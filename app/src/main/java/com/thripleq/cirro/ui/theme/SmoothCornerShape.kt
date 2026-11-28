package com.thripleq.cirro.ui.theme

import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** 全站连续圆角的默认平滑度：0 = 正圆弧，1 = 曲率过渡最长（最接近 iOS 的方圆形）。 */
const val DefaultCornerSmoothing = 0.8f

/**
 * 连续圆角（continuous corner）—— iOS 图标 / 卡片那种「没有折痕」的圆角。
 *
 * 继承 [CornerBasedShape] 而不是自己实现 `Shape`：Material3 的 `Shapes` 五个槽位收的是
 * `CornerBasedShape`，这样 [CirroShapes] 才能直接用它。
 *
 * ## 与 [androidx.compose.foundation.shape.RoundedCornerShape] 的差别
 *
 * `RoundedCornerShape` 的角是一段**正圆弧**：直边处曲率为 0，一进圆弧曲率就突变成 1/r，
 * 切点两侧曲率不连续 —— 放大看就是一道"硬棱"。
 *
 * 本类把每个角画成**超椭圆** `|x|^n + |y|^n = R^n`（n = 2 + 2·smoothing）：
 * 曲率从 0 平滑升到峰值、再平滑落回 0，与直边二阶连续；同时切点比圆弧更靠外
 * （沿边 `1 + 0.3·smoothing` 倍半径），所以看起来更柔和、更饱满。
 *
 * `smoothing = 0` 时 n = 2、切点不延伸 ⇒ **逐像素等价于正圆弧**，可当作无损退回开关。
 *
 * ## 参数
 *
 * | 参数 | 含义 |
 * |------|------|
 * | topStart / topEnd / bottomEnd / bottomStart | 四角半径，语义与 `RoundedCornerShape` 完全一致（RTL 自动镜像） |
 * | smoothing | 0..1，越大曲率过渡越长、角越饱满；全站默认 [DefaultCornerSmoothing] |
 *
 * 四角同半径时可直接用 `SmoothCornerShape(22.dp)`；只圆上两角时用
 * `SmoothCornerShape(topStart = CornerSize(28.dp), topEnd = CornerSize(28.dp))`。
 *
 * 半径超限（同一条边上两个角会相遇）时按边长等比收敛，与平台 `RoundedCornerShape`
 * 的钳制思路一致，不会画出越界或自交的路径。
 *
 * ## 代价
 *
 * 轮廓是 [Outline.Generic]（手写 [Path]），不是 `Outline.Rounded`：用 `Modifier.clip()`
 * 裁剪时走路径裁剪，没有圆角裁剪那种解析抗锯齿。这是 Android 上所有自定义形状的共同
 * 限制；`background` / `border` / Material3 `Surface` 的底色与描边都是直接绘制路径，
 * 抗锯齿正常。
 */
