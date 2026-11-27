package com.yinxia.music.ui.theme

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween

/**
 * 全局动效规范。
 *
 * 为什么要集中管理：动效散落在各处、各写各的 `tween(280)` / `tween(360)` 时，
 * 每个动画单独看都没问题，凑在一起节奏就不统一 —— 有的拖沓、有的又太生硬。
 * 收到这里之后，同类交互用同一组弹簧参数，整体节奏一致；想统一调快或调"弹"，只改这一个文件。
 *
 * 三条原则：
 *  1. **响应要快**：任何"我点了一下"的反馈（高亮、选中、按下）都用短弹簧，
 *     宁可略过冲，也不要拖尾 —— 拖尾会觉得"卡"。
 *  2. **位移/缩放用弹簧，透明度用缓动**：弹簧套在透明度上会过冲成闪烁，
 *     而缩放/位移过冲一下正是"Q弹"的来源。
 *  3. **持续运动绝不能弹**：唱片旋转、进度条这类"一直在走"的动画必须线性，
 *     一旦弹起来，看起来就像掉帧。
 */
object Motion {

    /**
     * 通用小交互：点选、高亮、颜色切换。
     * 阻尼 0.75 只有极轻微回弹，观感是"干脆利落"，不是果冻。
     */
    fun <T> snappy(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.75f,
        stiffness = 700f,
    )

    /**
     * 有存在感的"Q弹"：小元素出现/退出、唱臂落下、当前歌词行放大。
     * 阻尼 0.55 会明显过冲一次再落定。**只用在短距离、小尺寸上** ——
     * 大块内容这么弹，整页会像在晃。
     */
    fun <T> bouncy(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.55f,
        stiffness = 620f,
    )

    /**
     * 大面积内容替换（唱片 ↔ 歌词）：位移和缩放用它。
     * 阻尼比 snappy 更低一点但刚度明显更小，落定更慢、更柔和，不会"啪"地一下停住。
     */
    fun <T> gentle(): FiniteAnimationSpec<T> = spring(
        dampingRatio = 0.82f,
        stiffness = 340f,
    )

    /**
     * 颜色、透明度这类没法"弹"的属性：用缓动，时长压短才跟手。
     * 默认 200ms —— 再长就能感觉到延迟。
     */
    fun <T> fade(durationMillis: Int = 200): FiniteAnimationSpec<T> = tween(
        durationMillis = durationMillis,
        easing = FastOutSlowInEasing,
    )
}
