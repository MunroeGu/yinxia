package com.yinxia.music.ui

import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import com.yinxia.music.ui.theme.Motion
import com.yinxia.music.ui.theme.pressScale
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import com.yinxia.music.R
import com.yinxia.music.data.ArtworkLoader
import com.yinxia.music.data.LibraryPreferences
import com.yinxia.music.data.LyricsCandidate
import com.yinxia.music.data.LyricsDoc
import com.yinxia.music.data.LyricsRepository
import com.yinxia.music.data.Song
import com.yinxia.music.util.formatDuration
import kotlin.math.abs
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 全屏播放页（由 ModalBottomSheet 承载）。
 *
 * 页面中间是一块「模式区」：默认是黑胶唱片，点一下交叉淡入成歌词，在歌词区任意处点一下再回到唱片。
 * 两种视图共用 weight(1f) 的同一块区域，切换时整个面板的高度不会跳。
 *
 * 进度条拖动期间用本地 dragPosition 显示，松手才 seek：
 * 否则每帧都把拖动位置写回播放器，会和播放进度互相打架，出现"拖不动"的抖动。
 *
 * 歌词数据刻意不经 App / PlayerViewModel：搜索、保存、读取都在这里直接调 [LyricsRepository]。
 * 播放页自带一份歌词状态，[NowPlayingContent] 的调用签名因此一个字都不用改，App.kt 无需配合。
 */
