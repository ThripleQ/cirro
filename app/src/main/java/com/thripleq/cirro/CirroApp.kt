@file:OptIn(UnstableApi::class)

package com.thripleq.cirro

import androidx.media3.common.util.UnstableApi
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
// 非 deprecated 的那一处（`androidx.hilt.navigation.compose` 只是转发的旧位置，站内其余文件
// 已统一到下面这个包）；改这一行两处 `hiltViewModel()` 的弃用告警一起消掉，行为不变。
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.thripleq.cirro.core.net.ApiPreferences
import com.thripleq.cirro.core.playback.PlayerHolder
import com.thripleq.cirro.core.repo.CommentThread
import com.thripleq.cirro.ui.components.CommentsOpener
import com.thripleq.cirro.ui.components.LocalCommentsOpener
import com.thripleq.cirro.ui.components.LocalOwnedTracks
import com.thripleq.cirro.ui.components.RevealLayer
import com.thripleq.cirro.ui.menu.LocalTrackMenu
import com.thripleq.cirro.ui.menu.TrackMenuController
import com.thripleq.cirro.ui.menu.TrackMenuHost
import com.thripleq.cirro.ui.menu.TrackMenuViewModel
import com.thripleq.cirro.ui.playerbar.BottomTab
import com.thripleq.cirro.ui.playerbar.PlayerDock
import com.thripleq.cirro.ui.playerbar.rememberPlayerDockState
import com.thripleq.cirro.ui.profile.ProfileViewModel
import com.thripleq.cirro.ui.screens.ArtistScreen
import com.thripleq.cirro.ui.screens.CommentsScreen
import com.thripleq.cirro.ui.screens.HomeScreen
import com.thripleq.cirro.ui.screens.PodcastScreen
import com.thripleq.cirro.ui.screens.ProfileScreen
import com.thripleq.cirro.ui.screens.SearchScreen
import com.thripleq.cirro.ui.screens.SettingsScreen
import com.thripleq.cirro.ui.screens.TrackListScreen
import com.thripleq.cirro.ui.screens.WebLoginScreen
import com.thripleq.cirro.ui.theme.Motion
import com.thripleq.cirro.ui.update.UpdatePromptHost
import kotlinx.serialization.Serializable

/** Type-safe navigation destinations. Navigation lives only in [CirroApp]. */
@Serializable
object Home

@Serializable
object Search

@Serializable
object Profile

/** 设置页（入口在「我的」右上角）。 */
@Serializable
object Settings

/** [TrackListScreen] for a chart: chart id IS a playlist id. */
@Serializable
data class ChartDestination(val chartId: String, val name: String)

/**
 * Generic track list opened from the Profile tab: liked tracks, purchases, a
 * playlist or an album (see [TrackListSource] for the `source` values).
 */
@Serializable
data class TrackListDestination(val source: String, val id: String, val title: String)

/** Full-screen WebView login (official NetEase login page, Kanade-style). */
@Serializable
object WebLogin

/** 歌手主页（资料 + 热门单曲 + 专辑）。name/avatarUrl 由来源页带过来，
 *  让歌手页在数据回来前就能先把头部头像画出来（共享元素目标必须立即存在）。 */
@Serializable
data class ArtistDestination(
    val id: String,
    val name: String = "",
    val avatarUrl: String = "",
)

/** 播客/电台详情（资料 + 节目列表）。 */
@Serializable
data class RadioDestination(val id: String)

/** origin-reveal 浮现的目标：这些详情页从被点对象的矩形浮现进入。开关见 [Motion.RevealEnabled]。 */
private fun androidx.navigation.NavBackStackEntry.isRevealTarget(): Boolean =
    Motion.RevealEnabled && (
        destination.hasRoute<ChartDestination>() ||
            destination.hasRoute<TrackListDestination>() ||
            destination.hasRoute<ArtistDestination>() ||
            destination.hasRoute<RadioDestination>()
        )

