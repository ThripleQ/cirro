package com.thripleq.cirro.core.repo

import com.google.common.truth.Truth.assertThat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

/**
 * 开放平台 OpenAPI 的 id 是 32 位大写十六进制密文串（不是数字）。
 * 解析器必须按不透明字符串保留，否则会整批丢弃或生成空壳。
 */
class EncryptedIdParsersTest {

    private val songId = "E0D0F90596B94E7F72DAE19D2D440EC4"
    private val albumId = "38CF06364EE9B64D921301F135D8DDEB"
    private val artistId = "F303DF5534E993DF55770B50A718BA74"
    private val playlistId = "A1EECD810B0C28EBD2C04445DD254AEE"

    @Test
    fun parseTrack_keepsOpenApiSongAlbumAndArtistIds() {
        val t = parseTrack(
            JSONObject(
                """
                {
                  "id": "$songId",
                  "name": "紫荆花盛开",
                  "duration": 210667,
                  "artists": [
                    {"id": "$artistId", "name": "李荣浩", "coverImgUrl": "http://p1.music.126.net/a.jpg"}
                  ],
                  "album": {"id": "$albumId", "name": "紫荆花盛开"},
                  "coverImgUrl": "http://p1.music.126.net/b.jpg",
                  "songFee": 8,
                  "originalId": 1974443814,
                  "owned": true
                }
                """.trimIndent(),
            ),
        )!!
        assertThat(t.id).isEqualTo(songId)
        // originalId 用于复用旧方案按数字 id 建立的音频缓存键。
        assertThat(t.originalId).isEqualTo("1974443814")
        // OpenAPI payed.singlePayed/albumPayed 推出来的逐曲已购标记。
        assertThat(t.owned).isTrue()
        assertThat(t.albumId).isEqualTo(albumId)
        assertThat(t.artist).isEqualTo("李荣浩")
        assertThat(t.albumName).isEqualTo("紫荆花盛开")
        assertThat(t.durationMs).isEqualTo(210_667L)
        assertThat(t.artworkUrl).isEqualTo("https://p1.music.126.net/b.jpg")
        assertThat(t.fee).isEqualTo(8)
    }

    @Test
    fun parseTrack_derivesFeeFromOpenApiFlagsWhenSongFeeMissing() {
        val vip = parseTrack(
            JSONObject(
                """{"id":"$songId","name":"vip","vipFlag":true,"vipPlayFlag":true,"playFlag":true}""",
            ),
        )!!
        assertThat(vip.fee).isEqualTo(1)
        val pay = parseTrack(
            JSONObject(
                """{"id":"$songId","name":"pay","vipFlag":false,"vipPlayFlag":false,"payPlayFlag":true}""",
            ),
        )!!
        assertThat(pay.fee).isEqualTo(4)
        val free = parseTrack(
            JSONObject(
                """{"id":"$songId","name":"free","vipFlag":true,"vipPlayFlag":false,"songFee":8}""",
            ),
        )!!
        assertThat(free.fee).isEqualTo(8)
    }

    @Test
    fun parsePlaylistObject_keepsOpaqueIdsAndFingerprintsThem() {
        val playlist = JSONObject(
            """
            {
              "id": "$playlistId",
              "name": "古典",
              "coverImgUrl": "http://p1.music.126.net/c.jpg",
              "creatorNickName": "云音乐",
              "playCount": "12345",
              "subscribedCount": "67",
              "trackCount": "2",
              "describe": "描述",
              "subed": true,
              "trackIds": [{"id": "$songId"}, {"id": "1CE4E2A5D6869390649E6FF192436A5F"}],
              "tracks": []
            }
            """.trimIndent(),
        )
        val c = parsePlaylistObject(playlist)
        assertThat(c.id).isEqualTo(playlistId)
        assertThat(c.creator).isEqualTo("云音乐")
        assertThat(c.playCount).isEqualTo(12_345L)
        assertThat(c.subscribedCount).isEqualTo(67L)
        assertThat(c.trackCount).isEqualTo(2L)
        assertThat(c.description).isEqualTo("描述")
        assertThat(c.subscribed).isTrue()
        assertThat(c.fingerprint).isNotEmpty()
        assertThat(c.fingerprint).isEqualTo(playlistFingerprint(playlist))
    }

    @Test
    fun parseAlbumObject_keepsOpaqueIds() {
        val root = JSONObject(
            """
            {
              "songs": [{
                "id": "$songId",
                "name": "歌",
                "al": {"id": "$albumId", "name": "专辑", "picUrl": "http://p1.music.126.net/d.jpg"},
                "ar": [{"id": "$artistId", "name": "歌手"}],
                "dt": 1000
              }]
            }
            """.trimIndent(),
        )
        val c = parseAlbumObject(root)
        assertThat(c.id).isEqualTo(albumId)
        assertThat(c.name).isEqualTo("专辑")
        assertThat(c.creator).isEqualTo("歌手")
        assertThat(c.tracks.single().id).isEqualTo(songId)
        assertThat(c.tracks.single().albumId).isEqualTo(albumId)
    }

    @Test
    fun ownedAndLikedParsers_keepEncryptedIds() {
        assertThat(
            parseOwnedSongIds(JSONObject("""{"code":200,"data":{"list":[{"songId":"$songId"}]}}""")),
        ).containsExactly(songId)
        assertThat(
            parseOwnedAlbumIds(JSONObject("""{"code":200,"paidAlbums":[{"albumId":"$albumId"}]}""")),
        ).containsExactly(albumId)
        assertThat(
            parseSubscribedAlbumIds(JSONObject("""{"code":200,"data":[{"id":"$albumId"}]}""")),
        ).containsExactly(albumId)
        assertThat(
            parseLikedIds(JSONObject("""{"code":200,"ids":["$songId", "1CE4E2A5D6869390649E6FF192436A5F"]}""")),
        ).containsExactly(songId, "1CE4E2A5D6869390649E6FF192436A5F").inOrder()
    }

    @Test
    fun homeParsers_keepOpaqueIds() {
        val card = parseCard(JSONObject("""{"id":"$playlistId","name":"x","coverImgUrl":"http://p1.music.126.net/e.jpg","trackCount":"5"}"""))!!
        assertThat(card.id).isEqualTo(playlistId)
        assertThat(card.trackCount).isEqualTo(5L)

        val blocks = JSONArray(
            """
            [{
              "resourceId": "$songId",
              "uiElement": {
                "mainTitle": {"title": "歌"},
                "image": {"imageUrl": "http://p1.music.126.net/f.jpg"}
              },
              "resourceExtInfo": {
                "artists": [{"id": "$artistId", "name": "歌手"}],
                "song": {"dt": 123000, "fee": 1, "al": {"id": "$albumId", "name": "专辑"}}
              }
            }]
            """.trimIndent(),
        )
        val resources = JSONObject().put("resources", blocks)
        val tracks = parseBlockSongs(blocks)
        assertThat(tracks.single().id).isEqualTo(songId)
        assertThat(tracks.single().albumId).isEqualTo(albumId)
        assertThat(tracks.single().durationMs).isEqualTo(123_000L)
        assertThat(firstResourceArtistId(JSONArray().put(resources))).isEqualTo(artistId)
    }
}
