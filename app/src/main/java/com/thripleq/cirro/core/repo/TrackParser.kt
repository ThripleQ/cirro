package com.thripleq.cirro.core.repo

import com.thripleq.cirro.core.model.Track
import org.json.JSONArray
import org.json.JSONObject

/**
 * 网易云部分端点返回 `http://` 图片址（典型：v6 `playlist/detail` 的 `al.picUrl`，
 * 而 `coverImgUrl` 多是 https）。Android 默认禁明文 HTTP，Coil/Media3 会直接加载失败，
 * 表现就是「封面全灰」。CDN 同时支持 https，统一升级（已是 https 的不动）。
 * 另有老端点（dj/节目、部分 playlist）返回**协议相对** `//p3.music.126.net/...`——
 * 无 scheme 一样加载失败且更隐蔽，补全为 https。
 */
fun httpsUrl(url: String?): String? = url
    ?.takeIf { it.isNotBlank() }
    ?.let {
        when {
            it.startsWith("http://") -> "https://" + it.removePrefix("http://")
            it.startsWith("//") -> "https:$it"
            else -> it
        }
    }

/**
 * Parses a netease song object. **两套字段都要认**：
 *
 * | 用途 | 新格式（v6/web、`songs`/`tracks`） | 老格式（`/api/v1/radio/get`、部分 dj 端点） |
 * |---|---|---|
 * | 专辑 | `al`（`al.picUrl` / `al.name`） | `album` |
 * | 歌手 | `ar` | `artists` |
 * | 时长 | `dt` | `duration` |
 *
 * 只认新格式的代价是**整批歌静默丢封面**：私人漫游（`/api/v1/radio/get`）返回的就是
 * 老格式，`al` 不存在 → `artworkUrl = null`、`albumName = ""`、`durationMs = 0`。
 * 表现正是「点漫游这一类直接播放的卡片，播放时没有封面，副标题也少了专辑」
 * （2026-10-05 探针实测确认：radio 的歌曲顶层键是 `album`/`artists`/`duration`）。
 *
 * 歌手那一行本来就兼容了 `ar`/`artists`，另外两项当时漏了。
 */
fun parseTrack(o: JSONObject?): Track? {
    if (o == null) return null
    // OpenAPI 返回的歌曲/专辑 id 是密文串，经典接口是数字；按不透明字符串统一接收。
    val id = o.idString("id")
    if (id.isEmpty()) return null
    val al = o.optJSONObject("al") ?: o.optJSONObject("album")
    val alCover = al?.optString("picUrl")?.takeIf { it.isNotBlank() && it != "null" }
    val topCover = o.optString("coverImgUrl").takeIf { it.isNotBlank() && it != "null" }
    return Track(
        id = id,
        name = o.optString("name"),
        artist = o.optJSONArray("ar")?.optJSONObject(0)?.optString("name")
            ?: o.optJSONArray("artists")?.optJSONObject(0)?.optString("name") ?: "",
        artworkUrl = httpsUrl(alCover ?: topCover),
        // dt 有时给 0（老端点），那种情况下才看 duration。
        durationMs = o.optLong("dt", 0L).takeIf { it > 0L } ?: o.optLong("duration", 0L),
        albumName = al?.optString("name") ?: "",
        albumId = al?.idString("id") ?: "",
        // 老端点没有这个字段 → 0（不画徽标），与「免费」同形，可接受。
        // OpenAPI 歌曲对象用 songFee；部分列表（如 album/song/list/get/v3）不带
        // songFee 只有 vipFlag/vipPlayFlag，按 VIP/付费标记补出档位。
        fee = run {
            val explicit = when {
                o.has("fee") && !o.isNull("fee") -> o.optInt("fee", 0)
                o.has("songFee") && !o.isNull("songFee") -> o.optInt("songFee", 0)
                else -> null
            }
            when {
                explicit != null && explicit > 0 -> explicit
                o.optBoolean("vipPlayFlag", false) -> 1
                !o.has("vipPlayFlag") && o.optBoolean("vipFlag", false) -> 1
                o.optBoolean("payPlayFlag", false) -> 4
                else -> explicit ?: 0
            }
        },
        // OpenAPI 歌曲对象带 originalId（经典数字 id）；经典接口没有 → 空串。
        // 播放缓存键据此复用旧方案按数字 id 缓存的音频（见 Track / trackMediaItem）。
        originalId = o.idString("originalId"),
        // OpenAPI 桥接层从 payed.singlePayed/albumPayed 算出的已购标记；经典接口没有 → false。
        owned = o.optBoolean("owned", false),
    )
}

/** Parses a whole song array, skipping unparseable entries. */
fun parseTracks(arr: JSONArray?): List<Track> {
    if (arr == null) return emptyList()
    return buildList {
        for (i in 0 until arr.length()) {
            parseTrack(arr.optJSONObject(i))?.let { add(it) }
        }
    }
}
