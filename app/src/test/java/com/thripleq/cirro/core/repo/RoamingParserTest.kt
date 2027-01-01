package com.thripleq.cirro.core.repo

import com.google.common.truth.Truth.assertThat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

class RoamingParserTest {

    private fun oldSong(
        id: Long = 123456L,
        name: String = "漫游歌曲",
        artist: String = "歌手",
        album: String = "专辑",
        duration: Long = 210_000L,
        fee: Int = 1,
    ) = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("duration", duration)
        put("fee", fee)
        put(
            "album",
            JSONObject()
                .put("id", 99L)
                .put("name", album)
                .put("picUrl", "http://p1.music.126.net/cover.jpg"),
        )
        put("artists", JSONArray().put(JSONObject().put("name", artist)))
    }

    @Test
    fun parsesOldFormatRadioSongs() {
        val root = JSONObject().put("code", 200)
            .put("data", JSONArray().put(oldSong()))
        val track = parseRoamingSongs(root).single()
        assertThat(track.id).isEqualTo("123456")
        assertThat(track.name).isEqualTo("漫游歌曲")
        assertThat(track.artist).isEqualTo("歌手")
        assertThat(track.albumName).isEqualTo("专辑")
        assertThat(track.albumId).isEqualTo("99")
        assertThat(track.durationMs).isEqualTo(210_000L)
        assertThat(track.artworkUrl).isEqualTo("https://p1.music.126.net/cover.jpg")
        assertThat(track.fee).isEqualTo(1)
    }

    @Test
    fun skipsInvalidBlankAndDuplicateEntries() {
        val data = JSONArray()
            .put(oldSong(id = 1L, name = "A"))
            .put(oldSong(id = 0L, name = "占位"))
            .put(oldSong(id = 2L, name = "  "))
            .put(oldSong(id = 1L, name = "A 重复"))
            .put(oldSong(id = 3L, name = "B"))
        val tracks = parseRoamingSongs(JSONObject().put("code", 200).put("data", data))
        assertThat(tracks.map { it.id }).containsExactly("1", "3").inOrder()
        assertThat(tracks.first().name).isEqualTo("A")
    }

    @Test
    fun nonSuccessCodeOrMissingDataReturnsEmpty() {
        assertThat(parseRoamingSongs(JSONObject().put("code", 301).put("data", JSONArray().put(oldSong()))))
            .isEmpty()
        assertThat(parseRoamingSongs(JSONObject().put("code", 200))).isEmpty()
        assertThat(parseRoamingSongs(JSONObject().put("code", 200).put("data", JSONObject())))
            .isEmpty()
    }
}
