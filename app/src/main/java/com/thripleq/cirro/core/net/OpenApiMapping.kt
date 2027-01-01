package com.thripleq.cirro.core.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 开放平台响应 → Cirro 内部口径的纯映射函数。
 *
 * 单独放一份不依赖 Android/OkHttp，方便 JVM 单测直接断言：
 * - 播放地址的 URL / 试听区间映射（播放失败的根因就在这层）；
 * - `songFee` 缺省时用 `vipFlag/vipPlayFlag/payPlayFlag` 补档位；
 * - 用户会员类型（黑胶 VIP / SVIP）的判定。
 */
internal fun openApiSongFee(raw: JSONObject): Int {
    val explicit = when {
        raw.has("songFee") && !raw.isNull("songFee") -> raw.optInt("songFee", 0)
        raw.has("fee") && !raw.isNull("fee") -> raw.optInt("fee", 0)
        else -> null
    }
    if (explicit != null && explicit > 0) return explicit
    val hasVipPlay = raw.has("vipPlayFlag") && !raw.isNull("vipPlayFlag")
    val vip = if (hasVipPlay) raw.optBoolean("vipPlayFlag", false)
    else raw.optBoolean("vipFlag", false)
    val pay = raw.optBoolean("payPlayFlag", false)
    return when {
        vip -> 1
        pay -> 4
        explicit != null -> 0
        else -> 0
    }
}

/**
 * 当前生效的会员：只有黑胶 VIP(6) / 黑胶 SVIP(15) 才算。
 * 单端会员（13/16/17/18）和音乐包（1）按文档不打 VIP 标。
 * `expireTime` 为零/缺省时按有效处理（部分响应省略）。
 */
internal fun openApiVipType(data: JSONObject, now: Long = System.currentTimeMillis()): Long {
    fun hasActiveVip(arr: JSONArray?): Boolean {
        if (arr == null) return false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val type = o.optInt("type", 0)
            if (type != 6 && type != 15) continue
            val expire = o.optLong("expireTime", 0L)
            if (expire <= 0L || expire > now) return true
        }
        return false
    }
    val vipDetail = data.optJSONArray("vipDetail")
    val fullVipDetail = data.optJSONArray("fullVipDetail")
    if (hasActiveVip(vipDetail) || hasActiveVip(fullVipDetail)) return 11L
    if (vipDetail == null && fullVipDetail == null && data.optInt("redVipLevel", 0) > 0) return 11L
    return 0L
}

/**
 * OpenAPI 播放地址响应（`song/playurl/get/v2`）与歌曲详情响应（`song/detail/get/v2`
 * withUrl）统一转成经典 `/song/enhance/player/url/v1` 的 `data[0]` 形状。
 *
 * 关键点：
 * - 播放地址接口把地址叫 `url`，详情接口叫 `playUrl`，两者都认；
 * - 试听区间叫 `freeTrail`（文档单位秒），转成播放器认的 `freeTrialInfo`；
 * - 拿不到 URL 时显式写 `JSONObject.NULL`，不能留空字符串或字面量 "null"。
 */
internal fun legacyPlayUrlItem(data: JSONObject): JSONObject {
    val url = sequenceOf("url", "playUrl")
        .map { data.optString(it).trim() }
        .firstOrNull { it.isNotEmpty() && it != "null" && it != "undefined" }
    val item = JSONObject()
    item.put("url", url ?: JSONObject.NULL)
    item.put("br", longField(data, "br", 0L))
    item.put("size", longField(data, "size", longField(data, "songSize", 0L)))
    val level = textField(data, "level")
    if (level.isNotEmpty()) item.put("level", level)
    val type = textField(data, "type")
    if (type.isNotEmpty()) item.put("type", type)
    val fill = data.optJSONObject("freeTrail") ?: data.optJSONObject("freeTrialInfo")
    if (fill != null) {
        val start = longField(fill, "start", -1L)
        val end = longField(fill, "end", -1L)
        if (start >= 0L && end > start) {
            item.put("freeTrialInfo", JSONObject().put("start", start).put("end", end))
        }
    }
    return item
}

/** 逐字歌词接口的 `lyrics[]` 拼成 LyricRepository 认的 yrc 文本。 */
internal fun buildYrcFromWordLyrics(data: JSONObject): String {
    val lines = data.optJSONArray("lyrics") ?: return ""
    val out = StringBuilder()
    for (i in 0 until lines.length()) {
        val line = lines.optJSONObject(i) ?: continue
        val words = line.optJSONArray("words") ?: continue
        if (words.length() == 0) continue
        val body = StringBuilder()
        for (j in 0 until words.length()) {
            val w = words.optJSONObject(j) ?: continue
            val text = w.optString("words").let {
                if (it == "null" || it == "undefined") "" else it
            }
            if (text.isEmpty()) continue
            val start = longField(w, "suspend", 0L)
            val dur = longField(w, "duration", 0L)
            body.append('(').append(start).append(',').append(dur).append(",0)").append(text)
        }
        if (body.isEmpty()) continue
        val start = longField(line, "start", 0L)
        val dur = longField(line, "duration", 0L)
        out.append('[').append(start).append(',').append(dur).append(']')
            .append(body).append('\n')
    }
    return out.toString()
}

private fun longField(o: JSONObject, key: String, default: Long): Long = when (val v = o.opt(key)) {
    is Number -> v.toLong()
    is String -> v.trim().toLongOrNull() ?: default
    else -> default
}

private fun textField(o: JSONObject, key: String): String =
    o.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" && it != "undefined" } ?: ""