/**
 * 详情页浮现进度：0=起点，1=全屏。方向感知——只有「正在被打开的子页」才从起点浮现，
 * 父页在被覆盖时保持满屏留底；返回时**被弹出的子页**收回，父页直接露底。
 *
 * 返回 `(进度, arm)`：前进进入时，进度在 [arm]（内容首次布局完成）前**恒为 0**——
 * 重详情页首次组合会吃掉一两帧，若不等布局就开跑，第一个画出来的帧已经长大、
 * 不贴着被点对象。[RevealLayer.onFirstLayout] 负责调用 [arm]。
 */
@Composable
private fun AnimatedVisibilityScope.rememberRevealProgress(
    forward: Boolean,
): Pair<State<Float>, () -> Unit> {
    // 关闭时：进度恒 1（满屏、无浮现）；RevealLayer 也不叠层，直接透传。
    if (!Motion.RevealEnabled) {
        return remember { mutableStateOf(1f) } to {}
    }
    var armed by remember { mutableStateOf(false) }
    val entering = transition.targetState == EnterExitState.Visible
    val target = when {
        entering && forward -> if (armed) 1f else 0f // 前进进入：从起点长出（等布局起手）
        !entering && !forward -> 0f                  // 返回时被弹出的子页：收回
        else -> 1f                                   // 父页留底 / 返回露底的父页：满屏
    }
    val progress = animateFloatAsState(
        targetValue = target,
        animationSpec = if (entering) Motion.revealEnter() else Motion.revealExit(),
        label = "revealProgress",
    )
    return progress to { armed = true }
}

/**
 * Root of the Compose UI: navigation graph + docked island + full-screen player.
 *
 * 常驻底部 dock（拉手+迷你播放条+底部导航）与全屏播放页合体在 [PlayerDock]：
 * 收起时只露 dock；点击迷你条整页弹出，迷你条上滑 1:1 跟手拉出全屏播放页。
 * 播放页盖住 dock 本身与下方内容，收起箭头/返回键回落。
 *
 * [startupReady] 由 MainActivity 传入（开屏是否已退场）：启动更新提示要等到这时才弹，
 * 否则会盖在品牌开屏上。
 */
