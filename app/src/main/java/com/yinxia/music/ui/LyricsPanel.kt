package com.yinxia.music.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.yinxia.music.R
import com.yinxia.music.data.LyricsDoc
import com.yinxia.music.data.LyricsLine
import com.yinxia.music.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlin.math.abs

/** 歌词时钟的刷新间隔（毫秒）。60ms ≈ 16 次/秒：误差上限 60ms，肉眼分辨不出来，代价也可以忽略 */
private const val LYRICS_TICK_MS = 60L

/** 自动滚动跨行超过这个数就直接跳，不做 animate（动画时长跟跨行数成正比，会明显落后于歌） */
private const val LYRICS_JUMP_THRESHOLD = 4

/**
 * 播放页里的歌词面板：铺满整块模式区，**在这个区域任意处点一下都回到唱片**。
 *
 * 三种状态：
 *  - 有 [LyricsDoc.Synced]：按行懒加载，高亮当前行并自动把它滚到垂直中线；
 *  - 有 [LyricsDoc.Plain]：一整段可滚动的文本；
 *  - 没有 / 正在读：空状态（带「搜索歌词」）或加载态。
 *
 * [positionNow] 返回"当前播放位置（毫秒）"，由上层按真实流逝时间外推得到；
 * 面板自己以 [LYRICS_TICK_MS] 的频率去读它，而不是等播放进度那 500ms 一次的更新 ——
 * 后者会让高亮行最多晚半秒，用户会感觉"歌词的时钟和歌曲的时钟刻度不一样"。
 *
 * [isPlaying] 只用来决定要不要继续跑这个时钟：暂停时位置不再变化，读一次准值就停。
 *
 * [showTranslation] 控制同步歌词的「原文 + 译文」双行显示：打开且当前文档里确实有译文时，
 * 每行原文下面多一行更小更淡的译文；关掉或没有译文时，和以前一样一行一条。
 *
 * [offsetMs] 是用户可调的歌词同步偏移（毫秒，正数=歌词提前 / 负数=歌词延后）。
 * 网上的 LRC 时间戳常有几百毫秒偏差，这个值直接加在播放位置上算当前行；
 * 只影响"哪一行算当前行与滚动"，不动 [positionNow] 的时钟本身。
 */
@Composable
fun LyricsPanel(
    doc: LyricsDoc?,
    loading: Boolean,
    positionNow: () -> Long,
    isPlaying: Boolean,
    showTranslation: Boolean,
    offsetMs: Int,
    onBack: () -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            // 整个歌词区都是"返回唱片"的热区。子内容里的按钮/滚动会自己吃掉手势，
            // 所以点「搜索歌词」不会误退回封面，滑动歌词也不会误触发点击
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = stringResource(R.string.lyrics_back_to_cover),
                onClick = onBack,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // 用局部变量做智能转换：doc 是参数，直接 when(doc) 里的类型细化不够稳
        val current = doc
        when {
            loading -> LyricsLoadingState()

            current == null -> LyricsEmptyState(onSearch = onSearch)

            // 解析出空行（只有时间戳没有正文）也按"没歌词"处理，免得只看到一片空白
            current is LyricsDoc.Synced && current.lines.isEmpty() ->
                LyricsEmptyState(onSearch = onSearch)

            current is LyricsDoc.Synced -> SyncedLyrics(
                lines = current.lines,
                positionNow = positionNow,
                isPlaying = isPlaying,
                showTranslation = showTranslation,
                offsetMs = offsetMs,
                modifier = Modifier.fillMaxSize(),
            )

            current is LyricsDoc.Plain -> PlainLyrics(
                text = current.text,
                modifier = Modifier.fillMaxSize(),
            )

            else -> LyricsEmptyState(onSearch = onSearch)
        }
    }
}

/**
 * 逐行滚动的同步歌词。
 *
 * 性能与手感要点（这块最容易写崩）：
 *  - 行必须懒加载。LRC 动辄上百行，普通 Column 会把它们全部组合出来；
 *  - **时间轴用自己的时钟**：上层给的播放位置是 500ms 一次的心跳，直接拿来判定当前行
 *    最多会晚半秒，而且晚多少取决于行边界落在采样窗口的哪个位置 —— 主观上就是
 *    "有时慢一点、有时慢很多"。这里按 [LYRICS_TICK_MS] 自己去读"外推后的位置"，误差上限 60ms；
 *  - 当前行号放在 [derivedStateOf] 里：行号没变时，那十几次/秒的位置读取不会让任何一行歌词失效；
 *  - 自动滚动只在行号变化时做一次；用户正在手动拖歌词时不抢滚动位置；
 *  - 滚动分两条路：目标行已在屏上时按"像素距离"做固定 320ms 的动画
 *    （animateScrollToItem 的时长随距离增长，120Hz 下每帧要跨好几行，看着就是飞 + 掉帧）；
 *    目标行不在屏上时才退回 animateScrollToItem —— 那种情况要跨过大量尚未组合的行。
 */
