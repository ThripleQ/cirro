@file:OptIn(UnstableApi::class)

package com.thripleq.cirro.core.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.ExoPlayer
import com.thripleq.cirro.core.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 惰性音频 URL 的来源：由 [PlaybackUrls] 实现，[PlayerHolder] 在 ExoPlayer 打开
 * 字节流时用它解析签名 URL，并在签名过期（CDN 403）时把它失效以触发重解析。
 */
interface PlaybackUrlSource {
    /**
     * 解析 song id 的签名音频 URL（附带**试听片段**信息，见 [PlayableUrl]）；
     * 不可播返回 null。运行在加载线程，需阻塞。
     */
    fun resolve(songId: String, originalId: String = ""): PlayableUrl?

    /**
     * 该曲**已知**的试听信息；只查缓存，不发请求。主线程调用（切歌那一刻要立刻决定收尾方式）。
     * 未知、已过期、或本来就不是试听 → null。
     */
    fun trialOf(songId: String): TrialClip?

    /** 该曲的试听身份是否**已知**（「不是试听」也算已知，与 [trialOf] 的 null 区分）。 */
    fun isTrialKnown(songId: String): Boolean

    /** 丢弃缓存的 URL，下次 [resolve] 重新请求（用于签名过期）。 */
    fun invalidate(songId: String)
}

/**
 * 播放上报的出口：由 [ScrobbleReporter] 实现、在 `CirroApplication` 启动时安装。
 *
 * 由 [PlayerHolder] 在**主线程**回调；实现方负责开关 / 登录判断与后台请求，
 * 不得阻塞。
 */
fun interface ScrobbleSink {
    /** 一首歌累计真正播放 [listenedSeconds] 秒后回调一次（同一次播放只回一次）。 */
    fun onScrobble(songId: String, listenedSeconds: Long)
}

/**
 * Process-scoped [ExoPlayer]. Built once with the byte-cache wired into its
 * media-source factory so every stream flows through [PlaybackCache].
 */
object PlayerHolder {

    @Volatile
    private var player: ExoPlayer? = null

    // 由 CirroApplication 在启动时安装（见 installUrlSource）。在 ExoPlayer 加载
    // 线程上被调用，实现必须阻塞且线程安全。
    @Volatile
    private var urlSource: PlaybackUrlSource? = null

    // 播放上报出口（见 installScrobbleSink）。默认 null = 不追踪也不上报。
    @Volatile
    private var scrobbleSink: ScrobbleSink? = null

    // ── 播放上报的累计状态（只在主线程读写）────────────────────────────────
    // 用「实际在播时长」而不是播放头位置：拖动进度条不该让一首没听的歌算作已听。
    private var scrobbleItemId: String? = null
    private var scrobbleDurationMs = 0L
    private var scrobbleListenedMs = 0L
    private var scrobbleAnchorMs = -1L
    private var scrobbled = false
    // 这一单是不是试听片段。按曲目记住而不是 flush 时读全局 currentTrial：
    // 切歌时试听监听器会先把身份换成**下一首**的，flush 旧歌就判错了。
    private var scrobbleTrial = false

    // 已为某首歌重试过一次的标记（签名过期原地重试，最多一次，避免死循环）。
    @Volatile
    private var retriedItemId: String? = null

    // 当前曲目是不是**试听片段**（非会员播 VIP 歌时官方只给 30 秒，见 [TrialClip]）。
    //
    // 写成 [Volatile] 而不是 Compose 状态：写入发生在加载线程（解析回调投回主线程前的读）
    // 与主线程（切歌）两处，读取方是 PlayerState 的 250ms 轮询与 togglePlay。
    // 值的**权威来源只有 URL 响应**：不从 Track.fee / payed 推（已购单曲 fee=1 但是整曲）。
    @Volatile
    private var currentTrial: TrialClip? = null

    // 当前队列（Track 原始对象）：MediaItem 只带 id+元数据，落盘/恢复需要完整 Track
    // （时长、专辑名等），故由 PlaybackLauncher 在入队时登记。
    @Volatile
    private var currentQueue: List<Track> = emptyList()

