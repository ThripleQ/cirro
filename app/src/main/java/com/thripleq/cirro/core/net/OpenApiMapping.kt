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
    // vipPlayFlag 比 vipFlag 更细：有 vipPlayFlag 时按播放权限，没有才看 vipFlag。
    val hasVipPlay = raw.has("vipPlayFlag") && !raw.isNull("vipPlayFlag")
    val vip = if (hasVipPlay) raw.optBoolean("vipPlayFlag", false)
    else raw.optBoolean("vipFlag", false)
    val pay = raw.optBoolean("payPlayFlag", false)
    return when {
        vip -> 1
        pay -> 4
        else -> 0
    }
}

/**
 * 当前账号是否已购这首歌：OpenAPI 官方 FAQ 口径 `payed.singlePayed == 1 || payed.albumPayed == 1`。
 * 只认歌曲对象里内嵌的 `payed`（已授权接口都会带）；已购列表接口个人应用未授权（300）。
 */
internal fun openApiOwned(raw: JSONObject): Boolean {
    val payed = raw.optJSONObject("payed") ?: return false
    fun flag(key: String): Boolean = when (val v = payed.opt(key)) {
        is Number -> v.toInt() != 0
        is Boolean -> v
        is String -> v.trim() == "1" || v.trim().equals("true", ignoreCase = true)
        else -> false
    }
    return flag("singlePayed") || flag("albumPayed")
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

private fun longField(o: JSONObject, key: String, default: Long): Long = when (val v = o.opt(key)) {
    is Number -> v.toLong()
    is String -> v.trim().toLongOrNull() ?: default
    else -> default
}

private fun textField(o: JSONObject, key: String): String =
    o.optString(key).trim().takeIf { it.isNotEmpty() && it != "null" && it != "undefined" } ?: ""

/**
 * OpenAPI 的 `songFee=0` 是否需要用经典接口再核一次。
 *
 * 实测 `孩子 (Live)`（originalId 536937393）：经典 `fee=1`（VIP），但 OpenAPI 的
 * `song/detail/get/v2` 与搜索都返回 `songFee=0`，且 `vipFlag/vipPlayFlag/payPlayFlag`
 * 全是 false、`visible=false`、`payed.singlePayed=1`。对这类不可见/已购曲目 OpenAPI
 * 会丢掉付费档位；只信任它会把 VIP/PAY 标整枚丢掉。其余字段（`visible=true` 且无
 * payed）的正常免费歌不做额外请求。
 */
internal fun openApiFeeNeedsClassicCheck(raw: JSONObject): Boolean {
    if (openApiSongFee(raw) != 0) return false
    if (raw.has("visible") && !raw.isNull("visible") && !raw.optBoolean("visible", true)) return true
    val payed = raw.optJSONObject("payed") ?: return false
    for (key in listOf("payed", "vipPackagePayed", "singlePayed", "albumPayed")) {
        when (val v = payed.opt(key)) {
            is Number -> if (v.toInt() != 0) return true
            is Boolean -> if (v) return true
            is String -> if (v.trim() == "1" || v.trim().equals("true", ignoreCase = true)) return true
            else -> Unit
        }
    }
    return false
}

/**
 * 解析经典 `/weapi/v3/song/detail` 响应里的歌曲 `fee`（数字 id → fee）。
 *
 * 经典响应的 song 对象通常自带 `fee`；部分端点还会把档位只放在 `privileges[].fee`，
 * 因此 song.fee 为 0 时再用同 id 的 privilege.fee 补一次（与常见客户端做法一致）。
 * 返回 null 表示请求失败/响应不可解析（不写缓存，下次可重试）；空 map 表示响应正常
 * 但列表里没有这些歌（调用方会记为已查过）。
 */
internal fun parseClassicSongFees(body: String?): Map<String, Int>? {
    if (body.isNullOrBlank()) return null
    return try {
        val root = JSONObject(body)
        if (root.has("code") && !root.isNull("code") && root.optInt("code", 200) != 200) {
            return null
        }
        val out = HashMap<String, Int>()
        fun idOf(o: JSONObject): String {
            val v = o.opt("id") ?: return ""
            return when (v) {
                is Number -> v.toLong().takeIf { it > 0L }?.toString().orEmpty()
                is String -> v.trim().let { t ->
                    if (t.isEmpty() || t == "null" || t == "undefined") "" else {
                        val n = t.toLongOrNull()
                        if (n != null && n <= 0L) "" else t
                    }
                }
                else -> ""
            }
        }
        fun feeOf(o: JSONObject): Int? = when (val v = o.opt("fee")) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
        root.optJSONArray("songs")?.let { songs ->
            for (i in 0 until songs.length()) {
                val s = songs.optJSONObject(i) ?: continue
                val id = idOf(s)
                val fee = feeOf(s) ?: continue
                if (id.isNotEmpty()) out[id] = fee
            }
        }
        root.optJSONArray("privileges")?.let { privileges ->
            for (i in 0 until privileges.length()) {
                val p = privileges.optJSONObject(i) ?: continue
                val id = idOf(p)
                val fee = feeOf(p) ?: continue
                if (id.isNotEmpty() && (out[id] ?: 0) == 0 && fee != 0) out[id] = fee
            }
        }
        out
    } catch (_: Exception) {
        null
    }
}
