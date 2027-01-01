package com.thripleq.cirro.core.net

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test

/** OpenAPI 响应到播放/徽标口径的纯映射测试。 */
class OpenApiMappingTest {

    @Test
    fun songFee_prefersExplicitValue() {
        assertThat(openApiSongFee(JSONObject("""{"songFee":8,"vipFlag":false}"""))).isEqualTo(8)
        assertThat(openApiSongFee(JSONObject("""{"songFee":1,"vipFlag":true}"""))).isEqualTo(1)
        assertThat(openApiSongFee(JSONObject("""{"songFee":4,"payPlayFlag":false}"""))).isEqualTo(4)
        assertThat(openApiSongFee(JSONObject("""{"fee":0,"vipFlag":true,"vipPlayFlag":false}"""))).isEqualTo(0)
    }

    @Test
    fun songFee_fallsBackToVipAndPayFlagsWhenFeeAbsent() {
        // album/song/list/get/v3 的响应没有 songFee，但有 vipFlag/vipPlayFlag。
        assertThat(openApiSongFee(JSONObject("""{"vipFlag":true,"vipPlayFlag":true}"""))).isEqualTo(1)
        assertThat(openApiSongFee(JSONObject("""{"vipFlag":true}"""))).isEqualTo(1)
        // 有更细的 vipPlayFlag 时以播放权限为准。
        assertThat(openApiSongFee(JSONObject("""{"vipFlag":true,"vipPlayFlag":false}"""))).isEqualTo(0)
        assertThat(openApiSongFee(JSONObject("""{"payPlayFlag":true}"""))).isEqualTo(4)
        assertThat(openApiSongFee(JSONObject("""{"songFee":0,"vipFlag":true,"vipPlayFlag":true}"""))).isEqualTo(1)
    }

    @Test
    fun owned_readsSingleOrAlbumPayed() {
        assertThat(openApiOwned(JSONObject("""{"payed":{"payed":3,"singlePayed":1,"albumPayed":0}}"""))).isTrue()
        assertThat(openApiOwned(JSONObject("""{"payed":{"payed":5,"singlePayed":0,"albumPayed":1}}"""))).isTrue()
        assertThat(openApiOwned(JSONObject("""{"payed":{"payed":0,"singlePayed":0,"albumPayed":0}}"""))).isFalse()
        assertThat(openApiOwned(JSONObject("""{"payed":null}"""))).isFalse()
        assertThat(openApiOwned(JSONObject("""{}"""))).isFalse()
    }