    // 播放器首次构建并完成上次状态恢复后的回调（RoamingController 用来挂监听/恢复漫游会话，
    // 避免 Application 在主线程提前触发 restore 的同步读盘，破坏启动预热）。
    private val readyListeners = mutableListOf<(ExoPlayer) -> Unit>()

    // 是否已尝试过恢复上次播放状态（进程内只恢复一次）。
    @Volatile
    private var restored = false

    // 前台播放服务是否已拉起。通知/后台保活都依赖它，任何播放路径都要覆盖
    // （含恢复后的"点播放"，那条路径不经过 PlaybackLauncher）。
    @Volatile
    private var foregroundServiceStarted = false

    /** Installs the lazy URL source used by the [ResolvingDataSource]. Call once at startup. */
    fun installUrlSource(source: PlaybackUrlSource) {
        urlSource = source
    }

    /** Installs the optional play-report sink. Call once at startup. */
    fun installScrobbleSink(sink: ScrobbleSink) {
        scrobbleSink = sink
    }

    /** 播放器是否已经创建（不触发构建/恢复）。 */
    fun hasPlayer(): Boolean = player != null

    /** 登记当前队列（供状态持久化落盘）。 */
    fun rememberQueue(tracks: List<Track>) {
        currentQueue = tracks
    }

    /**
     * 把 [track] 插到当前曲目的下一首位置（「下一首播放」）。
     *
     * ## 为什么必须同时改两份队列
     *
     * 播放器的队列（[MediaItem]）与 [currentQueue]（[Track]）是**按下标一一对应**的两份：
     * 落盘时用 `currentQueue[p.currentMediaItemIndex]` 取当前曲目（见 [persist]）。
     * 只往播放器里插、不动 [currentQueue]，两边下标就错开一格 —— 此后每次落盘都写错歌，
     * 下次冷启动恢复出来的是**另一首**。所以插入是「两份一起插同一个位置」的原子动作。
     *
     * 两份长度本来就对不上（例如恢复失败、或外部改过播放器队列）时**只插播放器**：
     * 这种情况下 [currentQueue] 已经不是权威映射，硬插只会把错位固定下来。等下一次
     * `setMediaItems`（PlaybackLauncher.play）重建两边的一致性。
     *
     * 必须在主线程调用（ExoPlayer 非线程安全）。
     */
    fun insertNext(context: Context, track: Track) {
        val p = get(context)
        if (p.mediaItemCount == 0) return
        // 入队**前**的长度，用来判断两份是否一致（add 之后就都是加过的了）。
        val inSync = currentQueue.size == p.mediaItemCount
        val at = (p.currentMediaItemIndex + 1).coerceIn(0, p.mediaItemCount)
        p.addMediaItem(at, trackMediaItem(track))
        if (inSync) {
            currentQueue = currentQueue.toMutableList().apply { add(at.coerceIn(0, size), track) }
        }
    }

    /**
     * 往当前队列末尾追加一首/一批歌（私人漫游连续补给）。
     *
     * 与 [insertNext] 同一套「两份队列按下标一一对应」的约束：追加两份一起追加，
     * 不同步时只动播放器，等下次 `setMediaItems` 重建一致性。追加后立即落盘。
     * 必须在主线程调用。
     */
    fun appendTracks(context: Context, tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val p = get(context)
        val inSync = currentQueue.size == p.mediaItemCount
        p.addMediaItems(tracks.map(::trackMediaItem))
        if (inSync) currentQueue = currentQueue + tracks
        persist(context, p)
    }

    /**
     * 前台服务销毁时回调（用户划掉通知 / 系统回收服务）：复位标记。
     * 否则标记仍为 true，之后的播放路径会跳过 [ensureForegroundService]，
     * 导致没有媒体通知、进程在后台也更易被系统回收。
     */
    fun onServiceDestroyed() {
        foregroundServiceStarted = false
    }

    // 错误恢复用的协程作用域。object 单例的普通属性在类初始化时就求值；
    // 用 lazy 推迟到首次真正需要时再取 Main dispatcher，避免在非 UI 线程
    // （如无 Looper 的工作线程）首次触碰对象导致 Main.immediate 初始化失败。
    private val recoveryScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
    private var recoveryJob: Job? = null

