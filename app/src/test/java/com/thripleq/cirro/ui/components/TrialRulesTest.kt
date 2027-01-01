package com.thripleq.cirro.ui.components

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class TrialRulesTest {

    private fun show(
        hasTrial: Boolean = true,
        fee: Int = 1,
        ownedInTrack: Boolean = false,
        songId: String? = "666443",
        albumId: String? = "100",
        ownedSongs: Set<String> = emptySet(),
        ownedAlbums: Set<String> = emptySet(),
        hasVip: Boolean = false,
    ) = shouldShowTrialBadge(
        hasTrial = hasTrial,
        fee = fee,
        ownedInTrack = ownedInTrack,
        songId = songId,
        albumId = albumId,
        ownedSongs = ownedSongs,
        ownedAlbums = ownedAlbums,
        hasVip = hasVip,
    )

    @Test
    fun showsOnlyWhenTrialAndNoFullListenRight() {
        assertThat(show(hasTrial = false)).isFalse()
        assertThat(show(fee = 1, hasVip = false)).isTrue()
        assertThat(show(fee = 4, hasVip = false)).isTrue()
    }

    @Test
    fun hidesWhenActiveVipCoversSong() {
        assertThat(show(fee = 1, hasVip = true)).isFalse()
        assertThat(show(fee = 0, hasVip = true)).isFalse()
        assertThat(show(fee = 8, hasVip = true)).isFalse()
        // 数字专辑需购买，会员不覆盖。
        assertThat(show(fee = 4, hasVip = true)).isTrue()
    }

    @Test
    fun hidesWhenPurchasedAsSingleOrAlbum() {
        assertThat(show(ownedInTrack = true)).isFalse()
        assertThat(show(ownedSongs = setOf("666443"))).isFalse()
        assertThat(show(albumId = "100", ownedAlbums = setOf("100"))).isFalse()
        // 其他歌/专辑的已购不串到当前曲。
        assertThat(show(songId = "666443", albumId = "100", ownedSongs = setOf("1"), ownedAlbums = setOf("2")))
            .isTrue()
        // 空 id 不能误命中空集合。
        assertThat(show(songId = "", albumId = "")).isTrue()
    }
}