@Composable
private fun SyncedLyrics(
    lines: List<LyricsLine>,
    positionNow: () -> Long,
    isPlaying: Boolean,
    showTranslation: Boolean,
    /** 歌词同步偏移（毫秒）：正数=歌词提前，负数=歌词延后。见 [LyricsPanel] 的参数说明 */
    offsetMs: Int,
    modifier: Modifier = Modifier,
) {
    // 歌词自己的高频时钟：只在播放时走；暂停时位置不再变化，读一次准值就停，不空转
    val tickingPosition = remember { mutableStateOf(positionNow()) }

    LaunchedEffect(isPlaying, lines) {
        tickingPosition.value = positionNow()
        if (!isPlaying) return@LaunchedEffect
        while (true) {
            delay(LYRICS_TICK_MS)
            tickingPosition.value = positionNow()
        }
    }

    // 偏移直接加在"播放位置"上再算行号：+100ms 就是"把整份歌词提前 100ms"，
    // -100ms 就是延后。只影响行号判定/滚动，tickingPosition 这个时钟本身不动。
    // offsetMs 必须进 remember 的 key：derivedStateOf 只在自己读到的 State 变化时重算，
    // 光把新参数捕获进旧 lambda 不会让它失效 —— 那样点「＋」之后歌词会纹丝不动。
    val activeIndex by remember(lines, tickingPosition, offsetMs) {
        derivedStateOf { activeLineIndex(lines, tickingPosition.value + offsetMs) }
    }

    // 换歌 / 换了另一份歌词时重建列表状态：不能把上一份歌词的滚动位置继承过来
    val listState = remember(lines) { LazyListState() }

    // 切换译文会改变每一行的高度（原文下面多一行），当前行会因此偏离中线，
    // 所以把 showTranslation 也作为 key：开/关之后重新居中一次，而不是等下一次换行
    LaunchedEffect(activeIndex, showTranslation, lines) {
        if (activeIndex < 0) return@LaunchedEffect
        // 用户正在手动拖歌词：别把他拽回当前行，等下一次换行再接管
        if (listState.isScrollInProgress) return@LaunchedEffect

        // LaunchedEffect 跑在 layout 之前，第一帧 layoutInfo 还是空的。
        // 等视口真的量出来再滚，否则"刚打开歌词页"那一次居中会静默失败（不滚也不报错）。
        val viewport = snapshotFlow { listState.layoutInfo.viewportSize.height }
            .first { it > 0 }
        val info = listState.layoutInfo

        // 居中要按目标行自己的高度算：长句会折行，每行高度并不一致。
        // 目标行还没上屏时先用可见行的平均高度估一个 —— 只动一次，
        // 不要"先滚到顶再补一次偏移"，那样看起来会跳两下。
        val lineHeight = info.visibleItemsInfo.firstOrNull { it.index == activeIndex }?.size
            ?: info.visibleItemsInfo.takeIf { it.isNotEmpty() }
                ?.let { visible -> visible.sumOf { it.size } / visible.size }
            ?: 0
        val centerOffset = if (lineHeight > 0) lineHeight / 2 - viewport / 2 else 0

        // —— 只在"当前行快要离开中线"时才滚动 ——
        // 每换一行就把列表微调一次，整片歌词会一直在"呼吸"，看着又抖又累 ——
        // 这也是之前滚动动效难受的另一半原因（不只是动画时长）。
        // 主流播放器的做法：中间留一条约 1/3 视口高的"舒适带"，当前行在带内完全不动列表，
        // 快出带时才平滑送回中央。于是滚动是"偶尔整段走一下"，而不是每行抖一下。
        val activeInfo = info.visibleItemsInfo.firstOrNull { it.index == activeIndex }
        if (activeInfo != null) {
            val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2f
            val activeCenter = activeInfo.offset + activeInfo.size / 2f
            val comfortableHalf = viewport * 0.18f
            if (abs(activeCenter - viewportCenter) <= comfortableHalf) return@LaunchedEffect

            // —— 目标行已经上屏：按像素滚，时长钉死 ——
            //
            // animateScrollToItem 的签名只有 index / scrollOffset，没有 animationSpec，
            // 动画时长跟距离成正比；它还很可能在一帧里跨过好几行，120Hz 下每帧都要重新
            // 组合一批行 —— 主观上就是"歌词刷地飞过去、还掉帧"。
            //
            // 改成像素驱动：先算出"行中心 → 视口中心"还差多少像素（delta），
            // 再把这段距离均摊到固定的 320ms 里，每帧只滚一小步。
            //
            // 坐标系：item.offset 向下变大；viewportStart/EndOffset 是同一坐标系里的视口边界；
            // ScrollScope.scrollBy 正数 = 向列表"前方"滚（内容上移、item.offset 变小）。
            // 所以 delta > 0（行中心在视口中心下方）要滚 +delta，把它往上送到中心；
            // delta < 0（行中心在上方）也滚 +delta（即负数），把它往下送回中心。
            // 每帧只滚 delta * 本帧进度增量，累计起来正好是 delta。
            val delta = activeCenter - viewportCenter
            // 外面这层 scroll {} 是必须的：Animatable.animateTo 的回调不是 suspend lambda，
            // 里面调不了挂起的 ScrollableState.scrollBy；而 scroll {} 的接收者 ScrollScope
            // 有一个同名的**非挂起** scrollBy —— foundation 自己实现 animateScrollBy 用的
            // 就是这个写法（scroll { animate(...) { scrollBy(...) } }）。
            listState.scroll {
                // ScrollScope：非挂起的 scrollBy 从这里来
                val scrollScope = this
                var last = 0f
                Animatable(0f).animateTo(
                    targetValue = 1f,
                    animationSpec = tween<Float>(
                        durationMillis = 320,
                        easing = FastOutSlowInEasing,
                    ),
                ) {
                    scrollScope.scrollBy(delta * (value - last))
                    last = value
                }
            }
        } else {
            // —— 目标行还没上屏：只能按行滚 ——
            // 首次打开歌词、或者播放位置一次跨了很多行时，屏上没有它的像素位置可算；
            // 这条路径要跨过大量尚未组合的行，交给框架的 animateScrollToItem 兜底。
            listState.animateScrollToItem(
                index = activeIndex,
                scrollOffset = centerOffset,
            )
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier,
        // 首尾各留一点空白：第一行/最后一行滚到边缘时不至于贴死在屏幕边上
        contentPadding = PaddingValues(vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        itemsIndexed(lines) { index, line ->
            val active = index == activeIndex
            // 空串 / 纯空白也算"没有译文"，否则会多出一行空气把行距撑开
            val translation = line.translation?.takeIf { it.isNotBlank() }

            // 只做颜色渐变，不做缩放：逐行缩放在滚动时会让整片文字"呼吸"、视觉更乱
            val scheme = MaterialTheme.colorScheme
            val textColor by animateColorAsState(
                targetValue = if (active) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.55f),
                animationSpec = Motion.fade(200),
                label = "lyricColor",
            )

            if (showTranslation && translation != null) {
                // 原文 + 译文两行：原文保持原来的字号、字重和强调色；
                // 译文小一号、整体压暗，当前行略微提亮，让"正在唱的那句"连译文一起读得到。
                // 译文的亮度是相对原文调的（原文满 alpha，译文始终更淡），不会抢掉主行。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = line.text,
                        style = if (active) {
                            MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                        } else {
                            MaterialTheme.typography.bodyMedium
                        },
                        color = textColor,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = translation,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (active) {
                            scheme.primary.copy(alpha = 0.72f)
                        } else {
                            scheme.onSurfaceVariant.copy(alpha = 0.38f)
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Text(
                    text = line.text,
                    style = if (active) {
                        MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                    } else {
                        MaterialTheme.typography.bodyMedium
                    },
                    color = textColor,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** 只有纯文本的歌词：一整段可滚动的文字，不做任何高亮 */
@Composable
private fun PlainLyrics(
    text: String,
    modifier: Modifier = Modifier,
) {
    // 换歌时重建滚动状态，避免停在上一首歌词的中间位置
    val scrollState = remember(text) { ScrollState(0) }

    Column(
        modifier = modifier
            .verticalScroll(scrollState)
            .padding(vertical = 24.dp, horizontal = 4.dp),
    ) {
        Text(
            text = text.trim(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 还没保存过歌词时的空状态：说清楚为什么空，并给一个直接的出口 */
@Composable
private fun LyricsEmptyState(onSearch: () -> Unit) {
    Column(
        modifier = Modifier.padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.lyrics_empty_title),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.lyrics_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Button(onClick = onSearch) {
            Text(stringResource(R.string.lyrics_search))
        }
    }
}

/** 正在读本地已保存歌词时的过渡态 */
@Composable
private fun LyricsLoadingState() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator()
        Spacer(Modifier.height(14.dp))
        Text(
            text = stringResource(R.string.lyrics_loading),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * 播放位置对应第几行：取"时间 <= 播放位置"的最后一行，一行都没到返回 -1。
 *
 * 不用二分：解析层没有承诺行一定按时间升序（补丁 LRC 里偶尔会乱），
 * 线性扫一遍最多几千次比较，而且只在 [derivedStateOf] 里、位置变化时才跑，比高亮错行划算。
 */
private fun activeLineIndex(lines: List<LyricsLine>, positionMs: Long): Int {
    var index = -1
    for (i in lines.indices) {
        if (lines[i].timeMs <= positionMs) index = i
    }
    return index
}
