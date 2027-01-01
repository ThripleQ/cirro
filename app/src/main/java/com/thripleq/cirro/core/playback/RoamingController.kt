package com.thripleq.cirro.core.playback

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.thripleq.cirro.core.model.RoamingMode
import com.thripleq.cirro.core.model.RoamingModes
import com.thripleq.cirro.core.model.Track
import com.thripleq.cirro.core.repo.HomeRepository
import com.thripleq.cirro.core.repo.ROAMING_BATCH
import com.thripleq.cirro.core.repo.ROAMING_MAX_ROUNDS
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 漫游 UI 状态：当前生效模式 + 是否正在拉取（切换/启动中）。 */
data class RoamingState(
    val mode: RoamingMode? = null,
    val starting: Boolean = false,
    val startingMode: RoamingMode? = null,
)

/**
 * 私人漫游控制器（**连续电台**语义，不是一次性有限队列）：
 *
 * - 选模式后顺序拉一批歌（服务端单次只给 2~3 首）入队开播，禁止随机，循环设为列表循环；
 * - 播放过程中队列剩余 <= 2 首时自动**顺序**再拉下一批、去重后追加；到末尾强行补歌；
 * - 用户主动播放别的歌单/单曲/播客（走 [PlaybackLauncher] 普通入队）时自动退出漫游，
 *   并恢复用户原来的随机/循环设置；
 * - 进程重启后若上次仍在漫游且队列还在，恢复漫游身份并继续补给；
 * - 退出登录/切换账号时清空记录。
 *
 * 所有方法（除注入外）都在主线程调用；协程调度回主线程更新播放器与状态。
 */
