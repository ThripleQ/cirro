package com.thripleq.cirro.core.update

import org.json.JSONArray
import org.json.JSONObject

/**
 * 更新频道：稳定版只认正式发布；测试版把 GitHub 的 prerelease 一起算进来。
 *
 * 频道只影响「查哪一个 Release」，不影响下载与校验 —— 两条路的包名、签名规则完全一样。
 */
internal enum class UpdateChannel { STABLE, BETA }

/** 一次 GitHub Release 里与自更新有关的字段（其余响应一律不关心）。 */
internal data class UpdateRelease(
    /** 原始 tag，形如 `v0.3.4` / `v0.4.7-beta.1`；展示时带 `v`。 */
    val tag: String,
    /** 去掉前缀的版本号，与 `BuildConfig.VERSION_NAME` 同一口径。 */
    val versionName: String,
    /** Release 正文（本项目就是中文提交信息），当更新日志用。 */
    val notes: String,
    val apkName: String,
    val apkUrl: String,
    /** 资产字节数，下载完整性和进度总量都用它；拿不到时是 0。 */
    val sizeBytes: Long,
    /** GitHub 的 `prerelease` 标记；稳定版频道返回的永远是 false。 */
    val prerelease: Boolean = false,
)

/**
 * 解析单个 release 对象（`GET /releases/latest` 的响应），始终拒绝预发布。
 *
 * 稳定版频道走这个入口：`/releases/latest` 本身已经排除 draft 与 prerelease，
 * 这里再判一次是防「以后改成列表接口」时静默地把 beta 包发给所有人。
 */
internal fun parseRelease(json: String): UpdateRelease? {
    val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
    return releaseOf(root, allowPrerelease = false)
}

/**
 * 解析 `GET /repos/{owner}/{repo}/releases` 的数组响应，按频道筛选后返回**版本最高**的一个。
 *
 * 为什么不是「取列表第一条」：`/releases` 按创建时间倒序，正文更新（编辑旧 Release）
 * 或手动补发的包会打乱顺序；按版本号比较才是「最新」的正确口径。
 *
 * - [UpdateChannel.BETA]：prerelease 一起参与比较，`0.4.7-beta.2` 会排在 `0.4.6` 前面；
 * - [UpdateChannel.STABLE]：只留正式发布，即使列表里最新的几条都是 beta，也能退到
 *   上一个稳定版。
 */
internal fun parseBestRelease(json: String, channel: UpdateChannel): UpdateRelease? {
    val array = runCatching { JSONArray(json) }.getOrNull() ?: return null
    var best: UpdateRelease? = null
    for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val release = releaseOf(obj, allowPrerelease = channel == UpdateChannel.BETA) ?: continue
        val current = best
        if (current == null || compareVersions(release.versionName, current.versionName) > 0) {
            best = release
        }
    }
    return best
}

private fun releaseOf(root: JSONObject, allowPrerelease: Boolean): UpdateRelease? {
    if (root.optBoolean("draft")) return null
    val prerelease = root.optBoolean("prerelease")
    if (prerelease && !allowPrerelease) return null
    val tag = root.optString("tag_name").takeIf { it.isNotBlank() } ?: return null
    val assets = root.optJSONArray("assets") ?: return null
    for (i in 0 until assets.length()) {
        val asset = assets.optJSONObject(i) ?: continue
        val name = asset.optString("name")
        if (!name.endsWith(".apk", ignoreCase = true)) continue
        val url = asset.optString("browser_download_url").takeIf { it.isNotBlank() } ?: continue
        return UpdateRelease(
            tag = tag,
            versionName = normalizeVersion(tag),
            notes = root.optString("body").trim(),
            apkName = name,
            apkUrl = url,
            sizeBytes = asset.optLong("size").coerceAtLeast(0L),
            prerelease = prerelease,
        )
    }
    return null
}
