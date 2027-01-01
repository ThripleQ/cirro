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
 * ## 经典 Cookie 兜底（仅 OpenAPI 方案、且本机存在经典登录 Cookie 文件时）
 *
 * 个人应用的 OpenAPI 授权不覆盖全部接口：已购单曲/专辑列表固定 300，很多老歌
 * `visible=false` 拿不到播放地址。这些缺口按需回退到 libnetease：
 * - 已购列表（[NeteaseOp.SONG_PURCHASED] / [NeteaseOp.ALBUM_PURCHASED]）；
 * - 经典数字 id 的请求（已购页拿到的曲目/专辑 id、旧缓存里的数字 id）整体走经典；
 * - [NeteaseOp.SONG_URL_V1] 在 OpenAPI 没给出 URL 时用曲目的数字 originalId 回退。
 *
 * 只在本机经典 Cookie 文件非空时启用；没有经典登录或已登出时保持纯 OpenAPI 行为。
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
     * Blocking variant for callers that are already on a background thread and
     * cannot suspend — notably [androidx.media3.datasource.ResolvingDataSource]'s
     * resolver, which runs on ExoPlayer's loading thread and must return a URL
     * synchronously. Do NOT call from the main thread.
     */
    fun callBlocking(op: Int, vararg args: String): ApiResult {
        if (ApiPreferences.isOpenApi(context)) {
            val classicCookie = hasClassicCookie()
            if (classicCookie && shouldUseClassicForNumericId(op, args)) {
                return CirroNative.request(op, args).also { r ->
                    if (BuildConfig.DEBUG) {
                        Log.d("NetEaseGateway", "classic(numeric id) op=$op -> code=${r.code} err=${r.err}")
                    }
                }
            }
            val r = openApi.handle(op, args).also { res ->
                if (BuildConfig.DEBUG) {
                    Log.d("NetEaseGateway", "openapi op=$op args=${args.joinToString(",")} -> code=${res.code} err=${res.err}")
                }
            }
            if (classicCookie) {
                when (op) {
                    NeteaseOp.SONG_PURCHASED, NeteaseOp.ALBUM_PURCHASED -> {
                        val legacy = CirroNative.request(op, args)
                        if (legacySucceeded(legacy)) return legacy
                    }
                    NeteaseOp.SONG_URL_V1 -> if (!hasPlayableUrl(r)) {
                        val quality = args.getOrElse(1) { "" }
                        val classicId = classicIdFor(args.getOrElse(0) { "" }, args.getOrElse(2) { "" })
                        if (classicId.isNotEmpty()) {
                            val legacy = CirroNative.request(op, arrayOf(classicId, quality))
                            if (hasPlayableUrl(legacy)) return legacy
                        }
                    }
                }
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
}
