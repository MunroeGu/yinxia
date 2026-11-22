package com.yinxia.music.ui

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
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.yinxia.music.R
import com.yinxia.music.data.LyricsDoc
import com.yinxia.music.data.LyricsLine
import kotlinx.coroutines.flow.first

/**
 * 播放页里的歌词面板：铺满整块模式区，**在这个区域任意处点一下都回到唱片**。
 *
 * 三种状态：
 *  - 有 [LyricsDoc.Synced]：按行懒加载，高亮当前行并自动把它滚到垂直中线；
 *  - 有 [LyricsDoc.Plain]：一整段可滚动的文本；
 *  - 没有 / 正在读：空状态（带「搜索歌词」）或加载态。
 *
 * [position] 是"包着播放位置的 State"，不是裸的 Long：这样当前行号可以做成
 * [derivedStateOf]，进度每 500ms 更新一次时，只有"行号真的变了"才会让读取它的行失效。
 *
 * [showTranslation] 控制同步歌词的「原文 + 译文」双行显示：打开且当前文档里确实有译文时，
 * 每行原文下面多一行更小更淡的译文；关掉或没有译文时，和以前一样一行一条。
 */
@Composable
fun LyricsPanel(
    doc: LyricsDoc?,
    loading: Boolean,
    position: State<Long>,
    showTranslation: Boolean,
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
                position = position,
                showTranslation = showTranslation,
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
 * 性能要点（这块最容易写崩）：
 *  - 行必须懒加载。LRC 动辄上百行，普通 Column 会把它们全部组合出来；
 *  - 当前行号放在 [derivedStateOf] 里：它只读 [position] 这个 State，进度 tick 只会让派生值
 *    重算一次；算出来的行号没变，就不会通知任何读取它的行失效 ——
 *    于是那 2 次/秒的进度更新碰不到歌词行本身；
 *  - 自动滚动只在行号变化时做一次，用户手动翻歌词时不会被每 500ms 一次的 tick 拽回去。
 */
@Composable
private fun SyncedLyrics(
    lines: List<LyricsLine>,
    position: State<Long>,
    showTranslation: Boolean,
    modifier: Modifier = Modifier,
) {
    val activeIndex by remember(lines, position) {
        derivedStateOf { activeLineIndex(lines, position.value) }
    }

    // 换歌 / 换了另一份歌词时重建列表状态：不能把上一份歌词的滚动位置继承过来
    val listState = remember(lines) { LazyListState() }

    // 切换译文会改变每一行的高度（原文下面多一行），当前行会因此偏离中线，
    // 所以把 showTranslation 也作为 key：开/关之后重新居中一次，而不是等下一次换行
    LaunchedEffect(activeIndex, showTranslation) {
        if (activeIndex < 0) return@LaunchedEffect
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

        if (lineHeight <= 0) {
            listState.animateScrollToItem(activeIndex)
        } else {
            listState.animateScrollToItem(
                index = activeIndex,
                scrollOffset = lineHeight / 2 - viewport / 2,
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
                        // 当前行用强调色，其余行压淡：不用额外的动画/尺寸变化，
                        // 滚动时也不会因为行高跳动而抖
                        color = if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = translation,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (active) {
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.72f)
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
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
                    // 当前行用强调色，其余行压淡：不用额外的动画/尺寸变化，
                    // 滚动时也不会因为行高跳动而抖
                    color = if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                    },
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
