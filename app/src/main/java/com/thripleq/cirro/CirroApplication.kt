@file:OptIn(UnstableApi::class)

package com.thripleq.cirro

import androidx.media3.common.util.UnstableApi
import android.app.Application
import android.os.Build
import android.os.StrictMode
import coil.Coil
import coil.ImageLoader
import coil.disk.DiskCache
import com.thripleq.cirro.core.playback.PlaybackStateStore
import com.thripleq.cirro.core.playback.PlaybackUrls
import com.thripleq.cirro.core.playback.PlayerHolder
import com.thripleq.cirro.core.playback.RoamingController
import com.thripleq.cirro.core.playback.ScrobbleReporter
import com.thripleq.cirro.core.startup.StartupGate
import com.thripleq.cirro.core.update.UpdateManager
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** App entry point; Hilt generates the dependency graph rooted here. */
@HiltAndroidApp
class CirroApplication : Application() {

    // 播放器的惰性 URL 解析器（ResolvingDataSource 在 ExoPlayer 加载线程上回调）。
    // 必须在任何 PlayerHolder.get() 之前安装好，Application.onCreate 是所有
    // Activity/Service 之前唯一确定的时机。
    @Inject
    lateinit var playbackUrls: PlaybackUrls

    // 可选播放上报的出口（设置页开关默认关）。安装时机同 URL 解析器：必须早于
    // 任何 PlayerHolder.get()，否则第一次播放的判据会漏掉。
    @Inject
    lateinit var scrobbleReporter: ScrobbleReporter

    /** 开屏的「就绪」判据之一见 [com.thripleq.cirro.core.startup.StartupGate]。 */
    /** 私人漫游控制器：注册外部播放退出钩子并恢复上次漫游会话。 */
    @Inject
    lateinit var roamingController: RoamingController
    @Inject
    lateinit var startupGate: StartupGate

    override fun onCreate() {
        super.onCreate()
        PlayerHolder.installUrlSource(playbackUrls)
        PlayerHolder.installScrobbleSink(scrobbleReporter)
        roamingController.attach()
        if (BuildConfig.DEBUG) enableStrictMode()
        // 封面加载策略对齐成熟 Compose 播放器（InnerTune/ViMusic）的验证过路径：
        // 不预载、不限制并发（Coil 默认线程池 + LRU 已是千万设备验证过的行为）、磁盘缓存兜底。
        //
        // - 不预载：进列表不预拉一堆图（之前并发预载会一波占满 IO 线程，叠加滚动造成掉帧）。
        // - 磁盘缓存：封面持久化，首次冷缓存需下载，之后进入/重启命中磁盘，不再重复下载解码
        //   （实测"只有第一次卡"，正是磁盘缓存命中与否的差别）。
        // - crossfade(true)：加载完成淡入，观感顺滑（100ms 默认，不增 jank）。
        // - respectCacheHeaders(false)：网易云 CDN 若带 Cache-Control/Expires，默认 true 会跳过
        //   磁盘缓存每次重新下载 → 缓存看似"不生效"。关掉后永远命中磁盘缓存。
        // - allowHardware(true)：硬件位图，GPU 直接渲染纹理，减少 CPU 上传位图开销（CPU 是瓶颈）。
        val imageLoader = ImageLoader.Builder(this)
            .crossfade(true)
            .respectCacheHeaders(false)
            .allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .build()
            }
            .build()
        Coil.setImageLoader(imageLoader)
        // 播放状态（队列/进度）的读盘 + 解析搬到 IO 线程先做掉：它本来会在
        // `PlayerHolder.get()` 里同步执行，而那是在**首帧组合期的主线程**上
        // （restore → PlaybackStateStore.load）。这里提前预热，首帧只剩「取缓存」。
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { PlaybackStateStore.prewarm(applicationContext) }
            } finally {
                // 开屏的第三条就绪信号：**迷你条的有无**已定（= 上次队列恢复完了）。
                // 预热失败也算到 —— 那时 `PlayerHolder` 会走真读那条路，页面上至多是
                // 没有迷你条，不该为它把开屏多盖几秒。
                startupGate.signal(StartupGate.Signal.Playback)
            }
        }
        // 启动静默检查新版（24h 节流，见 [UpdateManager.checkOnLaunch]）。结果只进状态机：
        // 有新版时由根上的提示弹一次、设置页那一行持续可见；不自动下载。
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { UpdateManager.checkOnLaunch(applicationContext) }
        }
    }

    /** Debug-only: surface main-thread disk/network and leaks in logcat. */
    private fun enableStrictMode() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .penaltyLog()
                .build(),
        )
    }
}