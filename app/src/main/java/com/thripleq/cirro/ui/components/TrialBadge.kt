package com.thripleq.cirro.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.thripleq.cirro.ui.theme.CirroPay
import com.thripleq.cirro.ui.theme.CirroShape

/**
 * 「试听」标识：正在播的这首是**非会员只能听到的片段**（VIP 歌，官方只给 30 秒 ——
 * 判据与实测见 `core/playback/TrialClip`）。
 *
 * ## 为什么不是复用 [CirroPayBadge]
 *
 * 形制**完全照抄**它（描边小框 + 粗体 + [CirroShape.Badge] 圆角 + 同样的 8sp/1dp 内缩，
 * 尺寸口径那套逐像素推导见 [CirroPayBadge]），只有颜色不同 —— 因为两者是**不同类别**的标：
 *
 * | | 出现在 | 语义 | 颜色 |
 * |---|---|---|---|
 * | [CirroPayBadge] VIP | 曲目列表行、**播放条 / 播放页** | 静态属性（这首歌要会员 / 已有会员） | 红 / 蓝 |
 * | 本标 「试听」 | **播放条 / 播放页** | 正在发生的临时状态（你现在只能听 30 秒） | 蓝 |
 *
 * 播放器里两枚标**同时出现**（VIP 在左、试听在右），不是二选一：VIP 说的是「这首歌
 * 要会员」，试听说的是「你现在只拿到 30 秒」，丢掉任何一枚都少一半信息 —— 尤其
 * 试听片段本身不会告诉用户它为什么短。列表行不挂「试听」：那里没有「正在播」的
 * 语境，且试听是播放态而非曲目属性。
 *
 * 颜色用与已购 PAY / 有会员 VIP 同一档蓝（[CirroPay.OwnedLight] / [CirroPay.OwnedDark]），
 * 按所在底色明暗取档 —— 与需要开通/购买的红色徽标一眼区分。
 */
@Composable
fun CirroTrialBadge(modifier: Modifier = Modifier) {
    val color = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) {
        CirroPay.OwnedDark
    } else {
        CirroPay.OwnedLight
    }
    Text(
        text = "试听",
        color = color,
        fontSize = 8.sp,
        // 行盒 10sp（不是 8sp）：8sp 字体的自然行高约 9.3dp，行盒只给 8dp 时装不下、
        // 字形会被裁 —— 本标是**唯一的中文标**（CJK 墨迹约 0.88em 且上下都占），
        // 所以「被压扁」只出现在它身上；拉丁大写（VIP / PAY）墨迹才 5.7dp，看不出来。
        // 框高仍是 10dp：行盒 10 + 上下内缩 0 = 原先行盒 8 + 上下各 1。
        lineHeight = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.5.sp,
        maxLines = 1,
        modifier = modifier
            // 竖向**不许被压**（2026-10-24）：徽标行是播放卡片标题块里唯一「软」的东西 ——
            // 同行的歌手名用 `requiredHeight` 忽略来约束、标题行是固定高，只有这里能缩。
            // 卡片档竖向预算实测差约 8dp，差额会全部落在这 10dp 的小框上 —— 表现就是
            // 「试听」压成一条、VIP 只剩 1dp 描边（看着像不存在）。
            // `unbounded = true` 让它按自己的行盒量、超出部分照画：宁可探出一点到下方留白，
            // 也不许把字压扁。**不要**改成缩封面去腾地方 —— 封面尺寸只能由 sc 决定，否则
            // 展开/收起的出场会变成「放大浮现」（用户 2026-10-24 亲自指出）。
            .wrapContentHeight(unbounded = true)
            .border(1.dp, color, CirroShape.Badge)
            .padding(horizontal = 3.dp),
    )
}
