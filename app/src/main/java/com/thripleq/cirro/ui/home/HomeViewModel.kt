package com.thripleq.cirro.ui.home

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.thripleq.cirro.core.net.ApiPreferences
import com.thripleq.cirro.core.playback.PlaybackLauncher
import com.thripleq.cirro.core.playback.RoamingPreferences
import com.thripleq.cirro.core.repo.HomeRepository
import com.thripleq.cirro.core.repo.pickStyleTag
import com.thripleq.cirro.core.repo.styleWordFromTitle
import com.thripleq.cirro.core.model.PlaylistCard
import com.thripleq.cirro.core.model.RoamingModes
import com.thripleq.cirro.core.model.StyleTag
import com.thripleq.cirro.core.model.Track
import com.thripleq.cirro.core.startup.StartupGate
import com.thripleq.cirro.core.util.RefreshGate
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface HomeUiState {
    data object Loading : HomeUiState
    data object Error : HomeUiState

    /**
     * 逐块回填态：四个内容字段用 `null` 表示「这块还没拉到」，非空表示已就绪
     * （daily 的 `emptyList()` 表示就绪但确实没有/未登录，用于展示登录引导）。
     * 各块异步并行、一就绪即整体发布，让首屏先显示先到的区块，而不是等
     * 最慢的一块决定整页。
     */
    data class Ready(
        val loggedIn: Boolean,
        val playlists: List<PlaylistCard>?,
        /**
         * 「推荐歌单」区：**优先**首页 block 流里服务端按歌曲画像出的 6 张
         * （`HOMEPAGE_BLOCK_PLAYLIST_RCMD`），block 没给才退到每日推荐歌单
         * （`/weapi/v1/discovery/recommend/resource`）。
         *
         * 两个来源都带登录 cookie 才是个口味结果；这就是探索页新增的那一栏，
         * 以前只有 block 流却没解析，页面上自然显得「推荐很少」。
         */
        val recommended: List<PlaylistCard>? = null,
        /** 「推荐歌单」区的服务端栏目标题。 */
        val recommendedTitle: String? = null,
        /** 每日推荐歌单（`/weapi/v1/discovery/recommend/resource`，需登录），首张通常是私人雷达。 */
        val dailyPlaylists: List<PlaylistCard>? = null,
        val dailySongs: List<Track>?,
        /**
         * 「雷达歌单」区的卡（首页 block 流里 HOMEPAGE_BLOCK_MGC_PLAYLIST 那个
         * block，6 张官方雷达歌单：私人雷达 / 新歌雷达 / 会员雷达 / 乐迷雷达…）。
         * 它**不是**「精选推荐」里那张私人雷达功能卡 —— 后者见 [featured] 的
         * `radar_private`，两者数据源不同、故意不重名。
         */
        val radar: List<PlaylistCard>?,
        /** 雷达 block 的服务端栏目标题（未登录「网易云音乐的雷达歌单」/ 登录「<昵称>的雷达歌单」）。 */
        val radarTitle: String? = null,
        /**
         * 「精选推荐」**点了直接播**的功能卡的卡面（私人漫游 / 相似歌曲 / 相似艺人）。
         *
         * 2026-10-05 改：以前这些卡借「猜你喜欢」的歌曲封面（`guess[1]` / `guess[2]`）当
         * 卡面 —— 那是**东拼西凑**：卡面内容和卡片语义毫无关系（一张日语歌封面配「私人漫游」
         * 四个字），而且猜你喜欢那批数据一旦拿不到，这些卡的卡面就一起变白。
         * 现在各取**自己的内容源**：
         * - 私人漫游 → `/api/v1/radio/get` 出的第一首歌封面（就是点开后会播的那批歌之一）
         * - 相似艺人 → 种子歌手在 `/api/discovery/simiArtist` 里的第一个相似歌手头像
         *
         * 两者都是**卡片自己被点开后会给出的内容**，卡面因此与内容自洽。
         *
         * ## 卡面拿不到时**不借别人的图**（2026-10-05 晚，用户：「用 shimmer」）
         *
         * 原先这些卡各挂了**两级兜底**（先借猜你喜欢的歌曲封面 `guess[1]` / `guess[2]`，
         * 最后退到推荐歌单第一张 `playlists[0].coverUrl`）。问题是首页**逐块回填**：
         * [featured] 每发布一块就重算一次，而「推荐歌单」那块来得比 block 流早 ——
         * 于是多张卡同时落到**同一个** `playlists[0].coverUrl` 上，首屏闪一下
         * 「多张卡顶着同一张封面」（用户介意的那一瞬）；block 流到了之后又改成借
         * 猜你喜欢第 2、3 首的封面，与下方单曲行撞图，直到这些卡面真正回来才各就各位。
         *
         * 现在 null 就是 null，两级兜底**已删、别再挂回来**：卡面还没落定
         * （[cardFacesSettled] = false）时由 UI 画微光占位（见 [FeaturedCard.coverPending]）。
         *
         * 落定后**仍为 null → 整张卡不出场**（用户 2026-10-05：「如果是不存在而不是没加载完，
         * 就不显示」）。这两者是不同的：还在路上要闪微光（否则卡片凭空出现，位置会跳），
         * 确实没有就是没有 —— 一张顶着空壳的「相似艺人」既没信息量，还得占着一格。
         * 少掉的位置由 [featured] 末尾的补位卡自然填上。
         */
        val radioCover: String? = null,
        /**
         * 「相似歌曲」卡的卡面：种子歌在 `/weapi/discovery/simiSong` 里的
         * 第一首相似歌封面 —— 就是点开后会播的那批歌之一（与卡面内容自洽，
         * 理由同 [radioCover]）。未登录 / 种子拿不到 → null → 卡不出场。
         */
        val songCover: String? = null,
        val artistCover: String? = null,
        /**
         * 上面几笔卡面是否**已落定**（请求都回来了，不管有没有值）。
         *
         * false = 还在路上 → 卡面画 shimmer 微光；true = 有值就画图、没值那张卡就不出场。
         * **没有这一位就分不清「还没到」与「确实没有」**——前者该闪微光，后者不该
         * 一直闪（未登录时 `simiArtist` 返 301，相似艺人卡的卡面恒为 null）。
         */
        val cardFacesSettled: Boolean = false,
        /**
         * 「猜你喜欢的「XX」好歌」整块 —— 标题与歌曲都来自首页 block 流里的
         * `HOMEPAGE_BLOCK_STYLE_RCMD`（见 [HomeRepository.homePage]）。
         *
         * 以前这块是自己拼的：`/api/tag/list/get` 取风格词当标题、`style-tag/home/song`
         * 取几首歌。绕路不说，风格词还不是服务端真正给的那个，且任一环拿不到就整块
         * 变空 —— 连带「私人漫游 / 相似艺人」两张功能卡的封面（它们借这块的歌曲封面）
         * 一起空掉。现在直接吃 block 里的原数据。
         */
        val guessTitle: String? = null,
        /** 猜你喜欢的单曲，**按页分组**（每页 3 首，横滑翻页，见 [HomeContent]）。 */
        val guessPages: List<List<Track>> = emptyList(),
        /** 曲风标签总表（`/api/tag/list/get`），null = 还没拉到。 */
        val styles: List<StyleTag>? = null,
        /** 第二个曲风下的歌单（`/weapi/style-tag/home/playlist`）。 */
        val stylePlaylists: List<PlaylistCard>? = null,
        /**
         * 「场景音乐」卡：kanade 这一区是 **sceneTags**（清晨 / 夜晚 / 伤感 /
         * 治愈…的标签卡）。官方歌单分类里 category 2 = 场景、3 = 情感，标签名与
         * kanade 卡面重合，所以用它，封面取该标签下第一张热门歌单。
         * null = 还没拉到。
         */
        val scene: List<SceneCard>? = null,
    ) : HomeUiState {

        /**
         * 「猜你喜欢」区块标题。**优先用服务端给的**（block 的 `uiElement.subTitle.title`，
         * 形如「猜你喜欢的「日文」好歌」—— 那个风格词是按你口味算的，我们拼不出来），
         * 服务端没给才用曲风表自己拼一句兜底。
         */
        val guessHeadline: String
            get() = guessTitle?.takeIf { it.isNotBlank() }
                ?: styles?.firstOrNull()?.name?.takeIf { it.isNotBlank() }
                    ?.let { "猜你喜欢的「$it」好歌" }
                ?: "猜你喜欢的好歌"

        /**
         * 「猜你喜欢」的全部单曲（拍平，供直接播放用）。
         * 返回 null 表示这块还没就绪，UI 不渲染标题。
         */
        val guessSongs: List<Track>?
            get() = when {
                guessPages.isNotEmpty() -> guessPages.flatten()
                dailySongs == null -> null
                else -> dailySongs
            }

        /**
         * 场景音乐卡：直接用 [scene]（场景 / 情感标签卡）。
         *
         * 以前这里是「曲风歌单 / 大众推荐歌单」，与 kanade 的 sceneTags 不是一回事，
         * 而且与「雷达歌单」区共用推荐池会撞同一条歌单（见 466b035）。换成标签卡后
         * 数据源彻底分开，不会再撞。
         */
        val sceneCards: List<SceneCard> get() = scene.orEmpty()

        /** 「雷达歌单」区的卡：直接来自 [radar]（首页 block 流里的雷达 block）。 */
        val radarCards: List<PlaylistCard> get() = radar.orEmpty()

        /**
         * 「推荐歌单」区的最终卡面：block 流的按口味 6 张优先，拿不到才用每日推荐歌单。
         * 两者都是同一档「服务端按画像/口味出」的内容，不与 `/personalized/playlist`
         * 的大众池混用。
         */
        val recommendedCards: List<PlaylistCard>
            get() = recommended.orEmpty().ifEmpty { dailyPlaylists.orEmpty() }

        /** 「推荐歌单」区标题：服务端原文优先。 */
        val recommendedHeadline: String
            get() = recommendedTitle?.takeIf { it.isNotBlank() } ?: "推荐歌单"

        /**
         * 「精选推荐」横滑功能卡（布局与**内容**都照 kanade 主页，2026-10-17 复测）。
         *
         * kanade 登录态实测（uiautomator，逐张横滑到头）恰好 6 张，徽标 = 卡名、
         * 底部条 = 一句说明，顺序与文案如下 —— **我们按同一顺序、同一文案组装**：
         *
         * | # | 徽标 | 底部说明 | 我们的数据 |
         * |---|---|---|---|
         * | 1 | 每日推荐 | 符合你口味的新鲜好歌 | RECOMMEND_SONGS（需登录） |
         * | 2 | 私人漫游 | 多种听歌模式随心播放 | `/api/v1/radio/get`，点了直接播 |
         * | 3 | 私人雷达 | 你爱的歌值得反复聆听 | RECOMMEND_PLAYLISTS 里名称带「雷达」的那条 |
         * | 4 | 相似歌曲 | 从你喜欢的歌听起 | 种子歌（猜你喜欢第一首）→ `/weapi/discovery/simiSong`，点了直接播 |
         * | 5 | 相似艺人 | 从你喜欢的艺人听起 | 种子歌 → 歌手 → **相似歌手**（`/api/discovery/simiArtist`）→ 他们的热门歌 |
         * | 6 | 「XX」日推 | 你喜欢的XX歌曲 | 曲风歌单（style-tag 体系，风格词随账号口味） |
         *
         * ⚠️ 2026-10-17 起**不再放「热歌榜」卡**：旧实测（2026-10-04）以为 kanade
         * 首卡是它，登录态复测 6 张里没有 —— 按「kanade 没有的我们也不放」删掉。
         * toplist 数据仍归排行榜列表页（[ChartRepository] / TrackListViewModel），不删链路。
         *
         * 我们没有 kanade 那套 OpenAPI（个人开发者需成年，暂不可用），所以按同一视觉
         * 规格从**已有数据**组装等价物；拿不到就少一张，末尾用推荐歌单补位凑 6 张。
         */
        val featured: List<FeaturedCard> by lazy {
            // 私人雷达卡：从当日推荐池里挑名字带「雷达」的那条（通常是
            // 「今天从《X》听起|私人雷达」）。**必须按名过滤**：推荐池绝大多数条目
            // 是普通歌单，firstOrNull() 会把一张普通歌单当成私人雷达。
            //
            // 优先用「每日推荐歌单」里的私人雷达（`recommend/resource` 首张就是），
            // 再退到 block 的推荐歌单 / `/personalized/playlist` 大众池。数据源是
            // 这几处而不是下面的 radar —— 2026-10-04 起 radar 指「雷达歌单」区块
            // （首页 block 流里那 6 张雷达卡），而这张功能卡要的是「从你喜欢的歌
            // 听起」那条私人雷达；两者混用会让功能卡与雷达区第一张卡撞成同一张封面。
            val privateRadar = dailyPlaylists?.firstOrNull { it.name.contains("雷达") }
                ?: recommended?.firstOrNull { it.name.contains("雷达") }
                ?: playlists?.firstOrNull { it.name.contains("雷达") }
            // 补位去重：雷达区、推荐歌单区与私人雷达卡已经展示过的歌单，补位卡不再取，
            // 避免同一条歌单在一屏里出现两次（各区块 wire 不同只保证共享元素
            // 键唯一，视觉上还是会重复）。
            val used = radar.orEmpty().map { it.id }.toSet() +
                recommendedCards.map { it.id } +
                listOfNotNull(privateRadar?.id)
            // 「私人漫游 / 相似歌曲 / 相似艺人」不是歌单，没有歌单封面可用 ——
            // 卡面各自走 [Ready.radioCover] / [Ready.songCover] / [Ready.artistCover]
            //（各自的**内容源**）。
            //
            // 这里**故意不挂兜底**：卡面没到就让它空着，由 UI 画微光（`coverPending`）。
            // 原先的「借猜你喜欢歌曲封面 / 退到 playlists[0]」在逐块回填下会让几张卡
            // 同时落到同一张图上（首屏闪一下同图）、还会与下方单曲行撞图（见 [Ready.radioCover]）。
            val pending = !cardFacesSettled
            // 功能卡的出场条件：**卡面在路上**（出场闪微光）或**卡面已到手**。
            // 落定后仍无图 = 这张卡的内容源确实拿不到（未登录 simiArtist 返 301 等）→ 不出场。
            // 私人漫游需登录，且不再为卡面提前打接口消耗一批推荐：有上次漫游封面就用，
            // 没有就画内置渐变视觉；点击后进入模式选择面板而不是直接播放。
            val songShown = pending || songCover != null
            val artistShown = pending || artistCover != null
            buildList {
                if (!dailySongs.isNullOrEmpty()) {
                    add(
                        FeaturedCard(
                            "daily", dailySongs.first().artworkUrl,
                            "每日推荐", "符合你口味的新鲜好歌", HomeViewModel.DAILY_WIRE, "",
                        ),
                    )
                }
                if (loggedIn) {
                    add(
                        FeaturedCard(
                            "radio", radioCover,
                            "私人漫游", "多种听歌模式随心播放", "radio", "",
                            playKind = HomeViewModel.PLAY_RADIO,
                            roamCover = radioCover == null,
                        ),
                    )
                }
                // 心动模式：网易云在「精选推荐」里的功能入口 —— 以红心歌单和随机红心歌
                // 为种子生成「红心歌曲 + 相似推荐」混合队列（见 HomeRepository.heartModeSongs）。
                // 需登录；未登录时不展示（点开也不会凭空成功）。
                if (loggedIn) {
                    add(
                        FeaturedCard(
                            "heart", null,
                            "心动模式", "你的红心歌曲和相似推荐", "heart", "",
                            playKind = HomeViewModel.PLAY_HEART,
                            heartCover = true,
                        ),
                    )
                }
                privateRadar?.let {
                    add(
                        FeaturedCard(
                            "radar_private", it.coverUrl,
                            "私人雷达", "你爱的歌值得反复聆听", "fradar", it.id,
                        ),
                    )
                }
                if (songShown) {
                    add(
                        FeaturedCard(
                            "song", songCover,
                            "相似歌曲", "从你喜欢的歌听起", "song", "",
                            playKind = HomeViewModel.PLAY_SONG_SIMI,
                            coverPending = pending,
                        ),
                    )
                }
                if (artistShown) {
                    add(
                        FeaturedCard(
                            "artist", artistCover,
                            "相似艺人", "从你喜欢的艺人听起", "artist", "",
                            playKind = HomeViewModel.PLAY_ARTIST,
                            coverPending = pending,
                        ),
                    )
                }
                // 「XX日推」的口味词必须来自服务端（block 标题里的「华语」等），
                // 不能拿全局曲风表的第 1/2 个标签 —— 那是所有人的固定顺序。
                // 口味词在曲风表里匹配不到（如「日文」）就整张卡不出场，交给补位卡。
                val tasteWord = styleWordFromTitle(guessTitle)
                val styleTag = pickStyleTag(styles, tasteWord)
                val stylePick = stylePlaylists?.firstOrNull()
                if (styleTag != null && stylePick != null) {
                    val s = tasteWord ?: styleTag.name
                    add(
                        FeaturedCard(
                            "style_daily", stylePick.coverUrl,
                            "${s}日推", "你喜欢的${s}歌曲",
                            HomeViewModel.FEATURED_PLAYLIST_WIRE, stylePick.id,
                        ),
                    )
                }
                playlists.orEmpty().filter { it.id !in used }.forEachIndexed { i, p ->
                    if (size < 6) {
                        add(
                            FeaturedCard(
                                "pl$i", p.coverUrl, "歌单", p.name,
                                HomeViewModel.FEATURED_PLAYLIST_WIRE, p.id,
                            ),
                        )
                    }
                }
            }
        }

    }
}

