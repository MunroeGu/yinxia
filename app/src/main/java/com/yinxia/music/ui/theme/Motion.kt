package com.yinxia.music.ui.theme

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VisibilityThreshold
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.IntOffset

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
     * 自动滚动（歌词跟随当前行、长列表把某一行送回中线）的"落定"弹簧。
     *
     * 为什么不用 tween：`tween(320, FastOutSlowInEasing)` 是"到点就停"，
     * 越接近终点越像被人按住；弹簧的速度和剩余距离成正比，最后几十像素会慢慢蹭进去，
     * 这就是 iOS 那种"滑到位"的手感 —— 慢，但尾巴是软的，不是拖。
     *
     * 参数取舍（算过，不是拍的）：
     *  - 阻尼 0.9：非常接近临界阻尼，过冲 ≈ e^(-πζ/√(1-ζ²)) ≈ 0.15%，
     *    滚 400px 也才过冲半像素，看不见回弹；再低（0.8）就能看到歌词"回晃"一下。
     *  - 刚度 260：自然频率 √260 ≈ 16.1 rad/s，衰减率 ζω ≈ 14.5 s⁻¹。
     *    Compose 的落定时间估算（animation-core 的 estimateUnderDamped）在这里是
     *    ln(2.294·位移/阈值)/14.5 —— 一行（约 90~150px）≈ 0.37~0.40s，
     *    两行（约 300px）≈ 0.45s，半屏（约 500px）≈ 0.49s。
     *    比原来 320ms 的 tween 慢一档，但仍跟得上歌；再软（刚度 200 以下）就会明显落后。
     *  - 阈值 1f 的单位是**像素**：动画停在离目标 1px 以内（2.75x 的屏上约 1/3 dp，
     *    肉眼不可见；估算用的是衰减包络，真正停下时偏差还远小于 1px）。
     *    若沿用默认阈值 0.01，弹簧会为了最后那 0.01px 多空转 ~0.3s。
     */
    fun scroll(): FiniteAnimationSpec<Float> = spring(
        dampingRatio = 0.9f,
        stiffness = 260f,
        visibilityThreshold = 1f,
    )

    /**
     * 列表项换位（拖拽排序、增删导致的重新排布）的位移弹簧，位移单位是 [IntOffset]（像素）。
     *
     * 手感和 [gentle] 同源（阻尼 0.82，轻微过冲），但这里把可见阈值换成 1px：
     * `Modifier.animateItem` 的 placementSpec 若沿用默认的 0.01，
     * 动画尾巴会在亚像素上多磨 0.3s，一列行看起来像在"飘"。
     * 用弹簧而不是 tween 还有个实际原因：换位被打断时 foundation 会继续沿用同一条
     * 弹簧（它只对 SpringSpec 这么做，非弹簧 spec 会被替换成内部的 InterruptionSpec），
     * 连续换位时节奏才不会断。
     */
    fun placement(): FiniteAnimationSpec<IntOffset> = spring(
        dampingRatio = 0.82f,
        stiffness = 380f,
        visibilityThreshold = IntOffset.VisibilityThreshold,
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
