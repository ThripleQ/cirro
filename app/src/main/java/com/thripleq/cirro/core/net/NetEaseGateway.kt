package com.thripleq.cirro.core.net

import android.content.Context
import android.util.Log
import com.thripleq.cirro.BuildConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * Facade over the libnetease request kernel and the optional OpenAPI backend.
 *
 * 经典方案走 libnetease（Cookie + weapi/eapi）；在设置里切换到开放平台方案后，
 * 同一个 [call]/[callBlocking] 会交给 [OpenApiBridge] 翻译成 OpenAPI 调用并返回
 * 结构兼容的 JSON，仓库层无需分叉。
 *
 * ## OpenAPI 与经典接口的分工（仅 OpenAPI 方案、且本机存在经典登录 Cookie 文件时）
 *
 * 个人应用的 OpenAPI 授权不覆盖全部接口，部分接口即使授权语义也不等价。所以不是
 * 处处硬切 OpenAPI，而是**只替换能替换掉的**：
 *
 * - OpenAPI 主路径（已授权且等价）：单曲/专辑/歌单搜索、歌曲详情、播放地址（详情
 *   withUrl）、歌单/专辑详情与曲目、我的歌单/红心列表/专辑收藏列表、每日推荐歌曲、
 *   账号资料、红心、私人漫游、相似歌曲/相似歌手、播放上报。
 * - 经典 Cookie 主路径（未授权或不等价）：已购单曲/专辑、排行榜、推荐歌单、每日
 *   推荐歌单、首页 block 流、龙珠、曲风标签/曲风歌曲/歌单分类、歌手详情/热歌/专辑/
 *   简介、逐字歌词、评论/热门评论/评论点赞、收藏歌单/专辑、播客（电台详情/节目）、
 *   歌手搜索/播客搜索，以及 OpenAPI 未实现的其它 op。经典登录态失效时再回退 OpenAPI。
 * - OpenAPI 密文 id 用接口对象里的 `originalId` 翻译成经典数字 id（歌曲/专辑/歌单/
 *   歌手/评论 thread 都支持）；翻译不到时不硬调经典，交给 OpenAPI 自身能力处理。
 * - OpenAPI 主路径缺少数据时再按需回退经典：播放地址无 URL、漫游/相似为空、收藏/
 *   评论点赞等写接口未授权、每日推荐失败。
 * - 经典数字 id 的请求（已购页、旧缓存等）整体走经典接口。
 *
 * 没有经典 Cookie 文件时保持纯 OpenAPI 行为。
 *
 * The C request layer guards its global cookie jar with an internal mutex
 * (see netease/request.h), so classic calls no longer need to be funneled through a
 * single serializing lock. Each [call] still hops to [io] to keep the native
 * call off the main thread, and concurrent callers now run in parallel.
 */
