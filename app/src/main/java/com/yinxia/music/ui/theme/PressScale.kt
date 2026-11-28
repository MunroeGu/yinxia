package com.yinxia.music.ui.theme

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/**
 * 按下时整体缩小的触感反馈：按下 → 缩到 [pressedScale]，松手/滑走 → 弹回 1f。
 *
 * 这是 iOS 那种"按钮被按进去一点"的反馈。为什么不用水波纹/颜色变化代替：
 * 播放页的运输键本身就带 M3 的水波纹，但水波纹是"扩散"的，快节奏连点时几乎看不见；
 * 缩放是整颗按钮一起动，余光也能看到，按下去更"实"。
 *
 * 实现要点：
 *  - 按下状态必须来自**按钮自己的** [interactionSource]：调用方要把它同时传给
 *    IconButton / FilledIconButton 的 `interactionSource` 参数，否则这里永远收不到
 *    PressInteraction，永远不会缩。水波纹也一起走这个 source，行为不变。
 *  - 缩放放在 [graphicsLayer] 里：只影响绘制，不改测量尺寸 —— 按钮的可点区域、
 *    布局位置、图标大小都和原来一模一样，不会因为按下而挤动旁边的控件。
 *  - 用 [Motion.snappy]：衰减率 ζω ≈ 19.8 s⁻¹，0.9↔1.0 这种小位移约 0.14s 就落定，
 *    跟手；换慢弹簧会变成"按下去软绵绵"。
 *  - 动画结束那一帧 Compose 会把值精确设为 targetValue（TargetBasedAnimation 在
 *    isFinished 时直接返回 target），所以松手后一定是 1f，不会停在 0.99。
 *
 * @param interactionSource 按钮使用的同一个 InteractionSource
 * @param pressedScale 按下时缩到的比例。0.90 对 56/72dp 的运输键约缩 5~7dp，看得见但不夸张
 */
@Composable
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.90f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = Motion.snappy(),
        label = "pressScale",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
