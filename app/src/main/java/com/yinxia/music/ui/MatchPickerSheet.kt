package com.yinxia.music.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yinxia.music.R
import com.yinxia.music.data.MatchField
import com.yinxia.music.data.MatchRepository
import com.yinxia.music.data.Song
import com.yinxia.music.data.SongMatch
import com.yinxia.music.util.formatDuration

/**
 * 「匹配」底部面板：一次搜索的候选同时带歌词和歌曲信息，用户从中挑一条、
 * 再勾选要应用哪些字段（歌词 / 歌名 / 歌手 / 专辑 / 封面），点候选即应用勾中的部分。
 *
 * 搜索状态由面板自己持有：每次打开（或点「重试」）都是一次新的搜索。
 * 字段勾选也由面板自己持有，默认只勾「歌词」——「只匹配歌词」是最常见的路径；
 * 不持久化，每次打开都回到这个默认值。
 *
 * 候选行里封面缩略图复用 [MatchRepository.loadCoverPreview]，歌词预览来自原来的
 * LyricsPickerSheet。搜索用的是 [song]（原始歌曲），不是界面上已经覆盖过名字的 Song。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun MatchPickerSheet(
    song: Song,
    hasMetadataOverride: Boolean,
    selectedLyricsId: String?,
    selectedMetadataId: String?,
    onPick: (SongMatch, Set<MatchField>) -> Unit,
    onRestoreMetadata: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current

    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf<List<SongMatch>>(emptyList()) }
    // 点「重试」就 +1；拿它当 LaunchedEffect 的 key 就能重新发起一次搜索
    var attempt by remember { mutableStateOf(0) }
    // 只勾歌词是默认值：用户不额外选择时，匹配不会改动歌曲信息/封面
    var fields by remember { mutableStateOf(setOf(MatchField.LYRICS)) }

    LaunchedEffect(song.id, attempt) {
        loading = true
        failed = false
        candidates = emptyList()

        val result = runCatching { MatchRepository.search(context, song) }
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 12.dp, top = 6.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.match_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                // 只有这首歌当前确实套着歌曲信息覆盖时才显示；点了只恢复信息，歌词保留
                if (hasMetadataOverride) {
                    TextButton(onClick = onRestoreMetadata) {
                        Text(stringResource(R.string.match_restore))
                    }
                }
            }
            Text(
                text = stringResource(R.string.match_searching_for, song.title),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))

            Text(
                text = stringResource(R.string.match_fields_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp),
            )
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                MatchField.entries.forEach { field ->
                    FieldToggle(
                        field = field,
                        checked = field in fields,
                        onToggle = { checked ->
                            fields = if (checked) fields + field else fields - field
                        },
                    )
                }
            }
            if (fields.isEmpty()) {
                Text(
                    text = stringResource(R.string.match_no_field_selected),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 2.dp),
                )
            }

            Spacer(Modifier.height(8.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    // 结果少时面板不会矮得只剩一条；上面多了字段勾选行，结果区封顶比旧面板低一些，
                    // 小屏上也不会把面板底部挤出屏幕。结果多时在内部滚动。
                    .heightIn(min = 140.dp, max = 360.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> MatchSearchingState()

                    failed -> MatchSearchMessage(
                        message = stringResource(R.string.match_search_failed),
                        onRetry = { attempt++ },
                    )

                    candidates.isEmpty() -> MatchSearchMessage(
                        message = stringResource(R.string.match_search_empty),
                        onRetry = { attempt++ },
                    )

                    else -> LazyColumn(modifier = Modifier.fillMaxWidth()) {
                        // 不传 key：候选的 id 由数据层决定，重复 id 会让 LazyColumn 直接崩，
                        // 而这里的列表本来也不会做增删动画，用下标当 key 足够
                        items(items = candidates) { candidate ->
                            MatchCandidateRow(
                                candidate = candidate,
                                current = candidate.id == selectedLyricsId ||
                                    candidate.id == selectedMetadataId,
                                onClick = {
                                    if (fields.isNotEmpty()) onPick(candidate, fields)
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
        }
    }
}

/** 一个字段开关：勾上就代表这次匹配要应用这个字段 */
@Composable
private fun FieldToggle(
    field: MatchField,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .clickable { onToggle(!checked) }
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // onCheckedChange = null：由整行负责点击/无障碍，避免勾选框和行各触发一次
        Checkbox(
            checked = checked,
            onCheckedChange = null,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(2.dp))
        Text(
            text = fieldLabel(field),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun fieldLabel(field: MatchField): String = stringResource(
    when (field) {
        MatchField.LYRICS -> R.string.match_field_lyrics
        MatchField.TITLE -> R.string.match_field_title
        MatchField.ARTIST -> R.string.match_field_artist
        MatchField.ALBUM -> R.string.match_field_album
        MatchField.COVER -> R.string.match_field_cover
    },
)

/**
 * 一条候选：封面缩略图 / 歌名 / 歌手·专辑 / 两行歌词预览 / 同步标记和时长。
 * 当前正在用的那一份（歌词或信息的来源）打上「当前使用」标签。
 */
@Composable
private fun MatchCandidateRow(
    candidate: SongMatch,
    current: Boolean,
    onClick: () -> Unit,
) {
    // 有至少一个时间戳才算「同步歌词」；只有正文、没有时间戳的 LRC 按纯文本显示
    val hasSynced = candidate.syncedLyrics?.let { LRC_TIME_TAG.containsMatchIn(it) } == true

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MatchCover(
            url = candidate.coverUrl,
            modifier = Modifier.size(48.dp),
        )
        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = candidate.trackName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (current) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.match_current),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .background(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                                shape = RoundedCornerShape(6.dp),
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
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

/**
 * 候选的小封面。下载/解码失败就显示占位图标；缩略图由数据层缓存，
 * 重复打开面板不会重新下载。
 */
@Composable
private fun MatchCover(url: String?, modifier: Modifier = Modifier) {
    var bitmap by remember(url) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(url) {
        bitmap = if (url.isNullOrBlank()) {
            null
        } else {
            runCatching { MatchRepository.loadCoverPreview(url) }.getOrNull()
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp),
            ),
        contentAlignment = Alignment.Center,
    ) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_search),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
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
            if (hasSynced) R.string.match_synced_badge else R.string.match_plain_badge,
        ),
        style = MaterialTheme.typography.labelSmall,
        color = color,
        modifier = Modifier
            .background(color = color.copy(alpha = 0.12f), shape = RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun MatchSearchingState() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(
            modifier = Modifier.size(28.dp),
            strokeWidth = 2.5.dp,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.match_searching),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 搜索失败 / 没结果共用：一句话 + 一个「重试」，反正动作都是重搜 */
@Composable
private fun MatchSearchMessage(message: String, onRetry: () -> Unit) {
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
            Text(stringResource(R.string.match_retry))
        }
    }
}

/**
 * 列表里的一两行预览。
 *
 * 先把 LRC 时间标签和 [ar:] / [ti:] 这类元信息剥掉 —— 直接把 "[00:12.34]第一句"
 * 摆出来太难看。这只是显示用的近似处理，真正决定播放高亮的是 [MatchRepository.parse]。
 */
private fun candidatePreview(candidate: SongMatch): String {
    val raw = candidate.syncedLyrics?.takeIf { it.isNotBlank() } ?: return ""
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