    @Test
    fun feeNeedsClassicCheck_flagsInvisibleOrPayedZeroFeeSongs() {
        // 华晨宇《孩子 (Live)》实测：OpenAPI 丢档位（songFee=0/visible=false/payed），经典被回 fee=1。
        val childLive = JSONObject(
            """
            {
              "songFee":0,"vipFlag":false,"vipPlayFlag":false,"payPlayFlag":false,
              "playFlag":false,"downloadFlag":false,"freeTrailFlag":false,"visible":false,
              "payed":{"payed":3,"vipPackagePayed":1,"singlePayed":1,"albumPayed":0}
            }
            """.trimIndent(),
        )
        assertThat(openApiFeeNeedsClassicCheck(childLive)).isTrue()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":0,"visible":false}"""))).isTrue()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":0,"payed":{"singlePayed":1}}"""))).isTrue()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":0,"payed":{"albumPayed":true}}"""))).isTrue()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"fee":0,"vipFlag":true,"vipPlayFlag":false,"visible":false}"""))).isTrue()
        // 明确非 0 档位或正常免费歌无需额外查经典接口。
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":1,"visible":false}"""))).isFalse()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":4,"payed":{"singlePayed":1}}"""))).isFalse()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":8,"visible":false}"""))).isFalse()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":0,"visible":true}"""))).isFalse()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":0,"payed":{"singlePayed":0,"albumPayed":0}}"""))).isFalse()
        assertThat(openApiFeeNeedsClassicCheck(JSONObject("""{"songFee":0}"""))).isFalse()
    }

    @Test
    fun parseClassicSongFees_readsSongsAndFallsBackToPrivileges() {
        val parsed = parseClassicSongFees(
            """
            {
              "code":200,
              "songs":[{"id":536937393,"fee":1},{"id":100,"fee":0},{"id":200,"fee":4}],
              "privileges":[{"id":100,"fee":8},{"id":200,"fee":1},{"id":300,"fee":1}]
            }
            """.trimIndent(),
        )!!
        assertThat(parsed["536937393"]).isEqualTo(1)
        // song.fee=0 时用 privilege.fee 补；已非 0 的 song.fee 不被覆盖。
        assertThat(parsed["100"]).isEqualTo(8)
        assertThat(parsed["200"]).isEqualTo(4)
        assertThat(parsed["300"]).isEqualTo(1)

        val onlySongs = parseClassicSongFees("""{"code":200,"songs":[{"id":536937393,"fee":1}]}""")!!
        assertThat(onlySongs).containsExactly("536937393", 1)
        // 支持字符串 id / 字符串 fee；空响应是成功但无歌曲。
        assertThat(parseClassicSongFees("""{"code":200,"songs":[{"id":"42","fee":"1"}]}"""))
            .containsExactly("42", 1)
        assertThat(parseClassicSongFees("""{"code":200,"songs":[],"privileges":[]}""")).isEmpty()
        // 请求失败/非 200/坏 JSON 返回 null，让调用方之后重试。
        assertThat(parseClassicSongFees("""{"code":301,"message":"需要登录"}""")).isNull()
        assertThat(parseClassicSongFees("not json")).isNull()
        assertThat(parseClassicSongFees("")).isNull()
    }

    @Test
    fun vipType_onlyCountsActiveBlackVipAndSvip() {
        val now = 1_800_000_000_000L
        assertThat(openApiVipType(JSONObject("""{"vipDetail":[{"type":6,"expireTime":${now + 1}}]}"""), now)).isEqualTo(11L)
        assertThat(openApiVipType(JSONObject("""{"vipDetail":[{"type":15,"expireTime":${now + 1}}]}"""), now)).isEqualTo(11L)
        assertThat(openApiVipType(JSONObject("""{"vipDetail":[{"type":1,"expireTime":${now + 1}}]}"""), now)).isEqualTo(0L)
        assertThat(openApiVipType(JSONObject("""{"vipDetail":[{"type":13,"expireTime":${now + 1}}]}"""), now)).isEqualTo(0L)
        assertThat(openApiVipType(JSONObject("""{"vipDetail":[{"type":6,"expireTime":${now - 1}}]}"""), now)).isEqualTo(0L)
        assertThat(
            openApiVipType(
                JSONObject("""{"vipDetail":[],"fullVipDetail":[{"type":6,"expireTime":${now + 1}}]}"""),
                now,
            ),
        ).isEqualTo(11L)
    }

    @Test
    fun legacyPlayUrlItem_supportsPlayUrlEndpointAndDetailFallback() {
        val play = legacyPlayUrlItem(
            JSONObject(
                """
                {
                  "url":"http://m7.music.126.net/a.mp3",
                  "br":320000,
                  "size":123456,
                  "level":"exhigh",
                  "type":"mp3",
                  "freeTrail":{"start":0,"end":30}
                }
                """.trimIndent(),
            ),
        )
        assertThat(play.optString("url")).isEqualTo("http://m7.music.126.net/a.mp3")
        assertThat(play.optLong("size")).isEqualTo(123456L)
        assertThat(play.optLong("br")).isEqualTo(320000L)
        assertThat(play.optString("level")).isEqualTo("exhigh")
        assertThat(play.optJSONObject("freeTrialInfo")?.optLong("start")).isEqualTo(0L)
        assertThat(play.optJSONObject("freeTrialInfo")?.optLong("end")).isEqualTo(30L)

        val detail = legacyPlayUrlItem(
            JSONObject("""{"playUrl":"https://m7.music.126.net/b.flac","songSize":999,"br":999000}"""),
        )
        assertThat(detail.optString("url")).isEqualTo("https://m7.music.126.net/b.flac")
        assertThat(detail.optLong("size")).isEqualTo(999L)

        val none = legacyPlayUrlItem(JSONObject("""{"url":null,"br":0}"""))
        assertThat(none.opt("url")).isEqualTo(JSONObject.NULL)
        assertThat(none.optJSONObject("freeTrialInfo")).isNull()
    }
}
