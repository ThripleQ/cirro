package com.thripleq.cirro.core.model

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RoamingModeTest {

    @Test
    fun catalog_hasThreeStrategiesAndFortyTwoSubModes() {
        assertThat(RoamingModes.strategies.map { it.mode })
            .containsExactly("DEFAULT", "FAMILIAR", "EXPLORE").inOrder()
        assertThat(RoamingModes.subModes).hasSize(42)
        assertThat(RoamingModes.subModes.all { it.mode == RoamingModes.MODE_SCENE }).isTrue()
        assertThat(RoamingModes.all).hasSize(45)
    }

    @Test
    fun subModes_matchOfficialEnumSet() {
        val expected = setOf(
            "EXERCISE", "FOCUS", "SLEEP_HELP", "COMMUTE", "TAKE_SHOWER",
            "COFFEE_SHOP", "RAINY", "GAMES", "DANCE",
            "NIGHT_EMO", "RELAX", "CHEERFUL", "LYRICAL", "CURE", "SWEET",
            "INSPIRATIONAL",
            "RHYTHM_BLUES", "RAP", "ELECTRONIC", "ROCK", "FOLK", "GUOFENG",
            "LIGHT", "JAZZ", "GUDIAN", "BLUE", "PUNK", "LATIN", "COUNTRY",
            "K_POP", "ACG", "MANYAO", "JINGDIAN", "ORIGINAL_MUSICIAL",
            "MUSICAL", "YINGSHI",
            "CHINESE", "ENGLISH", "YUEYU", "JAPANESE", "FRANCH", "GLOBAL",
        )
        assertThat(RoamingModes.subModes.map { it.subMode }.toSet()).isEqualTo(expected)
        // 服务端枚举拼写不能"修正"。
        assertThat(expected).contains("ORIGINAL_MUSICIAL")
        assertThat(expected).contains("FRANCH")
    }

    @Test
    fun idsAreUniqueAndFindRoundTrips() {
        val ids = RoamingModes.all.map { it.id }
        assertThat(ids.toSet()).hasSize(ids.size)
        RoamingModes.all.forEach { mode ->
            assertThat(RoamingModes.find(mode.id)).isEqualTo(mode)
        }
        assertThat(RoamingModes.find(null)).isNull()
        assertThat(RoamingModes.find("UNKNOWN")).isNull()
    }

    @Test
    fun strategyAndSceneRequestFields() {
        val default = RoamingModes.DEFAULT
        assertThat(default.mode).isEqualTo("DEFAULT")
        assertThat(default.subMode).isNull()

        val focus = RoamingModes.sceneModes.first { it.subMode == "FOCUS" }
        assertThat(focus.id).isEqualTo("SCENE_RCMD:FOCUS")
        assertThat(focus.label).isEqualTo("专注")
        assertThat(focus.mode).isEqualTo("SCENE_RCMD")
        assertThat(focus.group).isEqualTo(RoamingGroup.SCENE)

        assertThat(RoamingModes.subModeGroups.map { it.first })
            .containsExactly(RoamingGroup.SCENE, RoamingGroup.MOOD, RoamingGroup.GENRE, RoamingGroup.LANGUAGE)
            .inOrder()
        assertThat(RoamingModes.subModeGroups.map { it.second.size })
            .containsExactly(9, 7, 20, 6).inOrder()
    }
}
