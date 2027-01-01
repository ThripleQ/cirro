package com.thripleq.cirro.core.net

import android.content.Context
import android.util.Log
import com.thripleq.cirro.BuildConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Facade over the libnetease request kernel and the optional OpenAPI backend.
 *
 * 经典方案走 libnetease（Cookie + weapi/eapi）；在设置里切换到开放平台方案后，
 * 同一个 [call]/[callBlocking] 会交给 [OpenApiBridge] 翻译成 OpenAPI 调用并返回
 * 结构兼容的 JSON，仓库层无需分叉。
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
    /** Points the cookie jar at file and remembers it for future sessions. */
    fun configure(cookieFile: File) {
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
            return openApi.handle(op, args).also { r ->
                if (BuildConfig.DEBUG) {
                    Log.d("NetEaseGateway", "openapi op=$op args=${args.joinToString(",")} -> code=${r.code} err=${r.err}")
                }
            }
        }
        val r = CirroNative.request(op, args)
        // args 可能是搜索词/用户 ID，body 是接口原文 —— 仅 debug 打印，避免
        // release 泄露隐私并省掉每次请求的字符串拼接开销。
        if (BuildConfig.DEBUG) {
            Log.d("NetEaseGateway", "op=$op args=${args.joinToString(",")} -> code=${r.code} err=${r.err} body=${String(r.body, Charsets.UTF_8).take(200)}")
        }
        return r
    }
}
