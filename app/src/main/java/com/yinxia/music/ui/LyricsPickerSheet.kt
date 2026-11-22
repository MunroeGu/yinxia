package com.yinxia.music.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yinxia.music.R
import com.yinxia.music.data.LyricsCandidate
import com.yinxia.music.data.LyricsRepository
import com.yinxia.music.data.Song
import com.yinxia.music.util.formatDuration

/**
 * 「匹配歌词」底部面板：把 [LyricsRepository.search] 的结果摆出来让用户自己挑。
 *
 * 接口只保证"歌名/歌手/专辑/时长/有没有同步歌词"这几个字段，所以每一条按这个顺序摆：
 * 歌名 → 歌手·专辑（同名歌曲经常差在专辑或版本上）→ 歌词预览 → 同步标记和时长。
 * 光看歌名很难判断是不是同一首，两行预览能省掉一次"选了再换"的试错。
 *
 * 搜索状态由面板自己持有：每次打开（或点「重试」）都是一次新的搜索，
 * 所以「重新匹配」天然就是"重新搜一遍再选"，不需要外面额外维护缓存。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsPickerSheet(
    song: Song,
    selectedId: String?,
    onPick: (LyricsCandidate) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current

    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<LyricsCandidate>>(emptyList()) }
    // 点「重试」就 +1；拿它当 LaunchedEffect 的 key 就能重新发起一次搜索
    var attempt by remember { mutableStateOf(0) }

    LaunchedEffect(song.id, attempt) {
        loading = true
        failed = false
        candidates = emptyList()

        val result = runCatching { LyricsRepository.search(context, song) }
        loading = false
        result
            .onSuccess { candidates = it }
            .onFailure { failed = true }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            Text(
                text = stringResource(R.string.lyrics_search_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
            )
            Text(
                text = stringResource(R.string.lyrics_searching_for, song.title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            Spacer(Modifier.height(12.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    // 结果少时面板不会矮得只剩一条，结果多时到 420dp 封顶、在内部滚动
                    .heightIn(min = 140.dp, max = 420.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> SearchingState()

                    failed -> LyricsSearchMessage(
                        message = stringResource(R.string.lyrics_search_failed),
                        onRetry = { attempt++ },
                    )

                    candidates.isEmpty() -> LyricsSearchMessage(
                        message = stringResource(R.string.lyrics_search_empty),
                        onRetry = { attempt++ },
                    )

                    else -> LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        // 不传 key：候选的 id 由数据层决定，重复 id 会让 LazyColumn 直接崩，
                        // 而这里的列表本来也不会做增删动画，用下标当 key 足够
                        items(items = candidates) { candidate ->
                            CandidateRow(
                                candidate = candidate,
                                selected = candidate.id == selectedId,
                                onClick = { onPick(candidate) },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

/** 一条候选：歌名 / 歌手·专辑 / 歌词预览 / 时长 / 是否带同步歌词 */
@Composable
private fun CandidateRow(
    candidate: LyricsCandidate,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val hasSynced = !candidate.syncedLyrics.isNullOrBlank()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = candidate.trackName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // 当前正在用的那一份打个勾，用户能一眼看出"要不要换"
                if (selected) {
                    Spacer(Modifier.width(6.dp))
                    Icon(
                        painter = painterResource(R.drawable.ic_check),
                        contentDescription = stringResource(R.string.lyrics_current),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            // 歌手和专辑拼一行：同名歌曲往往差在专辑/版本上，分两行会把这一条撑得太高
            val subtitle = listOfNotNull(
                candidate.artistName.takeIf { it.isNotBlank() },
                candidate.albumName?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (subtitle.isNotEmpty()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val preview = candidatePreview(candidate)
            if (preview.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SyncBadge(hasSynced = hasSynced)
                candidate.durationSeconds?.let { seconds ->
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = formatDuration(seconds * 1000L),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** 「同步歌词 / 纯文本」小标签：有没有逐行时间轴，直接决定能不能跟着高亮 */
@Composable
private fun SyncBadge(hasSynced: Boolean) {
    val color = if (hasSynced) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = stringResource(
            if (hasSynced) R.string.lyrics_synced_badge else R.string.lyrics_plain_badge,
        ),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .background(color = color.copy(alpha = 0.12f), shape = RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun SearchingState() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(
            modifier = Modifier.size(28.dp),
            strokeWidth = 2.5.dp,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.lyrics_searching),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 搜索失败 / 没结果共用：一句话 + 一个「重试」，不额外区分，反正动作都是重搜 */
@Composable
private fun LyricsSearchMessage(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRetry) {
            Text(stringResource(R.string.lyrics_search_retry))
        }
    }
}

/**
 * 列表里的一两行预览。
 *
 * 优先用纯文本歌词；只有同步歌词时，先把 LRC 时间标签和 [ar:] / [ti:] 这类元信息剥掉
 * —— 直接把 "[00:12.34]第一句" 摆出来太难看。这只是显示用的近似处理，
 * 真正决定播放高亮的是 [LyricsRepository.parse]。
 */
private fun candidatePreview(candidate: LyricsCandidate): String {
    val raw = candidate.plainLyrics?.takeIf { it.isNotBlank() }
        ?: candidate.syncedLyrics
        ?: return ""
    return raw.lineSequence()
        .map { LRC_TIME_TAG.replace(it, "").trim() }
        .filter { it.isNotEmpty() && !it.startsWith("[") }
        .take(2)
        .joinToString(" / ")
        .take(PREVIEW_MAX_CHARS)
}

/** LRC 行首的时间标签，例如 [00:12.34] / [1:02:45.6] */
private val LRC_TIME_TAG = Regex("\\[\\d{1,3}:\\d{1,2}(?:[.:]\\d{1,3})?]")

/** 预览最多这么多个字，再多就截断：一行放不下，两行也够判断了 */
private const val PREVIEW_MAX_CHARS = 80
