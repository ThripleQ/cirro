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
        // vipFlag 本身就表示“需要 VIP 才能播放/下载”，不因 vipPlayFlag=false 掉档。
        assertThat(openApiSongFee(JSONObject("""{"vipFlag":true,"vipPlayFlag":false}"""))).isEqualTo(1)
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