    // 状态持久化用的作用域（与 recoveryScope 同理，lazy 推迟 Main dispatcher 初始化）。
    private val persistScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    fun get(context: Context): ExoPlayer = player ?: synchronized(this) {
        player ?: build(context).also {
            it.addErrorRecovery()
            it.attachTrialTracking()
            it.attachScrobbleTracking()
            it.attachStatePersistence(context.applicationContext)
            player = it
            restore(it, context.applicationContext)
            val ready = readyListeners.toList()
            readyListeners.clear()
            ready.forEach { listener -> listener(it) }
        }
    }

    /**
     * 播放器就绪回调：已构建则立即回调，否则等首次 [get] 恢复完上次队列后回调。
     * 回调在主线程执行一次。
     */
    fun addPlayerReadyListener(listener: (ExoPlayer) -> Unit) {
        val existing = player
        if (existing != null) {
            listener(existing)
            return
        }
        val immediate = synchronized(this) {
            val p = player
            if (p == null) {
                readyListeners += listener
                null
            } else {
                p
            }
        }
        if (immediate != null) listener(immediate)
    }

    /**
     * 设置页切「允许与其他应用同时播放」后**立刻生效**。
     *
     * player 是进程级单例、只 build 一次，光落盘要等下次冷启动才见效；Media3 的
     * [Player.setAudioAttributes] 支持运行期改 `handleAudioFocus`（true→false 会顺带
     * 释放已持有的焦点）。必须在主线程调用（ExoPlayer 非线程安全）。
     * 播放器还没建时直接返回 —— [get] 创建时会读同一份偏好，不会漏掉。
     */
    fun applyAudioFocusPolicy(context: Context) {
        val p = player ?: return
        val handle = AudioFocusPolicy.handlesAudioFocus(
            PlaybackPreferences.allowConcurrentPlayback(context.applicationContext),
        )
        p.setAudioAttributes(p.audioAttributes, handle)
    }

    /**
     * 播放失败的处理，分两种：
     * - **可恢复的 IO 错误**（CDN 403 签名过期、网络抖动）：失效该曲 URL 缓存、
     *   原地 `prepare()` 重解析一次，而不是直接跳歌（成熟播放器的做法）。
     * - **不可恢复**（无版权/VIP、确实拿不到 URL）：跳到下一首，别让队列卡死在
     *   source error 上。队列已整单入队，通常下一首就在手边。
     */
    private fun ExoPlayer.addErrorRecovery() {
        addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                // 切到新曲目后清掉重试标记，让新曲目也有一次重试机会。
                retriedItemId = null
            }

