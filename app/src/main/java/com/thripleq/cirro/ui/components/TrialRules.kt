package com.thripleq.cirro.ui.components

/**
 * 「试听」标签是否显示：**只在当前用户确认没有整曲权益时显示**。
 *
 * - 已购单曲 / 已购数字专辑（列表自带标记或全局已购集合命中）→ 不显示；
 * - 有效 VIP 且不是数字专辑（`fee == 4` 需购买，会员不覆盖）→ 不显示；
 * - 其余确实在播试听片段的情况 → 显示。
 *
 * 纯函数、零 Android 依赖，便于单测（见 `TrialRulesTest`）。
 */
fun shouldShowTrialBadge(
    hasTrial: Boolean,
    fee: Int,
    ownedInTrack: Boolean,
    songId: String?,
    albumId: String?,
    ownedSongs: Set<String>,
    ownedAlbums: Set<String>,
    hasVip: Boolean,
): Boolean {
    if (!hasTrial) return false
    val owned = ownedInTrack ||
        (!songId.isNullOrEmpty() && songId in ownedSongs) ||
        (!albumId.isNullOrEmpty() && albumId in ownedAlbums)
    if (owned) return false
    if (hasVip && fee != 4) return false
    return true
}