class NetEaseGateway(
    private val openApi: OpenApiBridge,
    private val context: Context,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    @Volatile
    private var cookieFile: File? = null

    /** Points the cookie jar at file and remembers it for future sessions. */
    fun configure(cookieFile: File) {
        this.cookieFile = cookieFile
        CirroNative.setCookieFile(cookieFile.absolutePath)
    }

    /** Merges a browser-exported cookie string into the jar and persists it. */
    fun importCookies(cookieStr: String) {
        CirroNative.importCookies(cookieStr)
    }

    /**
     * 把 jar **整份丢掉**重建（重新读 cookie 文件；文件不存在 = 空 jar）。
     *
     * 登出用。调用方必须先删掉 cookie 文件（见 [com.thripleq.cirro.core.net.CookieStore]）：
     * jar 在进程里只创建一次，[configure] 只改路径不重建，光删文件不影响内存里那份。
     */
    fun reloadCookies() {
        CirroNative.reloadCookies()
    }

    /** Runs one service call, blocking on [io] while it round-trips. */
    suspend fun call(op: Int, vararg args: String): ApiResult =
        withContext(io) { callBlocking(op, *args) }

    /**
     * 强制走经典 Cookie / libnetease 接口（即使当前是 OpenAPI 方案）。
     *
     * 供少数只有经典侧才成立的接口/参数使用：例如心动模式及其前置的「我喜欢的音乐」
     * 歌单 id、红心歌曲 id 都必须是经典数字 id，不能拿 OpenAPI 密文 id 去调。
     */
    suspend fun callClassic(op: Int, vararg args: String): ApiResult =
        withContext(io) { CirroNative.request(op, args) }

    /**
     * 私人漫游专用：官方漫游模式（FAMILIAR/EXPLORE/42 个 SCENE_RCMD 子模式）只在
     * 经典 `/weapi/v1/radio/get` 上存在，OpenAPI 的漫游接口只有 `DEFAULT`。
     * 因此有经典 Cookie 时（即使当前处于 OpenAPI 方案）优先走经典；纯 OpenAPI
     * 且没有经典登录态时，只能让 OpenAPI 处理默认模式。
     */
    suspend fun callRoaming(mode: String, subMode: String, limit: String): ApiResult =
        withContext(io) {
            val m = mode.ifBlank { "DEFAULT" }
            val sub = if (m == "SCENE_RCMD") subMode else ""
            val args = arrayOf(m, sub, limit)
            if (!ApiPreferences.isOpenApi(context) || hasClassicCookie()) {
                val legacy = CirroNative.request(NeteaseOp.RADIO, args)
                if (!ApiPreferences.isOpenApi(context) || m != "DEFAULT" || legacySucceeded(legacy)) {
                    return@withContext legacy
                }
                val open = openApi.handle(NeteaseOp.RADIO, args).also { logOpenApi(NeteaseOp.RADIO, args, it) }
                return@withContext if (legacySucceeded(open)) open else legacy
            }
            openApi.handle(NeteaseOp.RADIO, args).also { logOpenApi(NeteaseOp.RADIO, args, it) }
        }

    /**
     * Blocking variant for callers that are already on a background thread and
     * cannot suspend — notably [androidx.media3.datasource.ResolvingDataSource]'s
     * resolver, which runs on ExoPlayer's loading thread and must return a URL
     * synchronously. Do NOT call from the main thread.
     */
    fun callBlocking(op: Int, vararg args: String): ApiResult {
        if (ApiPreferences.isOpenApi(context)) {
            val classicCookie = hasClassicCookie()
            if (classicCookie) {
                if (shouldUseClassicForNumericId(op, args)) {
                    return CirroNative.request(op, args).also { r ->
                        if (BuildConfig.DEBUG) {
                            Log.d("NetEaseGateway", "classic(numeric id) op=$op -> code=${r.code} err=${r.err}")
                        }
                    }
                }
                val classicArgs = classicFirstArgs(op, args)
                if (classicArgs != null) {
                    val legacy = CirroNative.request(op, classicArgs).also { r ->
                        if (BuildConfig.DEBUG) {
                            Log.d("NetEaseGateway", "classic(fallback) op=$op -> code=${r.code} err=${r.err}")
                        }
                    }
                    if (legacySucceeded(legacy) || keepClassicFailure(op, legacy)) return legacy
                    // 经典登录态过期/接口失败时仍让 OpenAPI 接手，避免整项直接不可用。
                    return openApi.handle(op, args).also { logOpenApi(op, args, it) }
                }
            }
            val r = openApi.handle(op, args).also { logOpenApi(op, args, it) }
            if (classicCookie) {
                fallbackToClassic(op, args, r)?.let { return it }
            }
            return r
        }
        val r = CirroNative.request(op, args)
        // args 可能是搜索词/用户 ID，body 是接口原文 —— 仅 debug 打印，避免
        // release 泄露隐私并省掉每次请求的字符串拼接开销。
        if (BuildConfig.DEBUG) {
            Log.d("NetEaseGateway", "op=$op args=${args.joinToString(",")} -> code=${r.code} err=${r.err} body=${String(r.body, Charsets.UTF_8).take(200)}")
        }
        return r
    }

    private fun logOpenApi(op: Int, args: Array<out String>, r: ApiResult) {
        if (BuildConfig.DEBUG) {
            Log.d("NetEaseGateway", "openapi op=$op args=${args.joinToString(",")} -> code=${r.code} err=${r.err}")
        }
    }

    /**
     * OpenAPI 模式下优先走经典接口的请求（经典 Cookie 存在时）。
     *
     * 只有「个人应用已授权且语义等价」的接口留给 OpenAPI；其余接口用经典方案：
     * 未授权/不等价：已购单曲/专辑、排行榜、推荐歌单/每日推荐歌单、首页 block 流、
     * 龙珠、曲风/标签/歌单分类、歌手详情/热歌/专辑/简介、逐字歌词、评论与评论点赞、
     * 收藏歌单/专辑、播客（电台详情/节目）、歌手/播客搜索，以及 OpenAPI 未实现的 op。
     *
     * 经典接口必须吃经典数字 id；OpenAPI 密文 id 先查 [OpenApiBridge] 里从接口对象
     * 收集的 `originalId` 映射，映射不到时返回 null 让 OpenAPI 自己处理（例如歌手页
     * 退化为 OpenAPI 最新作品），不做注定失败的经典调用。
     */
    private fun classicFirstArgs(op: Int, args: Array<out String>): Array<out String>? = when (op) {
        NeteaseOp.RECOMMEND_PLAYLISTS,
        NeteaseOp.RECOMMEND_RESOURCE,
        NeteaseOp.TOPLIST_DETAIL,
        NeteaseOp.DRAGON_BALL,
        NeteaseOp.STYLE_LIST,
        NeteaseOp.STYLE_SONG,
        NeteaseOp.STYLE_PLAYLIST,
        NeteaseOp.PLAYLIST_CATALOGUE,
        NeteaseOp.PLAYLIST_LIST,
        NeteaseOp.HOME_BLOCK_PAGE,
        NeteaseOp.RADIO_DETAIL,
        NeteaseOp.RADIO_PROGRAMS,
        NeteaseOp.SONG_PURCHASED,
        NeteaseOp.ALBUM_PURCHASED,
        -> args

        // OpenAPI 只有单曲/专辑/歌单专用搜索；歌手/播客搜索走经典完整搜索。
        NeteaseOp.SEARCH -> {
            val type = args.getOrElse(1) { "1" }
            if (type == "1" || type == "10" || type == "1000") null else args
        }

        // OpenAPI 歌词只有行级 lrc/tlyric；逐字 yrc/ytlrc 只有经典接口有。
        NeteaseOp.LYRIC -> classicIdArg(args, 0, openApi::classicIdFor)?.let { replaceFirst(args, it) }

        // 歌手：OpenAPI 仅授权「按发行时间取作品」，热歌/专辑/详情/简介走经典。
        NeteaseOp.ARTIST_DETAIL,
        NeteaseOp.ARTIST_SONGS,
        NeteaseOp.ARTIST_ALBUMS,
        NeteaseOp.ARTIST_DESC,
        -> classicIdArg(args, 0, openApi::classicArtistIdFor)?.let { replaceFirst(args, it) }

        // 收藏歌单/专辑、评论点赞：OpenAPI 实测 300 未授权，转经典数字 id 调用。
        NeteaseOp.PLAYLIST_SUBSCRIBE ->
            classicIdArg(args, 0, openApi::classicPlaylistIdFor)?.let { replaceFirst(args, it) }
        NeteaseOp.ALBUM_SUBSCRIBE ->
            classicIdArg(args, 0, openApi::classicAlbumIdFor)?.let { replaceFirst(args, it) }
        NeteaseOp.COMMENT_LIKE -> classicThreadArg(args)?.let { replaceFirst(args, it) }

        // 评论：OpenAPI 缺热门评论且评论 id 为密文（无法给经典点赞用），能翻译就回经典。
        NeteaseOp.COMMENTS, NeteaseOp.COMMENTS_HOT ->
            classicThreadArg(args)?.let { replaceFirst(args, it) }

        // 其它需要数字 id 的经典接口（当前 UI 未用全，先保持映射正确）。
        NeteaseOp.PLAYLIST_TRACKS ->
            classicIdArg(args, 0, openApi::classicPlaylistIdFor)?.let { replaceFirst(args, it) }
        NeteaseOp.SONG_URL_OLD,
        NeteaseOp.SONG_DOWNLOAD_URL,
        NeteaseOp.SONG_MUSIC_QUALITY,
        -> classicIdArg(args, 0, openApi::classicIdFor)?.let { replaceFirst(args, it) }

        // OpenAPI 完全没实现的 op（VIP_INFO、歌单增删改、旧接口等）直接走经典。
        else -> if (isOpenApiNativeOp(op)) null else args
    }

    /** OpenAPI 自身可作为主路径的 op；其余 op 有经典 Cookie 时优先经典。 */
    private fun isOpenApiNativeOp(op: Int): Boolean = op in OPENAPI_NATIVE_OPS

    private fun replaceFirst(args: Array<out String>, value: String): Array<String> {
        if (args.isEmpty()) return arrayOf(value)
        return Array(args.size) { if (it == 0) value else args[it] }
    }

    private fun classicIdArg(
        args: Array<out String>,
        index: Int,
        lookup: (String) -> String?,
    ): String? {
        val raw = args.getOrElse(index) { "" }
        if (raw.isEmpty()) return null
        if (isClassicNumericId(raw)) return raw
        return lookup(raw)?.takeIf(::isClassicNumericId)
    }

    /** 评论 threadId 里的密文资源 id → 经典数字 id（保留 R_SO_4_/R_AL_3_/A_PL_0_/R_VI_62_ 前缀）。 */
    private fun classicThreadArg(args: Array<out String>): String? {
        val thread = args.getOrElse(0) { "" }
        if (thread.isEmpty()) return null
        val prefixed: List<Pair<String, (String) -> String?>> = listOf(
            "R_SO_4_" to { id -> openApi.classicIdFor(id) },
            "R_AL_3_" to { id -> openApi.classicAlbumIdFor(id) },
            "A_PL_0_" to { id -> openApi.classicPlaylistIdFor(id) },
            "R_VI_62_" to { _ -> null },
        )
        for ((prefix, lookup) in prefixed) {
            if (!thread.startsWith(prefix)) continue
            val resourceId = thread.removePrefix(prefix)
            if (isClassicNumericId(resourceId)) return thread
            val classic = lookup(resourceId)?.takeIf(::isClassicNumericId) ?: return null
            return prefix + classic
        }
        if (isClassicNumericId(thread)) return thread
        return openApi.classicIdFor(thread)?.takeIf(::isClassicNumericId)
    }

    /** 写接口经典返回明确的业务错（未登录/下架/已收藏）时原样带回，别被 OpenAPI 的占位错误盖掉。 */
    private fun keepClassicFailure(op: Int, legacy: ApiResult): Boolean {
        if (legacy.err != 0 || legacy.body.isEmpty()) return false
        return op == NeteaseOp.PLAYLIST_SUBSCRIBE ||
            op == NeteaseOp.ALBUM_SUBSCRIBE ||
            op == NeteaseOp.COMMENT_LIKE ||
            op == NeteaseOp.SONG_LIKE
    }

    /**
     * OpenAPI 主路径的结果不完整时，再用经典兜底：
     * - 播放地址拿不到 URL（不可见老歌/无版权但本地有经典权益）；
     * - 私人漫游/相似歌曲/相似歌手返回空或失败；
     * - 播放上报、收藏、每日推荐、专辑收藏列表失败（未授权/经典登录态可用）。
     */
    private fun fallbackToClassic(
        op: Int,
        args: Array<out String>,
        openApiResult: ApiResult,
    ): ApiResult? {
        when (op) {
            NeteaseOp.SONG_URL_V1 -> {
                if (hasPlayableUrl(openApiResult)) return null
                val quality = args.getOrElse(1) { "" }
                val classicId = classicIdFor(args.getOrElse(0) { "" }, args.getOrElse(2) { "" })
                if (classicId.isEmpty()) return null
                val legacy = CirroNative.request(op, arrayOf(classicId, quality))
                return if (hasPlayableUrl(legacy)) legacy else null
            }
            NeteaseOp.SONG_LIKE -> {
                if (!openApiUnsupported(openApiResult)) return null
                val classicId = classicIdFor(args.getOrElse(0) { "" }, "")
                if (classicId.isEmpty()) return null
                val legacy = CirroNative.request(op, arrayOf(classicId, args.getOrElse(1) { "false" }))
                return if (legacy.err == 0 && legacy.body.isNotEmpty()) legacy else null
            }
            NeteaseOp.RADIO -> {
                if (legacySucceeded(openApiResult) && resultItemCount(openApiResult) > 0) return null
                val legacy = CirroNative.request(op, args)
                return if (legacySucceeded(legacy)) legacy else null
            }
            NeteaseOp.SIMI_SONG -> {
                if (legacySucceeded(openApiResult) && resultItemCount(openApiResult) > 0) return null
                val classicId = classicIdFor(args.getOrElse(0) { "" }, "")
                if (classicId.isEmpty()) return null
                val legacy = CirroNative.request(op, arrayOf(classicId))
                return if (legacySucceeded(legacy)) legacy else null
            }
            NeteaseOp.SIMI_ARTIST -> {
                if (legacySucceeded(openApiResult) && resultItemCount(openApiResult) > 0) return null
                val classicId = classicIdArg(args, 0, openApi::classicArtistIdFor) ?: return null
                val legacy = CirroNative.request(op, arrayOf(classicId))
                return if (legacySucceeded(legacy)) legacy else null
            }
            NeteaseOp.SCROBBLE -> {
                if (!openApiUnsupported(openApiResult)) return null
                val classicId = classicIdFor(args.getOrElse(0) { "" }, "")
                if (classicId.isEmpty()) return null
                val rest = args.drop(1)
                val classicArgs = Array(1 + rest.size) { i -> if (i == 0) classicId else rest[i - 1] }
                val legacy = CirroNative.request(op, classicArgs)
                return if (legacySucceeded(legacy)) legacy else null
            }
            NeteaseOp.RECOMMEND_SONGS,
            NeteaseOp.ALBUM_SUBLIST,
            NeteaseOp.SEARCH,
            -> {
                if (legacySucceeded(openApiResult)) return null
                val legacy = CirroNative.request(op, args)
                return if (legacySucceeded(legacy)) legacy else null
            }
        }
        return null
    }

    private fun openApiUnsupported(result: ApiResult): Boolean {
        if (result.err != 0 || result.body.isEmpty()) return true
        return runCatching {
            JSONObject(String(result.body, Charsets.UTF_8))
                .optInt("code", 200) in setOf(300, 404, 405, 501)
        }.getOrDefault(false)
    }

    private fun resultItemCount(result: ApiResult): Int {
        if (result.err != 0 || result.body.isEmpty()) return 0
        return runCatching {
            val root = JSONObject(String(result.body, Charsets.UTF_8))
            val direct = root.optJSONArray("data")
                ?: root.optJSONArray("songs")
                ?: root.optJSONArray("artists")
            if (direct != null) {
                direct.length()
            } else {
                val data = root.optJSONObject("data")
                data?.optJSONArray("songs")?.length()
                    ?: data?.optJSONArray("dailySongs")?.length()
                    ?: data?.optJSONArray("artists")?.length()
                    ?: 0
            }
        }.getOrDefault(0)
    }

    private fun hasClassicCookie(): Boolean =
        cookieFile?.let { it.exists() && it.length() > 0L } == true

    /** OpenAPI 密文 id 是 32 位 hex；经典数字 id 是短的纯数字串。 */
    private fun isClassicNumericId(s: String): Boolean =
        s.isNotEmpty() && s.length <= 12 && s.all { it.isDigit() }

    private fun isClassicThreadId(s: String): Boolean =
        Regex("^(R_SO_4_|R_AL_3_|A_PL_0_|R_VI_62_)?\\d{1,12}$").matches(s)

    /**
     * 参数里出现经典数字 id 时整条请求回退经典方案：这些请求的数据源本来就是经典
     * 接口（已购列表、旧缓存），用 OpenAPI 的密文接口去查必然 400/空。
     */
    private fun shouldUseClassicForNumericId(op: Int, args: Array<out String>): Boolean {
        val first = args.getOrElse(0) { "" }
        return when (op) {
            NeteaseOp.SONG_URL_V1,
            NeteaseOp.SONG_URL_OLD,
            NeteaseOp.SONG_DOWNLOAD_URL,
            NeteaseOp.SONG_MUSIC_QUALITY,
            NeteaseOp.ALBUM_DETAIL,
            NeteaseOp.PLAYLIST_DETAIL,
            NeteaseOp.LYRIC,
            NeteaseOp.ARTIST_DETAIL,
            NeteaseOp.ARTIST_SONGS,
            NeteaseOp.ARTIST_ALBUMS,
            NeteaseOp.ARTIST_DESC,
            NeteaseOp.PLAYLIST_TRACKS,
            NeteaseOp.PLAYLIST_SUBSCRIBE,
            NeteaseOp.ALBUM_SUBSCRIBE,
            NeteaseOp.SIMI_ARTIST,
            NeteaseOp.SIMI_SONG,
            NeteaseOp.SONG_LIKE,
            NeteaseOp.SCROBBLE,
            -> isClassicNumericId(first)
            NeteaseOp.SONG_DETAIL -> first.split(',')
                .map { it.trim() }
                .let { parts -> parts.isNotEmpty() && parts.all(::isClassicNumericId) }
            NeteaseOp.COMMENTS, NeteaseOp.COMMENTS_HOT -> isClassicThreadId(first)
            else -> false
        }
    }

    private fun classicIdFor(songId: String, originalIdArg: String): String = when {
        isClassicNumericId(songId) -> songId
        isClassicNumericId(originalIdArg) -> originalIdArg
        else -> openApi.classicIdFor(songId).orEmpty()
    }

    private fun legacySucceeded(result: ApiResult): Boolean {
        if (result.err != 0 || result.body.isEmpty()) return false
        return runCatching {
            JSONObject(String(result.body, Charsets.UTF_8)).optInt("code", 200) == 200
        }.getOrDefault(false)
    }

    private fun hasPlayableUrl(result: ApiResult): Boolean {
        if (result.err != 0 || result.body.isEmpty()) return false
        return runCatching {
            val root = JSONObject(String(result.body, Charsets.UTF_8))
            if (root.optInt("code", 200) != 200) {
                false
            } else {
                val arr = root.optJSONArray("data")
                var found = false
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val url = arr.optJSONObject(i)?.optString("url").orEmpty()
                        if (url.isNotBlank() && url != "null" && url != "undefined") {
                            found = true
                            break
                        }
                    }
                }
                found
            }
        }.getOrDefault(false)
    }

    private companion object {
        /** OpenAPI 能作为主路径的 op；其余 op 在经典 Cookie 可用时优先经典。 */
        val OPENAPI_NATIVE_OPS: Set<Int> = setOf(
            NeteaseOp.SEARCH,
            NeteaseOp.SONG_URL_V1,
            NeteaseOp.SONG_DETAIL,
            NeteaseOp.ALBUM_DETAIL,
            NeteaseOp.PLAYLIST_DETAIL,
            NeteaseOp.USER_PLAYLIST,
            NeteaseOp.LIKE_LIST,
            NeteaseOp.RECOMMEND_SONGS,
            NeteaseOp.USER_ACCOUNT,
            NeteaseOp.ALBUM_SUBLIST,
            NeteaseOp.SONG_LIKE,
            NeteaseOp.RADIO,
            NeteaseOp.SIMI_SONG,
            NeteaseOp.SIMI_ARTIST,
            NeteaseOp.SCROBBLE,
        )
    }
}