/**
 * 「精选推荐」一张功能卡：方形封面 + 左上角白底徽标（卡名）+ 底部浅灰说明条。
 * 与 kanade 实测一致：徽标是**卡名**，说明条是**一句描述**，不是歌单名。
 */
/** 「场景音乐」一张标签卡：卡面是该标签下第一张热门歌单的封面，名称条是标签名。 */
data class SceneCard(
    val tag: String,
    val coverUrl: String?,
    val playlistId: String,
)

data class FeaturedCard(
    val key: String,
    val coverUrl: String?,
    /** 左上角白底圆角徽标。 */
    val label: String,
    /** 底部说明条。 */
    val caption: String,
    val source: String,
    val id: String,
    /** null = 点开列表壳；[HomeViewModel.PLAY_RADIO] / [PLAY_ARTIST] = 拉一批直接播。 */
    val playKind: String? = null,
    /** 卡面用内置的「心动模式」红心视觉（不依赖封面图）。 */
    val heartCover: Boolean = false,
    /** 卡面用内置的「私人漫游」渐变视觉（还没有上次漫游封面时）。 */
    val roamCover: Boolean = false,
    /**
     * 卡面**还在路上**（[Ready.cardFacesSettled] = false）→ 卡面画微光占位而不是空封面。
     *
     * 只有「私人漫游 / 相似歌曲 / 相似艺人」这三张（卡面各自去别的接口取）会为 true；其余卡的
     * coverUrl 是跟数据一块到的，恒为 false。
     */
    val coverPending: Boolean = false,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val homeRepo: HomeRepository,
    private val playback: PlaybackLauncher,
    private val startupGate: StartupGate,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    companion object {
        /** [FeaturedCard.playKind]：点击打开私人漫游模式选择面板。 */
        const val PLAY_RADIO = "radio"

        /** [FeaturedCard.playKind]：点了按种子歌拉 `/weapi/discovery/simiSong` 直接播。 */
        const val PLAY_SONG_SIMI = "simi_song"

        /** [FeaturedCard.playKind]：点了播「种子歌所属艺人」的热门歌。 */
        const val PLAY_ARTIST = "artist"

        /** [FeaturedCard.playKind]：点了开启心动模式（红心歌曲 + 相似推荐队列）。 */
        const val PLAY_HEART = "heart"

        /** 场景音乐取几个场景 / 情感标签（kanade 实测首屏 3 张，多给几张可横滑）。 */
        const val SCENE_TAG_COUNT = 8

        /**
         * 歌单型功能卡的 wire：故意不叫 "playlist"。
         *
         * 共享元素 key 是 `shell:<source>:<id>`，而推荐池之间高度重叠 —— 同一条歌单
         * 会同时在「精选推荐」补位卡和下面某区块出现。各区块各用各的 wire
         * （功能卡 fpl / 雷达卡 fradar / 雷达区 radar / 场景区 scene，见各处注释），
         * 保证**整页范围内一个 key 只有一个源**；TrackListSource.from 对未知 wire
         * 一律回落 PLAYLIST，取数完全不受影响。
         */
        const val FEATURED_PLAYLIST_WIRE = "fpl"

        /**
         * 「雷达歌单」区的 wire。与 [FEATURED_PLAYLIST_WIRE] 同理：雷达卡也是歌单，
         * 若沿用 "playlist" 就可能与别处的同一条歌单撞共享元素键。
         * 源端 key = `shell:radar:<id>`，目标端由 `ExpandTarget("radar", …)` 原样拼出。
         */
        const val RADAR_WIRE = "radar"

        /** 「推荐歌单」区的 wire（同理由：避免与其它区块的同一条歌单撞共享元素键）。 */
        const val RECOMMENDED_WIRE = "rcmd"

        /** 每日推荐歌曲列表的 wire（与 [com.thripleq.cirro.ui.profile.TrackListSource.DAILY] 一致）。 */
        const val DAILY_WIRE = "daily"
    }

    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    /** 见 [onEnterVisible]：反复切回「探索」tab 不该反复打网络。 */
    private val enterGate = RefreshGate()

    /**
     * 最后一次**发布出去**的完整内容。
     *
     * 为什么不直接从 `_uiState` 里读：手动刷新会先把 `_uiState` 置成
     * [HomeUiState.Loading]（要显骨架屏），而那一刻恰恰是「这一块拉空了、要不要保留
     * 旧值」需要旧内容的时候 —— 从 `_uiState` 读只会读到 Loading。所以单独留一份引用，
     * 它**只被成功发布的内容覆盖**。见 [reload] 的起手值与 `keep` 的判据。
     */
    private var lastContent: HomeUiState.Ready? = null

    /** 正在跑的那趟取数；新的一趟开始时把它取消，见 [reload]。 */
    private var reloadJob: Job? = null

    /** 上次加载时使用的 API 方案；设置里切换后回首页会强制整页重载。 */
    private var loadedApiMode: String = ApiPreferences.mode(context)

    init {
        // 首次取数由 init 自己发起，所以先把门关上 —— 页面组合时那次 onEnterVisible()
        // 会被冷却吃掉，不会跟着补一枪重复请求。
        enterGate.mark()
        load()
    }

    /** 手动刷新（探索页顶栏那颗刷新键）：显示加载态、无条件重取。 */
    fun load() = reload(quiet = false)

    /**
     * 页面重新可见（切回「探索」tab、从详情页返回）时调用。
     *
     * 冷却期内什么都不做；冷却之外**静默**重取 —— 页面上已经有内容，不该退回骨架屏。
     * 页面的 VM 挂在导航回退栈上不会重建，刷新若只挂在 `init` 上就这辈子只跑一次，
     * 见 [RefreshGate] 的类注释。
     */
    fun onEnterVisible() {
        val mode = ApiPreferences.mode(context)
        if (mode != loadedApiMode) {
            // API 方案切换：旧内容与旧登录态作废，不能拿上一套方案的数据兜底。
            loadedApiMode = mode
            lastContent = null
            enterGate.reset()
            enterGate.mark()
            reload(quiet = false)
            return
        }
        if (!enterGate.allow()) return
        enterGate.mark()
        reload(quiet = true)
    }

    /**
     * [quiet] = 静默刷新：不置 Loading（不显骨架屏）。
     *
     * 另外，**任何一次刷新**（手动或静默）都以「页面上现有那份」为底、某一块拉空时
     * 保留旧值 —— 一次失败的请求不该让区块从页面上消失。只有**首屏那趟**没有旧值
     * 可保留：那时的「空」要如实反映，末了统一判空落到 Error。
     */
    private fun reload(quiet: Boolean) {
        // [quiet] 与「有没有旧内容」是两件事，别混：
        //   quiet      → 要不要显骨架屏（用户点了刷新键，该给个反馈）
        //   hasContent → 拉空时要不要保留旧值
        // 手动刷新同样是「刷新」而不是「清空重来」：点一下刷新就看到某个区块没了，
        // 比"数据晚一点到"严重得多。所以保留旧值的判据是 hasContent。
        val previous = lastContent
        val hasContent = previous != null
        val silent = quiet && hasContent
        // 上一趟还在飞就先取消。两趟并发回填会各持一份 `ready` 交替发布，后发布的那份
        // 可能恰好缺了某一块 —— 表现就是区块莫名消失、或闪回旧值。取消是安全的：
        // 已经发布出去的内容留在 [lastContent] 里，新的一趟以它为底。
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            if (!silent) _uiState.value = HomeUiState.Loading

            // 并行发起五块请求（登录态仅决定是否拉 daily）。
            // loggedIn 是网络调用（account 接口）：不能串行挡在内容块前面——
            // account 慢（风控抖动时数秒）会让整个首页干等。它只是 daily 的
            // 前置条件，与其余四块无依赖，async 并行。
            val loggedInAsync = async { homeRepo.loggedIn() }
            val playlists = async { homeRepo.recommendPlaylists() }
            // 每日推荐歌单（recommend/resource）：私人雷达卡的正经来源，也是
            // 「推荐歌单」区的兜底。静默刷新不必重拉（同一天的口味结果）。
            val dailyPlaylists = async {
                if (silent) null else homeRepo.dailyPlaylists()
            }
            // 首页 block 流：**一次请求喂三块** —— 推荐歌单 + 雷达歌单 + 猜你喜欢。
            // 非静默刷新强制服务端按当前账号重新出卡（refresh=true）：缓存若来自
            // 登录前/游客态，口味会一直停在大众池（见 [HomeRepository.homePage]）。
            val homePage = async { homeRepo.homePage(refresh = !silent) }
            val styles = async { homeRepo.styleList() }
            // 场景音乐：先拿场景/情感标签，再为每个标签各取一张热门歌单当封面
            // （分类表里标签没有封面）。标签之间无依赖 → 并行。
            //
            // **登录后整块不打**：它用的是全站分类热门歌单，与账号口味无关；登录态
            // 下探索页已经有「推荐歌单 / 猜你喜欢 / 每日推荐」这些真正的口味内容，
            // 再塞一栏大众热门只会稀释。未登录时保留它当浏览入口。
            //
            // **静默刷新（切回 tab）也不打**：它是全页唯一「1 次分类表 + 每标签
            // 各 1 次歌单」= 9 个请求的区块，也是唯一一次对同一端点并发 8 枪的地方；
            // 而场景标签与它们的热门歌单几乎不变 —— 每次回 tab 都重打 9 枪换不来任何
            // 新东西，只让它成为全页最容易因抖动/限流而整块消失的一块。
            val scene = async {
                if (silent || loggedInAsync.await()) {
                    null
                } else {
                    val tags = homeRepo.sceneTags(SCENE_TAG_COUNT)
                    coroutineScope {
                        tags.map { tag ->
                            async {
                                homeRepo.playlistsByCat(tag, "1").firstOrNull()
                                    ?.let { SceneCard(tag, it.coverUrl, it.id) }
                            }
                        }.awaitAll().filterNotNull()
                    }
                }
            }
            // account 慢只拖后 daily 一块，其余四块完全不受影响。
            val daily = async { if (loggedInAsync.await()) homeRepo.dailySongs() else emptyList() }

            // 逐块回填：每一块一就绪就整体发布，最慢的那块不再拖慢整页首屏。
            // 全部聚齐后统一判空，全部为空才落到 Error。
            // 有旧内容时以**它**为底（首屏那趟才从空壳起手）。
            // 首屏从空壳起手；字段多且顺序会变，一律具名，别再依赖位置。
            var ready = previous ?: HomeUiState.Ready(
                loggedIn = false,
                playlists = null,
                dailySongs = null,
                radar = null,
                radioCover = RoamingPreferences.cover(context),
            )

            /** 发布一块进度，并把这份记成「页面上现在有的内容」（见 [lastContent]）。 */
            fun publish() {
                lastContent = ready
                _uiState.value = ready
                // 开屏的第一条就绪信号：第一块内容已经能画 —— 判据见 [StartupGate]。
                // 放这里而不是等全部块回来：剩下的块在开屏退场后接着填，等全部只会白
                // 白把开屏拖长。
                startupGate.signal(StartupGate.Signal.Content)
            }

            /**
             * 这一块拉空（含 null）就保留旧值 —— 一次失败的请求不该让区块从页面上消失。
             * **首屏那趟不进这个分支**（[hasContent] 为 false）：那时「空」是要如实反映的
             * （最后统一判空落到 Error），不该拿一个本来就没有的旧值去顶。
             */
            fun <T> keep(next: T?, old: T?, isEmpty: (T) -> Boolean): T? =
                if (hasContent && (next == null || isEmpty(next))) old else next

            val pl = playlists.await()
            ready = ready.copy(playlists = keep(pl, ready.playlists) { it.isEmpty() })
            publish()

            val hp = homePage.await()
            ready = ready.copy(
                recommended = keep(hp.recommendedPlaylists, ready.recommended) { it.isEmpty() },
                recommendedTitle = keep(hp.recommendedTitle, ready.recommendedTitle) { it.isEmpty() },
                radar = keep(hp.radar, ready.radar) { it.isEmpty() },
                radarTitle = keep(hp.radarTitle, ready.radarTitle) { it.isEmpty() },
                guessTitle = keep(hp.guessTitle, ready.guessTitle) { it.isEmpty() },
                guessPages = keep(hp.guessPages, ready.guessPages) { it.isEmpty() } ?: emptyList(),
            )
            publish()

            // 「相似艺人 / 相似歌曲」的卡面：都依赖种子（前者要种子歌手 id，来自
            // homePage；后者要种子歌 id，来自刚回填的 guessPages），所以只能等在这里发
            // （「私人漫游」那笔在开头就已发出，见 radioCover）。
            // 它们不参与上面的逐块发布，晚到不影响任何区块的首屏。
            val artistCover = async {
                hp.seedArtistId?.let { homeRepo.simiArtist(it).firstOrNull()?.picUrl }
            }
            val songCover = async {
                ready.guessSongs?.firstOrNull()?.id?.let { seed ->
                    homeRepo.simiSongs(seed).firstOrNull()?.artworkUrl
                }
            }

            // 曲风表：只为「XX日推」功能卡服务。口味词**取自服务端 block 标题**
            // （「猜你喜欢的「华语」好歌」→ 华语），再匹配到二级曲风标签；
            // 匹配不到就不出这张卡（以前拿全局表第 2 个标签凑，与账号无关）。
            val st = styles.await()
            ready = ready.copy(styles = keep(st, ready.styles) { it.isEmpty() })
            publish()
            val tasteTag = pickStyleTag(st, styleWordFromTitle(ready.guessTitle))
            val stylePlaylists = async {
                if (tasteTag != null) homeRepo.stylePlaylists(tasteTag.id, "6") else emptyList()
            }

            val da = daily.await()
            // try/finally：拿到结果、或**判定本身失败**，都算「登录态已定」—— 失败时的
            // 画面就是「未登录」，也是个确定的状态。别把开屏拖到超时才放。
            val online = try {
                loggedInAsync.await()
            } finally {
                // 开屏的第二条就绪信号：登录态决定「每日推荐 + 登录引导」这一整块的有无，
                // 未定就放行会看到它在退场后凭空长出来（见 [StartupGate.Signal.Session]）。
                startupGate.signal(StartupGate.Signal.Session)
            }
            val wasLoggedIn = ready.loggedIn
            // 登录态是单向的上升：只有未登录 → 登录才有信息量。静默刷新时抖动返回的
            // false 不该把已经登录的页面退回登录引导。
            val nowLoggedIn = if (silent) ready.loggedIn || online else online
            val dpl = dailyPlaylists.await()
            ready = ready.copy(
                // 登出（非静默刷新、确认未登录）要**真的清掉**每日推荐：`keep` 会在拉空时
                // 保留旧值，登录态翻了还留着上一份个性化内容就成了越权展示。
                dailySongs = if (nowLoggedIn) {
                    keep(da, ready.dailySongs) { it.isEmpty() }
                } else {
                    emptyList()
                },
                dailyPlaylists = if (nowLoggedIn) {
                    keep(dpl, ready.dailyPlaylists) { it.isEmpty() }
                } else {
                    null
                },
                loggedIn = nowLoggedIn,
            )
            // 登录态变了（WebView 刚导完 cookie / 登出）→ 下次切回本页必须真刷一次，
            // 否则 30s 冷却会把「刚登录却还是游客推荐」挡在门外。
            if (wasLoggedIn != ready.loggedIn) enterGate.reset()
            publish()

            // 曲风歌单与场景音乐**各自发布**：原来这一块是攒到最后跟卡面一起发的，
            // 于是它的可见性被后面那两个 await（私人漫游 / 相似艺人的封面）拖住 ——
            // 场景音乐那条链路本身就要 1 次分类表 + 每标签各 1 次歌单，是首页最慢的一块，
            // 再让别人拖一道，表现就是「这一区迟迟不出现、甚至看着像没了」。
            ready = ready.copy(
                stylePlaylists = keep(stylePlaylists.await(), ready.stylePlaylists) { it.isEmpty() },
            )
            publish()

            ready = ready.copy(scene = keep(scene.await(), ready.scene) { it.isEmpty() })
            publish()

            // 卡面最后合入（不挡住上面任何一块的展示）。拿不到就为 null —— **不再借别人的图**
            // 兜底，由 UI 画中性空封面；这一笔同时把 cardFacesSettled 标上，微光到此为止
            // （否则未登录时 simiArtist 返 301、相似艺人卡的封面会永远闪，见 [Ready.cardFacesSettled]）。
            ready = ready.copy(
                radioCover = RoamingPreferences.cover(context),
                songCover = keep(songCover.await(), ready.songCover) { it.isEmpty() },
                artistCover = keep(artistCover.await(), ready.artistCover) { it.isEmpty() },
                cardFacesSettled = true,
            )

            val allEmpty = ready.playlists.isNullOrEmpty() &&
                ready.recommended.isNullOrEmpty() &&
                ready.dailyPlaylists.isNullOrEmpty() &&
                ready.radar.isNullOrEmpty() &&
                ready.dailySongs.isNullOrEmpty() &&
                ready.guessPages.isEmpty() &&
                ready.stylePlaylists.isNullOrEmpty() &&
                ready.scene.isNullOrEmpty()
            // 判 Error 的判据是「首屏且全空」：页面上已经有旧内容时（刷新），
            // 没有理由因为这一趟全拉空就清掉它去显示错误页。
            // 开放平台方案未登录时业务接口全部返回 301，首页本来就是空的 ——
            // 这时要落到 Ready(loggedIn=false) 显示登录引导（去设置扫码），而不是错误页。
            val openApiLoggedOut = ApiPreferences.isOpenApi(context) && !ready.loggedIn
            if (allEmpty && !hasContent && !openApiLoggedOut) {
                _uiState.value = HomeUiState.Error
                // 取数彻底失败也要放行：那时该给用户看的是**错误页**，而不是把错误页
                // 藏在开屏的红背后（开屏自己有超时兜底，但能早放就早放）。
                startupGate.signal(StartupGate.Signal.Content)
            } else {
                publish()
            }
        }
    }

    /** 小封面单曲行：点了直接播 —— **不弹播放页**（2026-10-03 用户：「点一首歌进行播放不要
     *  进入播放页，就单纯开始播放就行」）。展开播放页的入口只有底部迷你条本身。 */
    fun onPlayTrack(tracks: List<Track>, index: Int) {
        viewModelScope.launch {
            playback.play(context, tracks, index)
        }
    }

    /**
     * 「精选推荐」里点了直接播的卡（[FeaturedCard.playKind] 非空）。
     *
     * 这两类卡的共同点：内容不是一份可列的清单，而是**每次调用都不一样的一批歌**
     * （漫游是服务端随口味出，艺人是按种子歌的歌手现拉），所以不进列表壳 ——
     * 壳里那种「固定队列 + 播放全部」的语义对它们不成立。拉空就什么都不做，
     * 避免把空队列塞给播放器。
     */
    fun onPlayFeatured(kind: String) {
        viewModelScope.launch {
            val seed = (_uiState.value as? HomeUiState.Ready)?.guessSongs?.firstOrNull()?.id
            val tracks = when (kind) {
                PLAY_ARTIST -> homeRepo.artistRadio(seed)
                    .ifEmpty { homeRepo.roamingSongs(RoamingModes.DEFAULT, limit = 10) }
                PLAY_SONG_SIMI -> seed?.let { homeRepo.simiSongs(it) }.orEmpty()
                    .ifEmpty { homeRepo.roamingSongs(RoamingModes.DEFAULT, limit = 10) }
                PLAY_HEART -> homeRepo.heartModeSongs()
                else -> homeRepo.roamingSongs(RoamingModes.DEFAULT, limit = 10)
            }
            if (tracks.isNotEmpty()) {
                playback.play(context, tracks, 0)
            } else if (kind == PLAY_HEART) {
                Toast.makeText(context, "心动模式暂时没有可播放的歌曲", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