@Singleton
class RoamingController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val homeRepository: HomeRepository,
    private val playback: PlaybackLauncher,
) {

    private data class Session(
        val mode: RoamingMode,
        val ids: LinkedHashSet<String>,
        val savedShuffle: Boolean,
        val savedRepeat: Int,
    )

    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    private val _state = MutableStateFlow(RoamingState())
    val state: StateFlow<RoamingState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private var attached = false
    private var session: Session? = null
    private var startJob: Job? = null
    private var refillJob: Job? = null
    private var generation = 0
    private var refillWarned = false

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            maybeRefill()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) maybeRefill()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) maybeRefill()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            maybeRefill()
        }
    }

    /** 由 Application 在任何播放发生前调用一次（幂等）。 */
    fun attach() {
        if (attached) return
        attached = true
        playback.setExternalQueueStartListener { stopInternal(restoreOrder = true) }
        PlayerHolder.addPlayerReadyListener { player -> onPlayerReady(player) }
    }

    private fun onPlayerReady(player: ExoPlayer) {
        player.addListener(playerListener)
        if (!RoamingPreferences.active(context)) return
        val mode = RoamingModes.find(RoamingPreferences.modeId(context)) ?: RoamingModes.DEFAULT
        val ids = queueIds(player)
        if (ids.isEmpty()) {
            RoamingPreferences.setActive(context, false)
            return
        }
        session = Session(
            mode = mode,
            ids = ids,
            savedShuffle = RoamingPreferences.savedShuffle(context),
            savedRepeat = RoamingPreferences.savedRepeat(context),
        )
        _state.value = RoamingState(mode = mode)
        // 漫游按顺序连播；恢复出来的上一次快照可能是随机开着时的强制值，重新压一遍。
        player.shuffleModeEnabled = false
        player.repeatMode = Player.REPEAT_MODE_ALL
    }

    /**
     * 切换到 [mode] 的漫游（同模式再点也视为重新开一批）。先拉首批成功后再替换队列，
     * 拉取失败保留原来的会话/播放不中断。
     */
    fun start(mode: RoamingMode) {
        attach()
        val player = PlayerHolder.get(context)
        val oldSession = session
        val savedShuffle = oldSession?.savedShuffle ?: player.shuffleModeEnabled
        val savedRepeat = oldSession?.savedRepeat ?: player.repeatMode
        val token = ++generation
        refillJob?.cancel()
        startJob?.cancel()
        _state.value = RoamingState(
            mode = oldSession?.mode,
            starting = true,
            startingMode = mode,
        )
        startJob = scope.launch {
            val tracks = fetchNew(mode, exclude = emptySet(), wanted = ROAMING_BATCH)
            if (token != generation) return@launch
            if (tracks.isEmpty()) {
                _state.value = RoamingState(mode = oldSession?.mode)
                _messages.tryEmit("私人漫游加载失败，请检查网络或登录状态")
                if (oldSession != null) maybeRefill()
                return@launch
            }
            // 从普通播放进入漫游：记下用户原来的随机/循环设置；换模式则沿用之前记下的那一份。
            if (oldSession == null) {
                RoamingPreferences.setSavedOrder(context, savedShuffle, savedRepeat)
            }
            val newSession = Session(
                mode = mode,
                ids = LinkedHashSet(tracks.map { it.id }),
                savedShuffle = savedShuffle,
                savedRepeat = savedRepeat,
            )
            session = newSession
            refillWarned = false
            RoamingPreferences.setSession(context, mode.id, tracks.firstNotNullOfOrNull { it.artworkUrl })
            player.shuffleModeEnabled = false
            player.repeatMode = Player.REPEAT_MODE_ALL
            playback.playRoaming(context, tracks, 0)
            _state.value = RoamingState(mode = mode)
            maybeRefill()
        }
    }

    /** 结束漫游：停止补给并恢复用户原本的随机/循环设置（队列保留，不再继续追歌）。 */
    fun stop() = stopInternal(restoreOrder = true)

    /** 退出登录/切换账号：结束漫游并清空持久化记录（封面、模式、保存的播放顺序）。 */
    fun clear() {
        val s = session
        generation++
        startJob?.cancel()
        refillJob?.cancel()
        startJob = null
        refillJob = null
        session = null
        _state.value = RoamingState()
        RoamingPreferences.clear(context)
        if (s != null && PlayerHolder.hasPlayer()) {
            val player = PlayerHolder.get(context)
            player.shuffleModeEnabled = s.savedShuffle
            player.repeatMode = s.savedRepeat
        }
    }

    private fun stopInternal(restoreOrder: Boolean) {
        val s = session
        val wasActive = s != null || RoamingPreferences.active(context)
        generation++
        startJob?.cancel()
        refillJob?.cancel()
        startJob = null
        refillJob = null
        session = null
        refillWarned = false
        _state.value = RoamingState()
        if (wasActive) RoamingPreferences.setActive(context, false)
        if (restoreOrder && s != null) {
            val player = PlayerHolder.get(context)
            player.shuffleModeEnabled = s.savedShuffle
            player.repeatMode = s.savedRepeat
        }
    }

    private fun maybeRefill() {
        if (_state.value.starting) return
        val s = session ?: return
        val player = PlayerHolder.get(context)
        if (session !== s || player.mediaItemCount == 0) return
        val ended = player.playbackState == Player.STATE_ENDED
        if (!ended && !player.isPlaying && !player.playWhenReady) return
        val remaining = player.mediaItemCount - (player.currentMediaItemIndex + 1)
        if (!ended && remaining > REFILL_THRESHOLD) return
        if (refillJob?.isActive == true) return

        val token = generation
        refillJob = scope.launch {
            val exclude = HashSet(s.ids)
            exclude.addAll(queueIds(player))
            val more = fetchNew(s.mode, exclude, wanted = ROAMING_BATCH)
            if (token != generation || session !== s) return@launch
            if (more.isEmpty()) {
                if (!refillWarned) {
                    refillWarned = true
                    _messages.tryEmit("暂时没有更多漫游歌曲")
                }
                return@launch
            }
            s.ids.addAll(more.map { it.id })
            PlayerHolder.appendTracks(context, more)
            if (player.playbackState == Player.STATE_ENDED) {
                val firstNew = (player.mediaItemCount - more.size).coerceAtLeast(0)
                player.seekTo(firstNew, 0L)
                player.prepare()
                player.play()
            }
        }
    }

    /**
     * 取一批新歌：一次请求给 2~3 首，拿到非空新歌就采用这一批（不为了凑数再打一轮，
     * 否则服务端已经推进过的推荐流里多出的歌会被白白丢掉）。只有整批为空/全重复时
     * 才顺序重试，最多 [ROAMING_MAX_ROUNDS] 轮；连续两轮空响应直接放弃，避免断网刷请求。
     */
    private suspend fun fetchNew(
        mode: RoamingMode,
        exclude: Set<String>,
        wanted: Int,
    ): List<Track> {
        val out = ArrayList<Track>(wanted)
        val seen = HashSet(exclude)
        var rounds = 0
        var emptyRounds = 0
        while (out.isEmpty() && rounds < ROAMING_MAX_ROUNDS) {
            rounds++
            val batch = homeRepository.roamingBatch(mode, ROAMING_BATCH)
            if (batch.isEmpty()) {
                emptyRounds++
                if (emptyRounds >= 2) break
                continue
            }
            emptyRounds = 0
            for (track in batch) {
                if (out.size >= wanted) break
                if (track.id.isBlank() || !seen.add(track.id)) continue
                out += track
            }
        }
        return out
    }

    /** 当前播放器队列里的全部歌曲 id（主线程读 MediaItem，用来去重）。 */
    private fun queueIds(player: Player): LinkedHashSet<String> {
        val ids = LinkedHashSet<String>()
        for (i in 0 until player.mediaItemCount) {
            player.getMediaItemAt(i).mediaId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
        }
        return ids
    }

    private companion object {
        /** 剩余未播 <= 2 首时提前拉下一批（服务端单批 3 首，正好接上）。 */
        const val REFILL_THRESHOLD = 2
    }
}
