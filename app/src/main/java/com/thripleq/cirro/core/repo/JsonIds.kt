package com.thripleq.cirro.core.repo

import org.json.JSONArray
import org.json.JSONObject

/**
 * 解析网易云返回的 id：经典接口是数字，开放平台 OpenAPI 是 32 位大写十六进制密文串。
 * 解析器一律按不透明字符串处理 id，不能再用 optLong —— 否则 OpenAPI 模式下整批数据
 * 会被静默丢弃（表现为封面/歌曲/歌单全空）。
 */
private fun normalizeId(value: Any?): String = when (value) {
    is Number -> value.toLong().takeIf { it > 0L }?.toString().orEmpty()
    is String -> value.trim().let { s ->
        if (s.isEmpty() || s == "null" || s == "undefined") ""
        else {
            val n = s.toLongOrNull()
            if (n != null && n <= 0L) "" else s
        }
    }
    else -> ""
}

/** 取第一个非空的 id 字段（数字/字符串均可，0/负数/空视为无效）。 */
internal fun JSONObject.idString(vararg keys: String): String {
    for (key in keys) {
        val id = normalizeId(opt(key))
        if (id.isNotEmpty()) return id
    }
    return ""
}

/** 数组元素本身是 id（字符串或数字）时使用。 */
internal fun JSONArray.idString(index: Int): String = normalizeId(opt(index))

/** 开放平台部分计数字段是字符串，统一宽松转 Long。 */
internal fun JSONObject.looseLong(key: String, default: Long = 0L): Long =
    when (val v = opt(key)) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: default
        else -> default
    }
