package com.thripleq.cirro.core.net

import android.content.Context
import java.security.SecureRandom

/**
 * 本地 API 方案偏好：经典 Cookie 方案 / 开放平台 OpenAPI 方案，以及 OpenAPI 的应用凭据与 token。
 *
 * 凭据只保存在应用私有的 SharedPreferences 里，不参与构建、不写日志、不随代码分发；
 * 用户需要在设置页自己填自己的开放平台 AppID / AppSecret / RSA 私钥。
 */
object ApiPreferences {

    const val MODE_LEGACY = "legacy"
    const val MODE_OPENAPI = "openapi"

    private const val FILE = "api_preferences"

    private const val KEY_MODE = "mode"
    private const val KEY_APP_ID = "openapi_app_id"
    private const val KEY_APP_SECRET = "openapi_app_secret"
    private const val KEY_PRIVATE_KEY = "openapi_private_key"
    private const val KEY_DEVICE_ID = "openapi_device_id"
    private const val KEY_CLIENT_IP = "openapi_client_ip"
    private const val KEY_ANON_TOKEN = "openapi_anon_token"
    private const val KEY_ANON_APP_ID = "openapi_anon_app_id"
    private const val KEY_USER_TOKEN = "openapi_user_token"
    private const val KEY_REFRESH_TOKEN = "openapi_refresh_token"
    private const val KEY_USER_EXPIRE_AT = "openapi_user_expire_at"

    fun mode(context: Context): String =
        prefs(context).getString(KEY_MODE, MODE_LEGACY)
            ?.takeIf { it == MODE_LEGACY || it == MODE_OPENAPI } ?: MODE_LEGACY

    fun isOpenApi(context: Context): Boolean = mode(context) == MODE_OPENAPI

    fun setMode(context: Context, value: String) {
        val safe = if (value == MODE_OPENAPI) MODE_OPENAPI else MODE_LEGACY
        prefs(context).edit().putString(KEY_MODE, safe).apply()
    }

    fun appId(context: Context): String =
        prefs(context).getString(KEY_APP_ID, "").orEmpty().trim()

    fun appSecret(context: Context): String =
        prefs(context).getString(KEY_APP_SECRET, "").orEmpty().trim()

    fun privateKey(context: Context): String =
        prefs(context).getString(KEY_PRIVATE_KEY, "").orEmpty().trim()

    fun isConfigured(context: Context): Boolean =
        appId(context).isNotEmpty() && appSecret(context).isNotEmpty() && privateKey(context).isNotEmpty()

    /**
     * 保存开放平台应用凭据。凭据发生变化时清掉该应用此前缓存的 token，
     * 避免拿旧 AppID 的 token 去请求新应用。
     *
     * @return true 表示凭据实际发生了变化（调用方应刷新账号/缓存）。
     */
    fun saveCredentials(context: Context, appId: String, appSecret: String, privateKey: String): Boolean {
        val newId = appId.trim()
        val newSecret = appSecret.trim()
        val newKey = privateKey.trim()
        val oldId = appId(context)
        val oldSecret = appSecret(context)
        val oldKey = privateKey(context)
        val changed = newId != oldId || newSecret != oldSecret || newKey != oldKey
        val editor = prefs(context).edit()
            .putString(KEY_APP_ID, newId)
            .putString(KEY_APP_SECRET, newSecret)
            .putString(KEY_PRIVATE_KEY, newKey)
        if (newId != oldId) {
            editor
                .remove(KEY_ANON_TOKEN)
                .remove(KEY_ANON_APP_ID)
                .remove(KEY_USER_TOKEN)
                .remove(KEY_REFRESH_TOKEN)
                .remove(KEY_USER_EXPIRE_AT)
        } else if (newSecret != oldSecret) {
            // refresh token 绑定 clientSecret；secret 变了只能重新登录。
            editor
                .remove(KEY_USER_TOKEN)
                .remove(KEY_REFRESH_TOKEN)
                .remove(KEY_USER_EXPIRE_AT)
        }
        editor.apply()
        return changed
    }

    fun clearTokens(context: Context) {
        prefs(context).edit()
            .remove(KEY_ANON_TOKEN)
            .remove(KEY_ANON_APP_ID)
            .remove(KEY_USER_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_USER_EXPIRE_AT)
            .apply()
    }

    /** 只清匿名 token（重新匿名登录用），不动实名 token。 */
    fun clearAnonToken(context: Context) {
        prefs(context).edit()
            .remove(KEY_ANON_TOKEN)
            .remove(KEY_ANON_APP_ID)
            .apply()
    }

    fun clearUserTokens(context: Context) {
        prefs(context).edit()
            .remove(KEY_USER_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_USER_EXPIRE_AT)
            .apply()
    }

    fun deviceId(context: Context): String {
        val existing = prefs(context).getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        return synchronized(this) {
            val again = prefs(context).getString(KEY_DEVICE_ID, null)
            if (!again.isNullOrBlank()) return@synchronized again
            val bytes = ByteArray(12)
            SecureRandom().nextBytes(bytes)
            val id = "ncmcli_" + bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
            prefs(context).edit().putString(KEY_DEVICE_ID, id).apply()
            id
        }
    }

    fun clientIp(context: Context): String =
        prefs(context).getString(KEY_CLIENT_IP, "").orEmpty().trim()

    fun setClientIp(context: Context, value: String) {
        prefs(context).edit().putString(KEY_CLIENT_IP, value.trim()).apply()
    }

    fun anonToken(context: Context): String? = prefs(context).getString(KEY_ANON_TOKEN, null)
        ?.takeIf { it.isNotBlank() }

    fun anonAppId(context: Context): String =
        prefs(context).getString(KEY_ANON_APP_ID, "").orEmpty()

    fun setAnonToken(context: Context, token: String, forAppId: String) {
        prefs(context).edit()
            .putString(KEY_ANON_TOKEN, token)
            .putString(KEY_ANON_APP_ID, forAppId)
            .apply()
    }

    fun userAccessToken(context: Context): String? = prefs(context).getString(KEY_USER_TOKEN, null)
        ?.takeIf { it.isNotBlank() }

    fun userRefreshToken(context: Context): String? = prefs(context).getString(KEY_REFRESH_TOKEN, null)
        ?.takeIf { it.isNotBlank() }

    fun userExpireAt(context: Context): Long =
        prefs(context).getLong(KEY_USER_EXPIRE_AT, 0L)

    fun setUserTokens(context: Context, accessToken: String, refreshToken: String, expireSeconds: Long) {
        val now = System.currentTimeMillis()
        val expireAt = if (expireSeconds > 0L) now + expireSeconds * 1000L else 0L
        prefs(context).edit()
            .putString(KEY_USER_TOKEN, accessToken)
            .putString(KEY_REFRESH_TOKEN, refreshToken)
            .putLong(KEY_USER_EXPIRE_AT, expireAt)
            .apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