@Composable
fun NowPlayingContent(
    song: Song,
    isPlaying: Boolean,
    positionMs: Long,
    /**
     * 外推后的播放位置（毫秒）。歌词高亮必须用这个，不能用 [positionMs]：
     * 后者只在播放中每 500ms 更新一次，而 LRC 时间戳精确到 10ms ——
     * 直接拿它对齐，高亮会最多晚半秒，听起来就像"两个时钟的刻度不一样"。
     *
     * 传 lambda 而不是值：歌词面板可以按自己的频率（~60ms）去读，
     * 不必把整页卷进重组，`positionMs` 仍然留给进度条/时间标签用。
     */
    positionNow: () -> Long,
    durationMs: Long,
    shuffleEnabled: Boolean,
    repeatMode: Int,
    onCollapse: () -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var dragPosition by remember { mutableStateOf<Float?>(null) }

    // 是否在歌词页。刻意不挂 song.id：正在读歌词时切歌不该被踹回封面，
    // 新歌的歌词由下面的 LaunchedEffect(song.id) 负责换。
    var showLyrics by remember { mutableStateOf(false) }
    var showPicker by remember { mutableStateOf(false) }
    var savedCandidate by remember { mutableStateOf<LyricsCandidate?>(null) }
    var lyricsDoc by remember { mutableStateOf<LyricsDoc?>(null) }
    var lyricsLoading by remember { mutableStateOf(true) }

    // 「原文 / 原文+译文」是持久化偏好：进入页面时从 LibraryPreferences 读一次，
    // 之后用本地 State 驱动重绘、并在点击时写回偏好。
    // 写成 State 而不是每次渲染都去读 SharedPreferences，是为了「点一下立刻生效」——
    // 读盘不是响应式的，写盘（apply）也是异步的，两者都靠不住。
    val preferences = remember(context) { LibraryPreferences(context) }
    var showTranslation by remember { mutableStateOf(preferences.showLyricsTranslation) }

    // 歌词同步偏移（毫秒）。网上的 LRC 常有几百毫秒偏差，播放页里用 ±100ms 微调。
    // 和 showTranslation 一样：进入页面读一次偏好，之后由本地 State 驱动、点击时写回偏好 ——
    // 读盘不是响应式的、写盘（apply）也是异步的，靠它们都没法"点一下立刻生效"。
    var lyricsOffset by remember { mutableStateOf(preferences.lyricsOffsetMs) }

    // 点一下 ±100ms，夹在 ±3000ms，并且立刻落盘：下次进播放页/杀进程重进还是这个值
    val adjustLyricsOffset: (Int) -> Unit = { delta ->
        val next = (lyricsOffset + delta).coerceIn(-MAX_LYRICS_OFFSET_MS, MAX_LYRICS_OFFSET_MS)
        lyricsOffset = next
        preferences.lyricsOffsetMs = next
    }

    // 歌词高亮的位置由 [positionNow] 自己高频读取（见 LyricsPanel 里的时钟），
    // 所以这里不再把 positionMs 包成 State 往下传 —— 那个 State 每 500ms 变一次，
    // 正是"歌词慢半拍"的来源。

    // 唱片角度自己算，不用 rememberInfiniteTransition：后者既不能暂停，
    // 也没法"接着上次的角度转"（重新进入组合会从 0 开始，暂停/继续会直接跳回 0）。
    // 这里只在播放时推进，暂停时协程直接退出，角度停在原处；继续播放从同一角度接着转。
    // 状态提到 Crossfade 外面（就在这个函数里）持有，所以切到歌词页再切回来角度也不会重置。
    //
    // showLyrics 必须进 key：歌词页盖住唱片时唱片根本不可见，但循环还在每帧写 vinylAngle、
    // 让那一层失效 —— 用户报的"动画期间掉帧"有一部分就是它。停掉不丢角度：
    // 角度存在 effect 外面的 vinylAngle 里，协程退出时它停在原处，切回封面从同一角度接着转。
    val vinylAngle = remember { mutableStateOf(0f) }
    LaunchedEffect(isPlaying, showLyrics) {
        if (!isPlaying || showLyrics) return@LaunchedEffect
        var lastFrameNs = 0L
        while (isActive) {
            withFrameNanos { frameNs ->
                if (lastFrameNs != 0L) {
                    // 从后台回来 / 严重掉帧时这一帧的 delta 可能是好几秒，
                    // 按 MAX_FRAME_DELTA_NS 封顶，否则唱片会当着用户的面"跳"过一整圈
                    val deltaNs = (frameNs - lastFrameNs).coerceAtMost(MAX_FRAME_DELTA_NS)
                    vinylAngle.value = (vinylAngle.value +
                        360f * (deltaNs / 1_000_000_000f) / SECONDS_PER_REVOLUTION) % 360f
                }
                lastFrameNs = frameNs
            }
        }
    }

    // 换歌：先清空上一首的歌词，再读"已经给这首歌保存过的那一份"
    LaunchedEffect(song.id) {
        lyricsLoading = true
        lyricsDoc = null
        savedCandidate = null
        val saved = runCatching { LyricsRepository.loadSaved(context, song) }.getOrNull()
        savedCandidate = saved
        lyricsDoc = saved?.let { candidate ->
            runCatching { LyricsRepository.parse(candidate) }.getOrNull()
        }
        lyricsLoading = false
    }

    val total = durationMs.coerceAtLeast(1L)
    val shown = dragPosition?.toLong() ?: positionMs

    // 只有当前这份歌词真的带译文时才显示切换入口；没有译文就整个藏起来，
    // 免得用户点到一个永远没有效果的按钮，也免得空状态下多一行没意义的控件。
    // 纯文本歌词没有逐行译文，同样不显示。
    val hasTranslation = (lyricsDoc as? LyricsDoc.Synced)
        ?.lines
        ?.any { !it.translation.isNullOrBlank() } == true

    Column(
        modifier = modifier
            .fillMaxWidth()
            // 撑满面板：模式区用 weight(1f) 吃掉剩余高度，唱片 / 歌词切换时高度不会上下跳
            .fillMaxHeight()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // 用 Box 三向对齐而不是 SpaceBetween：右侧在"重新匹配"和占位之间切换时，
        // 标题始终停在正中间，不会跟着右边按钮的宽度左右跑
        Box(modifier = Modifier.fillMaxWidth()) {
            // 收起和「原文 / 原文+译文」都留在左边：标题必须永远居中，
            // 右边只放「重新匹配」。偏移微调另起一行（见下面），不跟标题抢中间这点宽度
            Row(
                modifier = Modifier.align(Alignment.CenterStart),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onCollapse) {
                    Icon(
                        painter = painterResource(R.drawable.ic_chevron_down),
                        contentDescription = stringResource(R.string.action_close),
                    )
                }
                if (showLyrics && hasTranslation) {
                    TextButton(
                        onClick = {
                            val next = !showTranslation
                            showTranslation = next
                            // 立刻写回偏好：杀进程/下次进播放页时还是用户刚选的那一档
                            preferences.showLyricsTranslation = next
                        },
                        // 紧凑一点，别让标题居中所需的左右空间被它吃掉
                        contentPadding = PaddingValues(horizontal = 8.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (showTranslation) {
                                    R.string.lyrics_original_translated
                                } else {
                                    R.string.lyrics_original
                                },
                            ),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            Text(
                text = stringResource(
                    if (showLyrics) R.string.lyrics_title else R.string.now_playing,
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center),
            )
            if (showLyrics && lyricsDoc != null) {
                TextButton(
                    onClick = { showPicker = true },
                    modifier = Modifier.align(Alignment.CenterEnd),
                ) {
                    Text(
                        text = stringResource(R.string.lyrics_rematch),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        // 歌词偏移微调：只在歌词模式出现，**单独一行**、右对齐，紧贴在「重新匹配」下方。
        // 为什么不并进上面那排：两个 TextButton 各有 58dp 的最小宽度，加上「重新匹配」
        // 约 190dp；在 360~412dp 的机器上那排按钮会直接盖住居中的标题
        // （标题只占中间二十来 dp）。独占一行后宽度永远够用，标题也不必为它让位。
        if (showLyrics) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val offsetHint = stringResource(R.string.lyrics_offset_hint)
                TextButton(
                    onClick = { adjustLyricsOffset(-LYRICS_OFFSET_STEP_MS) },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.semantics { contentDescription = offsetHint },
                ) {
                    Text(
                        text = stringResource(R.string.lyrics_offset_minus),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
                // 只在非零时显示当前偏移：0 的时候再摆一个「+0.0s」纯粹是噪音
                if (lyricsOffset != 0) {
                    Text(
                        text = lyricsOffsetLabel(lyricsOffset),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                TextButton(
                    onClick = { adjustLyricsOffset(LYRICS_OFFSET_STEP_MS) },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.semantics { contentDescription = offsetHint },
                ) {
                    Text(
                        text = stringResource(R.string.lyrics_offset_plus),
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            // 淡入 + 轻微放大 + 一点过冲：新内容"Q弹"一下出现。
            // 之前是纯 Crossfade，切换时像两张图在叠化，没有"翻到下一页"的感觉；
            // 退场只做短淡出，避免两套内容抢注意力。
            AnimatedContent(
                targetState = showLyrics,
                transitionSpec = {
                    (
                        fadeIn(animationSpec = Motion.fade(170)) +
                            scaleIn(initialScale = 0.93f, animationSpec = Motion.bouncy())
                        ).togetherWith(
                        fadeOut(animationSpec = Motion.fade(130)),
                    )
                },
                label = "nowPlayingView",
            ) { lyricsVisible ->
                if (lyricsVisible) {
                    LyricsPanel(
                        doc = lyricsDoc,
                        loading = lyricsLoading,
                        positionNow = positionNow,
                        isPlaying = isPlaying,
                        showTranslation = showTranslation,
                        offsetMs = lyricsOffset,
                        onBack = { showLyrics = false },
                        onSearch = { showPicker = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    RecordPane(
                        song = song,
                        isPlaying = isPlaying,
                        angle = { vinylAngle.value },
                        onOpenLyrics = { showLyrics = true },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Text(
            text = song.title,
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = song.artist ?: stringResource(R.string.unknown_artist),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(Modifier.height(20.dp))

        Slider(
            value = shown.coerceIn(0L, total).toFloat() / total.toFloat(),
            onValueChange = { fraction -> dragPosition = fraction * total },
            onValueChangeFinished = {
                dragPosition?.let { onSeek(it.toLong()) }
                dragPosition = null
            },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = formatDuration(shown),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = formatDuration(durationMs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(16.dp))

        // 三个主运输键各自一个 InteractionSource：pressScale 靠它拿"按下"状态，
        // 同一个 source 也传给按钮本身，所以水波纹和按下缩放用的是同一份交互流
        val prevInteraction = remember { MutableInteractionSource() }
        val playInteraction = remember { MutableInteractionSource() }
        val nextInteraction = remember { MutableInteractionSource() }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onToggleShuffle) {
                Icon(
                    painter = painterResource(R.drawable.ic_shuffle),
                    contentDescription = stringResource(R.string.action_shuffle),
                    tint = if (shuffleEnabled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            IconButton(
                onClick = onPrevious,
                modifier = Modifier
                    .size(56.dp)
                    .pressScale(prevInteraction),
                interactionSource = prevInteraction,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_skip_previous),
                    contentDescription = stringResource(R.string.action_previous),
                    modifier = Modifier.size(34.dp),
                )
            }

            FilledIconButton(
                onClick = onTogglePlay,
                modifier = Modifier
                    .size(72.dp)
                    .pressScale(playInteraction),
                interactionSource = playInteraction,
            ) {
                Icon(
                    painter = painterResource(
                        if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                    ),
                    contentDescription = stringResource(
                        if (isPlaying) R.string.action_pause else R.string.action_play,
                    ),
                    modifier = Modifier.size(34.dp),
                )
            }

            IconButton(
                onClick = onNext,
                modifier = Modifier
                    .size(56.dp)
                    .pressScale(nextInteraction),
                interactionSource = nextInteraction,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_skip_next),
                    contentDescription = stringResource(R.string.action_next),
                    modifier = Modifier.size(34.dp),
                )
            }

            IconButton(onClick = onCycleRepeat) {
                Icon(
                    painter = painterResource(
                        if (repeatMode == Player.REPEAT_MODE_ONE) {
                            R.drawable.ic_repeat_one
                        } else {
                            R.drawable.ic_repeat
                        },
                    ),
                    contentDescription = stringResource(R.string.action_repeat),
                    tint = if (repeatMode == Player.REPEAT_MODE_OFF) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    // 歌词匹配面板叠在播放页之上（它自己也是一个 ModalBottomSheet）
    if (showPicker) {
        LyricsPickerSheet(
            song = song,
            selectedId = savedCandidate?.id,
            onPick = { candidate ->
                showPicker = false
                // 先解析、先显示，再落盘：解析是纯内存操作，用户点完立刻就能看到歌词；
                // 存盘即使失败（磁盘满 / 仓库内部异常）也不该把已经能看的东西吞掉，只提示一句
                lyricsDoc = runCatching { LyricsRepository.parse(candidate) }.getOrNull()
                savedCandidate = candidate
                showLyrics = true
                scope.launch {
                    val saved = runCatching {
                        LyricsRepository.save(context, song, candidate)
                    }.isSuccess
                    if (!saved) {
                        Toast.makeText(
                            context,
                            R.string.lyrics_save_failed,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
            onDismiss = { showPicker = false },
        )
    }
}

/**
 * 唱片视图：居中的黑胶，整块区域点一下进歌词页。
 *
 * 唱片边长取「可用宽、可用高」里小的那个，所以从 16:9 到 21:9 的屏幕
 * 都不会出现唱片被裁掉一截的情况。
 */
@Composable
private fun RecordPane(
    song: Song,
    isPlaying: Boolean,
    angle: () -> Float,
    onOpenLyrics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }

    BoxWithConstraints(
        modifier = modifier
            // 整块区域可点，而不只是圆盘本身：手指落在唱片边缘外一点点也能进歌词页。
            // indication = null 是刻意的 —— 一张一直转的唱片上盖一层水波纹很难看。
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = stringResource(R.string.lyrics_open),
                onClick = onOpenLyrics,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val side = minOf(maxWidth, maxHeight)

        VinylRecord(
            song = song,
            isPlaying = isPlaying,
            angle = angle,
            modifier = Modifier.size(side),
        )
    }
}

/**
 * 黑胶唱片：黑胶底盘 + 随盘旋转的圆形封面，中心画标签环和轴孔，右上角一根唱臂随播放搭上/抬起。
 *
 * 旋转的实现细节：
 *  - 角度由调用方持有（[angle]），这里只负责读它。**读取发生在 graphicsLayer 的 lambda 里**，
 *    也就是绘制阶段：每帧只让这一层失效，不会带着整个播放页重组（2 次/秒的进度更新已经够多了）。
 *  - 暂停时上层协程退出、角度冻结；继续播放从同一角度接着转 —— 和真实唱机"停针再抬起接着放"一致。
 *  - **旋转只套在封面上**。底盘沟槽是同心圆、圆对称，转起来没有任何视觉变化 ——
 *    第一版把旋转加在底盘上、封面却静止，结果整个唱片看起来纹丝不动（这个 bug 的根因）。
 *  - 标签环和轴孔同样是圆对称图形，所以放在旋转层外面画：效果一样，但每帧少重绘一层。
 *  - 一圈 [SECONDS_PER_REVOLUTION]（20 秒）是主流音乐 App 唱片动画的常见速度，转太快会晕。
 */
@Composable
private fun VinylRecord(
    song: Song,
    isPlaying: Boolean,
    angle: () -> Float,
    modifier: Modifier = Modifier,
) {
    // 唱臂：播放时针头搭在唱片沟槽区（顺时针压向中心方向），暂停时抬起离开盘面
    val armAngle by animateFloatAsState(
        targetValue = if (isPlaying) VINYL_ARM_ENGAGED else VINYL_ARM_LIFTED,
        // 用弹簧而不是匀速缓动：真唱臂被放下时会"落定—微颤—停住"，
        // 匀速缓动反而像机械臂。bouncy 的过冲正好模拟那一下
        animationSpec = Motion.bouncy(),
        label = "vinylArm",
    )

    // 黑胶本身就是黑色的：这是唱片的物理材质，不是"跟随主题的表面色"。
    // 之前用 surfaceContainerHighest，浅色主题下会变成一张浅灰唱片，看着像块塑料板，
    // 所以盘面和盘缘在这里硬编码成黑色；标签环、轴孔与唱臂仍然取主题色，
    // 换强调色时中心装饰照样跟着变，不会破坏主题系统。
    val colors = MaterialTheme.colorScheme
    val discColor = Color(0xFF111111)
    val rimColor = Color(0xFF1C1C1C)
    // 沟槽是黑盘上的反光：用固定的黑白两色低透明度来画，
    // 不依赖 onSurface（它在浅色主题下近黑、深色主题下近白，沟槽会忽深忽浅）
    val grooveLight = Color.White.copy(alpha = 0.055f)
    val grooveDark = Color.Black.copy(alpha = 0.35f)
    val armColor = colors.onSurfaceVariant
    val labelColor = colors.primary
    val holeColor = colors.surface

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        // 黑胶底盘 + 沟槽纹理：同心圆是旋转对称的，转不转看不出来，静态画即可
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            drawCircle(color = discColor, radius = radius)
            // 外缘一圈略亮的黑边，勾出盘缘轮廓：盘面是黑的，深色背景里没有它就看不出边界
            drawCircle(
                color = rimColor,
                radius = radius - 1.dp.toPx(),
                style = Stroke(width = 2.dp.toPx()),
            )
            // 封面外圈到盘缘之间的沟槽：黑白交替的几圈细同心圆，模拟反光与阴影
            listOf(0.760f, 0.800f, 0.845f, 0.895f).forEachIndexed { index, fraction ->
                drawCircle(
                    color = if (index % 2 == 0) grooveLight else grooveDark,
                    radius = radius * fraction,
                    style = Stroke(width = 1f),
                )
            }
        }

        // 圆形封面，直径约唱片的 70%。**包在旋转层里** —— 封面图案才是
        // "唱片在转"的视觉主体，底盘沟槽转起来没有视觉变化
        Artwork(
            song = song,
            modifier = Modifier
                .fillMaxSize(0.70f)
                .graphicsLayer { rotationZ = angle() },
            shape = CircleShape,
            targetPx = ArtworkLoader.LARGE_PX,
        )

        // 中心标签环 + 轴孔：黑胶的必要特征，少了它看起来就是一张圆形头像。
        // 轴孔用面板底色（surface）画，视觉上像真的"透过去"了
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            drawCircle(
                color = labelColor.copy(alpha = 0.55f),
                radius = radius * CENTER_LABEL_RADIUS,
                style = Stroke(width = 2.dp.toPx()),
            )
            drawCircle(color = holeColor, radius = radius * CENTER_HOLE_RADIUS)
            drawCircle(
                color = labelColor.copy(alpha = 0.80f),
                radius = radius * CENTER_HOLE_RADIUS,
                style = Stroke(width = 1.dp.toPx()),
            )
        }

        // 唱臂：不随唱片转。pivot 固定在右上角，竖直向下为 0°，
        // 正角把针头往盘心方向压（搭上），负角往外摆（抬起）。
        Canvas(Modifier.fillMaxSize()) {
            val pivot = Offset(size.width * 0.90f, size.height * 0.07f)
            rotate(degrees = armAngle, pivot = pivot) {
                val needle = Offset(pivot.x, pivot.y + size.height * 0.21f)
                drawLine(
                    color = armColor,
                    start = pivot,
                    end = needle,
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round,
                )
                drawCircle(color = armColor, radius = 4.dp.toPx(), center = pivot)
                drawCircle(color = labelColor, radius = 2.dp.toPx(), center = needle)
            }
        }
    }
}

/** 一整圈用时：太快会有点晕，20 秒和主流音乐 App 的唱片动画速度一致 */
private const val SECONDS_PER_REVOLUTION = 20f

/**
 * 单帧最大增量（纳秒）。
 *
 * withFrameNanos 在后台是不跑的，切回前台那一帧的 delta 可能是好几秒：
 * 不封顶的话唱片会瞬间转过一整圈，看起来像"跳帧"。100ms 足够覆盖正常的掉帧。
 */
private const val MAX_FRAME_DELTA_NS = 100_000_000L

/** 中心标签环半径（相对唱片半径） */
private const val CENTER_LABEL_RADIUS = 0.18f

/** 轴孔半径（相对唱片半径） */
private const val CENTER_HOLE_RADIUS = 0.055f

/**
 * 唱臂角度：0° = 竖直下垂。正角把针头往盘心方向压（搭上），负角往外摆（抬起）。
 *
 * 几何是按"搭上时针头落在外圈黑色轨道的中间"反推的（比例都相对容器边长）：
 * 封面半径 = 0.35（fillMaxSize(0.70) 的一半），盘缘 = 0.50，轨道中线 = 0.425。
 * 针头位置 = 轴点 (0.90, 0.07) + 长 0.21 的臂旋转 [VINYL_ARM_ENGAGED] 度，
 * 代入 +10° 时针头到盘心的距离 ≈ 0.426 —— 正好压在轨道中线上。
 * 抬起 -20° 时针头到盘心 ≈ 0.53，已在盘缘之外，视觉上就是"悬在唱片外面"。
 */
private const val VINYL_ARM_ENGAGED = 10f
private const val VINYL_ARM_LIFTED = -20f

/**
 * 歌词偏移每次调整的步长（毫秒）。
 *
 * 100ms 是"能明显听出踩点对上了、又不至于一下子冲过头"的最小档：
 * 偏差动辄几百毫秒，50ms 的档要连点十几下才追得上，用起来很烦。
 */
private const val LYRICS_OFFSET_STEP_MS = 100

/** 歌词偏移的上下限（毫秒）。±3s 足够覆盖来源偏差；再大就不是"微调"了 */
private const val MAX_LYRICS_OFFSET_MS = 3000

/**
 * 偏移量的显示文本（如 −200 → "−0.2s"、100 → "+0.1s"）。
 *
 * 用整数运算自己拼，不经过 String.format / 浮点：小数点符号跟着系统 Locale 变
 * （有些区域写成逗号），浮点还会把 0.2 显示成 0.19999…。步长固定 100ms，整数除法精确。
 */
private fun lyricsOffsetLabel(offsetMs: Int): String {
    val tenths = abs(offsetMs) / 100
    val sign = if (offsetMs < 0) "−" else "+"
    return "$sign${tenths / 10}.${tenths % 10}s"
}
