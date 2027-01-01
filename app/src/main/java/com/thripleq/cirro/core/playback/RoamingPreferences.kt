package com.thripleq.cirro.core.playback

import android.content.Context
import androidx.media3.common.Player

/**
 * 私人漫游的持久化状态：当前模式、是否仍在漫游、最近一次漫游封面，
 * 以及开启漫游前的随机/循环设置（退出漫游时恢复用户原设置）。
 */
object RoamingPreferences {

    private const val FILE = "roaming"
    private const val KEY_MODE = "mode"
    private const val KEY_ACTIVE = "active"
    private const val KEY_COVER = "cover"
    private const val KEY_SAVED_SHUFFLE = "saved_shuffle"
    private const val KEY_SAVED_REPEAT = "saved_repeat"

    fun active(context: Context): Boolean = prefs(context).getBoolean(KEY_ACTIVE, false)

    fun setActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_ACTIVE, active).apply()
    }

    fun modeId(context: Context): String? =
        prefs(context).getString(KEY_MODE, null)?.takeIf { it.isNotBlank() }

    fun setSession(context: Context, modeId: String, coverUrl: String?) {
        val editor = prefs(context).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putString(KEY_MODE, modeId)
        if (!coverUrl.isNullOrBlank()) editor.putString(KEY_COVER, coverUrl)
        editor.apply()
    }

    fun cover(context: Context): String? =
        prefs(context).getString(KEY_COVER, null)?.takeIf { it.isNotBlank() }

    fun setSavedOrder(context: Context, shuffle: Boolean, repeatMode: Int) {
        prefs(context).edit()
            .putBoolean(KEY_SAVED_SHUFFLE, shuffle)
            .putInt(KEY_SAVED_REPEAT, repeatMode)
            .apply()
    }

    fun savedShuffle(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SAVED_SHUFFLE, false)

    fun savedRepeat(context: Context): Int =
        prefs(context).getInt(KEY_SAVED_REPEAT, Player.REPEAT_MODE_ALL)

    /** 退出登录/切换账号时清空漫游记录，避免把上一账号的偏好和封面带给下一账号。 */
    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}
