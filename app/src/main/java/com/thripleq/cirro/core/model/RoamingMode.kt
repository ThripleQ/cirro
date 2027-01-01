package com.thripleq.cirro.core.model

/** 漫游模式分组；策略（默认/熟悉/探索）单独出卡，其余 42 个官方子模式按组平铺。 */
enum class RoamingGroup(val label: String) {
    STRATEGY("策略"),
    SCENE("场景"),
    MOOD("心情"),
    GENRE("曲风"),
    LANGUAGE("语种"),
}

/**
 * 网易云「私人漫游」的一个模式。
 *
 * [mode] 是 `/api/v1/radio/get` 的 `mode` 字符串枚举；[subMode] 只在
 * `SCENE_RCMD` 时有值，是 42 个官方场景/心情/曲风/语种枚举之一。
 * [id] 用于持久化：策略直接用 `mode`，子模式用 `SCENE_RCMD:<subMode>`，
 * 避免与策略 id 撞车。
 */
data class RoamingMode(
    val id: String,
    val label: String,
    val description: String?,
    val mode: String,
    val subMode: String?,
    val group: RoamingGroup,
) {
    val isStrategy: Boolean get() = group == RoamingGroup.STRATEGY
}

object RoamingModes {

    const val MODE_DEFAULT = "DEFAULT"
    const val MODE_FAMILIAR = "FAMILIAR"
    const val MODE_EXPLORE = "EXPLORE"
    const val MODE_SCENE = "SCENE_RCMD"

    val DEFAULT = RoamingMode(
        id = MODE_DEFAULT,
        label = "默认模式",
        description = "沿着目前喜好继续聆听",
        mode = MODE_DEFAULT,
        subMode = null,
        group = RoamingGroup.STRATEGY,
    )

    val FAMILIAR = RoamingMode(
        id = MODE_FAMILIAR,
        label = "熟悉模式",
        description = "喜欢过的歌曲与相似推荐",
        mode = MODE_FAMILIAR,
        subMode = null,
        group = RoamingGroup.STRATEGY,
    )

    val EXPLORE = RoamingMode(
        id = MODE_EXPLORE,
        label = "探索模式",
        description = "偏好曲风与潜力好歌",
        mode = MODE_EXPLORE,
        subMode = null,
        group = RoamingGroup.STRATEGY,
    )

    val strategies: List<RoamingMode> = listOf(DEFAULT, FAMILIAR, EXPLORE)

    private fun scene(group: RoamingGroup, vararg entries: Pair<String, String>): List<RoamingMode> =
        entries.map { (code, label) ->
            RoamingMode(
                id = "$MODE_SCENE:$code",
                label = label,
                description = null,
                mode = MODE_SCENE,
                subMode = code,
                group = group,
            )
        }

    val sceneModes: List<RoamingMode> = scene(
        RoamingGroup.SCENE,
        "EXERCISE" to "运动",
        "FOCUS" to "专注",
        "SLEEP_HELP" to "助眠",
        "COMMUTE" to "出行",
        "TAKE_SHOWER" to "洗澡",
        "COFFEE_SHOP" to "咖啡馆",
        "RAINY" to "雨天",
        "GAMES" to "游戏",
        "DANCE" to "舞蹈",
    )

    val moodModes: List<RoamingMode> = scene(
        RoamingGroup.MOOD,
        "NIGHT_EMO" to "伤感",
        "RELAX" to "放松",
        "CHEERFUL" to "欢快",
        "LYRICAL" to "抒情",
        "CURE" to "治愈",
        "SWEET" to "情歌",
        "INSPIRATIONAL" to "励志",
    )

    val genreModes: List<RoamingMode> = scene(
        RoamingGroup.GENRE,
        "RHYTHM_BLUES" to "R&B",
        "RAP" to "说唱",
        "ELECTRONIC" to "电音",
        "ROCK" to "摇滚",
        "FOLK" to "民谣",
        "GUOFENG" to "国风",
        "LIGHT" to "轻音乐",
        "JAZZ" to "爵士",
        "GUDIAN" to "古典",
        "BLUE" to "蓝调",
        "PUNK" to "放克",
        "LATIN" to "拉丁",
        "COUNTRY" to "乡村",
        "K_POP" to "K-Pop",
        "ACG" to "二次元",
        "MANYAO" to "慢摇 DJ",
        "JINGDIAN" to "经典",
        // 服务端枚举原文就是 ORIGINAL_MUSICIAL（拼写错误也要照发，不能"修正"）。
        "ORIGINAL_MUSICIAL" to "宝藏原创",
        "MUSICAL" to "音乐剧",
        "YINGSHI" to "影视",
    )

    val languageModes: List<RoamingMode> = scene(
        RoamingGroup.LANGUAGE,
        "CHINESE" to "华语",
        "ENGLISH" to "欧美",
        "YUEYU" to "粤语",
        "JAPANESE" to "日语",
        // 服务端枚举原文就是 FRANCH（不是 FRENCH）。
        "FRANCH" to "法语",
        "GLOBAL" to "全球",
    )

    /** 42 个 `SCENE_RCMD` 子模式，按官方分组顺序。 */
    val subModes: List<RoamingMode> = sceneModes + moodModes + genreModes + languageModes

    val subModeGroups: List<Pair<RoamingGroup, List<RoamingMode>>> = listOf(
        RoamingGroup.SCENE to sceneModes,
        RoamingGroup.MOOD to moodModes,
        RoamingGroup.GENRE to genreModes,
        RoamingGroup.LANGUAGE to languageModes,
    )

    val all: List<RoamingMode> = strategies + subModes

    private val byId: Map<String, RoamingMode> = all.associateBy { it.id }

    fun find(id: String?): RoamingMode? = id?.let { byId[it] }
}