class SmoothCornerShape(
    topStart: CornerSize = CornerSize(0.dp),
    topEnd: CornerSize = CornerSize(0.dp),
    bottomEnd: CornerSize = CornerSize(0.dp),
    bottomStart: CornerSize = CornerSize(0.dp),
    val smoothing: Float = DefaultCornerSmoothing,
) : CornerBasedShape(topStart, topEnd, bottomEnd, bottomStart) {

    constructor(radius: Dp, smoothing: Float = DefaultCornerSmoothing) : this(
        CornerSize(radius),
        CornerSize(radius),
        CornerSize(radius),
        CornerSize(radius),
        smoothing,
    )

    override fun copy(
        topStart: CornerSize,
        topEnd: CornerSize,
        bottomEnd: CornerSize,
        bottomStart: CornerSize,
    ): CornerBasedShape = SmoothCornerShape(topStart, topEnd, bottomEnd, bottomStart, smoothing)

    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        if (size.width <= 0f || size.height <= 0f) {
            return Outline.Rectangle(Rect(0f, 0f, size.width, size.height))
        }

        val s = smoothing.coerceIn(0f, 1f)
        val start = topStart.toPx(size, density)
        val end = topEnd.toPx(size, density)
        val endBottom = bottomEnd.toPx(size, density)
        val startBottom = bottomStart.toPx(size, density)

        // topStart/topEnd 是「书写方向」的角：RTL 时左右互换，与 RoundedCornerShape 一致。
        val rtl = layoutDirection == LayoutDirection.Rtl
        var tl = if (rtl) end else start
        var tr = if (rtl) start else end
        var br = if (rtl) startBottom else endBottom
        var bl = if (rtl) endBottom else startBottom

        if (tl <= 0f && tr <= 0f && br <= 0f && bl <= 0f) {
            return Outline.Rectangle(Rect(0f, 0f, size.width, size.height))
        }

        // 曲率要提前开始爬升，切点沿边外扩；再按半边长封顶（避免两角交叉）。
        val grow = 1f + TANGENT_GROWTH * s
        val cap = size.minDimension * 0.5f
        tl = (tl * grow).coerceIn(0f, cap)
        tr = (tr * grow).coerceIn(0f, cap)
        br = (br * grow).coerceIn(0f, cap)
        bl = (bl * grow).coerceIn(0f, cap)

        // 同一条边上两个角不能互相越过：按边长等比收敛（只缩不放，一遍即收敛）。
        val fTop = fitFactor(tl, tr, size.width)
        val fBottom = fitFactor(bl, br, size.width)
        val fStart = fitFactor(tl, bl, size.height)
        val fEnd = fitFactor(tr, br, size.height)
        tl *= min(fTop, fStart)
        tr *= min(fTop, fEnd)
        bl *= min(fBottom, fStart)
        br *= min(fBottom, fEnd)

        val w = size.width
        val h = size.height
        val exponent = 2.0 + 2.0 * s
        val path = Path()
        path.moveTo(tl, 0f)
        path.lineTo(w - tr, 0f)
        // 每个角都是「进边切点 → 超椭圆 → 出边切点」，圆心在角内侧、半径 = 切点距角点。
        // 参数方向的 u/v 是圆心指向起点/终点切点的单位向量，整体按顺时针走。
        path.superellipseCorner(w - tr, tr, tr, 0f, -1f, 1f, 0f, exponent)
        path.lineTo(w, h - br)
        path.superellipseCorner(w - br, h - br, br, 1f, 0f, 0f, 1f, exponent)
        path.lineTo(bl, h)
        path.superellipseCorner(bl, h - bl, bl, 0f, 1f, -1f, 0f, exponent)
        path.lineTo(0f, tl)
        path.superellipseCorner(tl, tl, tl, -1f, 0f, 0f, -1f, exponent)
        path.close()
        return Outline.Generic(path)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SmoothCornerShape) return false
        return topStart == other.topStart &&
            topEnd == other.topEnd &&
            bottomEnd == other.bottomEnd &&
            bottomStart == other.bottomStart &&
            smoothing == other.smoothing
    }

    override fun hashCode(): Int {
        var result = topStart.hashCode()
        result = 31 * result + topEnd.hashCode()
        result = 31 * result + bottomEnd.hashCode()
        result = 31 * result + bottomStart.hashCode()
        result = 31 * result + smoothing.hashCode()
        return result
    }

    private companion object {
        /** 切点外扩比例：smoothing=1 时沿边多铺 30% 半径。 */
        const val TANGENT_GROWTH = 0.3f
    }
}

private const val CORNER_STEPS = 24

/**
 * 从切点 t=0 画到 t=π/2 的超椭圆角。
 *
 * 圆角心在 ([centerX], [centerY])（即角点朝内让出 [extent] 的那个点），
 * [ux]/[uy] 与 [vx]/[vy] 是圆心指向起点/终点切点的单位方向：
 * 参数方程 `P(t) = C' + u·R·cos^(2/n)(t) + v·R·sin^(2/n)(t)`。
 * n = 2 时正好是以 C' 为圆心的四分之一圆；n 越大曲线越往角点方向鼓（越"贴角"）。
 */
private fun Path.superellipseCorner(
    centerX: Float,
    centerY: Float,
    extent: Float,
    ux: Float,
    uy: Float,
    vx: Float,
    vy: Float,
    exponent: Double,
) {
    if (extent <= 0f) {
        lineTo(centerX, centerY)
        return
    }
    for (step in 1..CORNER_STEPS) {
        val t = (PI / 2.0) * step / CORNER_STEPS
        val a = cos(t).pow(2.0 / exponent).toFloat()
        val b = sin(t).pow(2.0 / exponent).toFloat()
        lineTo(
            centerX + ux * extent * a + vx * extent * b,
            centerY + uy * extent * a + vy * extent * b,
        )
    }
}

/** 相邻两角在同一条边上的总长超过边长时，返回等比收敛系数（否则 1）。 */
private fun fitFactor(a: Float, b: Float, length: Float): Float {
    val sum = a + b
    return if (sum > length && sum > 0f) (length / sum).coerceIn(0f, 1f) else 1f
}
