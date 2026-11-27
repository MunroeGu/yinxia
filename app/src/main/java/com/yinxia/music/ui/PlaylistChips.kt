package com.yinxia.music.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yinxia.music.R
import com.yinxia.music.data.Playlist
import com.yinxia.music.ui.theme.Motion

/**
 * 列表上方的歌单筛选条。
 *
 * 刻意**不用 Material 的 FilterChip**：Chip 自带一个非空的 onClick，内部会装一个
 * clickable，和外层包一层的 combinedClickable 抢手势，长按经常收不到事件。
 * 而"长按歌单 → 改名 / 删除"是这个界面唯一的入口，必须可靠，
 * 所以这里用 Row + 背景 + 描边自己画一个，手势完全交给 combinedClickable。
 *
 * 选中态的切换是动画的（颜色缓动 + 选中项轻微放大），并且会把刚选中的 chip
 * 平滑滚进视野 —— 歌单一多，选中项常常在屏幕外，仅换颜色等于"没有反馈"。
 */
@Composable
fun PlaylistChips(
    playlists: List<Playlist>,
    activeId: Long?,
    onSelect: (Long?) -> Unit,
    onLongPress: (Playlist) -> Unit,
    onCreateNew: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()

    // 选中项在 LazyRow 里的下标：item 0 是「全部」，之后每个歌单 +1，「新建」永远不被选中。
    // 找不到（歌单刚被删）就是 null，不滚动。
    val selectedIndex = when {
        activeId == null -> 0
        else -> playlists.indexOfFirst { it.id == activeId }.takeIf { it >= 0 }?.plus(1)
    }

    // 选中项变了就把它滚进视野。往前留一格（it - 1）：animateScrollToItem 会把目标项
    // 顶到左边缘，留一个前驱 chip 才看得出"前面还有内容"，也不至于贴着屏幕边。
    // 用 animateScrollToItem 而不是 scrollToItem：硬跳一下，等于把手势反馈又变回了生硬切换。
    LaunchedEffect(activeId) {
        selectedIndex?.let { listState.animateScrollToItem(maxOf(0, it - 1)) }
    }

    LazyRow(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item {
            ChipSurface(
                label = stringResource(R.string.playlist_all),
                selected = activeId == null,
                onClick = { onSelect(null) },
            )
        }

        items(items = playlists, key = { it.id }) { playlist ->
            ChipSurface(
                label = playlist.name + " · " +
                    stringResource(R.string.songs_count, playlist.songIds.size),
                selected = activeId == playlist.id,
                onClick = { onSelect(playlist.id) },
                onLongClick = { onLongPress(playlist) },
            )
        }

        item {
            ChipSurface(
                label = stringResource(R.string.playlist_new),
                selected = false,
                onClick = onCreateNew,
            )
        }
    }
}

/**
 * 自己画的 chip。[onLongClick] 为 null 时只响应点击（「全部」和「新建」用这种）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChipSurface(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(50)
    val scheme = MaterialTheme.colorScheme

    // 颜色用缓动（fade 180ms）：颜色套弹簧会过冲成"闪一下"，而 180ms 足够看出是渐变、
    // 又不至于慢到像卡了一下。
    val chipBackground by animateColorAsState(
        targetValue = if (selected) scheme.secondaryContainer else scheme.surfaceVariant,
        animationSpec = Motion.fade(180),
        label = "chipBackground",
    )
    val chipBorder by animateColorAsState(
        targetValue = if (selected) scheme.primary else scheme.outlineVariant,
        animationSpec = Motion.fade(180),
        label = "chipBorder",
    )
    val chipText by animateColorAsState(
        targetValue = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant,
        animationSpec = Motion.fade(180),
        label = "chipText",
    )

    // 选中时轻微放大。**必须走 graphicsLayer**：如果改 padding / 尺寸，chip 真的会变宽，
    // LazyRow 就要重新测量、把右边的 chip 全挤开，看起来是"整排在抖"。
    // graphicsLayer 只作用在绘制阶段，布局尺寸一个像素都不变。
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.06f else 1f,
        animationSpec = Motion.bouncy(),
        label = "chipScale",
    )

    Row(
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(chipBackground)
            .border(width = 1.dp, color = chipBorder, shape = shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = chipText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
