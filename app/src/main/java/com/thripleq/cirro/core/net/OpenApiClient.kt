package com.thripleq.cirro.core.net

import android.content.Context
import android.util.Log
import com.thripleq.cirro.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.PrivateKey
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 网易云开放平台 OpenAPI 客户端（个人开发者应用，ncmcli 设备形态）。
 *
 * 与经典 weapi/eapi 方案完全独立：用 AppID + RSA 私钥给公共参数签名，
 * 先匿名登录拿匿名 token，用户通过扫码授权拿实名 token；业务接口的返回
 * 由 [OpenApiBridge] 翻译成 Cirro 现有仓库认识的经典 JSON 形状。
 *
 * 任何 token / 私钥 / 请求体都不写日志；只打印路径、业务码与耗时量级。
 */
@Singleton
class OpenApiClient @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    enum class Auth {
        /** 不带 accessToken（仅匿名登录接口）。 */
        NONE,
        /** 匿名 token（扫码接口、匿名登录等）。 */
        ANON,
        /** 实名 token；没有或刷新失败直接按未登录处理。 */
        USER,
        /** 有实名 token 用实名，没有就用匿名 token。 */
        OPTIONAL,
    }

    data class OpenApiResponse(
        val code: Int,
        val message: String,
        val root: JSONObject?,
        val networkError: Boolean = false,
    ) {
        val ok: Boolean get() = !networkError && code == 200
        fun dataObject(): JSONObject? = root?.opt("data") as? JSONObject
        fun dataArray(): JSONArray? = root?.opt("data") as? JSONArray
        fun data(): Any? = root?.opt("data")?.takeIf { it != JSONObject.NULL }
    }

    data class QrStartResult(
        val ok: Boolean,
        val qrUrl: String = "",
        val uniKey: String = "",
        val message: String = "",
    )

    data class QrPollResult(
        val status: Int,
        val message: String,
        val networkError: Boolean = false,
    )

    private data class RefreshOutcome(
        val token: String? = null,
        val networkError: Boolean = false,
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private val metaHttp = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=UTF-8".toMediaType()

    private val tokenLock = Any()

    @Volatile private var cachedPrivateKeyRaw: String? = null
    @Volatile private var cachedPrivateKey: PrivateKey? = null
    @Volatile private var lastTokenError: String? = null

    fun isConfigured(): Boolean = ApiPreferences.isConfigured(context)

    fun isUserLoggedIn(): Boolean = ApiPreferences.userAccessToken(context) != null

    fun lastTokenError(): String = lastTokenError ?: "网络异常，请稍后重试"

    /** 校验并保存凭据；成功返回 null，否则返回给用户看的错误文案。 */
    fun saveCredentials(appId: String, appSecret: String, privateKey: String): String? {
        if (appId.isBlank() || appSecret.isBlank() || privateKey.isBlank()) {
            return "请填写 AppID、AppSecret 与私钥"
        }
        if (!OpenApiCrypto.isValidPrivateKey(privateKey)) {
            return "私钥格式不正确（需要 PKCS#8 RSA 私钥）"
        }
        val changed = ApiPreferences.saveCredentials(context, appId, appSecret, privateKey)
        if (changed) {
            synchronized(tokenLock) {
                cachedPrivateKeyRaw = null
                cachedPrivateKey = null
                lastTokenError = null
            }
        }
        return null
    }

    fun clearUserTokens() {
        ApiPreferences.clearUserTokens(context)
    }

    fun logout() {
        clearUserTokens()
    }

    private fun privateKeyOrNull(): PrivateKey? {
        val raw = ApiPreferences.privateKey(context)
        if (raw.isBlank()) return null
        val cachedRaw = cachedPrivateKeyRaw
        val cached = cachedPrivateKey
        if (cached != null && cachedRaw == raw) return cached
        return synchronized(tokenLock) {
            if (cachedPrivateKeyRaw == raw && cachedPrivateKey != null) return@synchronized cachedPrivateKey
            runCatching { OpenApiCrypto.decodePrivateKey(raw) }.getOrNull()?.also {
                cachedPrivateKeyRaw = raw
                cachedPrivateKey = it
            }
        }
    }

    private fun deviceJson(): String {
        val o = JSONObject()
        o.put("deviceType", "openapi")
        o.put("os", "ncmcli")
        o.put("appVer", "0.1.7")
        o.put("channel", "ncmcli")
        o.put("model", "Linux_x64_cli")
        o.put("brand", "ncmcli")
        o.put("osVer", System.getProperty("os.version")?.takeIf { it.isNotBlank() } ?: "6.1")
        o.put("clientIp", resolveClientIp())
        o.put("deviceId", ApiPreferences.deviceId(context))
        return o.toString()
    }

    /** 客户端出口 IP：首次/过期时用轻量 HTTP 查询，失败回退公共占位 IP（避免 127.0.0.1 被风控）。 */
    private fun resolveClientIp(): String {
        ApiPreferences.clientIp(context).takeIf { it.isNotBlank() }?.let { return it }
        val candidates = listOf(
            "https://api.ipify.org?format=json",
            "https://ifconfig.me/ip",
        )
        for (url in candidates) {
            val ip = runCatching {
                val req = Request.Builder().url(url).header("User-Agent", "curl/8.0").get().build()
                metaHttp.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty().trim()
                    if (!resp.isSuccessful || text.isEmpty()) return@use null
                    if (text.startsWith("{")) {
                        JSONObject(text).optString("ip").trim()
                    } else {
                        text.lineSequence().firstOrNull()?.trim()
                    }
                }
            }.getOrNull()
            if (!ip.isNullOrBlank() && isValidIp(ip) && !ip.startsWith("127.")) {
                ApiPreferences.setClientIp(context, ip)
                return ip
            }
        }
        return "1.1.1.1"
    }

    private fun isValidIp(value: String): Boolean =
        value.matches(Regex("""^[0-9a-fA-F:.]{3,64}$"""))

    private fun signedParams(biz: JSONObject, accessToken: String?): JSONObject {
        val appId = ApiPreferences.appId(context)
        val key = privateKeyOrNull() ?: error("invalid private key")
        val timestamp = System.currentTimeMillis().toString()
        val bizString = biz.toString()
        val deviceString = deviceJson()
        val values = linkedMapOf(
            "appId" to appId,
            "signType" to "RSA_SHA256",
            "timestamp" to timestamp,
            "bizContent" to bizString,
            "device" to deviceString,
        )
        if (!accessToken.isNullOrBlank()) values["accessToken"] = accessToken
        val sign = OpenApiCrypto.sign(values, key)
        val params = JSONObject()
        values.forEach { (k, v) -> params.put(k, v) }
        params.put("sign", sign)
        return params
    }

    private fun execute(path: String, params: JSONObject): OpenApiResponse {
        val body = params.toString().toRequestBody(jsonMedia)
        val req = Request.Builder()
            .url("$HOST$path")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://music.163.com/")
            .post(body)
            .build()
        return try {
            http.newCall(req).execute().use { resp ->
                val status = resp.code
                val text = resp.body?.string().orEmpty()
                val root = runCatching { JSONObject(text) }.getOrNull()
                if (root == null) {
                    OpenApiResponse(
                        code = if (status in 200..299) -1 else status,
                        message = if (text.isBlank()) "HTTP $status" else "HTTP $status: ${text.take(160)}",
                        root = null,
                    )
                } else {
                    val code = root.optInt("code", if (status in 200..299) -1 else status)
                    val msg = root.optString("msg")
                        .ifBlank { root.optString("message") }
                        .takeIf { it != "null" && it != "undefined" } ?: ""
                    if (BuildConfig.DEBUG) {
                        // 只打印路径/业务码；响应体与参数可能含 token。
                        Log.d("OpenApiClient", "POST $path -> http=$status code=$code")
                    }
                    OpenApiResponse(code, msg, root)
                }
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w("OpenApiClient", "POST $path network error: ${e.javaClass.simpleName}")
            OpenApiResponse(0, e.message ?: "网络错误", null, networkError = true)
        }
    }

    // ── token 管理 ─────────────────────────────────────────────

    private fun ensureAnonymousToken(): String? = synchronized(tokenLock) {
        val appId = ApiPreferences.appId(context)
        val existing = ApiPreferences.anonToken(context)
        if (!existing.isNullOrBlank() && ApiPreferences.anonAppId(context) == appId) return existing
        loginAnonymousLocked()
    }

    private fun loginAnonymousLocked(): String? {
        val appId = ApiPreferences.appId(context)
        if (appId.isBlank()) {
            lastTokenError = "请先填写开放平台 AppID"
            return null
        }
        val biz = JSONObject().put("clientId", appId)
        val resp = execute(PATH_LOGIN_ANON, signedParams(biz, null))
        if (!resp.ok) {
            lastTokenError = resp.message.ifBlank { "匿名登录失败（${resp.code}）" }
            return null
        }
        val data = resp.dataObject()
        val token = data?.optString("accessToken")?.takeIf { it.isNotBlank() && it != "null" }
        if (token == null) {
            lastTokenError = "匿名登录未返回 accessToken"
            return null
        }
        ApiPreferences.setAnonToken(context, token, appId)
        lastTokenError = null
        return token
    }

    private fun userTokenExpired(): Boolean {
        val expireAt = ApiPreferences.userExpireAt(context)
        return expireAt > 0L && System.currentTimeMillis() >= expireAt - 60_000L
    }

    private fun ensureUserToken(): String? {
        val current = ApiPreferences.userAccessToken(context) ?: return null
        if (!userTokenExpired()) return current
        val outcome = refreshUserTokenLocked(current)
        if (outcome.networkError) lastTokenError = "网络异常，请稍后重试"
        return outcome.token
    }

    private fun refreshUserTokenLocked(oldAccessToken: String?): RefreshOutcome = synchronized(tokenLock) {
        val refresh = ApiPreferences.userRefreshToken(context) ?: run {
            ApiPreferences.clearUserTokens(context)
            lastTokenError = "登录已过期，请重新扫码"
            return@synchronized RefreshOutcome()
        }
        val biz = JSONObject()
            .put("clientId", ApiPreferences.appId(context))
            .put("clientSecret", ApiPreferences.appSecret(context))
            .put("refreshToken", refresh)
        val resp = execute(PATH_REFRESH, signedParams(biz, oldAccessToken))
        if (!resp.ok) {
            if (resp.networkError) {
                return@synchronized RefreshOutcome(networkError = true)
            }
            lastTokenError = resp.message.ifBlank { "刷新登录态失败（${resp.code}）" }
            // 1406/1407/1408 说明 refresh token 也失效了，清掉等用户重新扫码。
            if (resp.code in AUTH_ERROR_CODES) {
                ApiPreferences.clearUserTokens(context)
                lastTokenError = "登录已过期，请重新扫码"
            }
            return@synchronized RefreshOutcome()
        }
        val data = resp.dataObject()
        val access = data?.optString("accessToken")?.takeIf { it.isNotBlank() && it != "null" }
        val newRefresh = data?.optString("refreshToken")?.takeIf { it.isNotBlank() && it != "null" } ?: refresh
        if (access == null) {
            lastTokenError = "刷新登录态未返回 accessToken"
            return@synchronized RefreshOutcome()
        }
        val expires = data?.optLong("expiresTime", 0L) ?: 0L
        ApiPreferences.setUserTokens(context, access, newRefresh, expires)
        lastTokenError = null
        RefreshOutcome(token = access)
    }

    private fun tokenFor(auth: Auth): String? = when (auth) {
        Auth.NONE -> null
        Auth.ANON -> ensureAnonymousToken()
        Auth.USER -> {
            val token = ensureUserToken()
            if (token == null) lastTokenError = "请先在设置中扫码登录开放平台账号"
            token
        }
        Auth.OPTIONAL -> {
            val user = ApiPreferences.userAccessToken(context)
            if (user != null) {
                val fresh = ensureUserToken()
                if (fresh != null) fresh else ensureAnonymousToken()
            } else {
                ensureAnonymousToken()
            }
        }
    }

    /**
     * 调用开放平台接口。会自动补公共参数/RSA 签名、按 [auth] 取 token；
     * 实名 token 遇到 1406/1407/1408 会刷新并重试一次。
     */
    fun call(path: String, biz: JSONObject, auth: Auth = Auth.USER): OpenApiResponse {
        if (!isConfigured()) {
            return OpenApiResponse(401, "请先在设置中填写开放平台凭据", null)
        }
        if (privateKeyOrNull() == null) {
            return OpenApiResponse(401, "开放平台私钥无效，请重新填写", null)
        }
        val token = tokenFor(auth)
        if (token == null && auth != Auth.NONE) {
            return OpenApiResponse(if (auth == Auth.USER) 301 else 401, lastTokenError(), null)
        }
        val usedUserToken = token != null && token != ApiPreferences.anonToken(context)
        var resp = execute(path, signedParams(biz, token))
        if (resp.code in AUTH_ERROR_CODES && token != null) {
            if (usedUserToken) {
                // 1406 先用 refresh token 续期；1407/1408 直接要求重新登录。
                val outcome = if (resp.code == 1406) {
                    refreshUserTokenLocked(token)
                } else {
                    ApiPreferences.clearUserTokens(context)
                    lastTokenError = "登录已过期，请重新扫码"
                    RefreshOutcome()
                }
                if (outcome.token != null) {
                    resp = execute(path, signedParams(biz, outcome.token))
                }
                if (resp.code in AUTH_ERROR_CODES) {
                    if (outcome.networkError && auth == Auth.USER) {
                        return OpenApiResponse(
                            code = 0,
                            message = lastTokenError ?: "网络异常，请稍后重试",
                            root = null,
                            networkError = true,
                        )
                    }
                    if (auth == Auth.USER) {
                        return OpenApiResponse(
                            code = 301,
                            message = lastTokenError() ?: "登录已过期，请重新扫码登录",
                            root = null,
                        )
                    }
                    if (auth == Auth.OPTIONAL) {
                        if (!outcome.networkError) ApiPreferences.clearUserTokens(context)
                        val anon = ensureAnonymousToken()
                        if (anon != null) resp = execute(path, signedParams(biz, anon))
                    }
                }
            } else {
                // 匿名 token 失效：只重做匿名登录后重试，不动实名 token。
                val fresh = synchronized(tokenLock) {
                    ApiPreferences.clearAnonToken(context)
                    loginAnonymousLocked()
                }
                if (fresh != null) {
                    resp = execute(path, signedParams(biz, fresh))
                }
            }
        }
        return resp
    }

    // ── 扫码登录 ───────────────────────────────────────────────

    fun createQrCode(): QrStartResult {
        val sp = runCatching { OpenApiCrypto.decodePrivateKey(ApiPreferences.privateKey(context)) }
            .getOrNull()
            ?: return QrStartResult(false, message = "开放平台私钥无效，请重新填写")
        val token = ensureAnonymousToken() ?: return QrStartResult(false, message = lastTokenError())
        val biz = JSONObject().put("type", 2).put("expiredKey", "300")
        var resp = execute(PATH_QR_KEY, signedParamsWithKey(biz, token, sp))
        if (resp.code in AUTH_ERROR_CODES) {
            // 匿名 token 失效：重新匿名登录后重试一次。
            val fresh = synchronized(tokenLock) {
                ApiPreferences.clearAnonToken(context)
                loginAnonymousLocked()
            }
            if (fresh != null) resp = execute(PATH_QR_KEY, signedParamsWithKey(biz, fresh, sp))
        }
        if (!resp.ok) {
            return QrStartResult(false, message = resp.message.ifBlank { "获取登录二维码失败（${resp.code}）" })
        }
        val data = resp.dataObject()
        val url = data?.optString("qrCodeUrl")?.takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val key = data?.optString("uniKey")?.takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        if (url.isBlank() || key.isBlank()) {
            return QrStartResult(false, message = "登录二维码返回不完整")
        }
        return QrStartResult(true, qrUrl = url, uniKey = key)
    }

    private fun signedParamsWithKey(biz: JSONObject, accessToken: String, key: PrivateKey): JSONObject {
        // 与 signedParams 一致，但显式用调用期私钥，避免并发改凭据时中途失效。
        val appId = ApiPreferences.appId(context)
        val values = linkedMapOf(
            "appId" to appId,
            "signType" to "RSA_SHA256",
            "timestamp" to System.currentTimeMillis().toString(),
            "bizContent" to biz.toString(),
            "device" to deviceJson(),
            "accessToken" to accessToken,
        )
        val params = JSONObject()
        values.forEach { (k, v) -> params.put(k, v) }
        params.put("sign", OpenApiCrypto.sign(values, key))
        return params
    }

    fun pollQrCode(uniKey: String): QrPollResult {
        if (!isConfigured()) return QrPollResult(-1, "请先在设置中填写开放平台凭据")
        if (privateKeyOrNull() == null) return QrPollResult(-1, "开放平台私钥无效，请重新填写")
        val biz = JSONObject()
            .put("key", uniKey)
            .put("clientId", ApiPreferences.appId(context))
        var token = ensureAnonymousToken()
            ?: return QrPollResult(-1, lastTokenError(), networkError = false)
        var resp = execute(PATH_QR_POLL, signedParams(biz, token))
        if (resp.code in AUTH_ERROR_CODES) {
            val fresh = synchronized(tokenLock) {
                ApiPreferences.clearAnonToken(context)
                loginAnonymousLocked()
            }
            if (fresh != null) {
                token = fresh
                resp = execute(PATH_QR_POLL, signedParams(biz, token))
            }
        }
        if (resp.networkError) return QrPollResult(-1, resp.message, networkError = true)
        if (!resp.ok) return QrPollResult(resp.code, resp.message.ifBlank { "轮询失败（${resp.code}）" })
        val data = resp.dataObject() ?: return QrPollResult(804, "登录响应为空")
        val status = data.optInt("status", 804)
        val msg = data.optString("msg").takeIf { it != "null" && it != "undefined" } ?: ""
        if (status == 803) {
            val at = data.opt("accessToken")
            val atObj = at as? JSONObject
            val access = atObj?.optString("accessToken")?.takeIf { it.isNotBlank() && it != "null" }
                ?: (at as? String)?.takeIf { it.isNotBlank() && it != "null" }
            val refresh = atObj?.optString("refreshToken")?.takeIf { it.isNotBlank() && it != "null" }.orEmpty()
            val expire = atObj?.optLong("expireTime", 0L) ?: 0L
            if (access == null) return QrPollResult(804, "登录成功但未返回 accessToken")
            ApiPreferences.setUserTokens(context, access, refresh, expire)
        }
        return QrPollResult(status, msg.ifBlank { qrStatusText(status) })
    }

    private fun qrStatusText(status: Int): String = when (status) {
        800 -> "二维码不存在或已过期"
        801 -> "等待扫码"
        802 -> "已扫码，请在网易云音乐 App 中确认"
        803 -> "登录成功"
        804 -> "未知错误"
        else -> "状态 $status"
    }

    companion object {
        private const val HOST = "https://openapi.music.163.com"
        private const val USER_AGENT = "ncm-cli/0.1.7"

        private const val PATH_LOGIN_ANON = "/openapi/music/basic/oauth2/login/anonymous"
        private const val PATH_REFRESH = "/openapi/music/basic/user/oauth2/token/refresh/v2"
        private const val PATH_QR_KEY = "/openapi/music/basic/user/oauth2/qrcodekey/get/v2"
        private const val PATH_QR_POLL = "/openapi/music/basic/oauth2/device/login/qrcode/get"

        private val AUTH_ERROR_CODES = setOf(1406, 1407, 1408)
    }
}