            override fun onPlayerError(error: PlaybackException) {
                if (mediaItemCount == 0) return
                val id = currentMediaItem?.mediaId

                if (id != null && id != retriedItemId && error.isRetryableIo()) {
                    retriedItemId = id
                    urlSource?.invalidate(id)
                    // error 状态停在 STATE_IDLE：需要显式 prepare() 才会重新解析并加载。
                    prepare()
                    play()
                    return
                }

                if (nextMediaItemIndex != C.INDEX_UNSET) {
                    recover()
                    return
                }
                // 队列末尾失败：轮询等一会儿（万一是并发补队列的竞态），超时放弃。
                recoveryJob?.cancel()
                recoveryJob = recoveryScope.launch {
                    var attempts = 0
                    while (attempts < RECOVERY_WAIT_ATTEMPTS) {
                        delay(RECOVERY_POLL_MS)
                        attempts++
                        if (nextMediaItemIndex != C.INDEX_UNSET && mediaItemCount > 0) {
                            recover()
                            return@launch
                        }
                        if (playbackState != Player.STATE_IDLE) return@launch
                    }
                }
            }
        })
    }

    /** 该错误是否值得"失效 URL + 原地重试"（IO/HTTP/网络类），排除"无 URL 可播"。 */
    private fun PlaybackException.isRetryableIo(): Boolean {
        var t: Throwable? = this
        while (t != null) {
            if (t is NoPlayableUrlException) return false
            t = t.cause
        }
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            -> true
            else -> false
        }
    }

    private fun ExoPlayer.recover() {
        seekToNextMediaItem()
        // error 状态 player 停在 STATE_IDLE：seekToNextMediaItem 只切换 index，
        // 不会自动开始缓冲；必须显式 prepare() 才会重新加载下一首的音频。
        prepare()
        play()
    }

    // ── 试听片段（VIP 歌非会员只给 30 秒，见 TrialClip）──────────────────────────

    /** 当前曲目是否为试听片段；不是（或尚未解析出来）返回 null。UI 与收尾逻辑都读它。 */
    fun currentTrial(): TrialClip? = currentTrial

    /**
     * 登记当前曲目的试听身份并据此决定收尾方式。
     *
     * ## 三条登记来源，缺一不可
     *
     * 1. **切歌那一刻查缓存**（本函数，主线程）。查到的往往是**预加载**过的那首 ——
     *    ExoPlayer 会在当前曲还没播完时就去解析下一首的 URL，那次解析的回调会因为
     *    「已经不是当前曲」被丢弃（见 [onResolved]），所以缓存是此刻唯一的线索。
     * 2. **解析回调补登记**。首次播放时缓存里还没有，切歌那刻查不到。
     * 3. **补解析**（[learnTrial]）。前两条都盖不住**字节缓存命中**：缓存位于解析器的
     *    上游（见 `PlayerHolder.build`），命中时 ExoPlayer 根本不解析 URL，进程重启后
     *    URL 缓存也是空的 —— 一首缓存过的试听曲会以「不知道」的身份播放：没有「试听」
     *    标、播到片段末尾还会自动跳下一首。2026-10-24 真机复现（Lovesong，fee=1，
     *    缓存命中，0:29 的片段却没有试听标）。所以身份未知时主动解析一次。
     *
     * ## 为什么必须显式复位
     *
     * [Player.pauseAtEndOfMediaItems] 作用于**每一首**（不是「设置过的某一首」）：上一首
     * 试听留下的 true 若不复位，下一首正常歌也会在末尾停住、不再连播。所以这里对每一首
     * 都重算一次：是试听 → true，否则 → false。
     *
     * 参数取 [ExoPlayer] 而不是 [Player]：`pauseAtEndOfMediaItems` 是 `ExoPlayer` 自己的
     * 属性（不在 `Player` 接口上），而全 app 的这个实例本来就是 ExoPlayer。
     */
    fun refreshTrial(player: ExoPlayer, learn: Boolean = true) {
        val id = player.currentMediaItem?.mediaId
        player.applyTrial(id?.let { urlSource?.trialOf(it) })
        if (learn && id != null && urlSource?.isTrialKnown(id) == false) {
            val orig = player.currentMediaItem?.localConfiguration?.uri
                ?.let { PlaybackUrls.originalId(it) }.orEmpty()
            learnTrial(id, orig)
        }
    }

    /**
     * 试听身份未知时补一次解析（见 [refreshTrial] 第 3 条）。
     *
     * 补解析结果会写进 [PlaybackUrls] 的缓存，所以同一进程里每首歌至多一次；与 ExoPlayer
     * 自己的解析并发时，由 `PlaybackUrls.resolve` 的按曲锁合并成一次请求。结果只在
     * 「仍是当前曲」时才登记（同 [onResolved]），免得预加载的身份落到别的歌头上。
     */
    private fun learnTrial(id: String, originalId: String) {
        persistScope.launch {
            if (urlSource?.isTrialKnown(id) != false) return@launch
            val playable = withContext(Dispatchers.IO) {
                urlSource?.resolve(id, originalId)
            } ?: return@launch
            applyResolved(id, playable)
        }
    }

    /**
     * 登记（或清除）当前曲目的试听身份。[trial] 为 null 表示「按整曲播」。
     *
     * 状态只落在两个地方，都是播放器自己的：本对象的 [currentTrial]（给 UI 与
     * [togglePlay] 读）与 [ExoPlayer.pauseAtEndOfMediaItems]（给播放器读）。
     */
    private fun ExoPlayer.applyTrial(trial: TrialClip?) {
        currentTrial = trial
        // 片段末尾停住，而不是自动跳下一首 —— 官方客户端就是这个语义（用户 2026-10-11 选定）。
        // 队列整单入队本来是「连播交给 ExoPlayer」的，这里是**唯一**刻意打断连播的地方，
        // 所以条件必须窄到「确实是官方给的试听片段」。
        pauseAtEndOfMediaItems = trial != null
    }

    /**
     * 解析回来的登记时机：**只在它仍是当前曲目时**才登记。
     *
     * 解析是预加载式的 —— 一首歌还在播时，下一首的 URL 可能已经解析完。那条结果若直接
     * 写进共享状态，就会把「下一首是试听」标到当前曲头上（歌曲 A 播到一半被叫停）。
     * 判等放在主线程做：`currentMediaItem` 只能在主线程读。
     */
    private fun onResolved(id: String, playable: PlayableUrl) {
        persistScope.launch { applyResolved(id, playable) }
    }

    private fun applyResolved(id: String, playable: PlayableUrl) {
        val p = player ?: return
        if (p.currentMediaItem?.mediaId != id) return
        p.applyTrial(playable.trial)
    }

    /**
     * 播放头是否停在试听片段的末尾。
     *
     * 一个判据两处用：**UI 的「试听已结束」提示**与 [togglePlay] 的「重播片段」。两者必须是
     * 同一条 —— 分开写迟早会出现「界面说结束了、但点播放毫无反应」这种组合。
     *
     * 容差取 400ms：比 UI 的 250ms 轮询粗一档，避免把「刚起播」误判成「已到末尾」。
     * 只认 `pauseAtEndOfMediaItems` 停下后的 `STATE_READY`：缓冲中的 `isPlaying == false`
     * 不是「结束」，靠 state 把它们分开。
     */
    fun isTrialEnded(player: Player): Boolean {
        if (currentTrial == null) return false
        if (player.playbackState != Player.STATE_READY) return false
        val duration = player.duration
        return duration > 0L && player.currentPosition >= duration - TRIAL_END_EPS_MS
    }

    /** 切歌/入队时重算试听身份（见 [refreshTrial]）。 */
    private fun ExoPlayer.attachTrialTracking() {
        val p = this
        addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // 走 refreshTrial 而不是只查缓存：缓存命中时身份可能未知，需要补解析。
                // 恢复态（冷启动 setMediaItems，暂停 + IDLE）例外：那时用户还没点播放，
                // 补解析会打破「未点播放不发网络请求」（见 restore）；点播放时 togglePlay 补。
                val coldRestore = playbackState == Player.STATE_IDLE && !playWhenReady
                refreshTrial(p, learn = !coldRestore)
            }
        })
    }

    /**
     * 播放状态持久化：切歌/播放暂停/随机/循环/进入 READY 时落盘，另每
     * [POSITION_SAVE_INTERVAL_MS] 落一次进度（只靠事件的话，进程被杀时进度会停在
     * 最后一次事件那一刻，比如刚切歌的 0:00）。
     */
    private fun ExoPlayer.attachStatePersistence(context: Context) {
        val p = this
        addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // play() 一旦被调用就拉起前台服务（含恢复后点播放这条不经 Launcher 的路径），
                // 否则无通知、且退到后台可能被系统杀进程。
                if (playWhenReady) ensureForegroundService(context)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                persist(context, p)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                persist(context, p)
                if (isPlaying) ensureForegroundService(context)
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                persist(context, p)
            }

            override fun onShuffleModeEnabledChanged(enabled: Boolean) {
                persist(context, p)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY || state == Player.STATE_ENDED) {
                    persist(context, p)
                }
            }
        })
        persistScope.launch {
            while (true) {
                delay(POSITION_SAVE_INTERVAL_MS)
                if (p.isPlaying) {
                    persist(context, p)
                    // 上报判据也在同一条 5s 心跳里推进：不另起轮询，暂停/切歌时立即 flush。
                    p.tickScrobble()
                }
            }
        }
    }

    // ── 播放上报（可选，设置页开关；判据见 ScrobbleReporter）─────────────────────

    /**
     * 追踪「这首歌真正播了多久」，够条件就交给 [scrobbleSink] 回调一次。
     *
     * 只在**实际播放**时累计（isPlaying 区间），暂停/拖动不计；切歌、暂停、
     * 播完都 flush 一次。试听片段不上报 —— 那不是完整播放（见 [currentTrial]）。
     *
     * 阈值 = min(曲长一半, [MAX_SCROBBLE_MS])，对齐成熟播放器的 scrobble 口径：
     * 正常歌听一半就算一次，超长歌最多听到 4 分钟即算。
     */
    private fun ExoPlayer.attachScrobbleTracking() {
        val p = this
        addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // 先给上一首结账（此时 scrobbleItemId 还是它），再开新的一单。
                p.flushScrobble()
                beginScrobble(mediaItem, p)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    scrobbleAnchorMs = SystemClock.elapsedRealtime()
                } else {
                    p.flushScrobble()
                    scrobbleAnchorMs = -1L
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) p.flushScrobble()
            }
        })
        // 监听器装上时可能已有当前曲目（恢复队列在 attach 之后才 setMediaItems，
        // 但别赌那条回调的顺序）—— 先按当前状态开一单。
        beginScrobble(p.currentMediaItem, p)
    }

    private fun beginScrobble(item: MediaItem?, p: Player) {
        scrobbleItemId = item?.mediaId
        scrobbleDurationMs = item?.mediaMetadata?.durationMs ?: 0L
        scrobbleListenedMs = 0L
        scrobbled = false
        scrobbleTrial = currentTrial != null
        scrobbleAnchorMs = if (p.isPlaying) SystemClock.elapsedRealtime() else -1L
    }

    /** 把上次锚点到此刻的真实在播时长记入账本；没在播时是空操作。 */
    private fun accumulateScrobble() {
        val now = SystemClock.elapsedRealtime()
        if (scrobbleAnchorMs < 0L) return
        scrobbleListenedMs += (now - scrobbleAnchorMs).coerceAtLeast(0L)
        scrobbleAnchorMs = now
    }

    private fun ExoPlayer.tickScrobble() {
        accumulateScrobble()
        flushScrobble()
    }

    /** 够条件就回调一次；同一次播放（到下次切歌为止）只回一次。 */
    private fun ExoPlayer.flushScrobble() {
        val id = scrobbleItemId ?: return
        if (scrobbled) return
        // 试听身份可能是起播后才解析出来的：仍停在这一首时刷新本单的判据。
        if (currentMediaItem?.mediaId == id) scrobbleTrial = currentTrial != null
        if (scrobbleTrial) return
        var duration = scrobbleDurationMs
        if (duration <= 0L && currentMediaItem?.mediaId == id) {
            duration = this.duration.coerceAtLeast(0L)
        }
        if (duration <= 0L) return
        val listened = scrobbleListenedMs
        if (listened < minOf(duration / 2, MAX_SCROBBLE_MS)) return
        scrobbled = true
        // 秒数取整：服务端 time 字段是秒。至少 1 秒，避免极短曲报 0。
        scrobbleSink?.onScrobble(id, (listened / 1000).coerceAtLeast(1L))
    }

    private fun persist(context: Context, p: ExoPlayer) {
        val queue = currentQueue
        if (queue.isEmpty() || p.mediaItemCount == 0) return
        PlaybackStateStore.save(
            context,
            PlaybackStateStore.Snapshot(
                queue = queue,
                index = p.currentMediaItemIndex.coerceIn(0, queue.lastIndex),
                positionMs = p.currentPosition.coerceAtLeast(0L),
                shuffle = p.shuffleModeEnabled,
                repeatMode = p.repeatMode,
            ),
        )
    }

    /** 幂等拉起前台播放服务；后台启动被系统拒绝时复位标记，下次再试。 */
    private fun ensureForegroundService(context: Context) {
        if (foregroundServiceStarted) return
        foregroundServiceStarted = true
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, PlaybackService::class.java),
            )
        } catch (_: Exception) {
            foregroundServiceStarted = false
        }
    }

    /**
     * App 在前台时调用：只要队列里已经有歌（**包括冷启动恢复出来的暂停态**），就把前台
     * 服务拉起来，让媒体通知从打开 App 那一刻就常驻 —— 通知不该只在按下播放之后才出现
     * （用户 2026-10-30：「通知应该是常驻的，不是播放时候才有」）。
     *
     * 幂等（见 [foregroundServiceStarted]）；队列为空（首次安装、从没播过任何东西）时
     * 什么都不做，免得弹出一张没内容的空通知。
     */
    fun ensureNotification(context: Context) {
        if (get(context).mediaItemCount == 0) return
        ensureForegroundService(context)
    }

    /** 启动时恢复上次的队列/进度/随机/循环；**恢复为暂停态**，等用户点播放。 */
    private fun restore(p: ExoPlayer, context: Context) {
        if (restored) return
        restored = true
        val snap = PlaybackStateStore.load(context) ?: return
        currentQueue = snap.queue
        val idx = snap.index.coerceIn(0, snap.queue.lastIndex)
        p.setMediaItems(snap.queue.map(::trackMediaItem), idx, snap.positionMs.coerceAtLeast(0L))
        p.shuffleModeEnabled = snap.shuffle
        // 播放顺序只有三档（见 [cyclePlayOrder]），旧快照里的 REPEAT_MODE_OFF 归到列表循环。
        p.repeatMode = if (snap.repeatMode == Player.REPEAT_MODE_OFF) {
            Player.REPEAT_MODE_ALL
        } else {
            snap.repeatMode
        }
        // 不 prepare()/play()：避免未点播放就发起网络请求；点播放时 togglePlay 会
        // 检测到 STATE_IDLE 自动 prepare（并补认领试听身份，见 [togglePlay]）。
    }

    /** error 或已恢复但尚未加载（STATE_IDLE）时都需 prepare，play() 才会真正出声。 */
    private fun Player.ensurePrepared() {
        if (playerError != null || playbackState == Player.STATE_IDLE) prepare()
    }

    /** 统一播放/暂停：error（或恢复后的 idle）状态下 play() 需先 prepare 才会加载。 */
    fun togglePlay(player: Player) {
        if (player.isPlaying) {
            player.pause()
            return
        }
        player.ensurePrepared()
        // 恢复态点播放时补认领试听身份：冷启动的 URL 缓存是空的，若这首的字节已缓存，
        // ExoPlayer 不会解析 URL，切歌回调也未必来（见 [learnTrial]）。
        if (player is ExoPlayer) refreshTrial(player)
        // 试听片段播完时播放器停在片段末尾（见 [applyTrial]）。此刻若直接 play()，播放头已经在
        // 末尾、会立刻再次停下 —— 用户读到的是「播放键坏了」。显式回到片段开头重播：
        // 试听语境下这是最不容易误会的处理（想跳到下一首，用户有 ⏭ 那颗按钮）。
        if (isTrialEnded(player)) player.seekTo(player.currentMediaItemIndex, 0L)
        player.play()
    }

    /** 统一下一首：error/idle 状态下 seekToNext 后必须 prepare+play 才会加载新曲目。 */
    fun skipNext(player: Player) {
        if (player.playerError != null || player.playbackState == Player.STATE_IDLE) {
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        } else {
            player.seekToNextMediaItem()
        }
    }

    /** 统一上一首：同上，error/idle 后需要显式 prepare 才能恢复加载。 */
    fun skipPrevious(player: Player) {
        if (player.playerError != null || player.playbackState == Player.STATE_IDLE) {
            player.seekToPreviousMediaItem()
            player.prepare()
            player.play()
        } else {
            player.seekToPreviousMediaItem()
        }
    }

    /** 统一 seek：error/idle 状态下拖动进度条同样需要先 prepare 恢复。 */
    fun seekTo(player: Player, positionMs: Long) {
        player.ensurePrepared()
        player.seekTo(positionMs)
    }

    /**
     * 播放顺序轮换，三档（对齐网易云）：列表循环 → 单曲循环 → 随机 → 列表循环。
     *
     * ExoPlayer 里只认 shuffle/repeat 两个互相独立的开关，这里把它们组合成**一个**轮换，
     * 因为用户心里就是一枚按钮：随机态固定 repeat=ALL（随机时从头到尾绕圈），
     * 不出现「随机 + 播完就停」这种第四种态。
     */
    fun cyclePlayOrder(player: Player) {
        when {
            player.shuffleModeEnabled -> {
                player.shuffleModeEnabled = false
                player.repeatMode = Player.REPEAT_MODE_ALL
            }
            player.repeatMode == Player.REPEAT_MODE_ONE -> {
                player.shuffleModeEnabled = true
                player.repeatMode = Player.REPEAT_MODE_ALL
            }
            else -> player.repeatMode = Player.REPEAT_MODE_ONE
        }
    }

    private fun build(context: Context): ExoPlayer {
        // Upstream HTTP (the audio CDN). Accept protocol redirects and keep a
        // UA so netease's CDN doesn't 4xx on us.
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(USER_AGENT)
            .setAllowCrossProtocolRedirects(true)

        val base = DefaultDataSource.Factory(context, http)

        // 惰性解析：队列里放的是合成 URI `cirro://song/<id>`，真正打开某首歌的字节流
        // 时才把 URI 换成签名 URL。放在 CacheDataSource 的**上游**，于是缓存键取合成
        // URI（稳定）：命中缓存根本不触发解析，签名 URL 轮换也不会让已缓存音频失效。
        val resolving = ResolvingDataSource.Factory(base) { dataSpec ->
            val id = PlaybackUrls.songId(dataSpec.uri)
            if (id == null) {
                dataSpec
            } else {
                val original = PlaybackUrls.originalId(dataSpec.uri)
                val playable = urlSource?.resolve(id, original) ?: throw NoPlayableUrlException(id)
                // 试听身份只能在解析这一刻拿到（body 只在这一层出现过），转交给主线程登记。
                onResolved(id, playable)
                dataSpec.withUri(Uri.parse(playable.url))
            }
        }

        // Byte-cache front: cache hit → local read; miss → resolve URL + range request.
        val cacheFactory = CacheDataSource.Factory()
            .setCache(PlaybackCache.get(context))
            .setUpstreamDataSourceFactory(resolving)

        val mediaFactory =
            androidx.media3.exoplayer.source.DefaultMediaSourceFactory(context)
                .setDataSourceFactory(cacheFactory)

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        // 创建时读一次偏好：关（默认）→ Media3 申请 AUDIOFOCUS_GAIN，独占焦点；
        // 开 → 不申请，两路声音并存。运行期在设置页改走 [applyAudioFocusPolicy]。
        val handleAudioFocus = AudioFocusPolicy.handlesAudioFocus(
            PlaybackPreferences.allowConcurrentPlayback(context),
        )

        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaFactory)
            .setAudioAttributes(audioAttributes, handleAudioFocus)
            // 流媒体用 NETWORK 唤醒锁（LOCAL 只持 CPU 锁，息屏后 WiFi 可能休眠，
            // 弱网/长缓冲时断流）。成熟播放器（Media3 示例 / ViMusic）均用 NETWORK。
            .setWakeMode(C.WAKE_MODE_NETWORK)
            // 拔耳机/蓝牙断开自动暂停：handleAudioFocus 只处理 AudioFocus，
            // 不覆盖 AUDIO_BECOMING_NOISY；不开会突然外放。
            .setHandleAudioBecomingNoisy(true)
            .build()
    }

    const val USER_AGENT = "cirro/0.1 (Android)"

    // 错误恢复轮询：间隔与次数共同决定最长等待(3s)。后台补队列可能还没就绪，
    // 等一小段让它补上；超时则放弃这首，避免播放长时间卡死在错误态。
    private const val RECOVERY_POLL_MS = 250L
    private const val RECOVERY_WAIT_ATTEMPTS = 12

    // 播放中进度落盘间隔：只靠事件落盘的话，进程被杀时进度最多回退到上次事件那一刻。
    private const val POSITION_SAVE_INTERVAL_MS = 5_000L

    // 「播放头已在试听片段末尾」的容差：比 UI 的 250ms 轮询粗一档。
    private const val TRIAL_END_EPS_MS = 400L

    // 上报判据的上限：再长的歌听到 4 分钟也算一次（曲长一半更小时取一半）。
    private const val MAX_SCROBBLE_MS = 240_000L
}