@Composable
fun CirroApp(startupReady: Boolean = true) {
    val navController = rememberNavController()
    val context = LocalContext.current.applicationContext
    val player = remember { PlayerHolder.get(context) }
    // Profile 的 ViewModel 提升到 Activity 作用域，Profile 页与 WebLogin 页共用同一实例。
    // 登录成功 loadProfile 后 Profile 页自动刷新；且不依赖 Profile 是否在回退栈上
    // （原先 WebLogin 里 getBackStackEntry<Profile>() 在当前不在 Profile 栈时会崩）。
    val profileVm: ProfileViewModel = hiltViewModel()

    // 曲目 ⋮ 菜单：控制器与状态 VM 都挂在根上，和评论浮层同一层 —— 它要被**任意列表
    // 深处**的曲目行触发（歌单 / 榜单 / 专辑 / 喜欢 / 已购 / 每日推荐 / 搜索结果…），
    // 而菜单要做的事（下一首播放 / 喜欢 / 评论 / 分享）与是哪个列表毫无关系。
    // 见 [TrackMenuController] 的说明。
    //
    // 注意这里**不读** `trackMenu.target`：状态读在 [TrackMenuHost] 内部（它自带重组
    // 作用域），否则菜单一开一关会把整棵导航树一起重组。
    val trackMenu = remember { TrackMenuController() }
    val trackMenuVm: TrackMenuViewModel = hiltViewModel()
    // 喜欢失败 / 未登录 / 喜欢成功的提示。菜单是根上这一份，Toast 也在这里弹。
    LaunchedEffect(trackMenuVm) {
        trackMenuVm.message.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val destination = backStackEntry?.destination

    // 顶栏 tab 用「类型化路由 + 备用 route 串」双判定：hasRoute 在个别构建/混淆下
    // 可能匹配不到 object 路由，单靠它会让某个 tab 一直落进 lastTab，按钮不亮。
    val route = destination?.route.orEmpty()
    val currentTab = when {
        destination?.hasRoute<Home>() == true || route.endsWith("Home") ->
            BottomTab.ExploreTab
        destination?.hasRoute<Search>() == true || route.endsWith("Search") ->
            BottomTab.SearchTab
        destination?.hasRoute<Profile>() == true || route.endsWith("Profile") ->
            BottomTab.ProfileTab
        else -> null
    }
    // 详情页时保持进入前的 tab，避免导航高亮闪到探索。
    var lastTab by remember { mutableStateOf(BottomTab.ExploreTab) }
    LaunchedEffect(currentTab) {
        if (currentTab != null) lastTab = currentTab
    }
    val selectedTab = currentTab ?: lastTab

    // 列表详情页的应用栏与 dock 之间**不再有联动**：原先这里维护「头部按钮是否滑出视口」
    // 的三个状态，供 dock 中间那行操作行（收藏 / 播放全部 / 评论）显隐 —— 2026-10-05
    // 用户「dock 中间那一行删掉」后该行已从 PlayerDock 移除，这套上报/接力状态随之删除，
    // 详情页也不再需要把自己的 collection 与 onPlayAll 交给上层。
    // 网页登录是全屏页：不挂 dock，否则迷你条/底部导航会盖住官方登录页、挡住底部操作。
    val isWebLogin = destination?.hasRoute<WebLogin>() == true

    // dock 总高（dp）：PlayerDock 上报，供 Profile 展开壳底部让位。
    var islandHeightDp by remember { mutableStateOf(0f) }

    // 展开壳（探索大封面 / Profile 面板）是否打开：打开时收起底部导航，只留迷你播放条。
    var shellOpen by remember { mutableStateOf(false) }

    // 详情页浮现起点：进入被点对象前记录其窗口矩形，供 RevealLayer 用；返回/无值则居中浮现。
    var navOriginRect by remember { mutableStateOf<Rect?>(null) }
    // 导航方向：决定「谁在浮现」。前进时**子页**从被点对象长出、父页原地留底；返回时
    // **子页**沿原路收回、父页直接露底。若不分方向，父页会在子页进入时同时缩回去（两处
    // 浮现打架）。openWithOrigin=前进，goBack=返回。
    var navForward by remember { mutableStateOf(true) }
    fun openWithOrigin(rect: Rect?, navigate: () -> Unit) {
        navOriginRect = rect?.takeIf { it.width > 0f && it.height > 0f }
        navForward = true
        navigate()
    }
    fun goBack() {
        navForward = false
        navController.popBackStack()
    }
    // 未登录时点「去登录」：经典方案走 WebView 网页登录；开放平台方案没有网页登录，
    // 直接去设置页填写凭据并扫码。
    fun requestLogin() {
        if (ApiPreferences.isOpenApi(context)) {
            Toast.makeText(context, "当前使用开放平台 API，请在设置中配置凭据并扫码登录", Toast.LENGTH_SHORT).show()
            navController.navigate(Settings) { launchSingleTop = true }
        } else {
            navController.navigate(WebLogin)
        }
    }

    // 评论浮层：盖在被覆盖的页之上（那一页保持打开），不再是「只能从播放页进」——
    // 歌单/榜单页头部的评论胶囊、专辑页也走这里。三个入口的区别只在 threadId
    // （单曲 R_SO_4_ / 歌单 A_PL_0_ / 专辑 R_AL_3_），浮层本身是同一个。
    // 以「从评论按钮处浮现」的 origin-reveal 进入/退出。
    // 系统返回键由浮层内的 BackHandler 拦截。
    var commentsThreadId by remember { mutableStateOf<String?>(null) }
    // 收起期间仍要渲染内容：threadId/起点保留到浮现退场跑完（由下面的 derivedStateOf 控制卸载）。
    var commentsShownThread by remember { mutableStateOf("") }
    var commentsOrigin by remember { mutableStateOf<Rect?>(null) }
    // 内容首次布局后才起手（否则重列表组合吃掉一两帧，第一个画出来的帧已长大）。
    var commentsArmed by remember { mutableStateOf(false) }
    LaunchedEffect(commentsThreadId) { if (commentsThreadId == null) commentsArmed = false }
    val commentsProgress = animateFloatAsState(
        targetValue = if (commentsThreadId != null && commentsArmed) 1f else 0f,
        // reveal 开着时几何由 RevealLayer 解释（窗口从评论按钮矩形长到全屏），时长走 reveal 那套；
        // 关着时它只透传内容，转场由下面那层 graphicsLayer 承担 —— 两套 spec 必须成对换
        // （revealEnter 带 48ms 起手延迟，是给"起点贴住被点对象"用的；淡入不需要等）。
        animationSpec = when {
            Motion.RevealEnabled ->
                if (commentsThreadId != null && commentsArmed) Motion.revealEnter() else Motion.revealExit()
            else ->
                if (commentsThreadId != null && commentsArmed) Motion.overlayEnter() else Motion.overlayExit()
        },
        label = "commentsReveal",
    )
    // 只在「可见或退场未结束」时组合浮层；derivedStateOf 保证逐帧进度变化不触发重组。
    val commentsLayerVisible by remember {
        derivedStateOf { commentsThreadId != null || commentsProgress.value > 0.01f }
    }
    // 打开的入口。挂在根上交给内容深处取用（见 [LocalCommentsOpener] 的说明）：
    // 浮层必须画在全屏最上层，而触发的按钮在展开壳/面板深处，就地画会被壳的圆角裁掉。
    val commentsOpener = remember {
        CommentsOpener { thread, origin ->
            commentsShownThread = thread
            commentsOrigin = origin?.takeIf { it.width > 0f && it.height > 0f }
            commentsThreadId = thread
        }
    }

    // 已购镜像（已购单曲 / 已购数字专辑）：曲目行徽标要用它来区分红 PAY（需购买）与
    // 蓝 PAY（已购）。和评论浮层同一类问题 —— 用它的行分布在所有列表深处，而数据的
    // 来源（Activity 作用域的 ProfileViewModel，App 一启动就在加载）只在根上。
    val ownedTracks by profileVm.owned.collectAsStateWithLifecycle()

    // 播放页状态：常驻 dock 与全屏播放页合体（同一组件/同一份 progress）。
    // **展开播放页只剩两个入口**（2026-10-03 起）：
    //   1. 点底部迷你条本身 —— 由 PlayerDock 内部直接调 state.open()，走点按专用动画；
    //   2. 歌单/专辑页头部的「播放全部」—— 经 TrackListScreen 的 onOpenPlayer 到这里。
    // 列表里点某一首、搜索结果点某一首、歌手热歌、播客节目都**不再弹播放页**，只开始播放
    // （用户：「点一首歌进行播放不要进入播放页，就单纯开始播放就行」）。
    val dockState = rememberPlayerDockState()
    fun openPlayer() {
        // 「播放全部」：直接盖满全屏。
        dockState.open(toFull = true)
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        // 评论浮层的入口交给内容深处（歌单页头部那枚胶囊在展开壳里，就地画会被壳的
        // 圆角裁掉，所以浮层只能挂在根上）。见 [LocalCommentsOpener]。
        // 已购镜像同理：曲目徽标在任意列表里都要用，见 [LocalOwnedTracks]。
        CompositionLocalProvider(
            LocalCommentsOpener provides commentsOpener,
            LocalOwnedTracks provides ownedTracks,
            LocalTrackMenu provides trackMenu,
        ) {
        // 浮现目标的中性转场时长：**必须 ≥ RevealLayer 自己的动画**，否则 AnimatedContent
        // 会先结束、把下层来源页撤掉，而浮现窗口还没铺满 → 露背景。多给一点余量。
        val revealInMs = Motion.RevealEnterMs + Motion.RevealArmDelayMs + 120
        val revealOutMs = Motion.RevealExitMs + 120
        // 导航转场：克制的 fade + 4% 屏高轻位移（不与展开壳的“卡片生长”抢戏）。
        // 旧实现无自定义转场，走库默认的长 fade，且 tab 间切换无位移反馈。
        // 进入 220ms；退出 90ms 快速让位；pop 逆向稍慢收回。
        // 注意 tween 泛型随上下文推断：fadeIn 是 Float，slide*Vertically 是 Int。
        //
        // ⚠️ 浮现目标的**退出**转场必须用「非零」alpha 变化（这里取 0.999f）撑住时长。
        // 曾写成 `targetAlpha = 1f`（起点==终点），Compose 的 Transition 会判定该动画**瞬时
        // 完成**，于是退出页在 pop 的同一帧就被移除——羽化层根本没机会逐帧收回，观感就是
        // 「关闭没有动画」。0.999f 肉眼不可见，却是一个真实变化，能把退出页保活到窗口收回。
        SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
            NavHost(
                navController = navController,
                startDestination = Home,
                modifier = Modifier.fillMaxSize(),
                enterTransition = {
                    if (targetState.isRevealTarget()) {
                        // 详情页进入：视觉全交给 RevealLayer。这里让**进入页**全程不透明即可。
                        fadeIn(tween(revealInMs), initialAlpha = 1f)
                    } else {
                        fadeIn(tween(Motion.NavEnterMs, easing = Motion.Standard)) +
                            slideInVertically(tween(Motion.NavEnterMs, easing = Motion.Standard)) { it / 24 }
                    }
                },
                exitTransition = {
                    if (targetState.isRevealTarget()) {
                        // 来源页要在浮现窗口长满屏前一直铺底：0.999f 撑住 revealInMs。
                        fadeOut(tween(revealInMs), targetAlpha = 0.999f)
                    } else {
                        fadeOut(tween(Motion.NavExitMs, easing = Motion.Standard))
                    }
                },
                popEnterTransition = {
                    if (initialState.isRevealTarget()) {
                        // 从详情返回：下层页需在浮现退场期间一直铺底。
                        fadeIn(tween(revealOutMs), initialAlpha = 0.999f)
                    } else {
                        fadeIn(tween(Motion.NavEnterMs, easing = Motion.Standard)) +
                            slideInVertically(tween(Motion.NavEnterMs, easing = Motion.Standard)) { -it / 24 }
                    }
                },
                popExitTransition = {
                    if (initialState.isRevealTarget()) {
                        // 关键：退出子页必须保留 revealOutMs，羽化收回才看得到（见上注）。
                        fadeOut(tween(revealOutMs), targetAlpha = 0.999f)
                    } else {
                        fadeOut(tween(Motion.NavPopExitMs, easing = Motion.Standard)) +
                            slideOutVertically(tween(Motion.NavPopExitMs, easing = Motion.Standard)) { it / 24 }
                    }
                },
            ) {
                composable<Home> {
                    HomeScreen(
                        onOpenPlayer = ::openPlayer,
                        onWebLogin = { requestLogin() },
                        islandHeight = islandHeightDp,
                        onShellOpenChange = { shellOpen = it },
                        shared = this@SharedTransitionLayout,
                    )
                }
                composable<ChartDestination> { entry ->
                    val args = entry.toRoute<ChartDestination>()
                    val origin = remember { navOriginRect }
                    val (revealProgress, armReveal) = rememberRevealProgress(navForward)
                    RevealLayer(
                        fromRect = origin,
                        progress = revealProgress,
                        onFirstLayout = armReveal,
                    ) {
                    TrackListScreen(
                        source = "chart",
                        id = args.chartId,
                        title = args.name,
                        onBack = { goBack() },
                        onOpenPlayer = ::openPlayer,
                    )
                    }
                }
                composable<Search> {
                    SearchScreen(
                        onOpenTracks = { source, id, title, origin ->
                            openWithOrigin(origin) {
                                navController.navigate(TrackListDestination(source, id, title))
                            }
                        },
                        onOpenArtist = { id, name, avatarUrl, origin ->
                            openWithOrigin(origin) {
                                navController.navigate(ArtistDestination(id, name, avatarUrl))
                            }
                        },
                        onOpenRadio = { id, _, origin ->
                            openWithOrigin(origin) { navController.navigate(RadioDestination(id)) }
                        },
                        islandHeight = islandHeightDp,
                        shared = this@SharedTransitionLayout,
                        avScope = this,
                    )
                }
                composable<Profile> {
                    ProfileScreen(
                        onOpenTracks = { source, id, title ->
                            // Profile 卡片自有展开壳；其余（喜欢/已购/歌单网格）无起点 → 居中浮现。
                            openWithOrigin(null) {
                                navController.navigate(TrackListDestination(source, id, title))
                            }
                        },
                        onWebLogin = { requestLogin() },
                        onOpenSettings = { navController.navigate(Settings) },
                        onOpenPlayer = ::openPlayer,
                        islandHeight = islandHeightDp,
                        onShellOpenChange = { shellOpen = it },
                        shared = this@SharedTransitionLayout,
                        vm = profileVm,
                    )
                }
                composable<Settings> {
                    SettingsScreen(
                        onBack = { goBack() },
                        // 与「我的」页共用 Activity 作用域的 VM：设置页里的退出登录要
                        // 落在同一份状态上，回到「我的」才立刻是未登录样子。
                        vm = profileVm,
                        islandHeight = islandHeightDp,
                    )
                }
                composable<WebLogin> {
                    // 复用 Activity 作用域的 ProfileViewModel（与 Profile 页同一实例）：
                    // 登录成功 loadProfile 直接更新该实例，返回 Profile 页即已刷新。
                    WebLoginScreen(
                        onDone = { navController.popBackStack() },
                        onBack = { goBack() },
                        vm = profileVm,
                    )
                }
                composable<TrackListDestination> { entry ->
                    val args = entry.toRoute<TrackListDestination>()
                    val origin = remember { navOriginRect }
                    val (revealProgress, armReveal) = rememberRevealProgress(navForward)
                    RevealLayer(
                        fromRect = origin,
                        progress = revealProgress,
                        onFirstLayout = armReveal,
                    ) {
                    TrackListScreen(
                        source = args.source,
                        id = args.id,
                        title = args.title,
                        onBack = { goBack() },
                        onOpenPlayer = ::openPlayer,
                    )
                    }
                }
                composable<ArtistDestination> { entry ->
                    val args = entry.toRoute<ArtistDestination>()
                    val avScope = this
                    val shared = this@SharedTransitionLayout
                    val origin = remember { navOriginRect }
                    val (revealProgress, armReveal) = rememberRevealProgress(navForward)
                    RevealLayer(
                        fromRect = origin,
                        progress = revealProgress,
                        onFirstLayout = armReveal,
                    ) {
                    ArtistScreen(
                        id = args.id,
                        name = args.name,
                        avatarUrl = args.avatarUrl,
                        onBack = { goBack() },
                        onOpenAlbum = { albumId, title, rect ->
                            openWithOrigin(rect) {
                                navController.navigate(TrackListDestination("album", albumId, title))
                            }
                        },
                        islandHeight = islandHeightDp,
                        shared = shared,
                        avScope = avScope,
                    )
                    }
                }
                composable<RadioDestination> { entry ->
                    val args = entry.toRoute<RadioDestination>()
                    val origin = remember { navOriginRect }
                    val (revealProgress, armReveal) = rememberRevealProgress(navForward)
                    RevealLayer(
                        fromRect = origin,
                        progress = revealProgress,
                        onFirstLayout = armReveal,
                    ) {
                    PodcastScreen(
                        id = args.id,
                        onBack = { goBack() },
                        islandHeight = islandHeightDp,
                    )
                    }
                }
            }
        }

        // 常驻 dock + 全屏播放页（合体，单点挂载）：覆盖在内容层之上。
        // 网页登录页是全屏 WebView，不挂 dock，避免遮挡官方页面操作。
        if (!isWebLogin) {
            PlayerDock(
                player = player,
                state = dockState,
                selected = selectedTab,
                onSelectTab = { tab ->
                    // 先落地选中态：不依赖 navigate 后重组时路由匹配能否命中，
                    // 点「我的」等 tab 时胶囊立刻亮起；详情页时仍由 lastTab 保持。
                    lastTab = tab
                    navController.navigate(tab.route) {
                        popUpTo(navController.graph.findStartDestination().id) {
                            saveState = true
                        }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                navVisible = !shellOpen,
                onComments = { rect ->
                    // 播放页盖在导航图之上：评论以浮层形式再盖在播放页之上，
                    // 播放页保持打开；以评论按钮矩形为起点浮现。
                    player.currentMediaItem?.mediaId?.let { id ->
                        commentsOpener.open(CommentThread.song(id), rect)
                    }
                },
                onIslandHeightChange = { islandHeightDp = it },
            )
        }

        // ---- 启动更新提示（独立窗口，画在哪一层都不影响层级）----
        // 只提示、不带下载：点「去设置」交给设置页里那一行继续（下载 / 安装）。
        UpdatePromptHost(
            startupReady = startupReady,
            onSettingsScreen = destination?.hasRoute<Settings>() == true,
            onOpenSettings = {
                navController.navigate(Settings) { launchSingleTop = true }
            },
        )

        // ---- 评论浮层（最上层）----
        // 置于 PlayerDock 之后：绘制顺序在播放页之上；播放页仍在组合中、保持打开。
        // BackHandler 在 CommentsScreen 内，晚于 PlayerPage 注册，返回键优先关评论。
        if (commentsLayerVisible && commentsShownThread.isNotEmpty()) {
            // reveal 关着时 [RevealLayer] 只会**透传内容**（`RevealEnabled == false` 时它早退）：
            // 既不叠浮现层，也**不回调 onFirstLayout**。于是两件事都没人管 ——
            //   ① 没人 arm ⇒ `commentsProgress` 恒为 0；
            //   ② 浮层没有任何转场。
            // 详情页那类有 NavHost 的 fade + slide 兜底，**评论浮层不是导航目的地**（不经 NavHost），
            // 所以这两件事只能在这里自己补（2026-10-10 用户：「打开评论区没做动画」）。
            val overlayRisePx = with(LocalDensity.current) { Motion.OverlayRiseDp.dp.toPx() }
            Box(
                Modifier
                    .fillMaxSize()
                    // 兜底 arm：内容首次布局后起手 —— 与 reveal 路径同一个语义（第一帧必须
                    // 停在起点、不能已经长大）。reveal 开着时交给 RevealLayer 自己回调，
                    // 这里就不再插一手（多 arm 一次会让浮现提前一帧起跑）。
                    .then(
                        if (Motion.RevealEnabled) Modifier
                        else Modifier.onGloballyPositioned { commentsArmed = true },
                    )
                    // 兜底转场：淡入 + 从"略微缩小 + 偏下"长到全屏，读作一块面浮上来。
                    // 只在 reveal 关着时生效；开着时进度被 RevealLayer 解释成浮现几何，
                    // 这里保持恒等变换（同一帧内两个 alpha 叠乘会double-dip）。
                    // 读 progress 在 draw 阶段，逐帧动画不触发重组。
                    .graphicsLayer {
                        if (!Motion.RevealEnabled) {
                            val t = commentsProgress.value
                            alpha = t
                            val s = lerp(Motion.OverlayEnterScale, 1f, t)
                            scaleX = s
                            scaleY = s
                            translationY = (1f - t) * overlayRisePx
                        }
                    },
            ) {
                RevealLayer(
                    fromRect = commentsOrigin,
                    progress = commentsProgress,
                    onFirstLayout = { commentsArmed = true },
                ) {
                    CommentsScreen(
                        threadId = commentsShownThread,
                        onBack = { commentsThreadId = null },
                        islandHeight = 0f,
                    )
                }
            }
        }

        // ---- 曲目 ⋮ 菜单（全站共用一份）----
        // 与评论浮层、已购镜像同一套办法：深处要用、来源在根上。放在 provider 之内
        // 是为了让它拿得到 [LocalCommentsOpener]（「评论」那一项要用）。
        // 面板本身是 ModalBottomSheet（独立窗口），画在哪一层都不影响层级。
        TrackMenuHost(controller = trackMenu, vm = trackMenuVm)
        }
    }
}
