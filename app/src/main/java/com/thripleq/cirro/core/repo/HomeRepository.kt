package com.thripleq.cirro.core.repo

import com.thripleq.cirro.core.model.DragonBallEntry
import com.thripleq.cirro.core.model.HomePageBlocks
import com.thripleq.cirro.core.model.PlaylistCard
import com.thripleq.cirro.core.model.SimiArtist
import com.thripleq.cirro.core.model.StyleTag
import com.thripleq.cirro.core.model.RoamingMode
import com.thripleq.cirro.core.model.RoamingModes
import com.thripleq.cirro.core.model.Track
import android.util.Log
import com.thripleq.cirro.BuildConfig
import com.thripleq.cirro.core.net.NetEaseGateway
import com.thripleq.cirro.core.net.NeteaseOp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton


/**
 * Explore (Home) content source. 推荐歌单 / 雷达歌单 / 排行榜匿名可拉；每日推荐歌曲
 * 需要登录（否则接口返回 301 / 空）。所有拉取容错返回空列表，不抛。
 */
@Singleton
class HomeRepository @Inject constructor(
    private val gateway: NetEaseGateway,
    private val profileRepo: ProfileRepository,
) {

    /** 是否已登录（复用 Profile 的 account 查询，code 301 = 未登录）。 */
    suspend fun loggedIn(): Boolean = profileRepo.account() != null

    /** 个性化推荐歌单（匿名可用）。 */
    suspend fun recommendPlaylists(limit: String = "12"): List<PlaylistCard> =
        withContext(Dispatchers.IO) {
            val r = gateway.call(NeteaseOp.RECOMMEND_PLAYLISTS, limit)
            if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
            try {
            parseCards(JSONObject(String(r.body, Charsets.UTF_8)))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 每日推荐歌单（`/weapi/v1/discovery/recommend/resource`，需登录）。
     *
     * 服务端按收听画像给 6 张（首张通常是「私人雷达」）—— 这是账号口味的
     * **歌单**侧入口；以前这条端点（[NeteaseOp.RECOMMEND_RESOURCE]）从未被调用，
     * 「私人雷达」只能从 `/weapi/personalized/playlist` 的 30 条大众推荐池里
     * 按名字捞，既多打一次请求又拿不到每日口径。返回壳是 `recommend[]`。
     */
    suspend fun dailyPlaylists(): List<PlaylistCard> = withContext(Dispatchers.IO) {
        val r = gateway.call(NeteaseOp.RECOMMEND_RESOURCE)
        dbg { "dailyPlaylists err=${r.err} len=${r.body.size}" }
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            parseCards(JSONObject(String(r.body, Charsets.UTF_8)))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 每日推荐歌曲（需登录）。 */
    suspend fun dailySongs(): List<Track> = withContext(Dispatchers.IO) {
        val r = gateway.call(NeteaseOp.RECOMMEND_SONGS)
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            val root = JSONObject(String(r.body, Charsets.UTF_8))
            val data = root.optJSONObject("data")
            parseTracks(data?.optJSONArray("dailySongs") ?: data?.optJSONArray("recommend"))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 首页 block 流（`/api/homepage/block/page`）—— **一次请求喂三块内容**。
     *
     * 这条通用流里住着探索页的三个区块，各请求一次等于同一条流拉三遍，
     * 现在一次解析、一起返回（见 [HomePageBlocks]）：
     *
     * - `HOMEPAGE_BLOCK_PLAYLIST_RCMD` → **推荐歌单** `creatives[]`（实测 6 张）。
     *   每张卡的 `alg = bysong_profile_ol`，是服务端按歌曲画像出的口味歌单 ——
     *   游客态只是大众池，带登录 cookie 才是「根据用户喜好」的那批。
     *
     * - `HOMEPAGE_BLOCK_MGC_PLAYLIST` → **雷达歌单** `creatives[]`（实测 6 张）。
     *   每张卡 `creativeId` 即歌单 id、`uiElement.mainTitle.title` 是名称、
     *   `uiElement.image.imageUrl` 是封面。曾经判定「weapi 拿不到雷达」并把整个
     *   区块删掉：带 radar 字样的 7 个候选路径全 404、api-enhanced 439 个 module
     *   里也没有 radar —— 因为它**从来不是独立端点**，服务端把雷达卡塞在这条通用流里，
     *   按名字找永远找不到（2026-10-04 复查 block 流才挖出来）。
     *
     * - `HOMEPAGE_BLOCK_STYLE_RCMD` → **「猜你喜欢的「XX」好歌」**。标题在
     *   `uiElement.subTitle.title`，风格词是服务端按口味给的（今天实测是「日文」），
     *   所以这一栏看起来「没有固定标题」；内容 4 组 × 3 首 = 12 首单曲，
     *   `showType = HOMEPAGE_SLIDE_SONGLIST_ALIGN` —— 它是**横滑翻页**的。
     *
     * refresh 由调用方决定（[refresh]）：
     * - 首屏 / 手动刷新 → true：强制服务端按**当前账号**重新出卡。2026-11 实测，同一
     *   账号 `refresh=false` 可能返回上一份缓存 —— 如果那份是登录前/游客态生成的，
     *   「猜你喜欢」会一直停在「古典乐 旧时光的美人」这类大众卡，看起来就是
     *   「推荐没按我的口味」；refresh=true 才会变成「猜你喜欢的「华语」好歌」。
     * - 静默刷新（切回 tab）→ false：服务端当日缓存已经是这份口味结果，没必要再出一次。
     *
     * **这个 "false" 曾经是假的**：C 层原先按「不等于 "0" 就算真」解析，于是它被判成
     * true，等于每次进探索页都在强制服务端重新出卡（2026-10-05 在 `ne_homepage_block_page`
     * 里改成「只有 "true"/"1" 算真」）。改 C 层时别把这里换成 "0" 来将就旧口径。
     *
     * cursor 传**空串 = 不传**，这是刻意的。本端点走主流 `/weapi/` 时只实现了
     * 「无分页」形态：cursor 只要非空（"-1" 哨兵、0、字符串还是数字、甚至服务端
     * 自己返回的那个真游标，全都一样）就固定返 HTTP 200 + 74 字节 {"code":50002}，
     * 于是解析不出 data.blocks → **雷达栏整栏消失 + 猜你喜欢只剩登录提示**，表象
     * 与 UI 层 bug 完全一样。2026-10-05 定测：不带 cursor（weapi）与带 cursor（api
     * 老网关）在未登录态下**逐字节等价**（397574 字节、15 个 blocks、雷达 6 张、
     * 猜你喜欢 4 组）。首页只要第一屏 blocks，所以不带 —— 这也正是上游
     * api-enhanced 的默认形态（它的 cursor 默认 undefined，序列化时被丢掉）。
     * 将来真要按 cursor 翻 block 流，得让 C 层改走 /api/ 老网关（ne_create_weapi_asis），
     * 光把这里填上值只会拿到 50002。
     */
    suspend fun homePage(refresh: Boolean = false): HomePageBlocks = withContext(Dispatchers.IO) {
        // 第三个参数是 cursor：留空 = 不传，原因见上。
        val r = gateway.call(NeteaseOp.HOME_BLOCK_PAGE, if (refresh) "true" else "false", "")
        dbg { "blockPage err=${r.err} len=${r.body.size}" }
        // 哨兵：正常响应 100KB+。短响应只剩「路径或参数又变了」一种可能，整段
        // 打出来，省掉再猜一轮。
        if (r.body.size in 1..600) {
            Log.e("HomeApi", "blockPage SMALL body=${String(r.body, Charsets.UTF_8)}")
        }
        if (r.err != 0 || r.body.isEmpty()) return@withContext HomePageBlocks()
        try {
            val blocks = JSONObject(String(r.body, Charsets.UTF_8))
                .optJSONObject("data")?.optJSONArray("blocks")
                ?: return@withContext HomePageBlocks()
            var rcmd: List<PlaylistCard> = emptyList()
            var rcmdTitle: String? = null
            var radar: List<PlaylistCard> = emptyList()
            var radarTitle: String? = null
            var guessTitle: String? = null
            var guessPages: List<List<Track>> = emptyList()
            var seedArtistId: String? = null
            for (i in 0 until blocks.length()) {
                val b = blocks.optJSONObject(i) ?: continue
                // 标题在 subTitle；个别皮肤把它放在 mainTitle，两个都试（两块都用得上）。
                val ui = b.optJSONObject("uiElement")
                val blockTitle = ui?.optJSONObject("subTitle")?.optString("title")
                    ?.takeIf { it.isNotBlank() }
                    ?: ui?.optJSONObject("mainTitle")?.optString("title")?.takeIf { it.isNotBlank() }
                when (b.optString("blockCode")) {
                    RECOMMEND_PLAYLIST_BLOCK_CODE -> {
                        rcmd = parseRadarCards(b.optJSONArray("creatives"))
                        rcmdTitle = blockTitle
                        dbg { "rcmdBlock cards=${rcmd.size} ${rcmd.map { it.name }}" }
                    }
                    RADAR_BLOCK_CODE -> {
                        radar = parseRadarCards(b.optJSONArray("creatives"))
                        radarTitle = blockTitle
                        dbg { "radarBlock cards=${radar.size} ${radar.map { it.name }}" }
                    }
                    GUESS_BLOCK_CODE -> {
                        guessTitle = blockTitle
                        val creatives = b.optJSONArray("creatives")
                        guessPages = parseSongListCreatives(creatives)
                        seedArtistId = firstResourceArtistId(creatives)
                        dbg {
                            "guessBlock title=$guessTitle pages=${guessPages.map { it.size }} " +
                                "seedArtist=$seedArtistId " +
                                guessPages.flatten().joinToString { it.name }
                        }
                    }
                }
            }
            // **release 包也留一行**（dbg 受 BuildConfig.DEBUG 管，CI 出的 release 没有）。
            // 这两块一旦拿不到，表现是「猜你喜欢不能翻页（只剩一页回落）+ 雷达栏整栏消失」，
            // 与 UI 层 bug 的表象一模一样，真机排查时没有这行就只能靠猜。
            Log.e(
                "HomeApi",
                "homePage blocks=${blocks.length()} rcmd=${rcmd.size} radar=${radar.size} " +
                    "pages=${guessPages.map { it.size }} " +
                    "rcmdTitle=$rcmdTitle radarTitle=$radarTitle guessTitle=$guessTitle",
            )
            HomePageBlocks(
                recommendedPlaylists = rcmd,
                recommendedTitle = rcmdTitle,
                radar = radar,
                radarTitle = radarTitle,
                guessTitle = guessTitle,
                guessPages = guessPages,
                seedArtistId = seedArtistId,
            )
        } catch (_: Exception) {
            HomePageBlocks()
        }
    }

    // ── 探索页补齐（2026-10-04）──────────────────────────────────────
    // 布局照抄 kanade 主页时，kanade 的「精选推荐」用的是客户端枚举的功能卡、
    // 「猜你喜欢的「风格」好歌」用的是它的 styleList、场景音乐走 scene/radio。
    // 我们没有那套 OpenAPI（个人开发者需成年，暂不可用），所以退一步把官方
    // **移动端同源**的 weapi 端点接上来，能拿到就拿，拿不到保持原样。

    /**
     * 首页「发现」页圆形入口（每日推荐 / 歌单 / 排行榜 / 私人 FM…）。
     *
     * 端点 `/api/homepage/dragon/ball/static`：**未登录返回空数组**，
     * 调用方必须能接受空结果并回落到本地拼装的功能卡。
     */
    suspend fun dragonBall(): List<DragonBallEntry> = withContext(Dispatchers.IO) {
        val r = gateway.call(NeteaseOp.DRAGON_BALL)
        dbg { "dragonBall err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(200)}" }
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            val arr = firstArray(JSONObject(String(r.body, Charsets.UTF_8)), "data", "result", "balls")
                ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    // 名称字段上游不统一：龙珠用 name，个别皮肤条目只有 title
                    val name = o.optString("name").ifBlank { o.optString("title") }
                    if (name.isBlank()) continue
                    add(
                        DragonBallEntry(
                            name = name,
                            iconUrl = httpsUrl(
                                o.optString("iconUrl").ifBlank { o.optString("picUrl") },
                            ),
                            targetType = o.optString("targetType").ifBlank { o.optString("skinType") },
                            targetId = o.optString("targetId").ifBlank { o.optString("id") },
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 曲风标签总表（`/api/tag/list/get`）。用来给「猜你喜欢的「XX」好歌」
     * 提供风格词 —— kanade 的标题就是带风格词的，我们以前写死了「好歌」。
     */
    suspend fun styleList(): List<StyleTag> = withContext(Dispatchers.IO) {
        val r = gateway.call(NeteaseOp.STYLE_LIST)
        dbg { "styleList err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(300)}" }
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            val arr = firstArray(
                JSONObject(String(r.body, Charsets.UTF_8)),
                "data", "tags", "result", "list",
            ) ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    // wire 上字段是 tagId/tagName（不是 id/name，2026-10-04 探针实测，
                    // 之前按 id/name 解析导致整表为空、曲风体系全体哑火）。
                    // 有 childrenTags 的（如 流行 → 华语流行/粤语流行/…）优先收二级标签：
                    // style-tag 端点吃的是二级 tagId，kanade 的「华语流行日推」也是二级词。
                    val children = o.optJSONArray("childrenTags")
                    if (children != null) {
                        for (j in 0 until children.length()) {
                            val c = children.optJSONObject(j) ?: continue
                            val cid = c.idString("tagId", "id")
                            val cname = c.optString("tagName").ifBlank { c.optString("name") }
                            if (cid.isNotEmpty() && cname.isNotBlank()) add(StyleTag(cid, cname))
                        }
                    } else {
                        val id = o.idString("tagId", "id")
                        val name = o.optString("tagName").ifBlank { o.optString("name") }
                        if (id.isNotEmpty() && name.isNotBlank()) add(StyleTag(id, name))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 某曲风下的歌曲（`style_song`）。返回结构多层不定，按「能解析出歌」来认。 */
    suspend fun styleSongs(tagId: String, size: String = "6"): List<Track> =
        withContext(Dispatchers.IO) {
            val r = gateway.call(NeteaseOp.STYLE_SONG, tagId, size, "0")
            dbg { "styleSongs tag=$tagId err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(300)}" }
            if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
            try {
                findTrackArray(JSONObject(String(r.body, Charsets.UTF_8)))?.let { parseTracks(it) }
                    ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }

    /**
     * 私人漫游（私人 FM，`/api/v1/radio/get`）单批。
     *
     * 官方语义是**连续电台**：服务端一次只给 2~3 首（`limit` 只是上限），
     * 连续调用会推进推荐；`mode`/`subMode` 是字符串枚举（见 [RoamingModes]）。
     * 调用方（`RoamingController`）负责顺序拉批、去重、追加入队和结束时补歌，
     * 不能并发拉多轮当固定歌单，也不能按有限队列播完就结束。
     */
    suspend fun roamingBatch(mode: RoamingMode, limit: Int = ROAMING_BATCH): List<Track> =
        withContext(Dispatchers.IO) {
            val r = gateway.callRoaming(
                mode = mode.mode,
                subMode = mode.subMode.orEmpty(),
                limit = limit.coerceIn(1, ROAMING_BATCH).toString(),
            )
            dbg {
                "roaming mode=${mode.id} err=${r.err} len=${r.body.size} " +
                    "body=${String(r.body, Charsets.UTF_8).take(300)}"
            }
            if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
            try {
                parseRoamingSongs(JSONObject(String(r.body, Charsets.UTF_8)))
            } catch (_: Exception) {
                emptyList()
            }
        }

    /**
     * 顺序拉取多批漫游歌曲（按 id 去重，最多 [maxRounds] 轮）。
     * 给旧卡片兜底/非漫游电台场景用；漫游本体走 `RoamingController` 的增量补给。
     */
    suspend fun roamingSongs(
        mode: RoamingMode = RoamingModes.DEFAULT,
        limit: Int = 10,
        maxRounds: Int = ROAMING_MAX_ROUNDS,
    ): List<Track> {
        val want = limit.coerceAtLeast(1)
        val out = LinkedHashMap<String, Track>()
        var rounds = 0
        while (out.size < want && rounds < maxRounds) {
            rounds++
            val batch = roamingBatch(mode)
            val before = out.size
            for (t in batch) {
                if (out.size >= want) break
                out.putIfAbsent(t.id, t)
            }
            if (batch.isEmpty() || out.size == before) break
        }
        return out.values.toList()
    }

    /**
     * 心动模式（网易云「心动模式 / 智能播放」）。
     *
     * 语义：以「我喜欢的音乐」歌单和一首随机红心歌为种子，调用
     * `/api/playmode/intelligence/list` 生成一批**红心歌曲 + 相似推荐**混合队列
     * （2026-12 实测一次约 150 首）。不是固定的相似歌单，所以点开直接播、不入
     * 列表壳（与私人漫游 / 相似歌曲 / 相似艺人同属功能卡）。
     *
     * 需要经典 Cookie（该接口只在经典 /weapi 侧）；未登录或红心歌单为空返回空表，
     * 交给调用方提示 / 不动作。随机种子每次点都可能换一批，符合官方「智能播放」观感。
     */
    suspend fun heartModeSongs(): List<Track> = withContext(Dispatchers.IO) {
        val account = profileRepo.account() ?: return@withContext emptyList()
        val playlistId = profileRepo.likedPlaylistId(account.uid)
            ?: return@withContext emptyList()
        val seeds = profileRepo.likedSongIds(account.uid)
        val seed = seeds.randomOrNull() ?: return@withContext emptyList()
        // 心动模式只在经典接口，前置的种子/歌单 id 也已在 ProfileRepository 强制走经典。
        val r = gateway.callClassic(NeteaseOp.HEART_MODE, seed, playlistId)
        dbg { "heartMode seed=$seed pid=$playlistId err=${r.err} code=${r.code} len=${r.body.size}" }
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            parseHeartModeSongs(JSONObject(String(r.body, Charsets.UTF_8)))
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 「相似艺人」卡的内容（kanade 源码里这张卡的标识就是 `artist_fm`）。
     *
     * **正经链路**（2026-10-04 换掉旧的三段拼）：
     * ```
     * 种子歌 ──song/detail──> 歌手 id ──/api/discovery/simiArtist──> 相似歌手（取前 3）
     *        ──artist/songs(hot)──> 各拉一批热门歌 ──交替合并──> 播放
     * ```
     * 上游 `module/simi_artist.js` 就是 `/api/discovery/simiArtist`（weapi），
     * NeteaseCloudMusicApi 的 `/simi/artist` 也是它。
     *
     * 旧实现止步于**种子歌手自己的热门歌** —— 播出来永远是同一个人的歌，与
     * 「相似艺人」四个字正好相反。相似歌手拿不到时才退化成它（至少还有得听）。
     */
    suspend fun artistRadio(seedSongId: String?): List<Track> = withContext(Dispatchers.IO) {
        val seed = seedSongId?.takeIf { it.isNotBlank() } ?: return@withContext emptyList()
        val artistId = seedArtistId(seed) ?: return@withContext emptyList()
        val simi = simiArtist(artistId).take(SIMI_ARTIST_TAKE)
        if (simi.isEmpty()) return@withContext artistTopSongs(artistId)
        // 相似歌手之间无依赖 → 并行拉；再**交替合并**，让前几首来自不同歌手，
        // 而不是把第一个歌手的歌全播完才轮到第二个。
        val lists = coroutineScope {
            simi.map { a -> async { artistTopSongs(a.id, SIMI_SONGS_PER_ARTIST) } }.awaitAll()
        }
        interleave(lists)
    }

    /** 种子歌 → 它的第一个歌手 id（`song/detail`）。 */
    private suspend fun seedArtistId(songId: String): String? {
        val d = gateway.call(NeteaseOp.SONG_DETAIL, songId)
        if (d.err != 0 || d.body.isEmpty()) return null
        return try {
            val song = firstArray(JSONObject(String(d.body, Charsets.UTF_8)), "songs")
                ?.optJSONObject(0)
            val ar = song?.optJSONArray("artists") ?: song?.optJSONArray("ar")
            ar?.optJSONObject(0)?.idString("id")?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 相似歌手（`/api/discovery/simiArtist`，args: artistId）。返回壳是 `artists[]`，
     * 每项含 id / name / picUrl / albumSize。
     */
    suspend fun simiArtist(artistId: String): List<SimiArtist> = withContext(Dispatchers.IO) {
        val r = gateway.call(NeteaseOp.SIMI_ARTIST, artistId)
        dbg { "simiArtist artist=$artistId err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(300)}" }
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            val arr = firstArray(JSONObject(String(r.body, Charsets.UTF_8)), "artists", "data", "result")
                ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.idString("id")
                    val name = o.optString("name")
                    if (id.isNotEmpty() && name.isNotBlank()) {
                        add(SimiArtist(id, name, httpsUrl(o.optString("picUrl"))))
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 相似歌曲（`/weapi/discovery/simiSong`，args: songId）。返回壳是 `songs[]`，
     * **老格式**歌对象（顶层 `album`/`artists`/`duration`），[parseTrack] 两套都认。
     *
     * 「相似歌曲」功能卡（kanade 登录态实测第 4 张）的内容源：种子歌 → 相似歌曲，
     * 与「相似艺人」的种子同源（都是猜你喜欢第一首）。服务端每次给约 5 首。
     */
    suspend fun simiSongs(songId: String): List<Track> = withContext(Dispatchers.IO) {
        val r = gateway.call(NeteaseOp.SIMI_SONG, songId)
        dbg { "simiSong song=$songId err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(300)}" }
        if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
        try {
            findTrackArray(JSONObject(String(r.body, Charsets.UTF_8)))?.let { parseTracks(it) }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 某歌手的 50 首热门歌（`artist/songs`, order=hot）。注意 C 侧签名 offset 在 limit 前。 */
    private suspend fun artistTopSongs(artistId: String, limit: Int = 50): List<Track> {
        val r = gateway.call(NeteaseOp.ARTIST_SONGS, artistId, "0", limit.toString(), "hot")
        if (r.err != 0 || r.body.isEmpty()) return emptyList()
        return try {
            findTrackArray(JSONObject(String(r.body, Charsets.UTF_8)))?.let { parseTracks(it) }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** 交替合并多份列表（轮转取，各自耗尽即止）。 */
    private fun interleave(lists: List<List<Track>>): List<Track> {
        val out = ArrayList<Track>()
        var i = 0
        while (true) {
            var added = false
            for (l in lists) {
                if (i < l.size) {
                    out += l[i]
                    added = true
                }
            }
            if (!added) break
            i++
        }
        return out
    }

    /** 某曲风下的歌单（`style_playlist`）。返回壳是 `data.playlist`，封面键是
     *  `cover`（不是 picUrl）、曲目数是 `songCount`（不是 trackCount）。 */
    suspend fun stylePlaylists(tagId: String, size: String = "6"): List<PlaylistCard> =
        withContext(Dispatchers.IO) {
            val r = gateway.call(NeteaseOp.STYLE_PLAYLIST, tagId, size, "0")
            dbg { "stylePlaylists tag=$tagId err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(300)}" }
            if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
            try {
                val root = JSONObject(String(r.body, Charsets.UTF_8))
                val arr = root.optJSONObject("data")?.optJSONArray("playlist")
                    ?: firstArray(root, "data", "result", "list", "playlists")
                if (arr != null) {
                    buildList {
                        for (i in 0 until arr.length()) {
                            parseCard(arr.optJSONObject(i))?.let { add(it) }
                        }
                    }
                } else {
                    parseCards(root)
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

    /**
     * 歌单分类总表（`/weapi/playlist/catalogue`）。
     *
     * kanade 的「场景音乐」是 **sceneTags**（清晨 / 夜晚 / 伤感 / 治愈…），
     * 我们拿不到它那套 OpenAPI，但官方这套歌单分类里 category 2 = 场景、
     * 3 = 情感，标签名与 kanade 卡面高度重合，语义对得上。
     * 只返回这两类的标签名（**标签本身没有封面**，封面要另取，见 [playlistsByCat]）。
     */
    suspend fun sceneTags(limit: Int = 8): List<String> =
        withContext(Dispatchers.IO) {
            val r = gateway.call(NeteaseOp.PLAYLIST_CATALOGUE)
            dbg { "catalogue err=${r.err} len=${r.body.size} body=${String(r.body, Charsets.UTF_8).take(300)}" }
            if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
            try {
                val root = JSONObject(String(r.body, Charsets.UTF_8))
                val sub = root.optJSONArray("sub") ?: return@withContext emptyList()
                buildList {
                    for (i in 0 until sub.length()) {
                        val o = sub.optJSONObject(i) ?: continue
                        // 2 = 场景，3 = 情感；其余（语种/风格/主题）不进场景音乐区
                        val cat = o.optInt("category", -1)
                        if (cat != 2 && cat != 3) continue
                        val name = o.optString("name")
                        if (name.isBlank()) continue
                        add(name)
                        if (size >= limit) break
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

    /** 某标签（场景 / 情感词）下的热门歌单（`/weapi/playlist/list`）。 */
    suspend fun playlistsByCat(cat: String, limit: String = "3"): List<PlaylistCard> =
        withContext(Dispatchers.IO) {
            val r = gateway.call(NeteaseOp.PLAYLIST_LIST, cat, limit, "0")
            dbg { "playlistList cat=$cat err=${r.err} len=${r.body.size}" }
            if (r.err != 0 || r.body.isEmpty()) return@withContext emptyList()
            try {
                parseCards(JSONObject(String(r.body, Charsets.UTF_8)))
            } catch (_: Exception) {
                emptyList()
            }
        }
}

/** 私人漫游服务端单轮实际给的量（传更大的 limit 也不生效，2026-11 实测）。 */
const val ROAMING_BATCH = 3

/** 顺序拉取多批漫游时的最多轮数（避免一次请求打太多轮）。 */
const val ROAMING_MAX_ROUNDS = 4

/**
 * 探索页这几个新端点没有公开文档，返回壳子全靠猜 —— 解析不出来时 UI 只会
 * 「和以前一样」，看不出是端点死了还是键名猜错了。所以 debug 包留一条
 * `Log.e`（vivo 屏蔽 Log.d，诊断一律用 e）：拿到原始 body 才能一眼分清。
 */
private inline fun dbg(msg: () -> String) {
    if (BuildConfig.DEBUG) Log.e("HomeApi", msg())
}
