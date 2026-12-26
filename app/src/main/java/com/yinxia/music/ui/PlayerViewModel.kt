package com.yinxia.music.ui

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.yinxia.music.R
import com.yinxia.music.data.ArtworkLoader
import com.yinxia.music.data.FolderEntry
import com.yinxia.music.data.LibraryCache
import com.yinxia.music.data.LibraryPreferences
import com.yinxia.music.data.LyricsDoc
import com.yinxia.music.data.MatchField
import com.yinxia.music.data.MatchRepository
import com.yinxia.music.data.MediaStoreFingerprint
import com.yinxia.music.data.MetadataOverride
import com.yinxia.music.data.MusicRepository
import com.yinxia.music.data.Playlist
import com.yinxia.music.data.SavedMatch
import com.yinxia.music.data.Song
import com.yinxia.music.data.SongMatch
import com.yinxia.music.data.SortMode
import com.yinxia.music.player.PlaybackConnection
import com.yinxia.music.player.toMediaItem
import com.yinxia.music.widget.PlayerWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val NO_SONG_ID = -1L

data class LibraryUiState(
    /** 过滤 + 排序后的结果，界面直接显示它，同时它就是播放队列 */
    val songs: List<Song> = emptyList(),
    /** 扫描到的全部歌曲，「全选」和文件夹汇总要用 */
    val allSongs: List<Song> = emptyList(),
    val folders: List<FolderEntry> = emptyList(),
    val query: String = "",
    val loading: Boolean = true,
    /**
     * 是否正在真正扫盘（查 MediaStore）。
     *
     * 和 [loading] 不是一回事：[loading] 只在"列表还没有任何内容可显示"时为 true，
     * 一旦缓存或上一次扫描把歌单画出来就变回 false —— 而下拉刷新只出现在列表**已经有
     * 内容**的时候，所以刷新指示器必须看这个字段，否则它永远不会亮。
     */
    val scanning: Boolean = false,
    val sortMode: SortMode = SortMode.TITLE,
    val sortAscending: Boolean = true,
    /**
     * 是否处在「手动排序」的拖动状态。
     * 退出后手动顺序依然生效，只是列表恢复成普通形态，不再显示任何拖拽相关的东西。
     */
    val manualEditing: Boolean = false,
    /** 用户自定义的默认主题色（ARGB）；null = 用主题自带颜色 */
    val defaultAccentArgb: Int? = null,
    /** 是否在列表里显示码率/采样率这类详细信息 */
    val showSongDetails: Boolean = false,
    /** 自建歌单 */
    val playlists: List<Playlist> = emptyList(),
    /** 当前只看哪个歌单；null = 看全部 */
    val activePlaylistId: Long? = null,
    /** false = 扫描全部文件夹；此时界面上的勾选一律显示为全选 */
    val folderFilterEnabled: Boolean = false,
    val selectedFolders: Set<String> = emptySet(),
    val selectionMode: Boolean = false,
    val selectedSongIds: Set<Long> = emptySet(),
    /** 当前实际生效的歌曲信息覆盖 id（给界面决定是否显示「恢复原信息」/「当前使用」） */
    val metadataOverrideIds: Set<Long> = emptySet(),
)

data class PlaybackUiState(
    val currentSongId: Long = NO_SONG_ID,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    /**
     * [positionMs] 是在哪一刻采到的（`SystemClock.elapsedRealtime()`）。
     *
     * 为什么需要它：进度只在播放中每 500ms 采一次，而歌词时间戳精确到 10ms。
     * 界面上只要拿"采样值 + 采样之后流逝的真实时间"就能外推出当前位置，
     * 歌词高亮的误差从最多 500ms 降到几十 ms —— 否则听起来就像
     * "歌词的时钟和歌曲的时钟刻度不一样"（用户反馈过）。
     */
    val positionSampledAtMs: Long = 0L,
    val durationMs: Long = 0L,
    val shuffleEnabled: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val hasQueue: Boolean = false,
) {
    val progress: Float
        get() = if (durationMs > 0L) {
            (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
}

/**
 * 当前播放歌曲的匹配状态。
 *
 * 歌词读取和歌曲信息覆盖现在都由 ViewModel 统一持有：两者共用同一份本地匹配文件
 * （[MatchRepository]），存储键用原始歌曲算，所以标题被覆盖以后歌词还能找得到。
 * [songId] 用来判断这份状态是不是当前这首歌的（换歌后、读取完成前界面按加载中处理）。
 */
data class MatchUiState(
    val songId: Long = NO_SONG_ID,
    /** 已保存歌词解析后的文档；null = 还没匹配或匹配文件损坏 */
    val lyricsDoc: LyricsDoc? = null,
    val lyricsLoading: Boolean = false,
    /** 当前歌曲保存下来的完整匹配（歌词候选 + 歌曲信息覆盖 + 候选 id） */
    val savedMatch: SavedMatch? = null,
)

/**
 * 界面状态持有者。
 *
 * 播放本身活在 PlaybackService 里，这里只保存"界面要显示什么"，
 * 所以旋转屏幕、退到后台再回来都不会中断播放。
 */
class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = MusicRepository(application)
    private val preferences = LibraryPreferences(application)
    private val connection = PlaybackConnection(application)

    // 自带作用域，不依赖 lifecycle-viewmodel-ktx，onCleared 里统一取消
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * 每个作用域（「全部」/ 每个歌单）各自一份手动顺序，常驻内存免得每次重排都读一遍
     * SharedPreferences。作用域字符串约定见 [manualOrderScope]。
     */
    private val manualOrders = HashMap<String, MutableList<Long>>()

    /**
     * 当前视图手动排序的作用域：看歌单时是 `playlist:<id>`，看全部时是 `library`。
     * 手动顺序按作用域分开存，拖动某个歌单不会影响其他歌单和「全部」。
     */
    private val manualOrderScope: String
        get() = _library.value.activePlaylistId?.let { "playlist:$it" } ?: "library"

    /** 冷启动的播放恢复只做一次，成功或确认"无队列可恢复"后置位 */
    private var playbackRestored = false

    /**
     * 上次把播放进度写进 SharedPreferences 的时刻（elapsedRealtime），用于节流。
     * 进度每 500ms 刷新一次，不能每次都写盘。
     */
    private var lastPositionPersistAt = 0L

    /** 上次落盘的位置；位置没变就不用再写一遍 */
    private var lastPersistedPositionMs = -1L

    /** 上次落盘时对应的歌曲 id；切歌时要强制写一次 */
    private var lastPositionSongId = NO_SONG_ID

    /** 等待系统删除确认的歌曲，删除结果回来后要用 */
    private var pendingDeleteSongs: List<Song> = emptyList()

    /** 冷启动缓存只读一次：init 和 loadLibrary 都可能触发，避免重复解析同一份 JSON */
    private var cacheRestored = false

    /**
     * 扫描/缓存里的「原始」歌曲（不含用户匹配的歌曲信息覆盖）。
     * LibraryCache 的写入、覆盖的重新映射都以它为准，所以清除覆盖能立刻恢复原信息，
     * 也绝不会把覆盖写进扫描缓存。
     */
    private var rawSongs: List<Song> = emptyList()

    /** 当前生效的歌曲信息覆盖，按歌曲 id 索引 */
    private var metadataOverrides: Map<Long, MetadataOverride> = emptyMap()

    /** 覆盖是否已经从磁盘读过（之后由 applyMatch / clearMetadataOverride 主动重读） */
    private var metadataOverridesLoaded = false

    /** 冷启动那次"用缓存填列表"的任务，loadLibrary 要先等它结束才知道列表是不是已经画出来了 */
    private var cachePublishJob: Job? = null

    /**
     * 冷启动的缓存里那份媒体库指纹。用户主动扫描时和当前指纹比较，
     * 一致就跳过扫描（FIX 5）。
     *
     * 冷启动那条"缓存已经画好了"的早退路径**不**消费它：留着给用户下一次手动扫描，
     * 那时媒体库要是没变就能秒回。删歌之后会被显式清掉（那时必须真扫）。
     */
    private var cachedFingerprint: MediaStoreFingerprint? = null

    /**
     * 冷启动时是否真的用缓存把列表画到了屏幕上。只对进程起来后的第一次加载有意义，
     * 读过就清掉。
     */
    private var publishedFromCacheAtStart = false

    /**
     * 冷启动恢复「上次停留在哪个歌单」只做一次。
     *
     * 恢复之后，扫描结束、歌单增删、用户点击都会正常改写 [LibraryUiState.activePlaylistId]；
     * 这个标记保证启动时那份旧偏好不会在之后被重新套用一遍（否则用户切到别的歌单后
     * 一扫描，列表又跳回上次停的那个）。
     */
    private var activePlaylistRestored = false

    /**
     * 最近一次从列表收到、还没（或刚）落盘的首项下标/偏移。
     *
     * [rememberListPosition] 每次滚动都会更新它；[onCleared] 用它做最后一次 best-effort
     * 写入 —— 防抖任务很可能还没等到 400ms 就被取消了。
     * 初值取偏好里的当前值，这样即使一次回调都没收到就 onCleared，也只是原样写回，
     * 不会把磁盘上已有的落点覆盖成 0。
     */
    private var pendingListFirstVisibleIndex = preferences.listFirstVisibleIndex
    private var pendingListFirstVisibleOffset = preferences.listFirstVisibleScrollOffset

    /** 列表落点的防抖落盘任务：滚动停下来 400ms 后才真正写 SharedPreferences */
    private var listPositionPersistJob: Job? = null

    private val _library = MutableStateFlow(
        LibraryUiState(
            sortMode = preferences.sortMode,
            sortAscending = preferences.sortAscending,
            folderFilterEnabled = preferences.folderFilterEnabled,
            selectedFolders = preferences.selectedFolders,
            defaultAccentArgb = preferences.defaultAccentArgb,
            showSongDetails = preferences.showSongDetails,
            playlists = preferences.playlists,
        ),
    )
    val library: StateFlow<LibraryUiState> = _library.asStateFlow()

    private val _playback = MutableStateFlow(PlaybackUiState())
    val playback: StateFlow<PlaybackUiState> = _playback.asStateFlow()

    /** 当前播放歌曲的歌词 / 已保存匹配；只在播放页读取，界面用 collectAsState 收集 */
    private val _matchState = MutableStateFlow(MatchUiState())
    val matchState: StateFlow<MatchUiState> = _matchState.asStateFlow()

    /** 正在进行的歌词/匹配读取任务：切歌或重新匹配时取消，避免旧结果覆盖新结果 */
    private var lyricsLoadJob: Job? = null

    /** 需要交给系统弹确认框的删除请求 */
    private val _pendingDelete = MutableStateFlow<List<Song>>(emptyList())
    val pendingDelete: StateFlow<List<Song>> = _pendingDelete.asStateFlow()

    init {
        // 先把上次停留的歌单恢复出来（只做一次），再发布缓存。
        // recompute() 依赖当前的 activePlaylistId：先恢复，缓存发布出来的第一份列表
        // 就已经是过滤好的那个歌单，不会先闪一下「全部」再跳过去。
        restoreActivePlaylistOnce()
        // 进程刚起来时先把上次扫到的歌单摆上去，MediaStore 扫描随后在后台刷新。
        // 第一次安装（还没有缓存文件）时这里什么也不做，加载/空列表语义和以前完全一致。
        cachePublishJob = scope.launch { publishedFromCacheAtStart = publishCachedLibrary() }
    }

    private var progressJob: Job? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            syncPlayback()
            if (isPlaying) startProgressUpdates() else stopProgressUpdates()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            syncPlayback()
            persistQueueIndex()
        }

        override fun onPlaybackStateChanged(playbackState: Int) = syncPlayback()

        override fun onRepeatModeChanged(repeatMode: Int) = syncPlayback()

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) = syncPlayback()
    }

    // ---------------------------------------------------------------- 播放

    fun connectPlayer() {
        connection.connect { controller ->
            controller.addListener(playerListener)
            // 恢复循环模式（默认列表循环）：Player 连接后默认是 OFF，
            // 不设的话最后一首播完会直接停下。偏好里存着用户上次的选择。
            controller.repeatMode = preferences.repeatMode
            syncPlayback()
            if (controller.isPlaying) startProgressUpdates()
            // 恢复上次播放：控制器就绪这一刻缓存可能已经画好了，也可能还没有，
            // 两条路都会试着恢复，playbackRestored 保证真正的恢复只发生一次。
            scope.launch { restorePlaybackIfIdle() }
        }
    }

    /** 点列表里的一首歌：当前显示的整个列表作为播放队列 */
    fun playSong(song: Song) {
        val controller = connection.controller ?: return
        val queue = _library.value.songs
        val startIndex = queue.indexOfFirst { it.id == song.id }
        if (startIndex < 0) return

        controller.setMediaItems(queue.map { it.toMediaItem() }, startIndex, 0L)
        // 把队列存下来：系统杀掉进程后，桌面插件要靠它把队列恢复回来
        preferences.queueSongIds = queue.map { it.id }
        preferences.queueIndex = startIndex
        controller.prepare()
        controller.play()
    }

    /**
     * 列表里点一首歌：
     *  - 点的就是当前这首 → 暂停 / 继续（不会从头开始，位置保留）
     *  - 点的是别的歌 → 从这首重新开始播
     */
    fun onSongSelected(song: Song) {
        if (song.id == _playback.value.currentSongId) {
            togglePlayPause()
        } else {
            playSong(song)
        }
    }

    fun togglePlayPause() {
        val controller = connection.controller ?: return
        if (controller.isPlaying) {
            controller.pause()
        } else {
            if (controller.playbackState == Player.STATE_IDLE) controller.prepare()
            controller.play()
        }
    }

    fun next() {
        connection.controller?.seekToNextMediaItem()
    }

    fun previous() {
        connection.controller?.seekToPreviousMediaItem()
    }

    fun seekTo(positionMs: Long) {
        connection.controller?.seekTo(positionMs)
    }

    /**
     * 外推后的当前播放位置（毫秒）：`positionMs` + 采样之后流逝的真实时间。
     *
     * 给歌词高亮用。ViewModel 的进度心跳是 500ms 一次，直接拿 [PlaybackUiState.positionMs]
     * 去对齐歌词会最多晚半秒 —— 晚多少取决于"这一行的起始时刻"落在 500ms 窗口的哪个位置，
     * 所以主观感受是"歌词的时钟和歌曲的时钟最小刻度不一致"（用户原话）。
     *
     * 这里每调用一次就按 [SystemClock.elapsedRealtime] 现算，纯计算、无 IO、不写状态；
     * 歌词面板以 ~60ms 的频率读它，误差上限 60ms，肉眼分辨不出来。
     * 暂停时直接返回采样值（位置不会自己走，外推反而会错）。
     */
    fun estimatedPositionMs(): Long {
        val state = _playback.value
        if (!state.isPlaying || state.positionSampledAtMs <= 0L) return state.positionMs

        val elapsed = (SystemClock.elapsedRealtime() - state.positionSampledAtMs).coerceAtLeast(0L)
        val estimated = state.positionMs + elapsed
        // 不能越过歌曲结尾：否则最后一行会提前"唱完"，进度条也会被推过 100%
        return if (state.durationMs > 0L) estimated.coerceAtMost(state.durationMs) else estimated
    }

    fun toggleShuffle() {
        val controller = connection.controller ?: return
        controller.shuffleModeEnabled = !controller.shuffleModeEnabled
    }

    /** 关 -> 列表循环 -> 单曲循环 -> 关 */
    fun cycleRepeat() {
        val controller = connection.controller ?: return
        controller.repeatMode = when (controller.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        // 记住用户的选择：下次冷启动连接播放器时恢复，而不是每次都重置回列表循环
        preferences.repeatMode = controller.repeatMode
    }

    /**
     * 播放进度靠轮询而不是靠插值：切歌、seek、暂停这些事件都会改变位置，
     * 每 500ms 同步一次的代价很小，但状态永远和播放器一致。
     */
    private fun startProgressUpdates() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            while (isActive) {
                syncPlayback()
                delay(PROGRESS_INTERVAL_MS)
            }
        }
    }

    private fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
        syncPlayback()
    }

    private fun syncPlayback() {
        val controller = connection.controller ?: return

        val currentSongId = controller.currentMediaItem?.mediaId?.toLongOrNull() ?: NO_SONG_ID
        val song = _library.value.allSongs.firstOrNull { it.id == currentSongId }
        val playerDuration = controller.duration
        // 播放器还没解析出时长时，用扫描时拿到的时长兜底，进度条不会突然跳成 0
        val fallbackDuration = song?.durationMs ?: 0L
        val positionMs = controller.currentPosition.coerceAtLeast(0L)
        val isPlaying = controller.isPlaying
        // 采样时刻必须和 positionMs 同一瞬间取，界面靠这两个值外推当前位置
        val sampledAtMs = SystemClock.elapsedRealtime()

        _playback.update {
            it.copy(
                currentSongId = currentSongId,
                isPlaying = isPlaying,
                positionMs = positionMs,
                positionSampledAtMs = sampledAtMs,
                durationMs = if (playerDuration > 0L) playerDuration else fallbackDuration,
                shuffleEnabled = controller.shuffleModeEnabled,
                repeatMode = controller.repeatMode,
                hasQueue = controller.mediaItemCount > 0,
            )
        }

        // 冷启动要靠它恢复进度；内部按 5 秒节流，不是每 tick 都写盘
        persistPositionIfDue(
            songId = currentSongId,
            positionMs = positionMs,
            isPlaying = isPlaying,
            playbackState = controller.playbackState,
        )

        // 桌面插件：内部会按"歌曲 + 播放状态"去重，
        // 所以每秒两次的进度刷新不会造成重复推送
        PlayerWidget.push(getApplication(), song, isPlaying)
    }

    /**
     * 把"听到第几毫秒"写进偏好设置，供冷启动恢复。
     *
     * 这个函数被 [syncPlayback] 调用，而 [syncPlayback] 在播放中每 500ms 跑一次，
     * 每次都写盘太浪费（即使 SharedPreferences.apply 是异步的，也仍要序列化整份文件），
     * 所以：
     *  - **播放中**最多每 [POSITION_PERSIST_INTERVAL_MS]（5 秒）写一次；
     *  - **切歌 / 暂停 / 停止 / 播完**不等节流窗口，立刻把当前进度钉住 ——
     *    这几个时刻之后位置基本不再变，正是最需要准确的时候；
     *  - 位置没变就不写：暂停后的事件风暴（[Player.Listener] 会连着回调几次）
     *    不会反复落同一份数据；
     *  - 队列为空（还没开始播 / 刚被清空）时直接不写：连接刚建立时
     *    `controller.currentPosition` 是 0，写下去会把上次的进度覆盖掉。
     */
    private fun persistPositionIfDue(
        songId: Long,
        positionMs: Long,
        isPlaying: Boolean,
        playbackState: Int,
    ) {
        if (songId == NO_SONG_ID) return

        val now = SystemClock.elapsedRealtime()
        val itemChanged = songId != lastPositionSongId
        // 暂停 / 停止 / 播完：进度不会再自己走，这一下必须写准
        val settled = !isPlaying ||
            playbackState == Player.STATE_ENDED ||
            playbackState == Player.STATE_IDLE
        val due = itemChanged || settled ||
            now - lastPositionPersistAt >= POSITION_PERSIST_INTERVAL_MS
        if (!due) return
        if (!itemChanged && positionMs == lastPersistedPositionMs) return

        preferences.queuePositionMs = positionMs
        lastPersistedPositionMs = positionMs
        lastPositionSongId = songId
        lastPositionPersistAt = now
    }

    /**
     * 冷启动把上次的播放队列、第几首、听到第几毫秒放回播放器，底部的迷你播放条
     * 才会重新出现。
     *
     * 只跑一次，且只在两个条件都成立时跑：(a) 音乐库已经有内容（缓存或扫描），
     * (b) 播放器的队列还是空的。任何一个条件没满足就**不置位地返回**，等下一次
     * 调用再来 —— 恢复能力不能因为"调用得早"就丢掉。
     *
     * 刻意不调用 `play()`：恢复的是"上次听到哪"，不是"自动出声"。
     */
    private suspend fun restorePlaybackIfIdle() {
        if (playbackRestored) return

        // 库还没出来（缓存/扫描都还没到）时先不认输，等 allSongs 有了再恢复
        if (_library.value.allSongs.isEmpty()) return

        val controller = connection.controller ?: return

        // 已经有队列：热启动（服务还活着），或者用户抢在恢复前点了歌 —— 都不能覆盖
        if (controller.mediaItemCount > 0) {
            playbackRestored = true
            return
        }

        val ids = preferences.queueSongIds
        if (ids.isEmpty()) {
            playbackRestored = true
            return
        }

        val byId = _library.value.allSongs.associateBy { it.id }
        // 按存下来的顺序重建；已经不在库里的歌直接跳过
        val songs = ids.mapNotNull { byId[it] }
        if (songs.isEmpty()) {
            playbackRestored = true
            return
        }

        val index = preferences.queueIndex.coerceIn(0, songs.lastIndex)
        val position = preferences.queuePositionMs.coerceAtLeast(0L)
        controller.setMediaItems(songs.map { it.toMediaItem() }, index, position)
        controller.prepare()
        // 刚恢复的位置就是磁盘上那一份：记进节流记账里，恢复后紧接着的同步
        // 不会把同一个位置再写一遍（也就不会因为播放器还没解析出位置而写成 0）。
        lastPositionSongId = songs[index].id
        lastPersistedPositionMs = position
        lastPositionPersistAt = SystemClock.elapsedRealtime()
        playbackRestored = true
    }

    // ------------------------------------------------------------ 音乐库

    /**
     * 冷启动恢复上次停留的歌单（只做一次）。
     *
     * 必须在发布缓存（[publishCachedLibrary]）之前调用：`recompute()` 按当前
     * [LibraryUiState.activePlaylistId] 过滤，先恢复作用域，第一份列表才直接是那个歌单。
     *
     * 歌单已经被删掉时退回「全部」（null）：否则 `recompute()` 会拿一个永远匹配不到
     * 任何歌曲的 id 去过滤，画面看起来就像空列表。
     *
     * 用 [activePlaylistRestored] 守住"只恢复一次"：这个函数只由 init 调用，
     * 之后无论扫描结束、歌单增删还是用户点击，都不会再把启动时那份旧值套回来。
     * 恢复本身**不**写偏好 —— 用户没有做任何操作，没必要每次启动都改动磁盘。
     */
    private fun restoreActivePlaylistOnce() {
        if (activePlaylistRestored) return
        activePlaylistRestored = true

        val savedId = preferences.activePlaylistId
        // 用 _library 里那份歌单：它就是构造这个 ViewModel 时刚从 preferences.playlists
        // 读出来的，内容一致，省掉一次 JSON 解析。
        val stillExists = preferences.hasActivePlaylist &&
            _library.value.playlists.any { playlist -> playlist.id == savedId }

        // 走和用户点歌单条完全相同的路径：更新状态 + 补齐该作用域的手动顺序 + 重算列表
        applyActivePlaylist(if (stillExists) savedId else null)
    }

    /**
     * 加载音乐库。
     *
     * [forceScan] = true 表示这次是**用户主动**要求扫盘（下拉刷新 / 空列表里的"刷新"按钮 /
     * 删歌之后）。冷启动不再自动扫盘：缓存已经把列表画出来就直接收工，这样才没有
     * "开始前零点几秒的卡顿"。
     */
    fun loadLibrary(forceScan: Boolean = false) {
        scope.launch {
            // 冷启动时 init 已经在读缓存了。先等它结束：只有确认列表已经（或马上就会）
            // 由缓存画到屏幕上，才能判断这次该不该扫描。不等它的话，扫描会先于
            // 缓存发布开始，判断也就失去意义。
            cachePublishJob?.join()

            // 缓存优先：先把上次的结果画出来，再决定要不要扫。
            // 注意顺序 —— 先发布缓存再决定 loading，否则会把已经画好的列表盖回加载页。
            val fromCache = publishedFromCacheAtStart || publishCachedLibrary()
            publishedFromCacheAtStart = false

            // 已经有内容（缓存或上一次的扫描结果）时不再显示加载页，列表不会闪成空白。
            // 第一次安装没有缓存也没有旧结果，这里仍然是 true，语义和以前一致。
            _library.update { it.copy(loading = it.allSongs.isEmpty()) }

            // ------------------------------------------------ 手动扫盘（用户要求）
            // 用户原话："每次冷启动自动扫盘能改成用户手动扫盘吗，这样应该能解决冷启动
            // 开始前零点几秒的卡顿。" 缓存已经把（非空的）列表画出来时，这里只把
            // loading 收掉就返回：不读指纹、不查 MediaStore、不写缓存。
            // 上一版只在"指纹没变"时才跳过扫描，指纹一变冷启动仍然会在后台扫一次；
            // 现在这最后一段自动扫描也去掉了，冷启动的扫盘次数是 0。
            //
            // 还会往下走到扫描代码的只有两种情况：
            //  - forceScan = true：用户下拉刷新 / 点了"刷新"按钮 / 删歌之后，必须重扫；
            //  - 没有缓存（第一次安装、缓存损坏）：列表还是空的，必须扫一次把库填出来。
            //    注意条件的后半段：缓存"发布成功"但里面是空的（老版本写的、被清过的），
            //    也当作没有缓存处理，否则空列表会永远停在"没有歌曲"那一页。
            if (!forceScan && fromCache && _library.value.allSongs.isNotEmpty()) {
                _library.update { it.copy(loading = false) }
                // 这里刻意**不消费** cachedFingerprint：留给用户下一次手动扫描，
                // 那时媒体库要是没变就能直接秒回（见下面 FIX 5 的指纹判断）。
                // 播放恢复 publishCachedLibrary() 已经试过一次；控制器当时若还没连上，
                // connectPlayer() 就绪之后还会再补一次，所以这里不用重复调用。
                return@launch
            }

            // 走到这里才需要这份指纹（用户主动扫描，或者第一次安装）。
            val fingerprintFromCache = cachedFingerprint
            cachedFingerprint = null

            // ---------------------------------------------------------------- FIX 5
            // 缓存里记着落盘那一刻的媒体库指纹。指纹一致（且缓存确实有歌）时，
            // 我们的列表就是权威数据，这次扫描可以直接不做 —— 于是"下拉刷新一个没有
            // 变化的媒体库"是秒回的：只多一次 generation 查询，不碰 MediaStore 的歌曲表。
            //
            // 只在指纹"已知"时才敢跳过：API < 30 没有 generation，readFingerprint()
            // 返回 UNKNOWN（isKnown = false），老设备的行为和以前完全一样（每次都扫）。
            val currentFingerprint = repository.readFingerprint()
            if (fingerprintFromCache != null &&
                fingerprintFromCache.isKnown &&
                fingerprintFromCache == currentFingerprint &&
                _library.value.allSongs.isNotEmpty()
            ) {
                _library.update { it.copy(loading = false) }
                // 列表已经就位（缓存），但控制器可能是刚刚才连上的；补一次恢复尝试。
                // 已经恢复过 / 已经有队列时它自己会立刻返回。
                restorePlaybackIfIdle()
                return@launch
            }

            // 扫描前先记一份指纹：媒体库如果在这中间被改动，"之前"和"之后"就对不上，
            // 我们宁可不写缓存（见下面），也好过把"新的指纹 + 旧的歌单"存下去。
            //
            // scanning 只包住真正耗时的查询：下拉刷新的指示器认这个字段
            // （见 [LibraryUiState.scanning]），而 loadSongs() 内部虽然吞掉了
            // SecurityException / IllegalArgumentException，别的地方仍可能抛异常，
            // 用 try/finally 保证扫描失败时指示器也不会一直转个不停。
            _library.update { it.copy(scanning = true) }
            val fingerprintBeforeScan = repository.readFingerprint()
            val songs = try {
                repository.loadSongs()
            } finally {
                _library.update { it.copy(scanning = false) }
            }
            // 扫描结果是原始标签：保存下来做覆盖映射和缓存，覆盖绝不写回扫描缓存
            rawSongs = songs
            // 这次扫描是媒体库的权威结果：清掉已删除歌曲的匹配文件（JSON + 封面），
            // 再重读覆盖，避免已删除歌曲的覆盖还留在内存里、撞上以后被复用的 song id。
            // 只在扫到非空结果时清理：扫描失败也会返回空表，不能拿空集去删所有人的匹配。
            if (songs.isNotEmpty()) {
                runMatchCall {
                    MatchRepository.prune(
                        getApplication<Application>(),
                        songs.mapTo(HashSet()) { it.id },
                    )
                }
            }
            reloadMetadataOverrides()
            val displayed = songs.map(::mapSong)
            val overrideIds = activeMetadataOverrideIds(songs)
            syncOverrideCovers()

            syncManualOrder(songs)
            dropMissingSongsFromPlaylists(songs)

            // 缓存优先让列表在扫描结束之前就画好了，用户很可能正拖着它滚动。
            // 这时如果扫描结果和屏幕上那份完全一样（按 id 顺序逐一比较），就绝不能
            // 再碰 allSongs / folders / songs：那会换掉整份数据、让 LazyColumn 在
            // 滚动途中重建每一个可见行 —— 用户看到的就是"列表已经出来了，一拖还是卡"。
            // 内容没变时只把 loading 收掉，其余一概不动（顺带也省掉了主线程上的
            // buildFolders 与 recompute 排序）。别把这层判断"简化"回无条件更新。
            //
            // 顺带比较 title/artist/album：只比 id 的话，在外面改了标签（id 不变、标题变了）
            // 就永远不会刷新那一行；歌曲信息覆盖也只影响这三个字段。String 比较不分配内存，
            // 代价可以忽略。其余字段（时长…）即使变了也不影响这一行是否需要重画。
            val current = _library.value.allSongs
            val unchanged = displayed.size == current.size &&
                displayed.indices.all {
                    displayed[it].id == current[it].id &&
                        displayed[it].title == current[it].title &&
                        displayed[it].artist == current[it].artist &&
                        displayed[it].album == current[it].album
                }

            if (unchanged) {
                _library.update {
                    it.copy(loading = false, metadataOverrideIds = overrideIds)
                }
            } else {
                _library.update {
                    it.copy(
                        allSongs = displayed,
                        folders = MusicRepository.buildFolders(displayed),
                        loading = false,
                        metadataOverrideIds = overrideIds,
                    )
                }
                recompute()
            }

            // allSongs 已经（或一直）有内容：补一次播放恢复尝试。
            // 缓存那条路可能跑在控制器就绪之前，这里是它的兜底。
            restorePlaybackIfIdle()

            // 扫描成功才落盘。loadSongs() 在没权限 / MediaStore 异常时也返回空列表，
            // 那种"空"不是真的空库，写进去会把好不容易攒下的缓存清掉。
            //
            // 指纹一起存，但只在"扫描前后指纹没变"时才存。否则可能是扫描期间媒体库
            // 又被改了 —— 那样写下去就成了"新指纹 + 旧歌单"，下次启动会误判成没变而
            // 跳过扫描，刚加进来的歌就永远看不到了。宁可不更新缓存（下次启动照常扫描）。
            if (songs.isNotEmpty()) {
                val fingerprintAfterScan = repository.readFingerprint()
                if (fingerprintAfterScan == fingerprintBeforeScan) {
                    LibraryCache.save(
                        getApplication<Application>(),
                        songs,
                        fingerprintAfterScan,
                    )
                }
            }
        }
    }

    /**
     * 冷启动时把上次扫描的结果立刻发布出来，界面不用干等 MediaStore。
     *
     * - 用 [cacheRestored] 保证只读一次：init 和 [loadLibrary] 都会调，不会重复解析；
     * - 已经有歌曲时直接跳过，避免拿旧数据盖掉刚扫出来的新结果。
     *
     * @return 是否真的用缓存填上了列表
     */
    private suspend fun publishCachedLibrary(): Boolean {
        if (cacheRestored) return false
        cacheRestored = true
        if (_library.value.allSongs.isNotEmpty()) return false

        val snapshot = LibraryCache.load(getApplication<Application>()) ?: return false
        val cached = snapshot.songs
        // 解析是挂起的，期间可能已经有扫描结果回来了，发布前再确认一次
        if (_library.value.allSongs.isNotEmpty()) return false

        rawSongs = cached
        ensureMetadataOverridesLoaded()
        val displayed = cached.map(::mapSong)
        val overrideIds = activeMetadataOverrideIds(cached)
        syncOverrideCovers()

        syncManualOrder(cached)
        // 刻意不在这里 dropMissingSongsFromPlaylists：缓存可能比真实库旧，
        // 拿旧数据去删歌单条目是会落盘的破坏性操作，等下面真正扫完再清理。
        _library.update {
            it.copy(
                allSongs = displayed,
                // 文件夹列表本来也只是从歌曲汇总出来的，不需要重新扫描
                folders = MusicRepository.buildFolders(displayed),
                loading = false,
                metadataOverrideIds = overrideIds,
            )
        }
        recompute()
        // 指纹交给 loadLibrary：它据此决定这次要不要真的扫（FIX 5）
        cachedFingerprint = snapshot.fingerprint
        // 缓存已经把 allSongs 填上了：控制器若已就绪，这里就把上次的播放恢复出来。
        // 控制器还没连上时它会不置位地返回，connectPlayer 就绪后再补一次。
        restorePlaybackIfIdle()
        return true
    }

    // ------------------------------------------- 歌曲匹配（歌词 + 歌曲信息统一管理）

    /**
     * 把磁盘上的歌曲信息覆盖读进内存。冷启动只在第一次用到时读一次；
     * [applyMatch] / [clearMetadataOverride] 会显式重读。
     */
    private suspend fun ensureMetadataOverridesLoaded() {
        if (metadataOverridesLoaded) return
        reloadMetadataOverrides()
    }

    private suspend fun reloadMetadataOverrides() {
        val loaded = runMatchCall {
            MatchRepository.loadOverrides(getApplication<Application>())
        }
        // 读盘失败时保留上一次的有效映射，不要因为一次瞬时 IO 错误把界面上的覆盖全丢掉
        if (loaded != null) metadataOverrides = loaded
        metadataOverridesLoaded = true
    }

    /**
     * 跑一次可能失败的挂起调用，失败返回 null。
     *
     * 不能直接用 `runCatching { ... }.getOrNull()`：它会把 CancellationException 也吞掉，
     * 被取消的旧读取任务就会在取消后继续写 [_matchState]、旧歌词盖掉新歌。
     * 这里取消异常原样抛出，让协程立刻停下。
     */
    private suspend fun <T> runMatchCall(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

    /**
     * 把原始扫描结果按当前覆盖映射成界面显示的 Song。
     * 只动 title/artist/album；id、uri、时长、文件夹等保持原样。
     *
     * 覆盖里记录着保存那一刻的原始标题/歌手：重扫后 id 被别的文件复用时，
     * 只要对不上就不套用（宁可显示原始标签，也不要拿另一首歌的封面/信息顶着）。
     */
    private fun mapSong(song: Song): Song {
        val metaOverride = metadataOverrides[song.id] ?: return song
        if (metaOverride.originalTitle != song.title) return song
        if (metaOverride.originalArtist != song.artist) return song
        return song.copy(
            title = metaOverride.title ?: song.title,
            artist = metaOverride.artist ?: song.artist,
            album = metaOverride.album ?: song.album,
        )
    }

    /** 当前真正能套用的覆盖 id（给界面判断「恢复原信息」该不该出现） */
    private fun activeMetadataOverrideIds(songs: List<Song>): Set<Long> {
        if (metadataOverrides.isEmpty()) return emptySet()
        return songs.asSequence()
            .filter { song ->
                val metaOverride = metadataOverrides[song.id] ?: return@filter false
                metaOverride.originalTitle == song.title && metaOverride.originalArtist == song.artist
            }
            .map { it.id }
            .toSet()
    }

    /** 把当前生效的覆盖封面文件名交给 ArtworkLoader；清空时也会传空表，退回系统封面 */
    private fun syncOverrideCovers() {
        val covers = HashMap<Long, String>()
        if (metadataOverrides.isNotEmpty()) {
            for (raw in rawSongs) {
                val metaOverride = metadataOverrides[raw.id] ?: continue
                if (metaOverride.originalTitle != raw.title || metaOverride.originalArtist != raw.artist) continue
                val coverFile = metaOverride.coverFile ?: continue
                covers[raw.id] = coverFile
            }
        }
        // 扫描后原始标签变了、旧覆盖不再适用时，映射也会变化：内存里的旧封面必须作废
        if (ArtworkLoader.setOverrideCovers(covers)) ArtworkLoader.clear()
    }

    /** 覆盖变了之后：重新映射整个库并重算列表（排序/搜索/歌单都会跟着新标题走） */
    private fun applyMappedMetadata() {
        val mapped = rawSongs.map(::mapSong)
        val overrideIds = activeMetadataOverrideIds(rawSongs)
        _library.update {
            it.copy(allSongs = mapped, metadataOverrideIds = overrideIds)
        }
        recompute()
    }

    /**
     * 界面上的 Song 可能已经套过歌曲信息覆盖；歌词/信息的存储键都必须用原始歌曲算，
     * 所以这里先从 [rawSongs] 取回原始那一首。找不到时退回传进来的
     * （原始库还没加载好的极端情况，此时界面上的标签也还没有被覆盖过）。
     */
    fun rawSongOf(song: Song): Song = rawSongs.firstOrNull { it.id == song.id } ?: song

    /**
     * 读取当前播放歌曲已保存的匹配（歌词 + 歌曲信息覆盖）。
     *
     * 以前歌词由 NowPlaying 直接拿界面上的 Song 去读，而那条 Song 的歌名可能已经被
     * 歌曲信息覆盖改过 —— 存储键跟着变，歌词就找不到了。现在统一走这里：先拿原始歌曲，
     * 再读同一份匹配文件。切歌 / 重新读取时取消上一次任务，旧结果不会覆盖新歌。
     */
    fun loadMatch(song: Song) {
        val raw = rawSongOf(song)
        val songId = raw.id
        lyricsLoadJob?.cancel()
        _matchState.update { state ->
            if (state.songId == songId) {
                state.copy(lyricsLoading = true)
            } else {
                MatchUiState(songId = songId, lyricsLoading = true)
            }
        }
        lyricsLoadJob = scope.launch {
            val saved = runMatchCall {
                MatchRepository.load(getApplication<Application>(), raw)
            }
            if (!isActive) return@launch
            _matchState.update { state ->
                if (state.songId != songId) {
                    state
                } else {
                    state.copy(
                        lyricsDoc = saved?.lyricsDoc,
                        lyricsLoading = false,
                        savedMatch = saved,
                    )
                }
            }
        }
    }

    /**
     * 应用一次匹配里用户勾选的部分。
     *
     * [fields] 决定落盘和显示各改哪些：只勾歌词时完全不碰歌曲信息（也不刷新封面缓存）；
     * 只勾封面时只换封面，歌名/歌手/专辑和歌词保持原样。调用方传来的是界面显示用的
     * Song，保存时先从 [rawSongs] 取回原始那首做存储键。
     */
    fun applyMatch(song: Song, match: SongMatch, fields: Set<MatchField>) {
        if (fields.isEmpty()) return
        val raw = rawSongOf(song)

        // 歌词先在内存里解析出来立刻显示（和以前一样），落盘异步做：
        // 存盘即使失败（磁盘满 / IO 异常）也不该把已经能看的东西吞掉，只提示一句。
        if (MatchField.LYRICS in fields) {
            lyricsLoadJob?.cancel()
            val doc = runCatching { MatchRepository.parse(match) }.getOrNull()
            _matchState.update { state ->
                val base = if (state.songId == raw.id) state else MatchUiState(songId = raw.id)
                base.copy(
                    lyricsDoc = doc,
                    lyricsLoading = false,
                    savedMatch = (base.savedMatch ?: SavedMatch()).copy(
                        lyrics = match,
                        lyricsDoc = doc,
                    ),
                )
            }
        }

        scope.launch {
            val applied = runMatchCall {
                MatchRepository.apply(getApplication<Application>(), raw, match, fields)
            }
            if (applied == null) {
                Toast.makeText(
                    getApplication<Application>(),
                    R.string.match_save_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                // 成功后再从磁盘读一次，把真正保存下来的候选 id / 歌词同步回来
                reloadMatchState(raw)
            }

            // 只有勾了歌曲信息字段才需要重映射显示和刷新封面缓存；只配歌词不碰这些
            if (applied != null && fields.any { it != MatchField.LYRICS }) {
                reloadMetadataOverrides()
                syncOverrideCovers()
                ArtworkLoader.clear()
                applyMappedMetadata()
            }
        }
    }

    /** 恢复原信息：只清歌曲信息覆盖和它引用的封面，已保存歌词不动 */
    fun clearMetadataOverride(song: Song) {
        val raw = rawSongOf(song)
        scope.launch {
            // clearMetadata 只删信息段及其封面，不碰歌词；失败也继续，保证界面侧能走到重新映射
            runMatchCall {
                MatchRepository.clearMetadata(getApplication<Application>(), raw)
            }

            reloadMetadataOverrides()
            syncOverrideCovers()
            ArtworkLoader.clear()
            applyMappedMetadata()
            reloadMatchState(raw)
        }
    }

    /** 从磁盘重读当前歌曲的匹配状态（用于匹配写入成功 / 恢复原信息之后） */
    private suspend fun reloadMatchState(raw: Song) {
        if (_matchState.value.songId == raw.id) lyricsLoadJob?.cancel()
        val saved = runMatchCall {
            MatchRepository.load(getApplication<Application>(), raw)
        }
        _matchState.update { state ->
            if (state.songId != raw.id) {
                state
            } else {
                state.copy(
                    lyricsDoc = saved?.lyricsDoc,
                    lyricsLoading = false,
                    savedMatch = saved,
                )
            }
        }
    }

    /** 取某个作用域的手动顺序（第一次用到才从偏好里读），返回常驻内存的可变表 */
    private fun manualOrderFor(scope: String): MutableList<Long> =
        manualOrders.getOrPut(scope) { preferences.manualOrderFor(scope).toMutableList() }

    /** 当前视图（「全部」或当前歌单）的手动顺序 */
    private fun currentManualOrder(): MutableList<Long> = manualOrderFor(manualOrderScope)

    /**
     * 让**当前作用域**的手动顺序覆盖到刚扫到的歌曲：新歌按名称追加在末尾，
     * 已删除 / 已移出歌单的 id 清掉。这样用户没手动排过的时候，手动模式也是一个
     * 合理的初始顺序。
     *
     * [all] 是整份媒体库；真正参与同步的只有当前视图看得见的那些歌：
     * 「全部」作用域用整个媒体库，歌单作用域只维护歌单里那些歌 —— 否则每个歌单
     * 都会存下全库的 id，既浪费空间，顺序也会被无关的歌带着走。
     */
    private fun syncManualOrder(all: List<Song>) {
        val state = _library.value
        val scope = manualOrderScope
        val playlistIds = state.activePlaylistId
            ?.let { active -> state.playlists.firstOrNull { it.id == active }?.songIds }
            ?.toHashSet()
        val scoped = if (playlistIds == null) all else all.filter { it.id in playlistIds }
        // 空歌单 / 还没扫描出结果时什么都不做，别把已有顺序清空
        if (scoped.isEmpty()) return

        val order = manualOrderFor(scope)
        val validIds = scoped.mapTo(HashSet()) { it.id }
        val removed = order.removeAll { it !in validIds }

        val known = order.toHashSet()
        val added = scoped.asSequence()
            .filter { it.id !in known }
            // 同理不用 sortedBy { it.title.lowercase() }：每次比较一个字符串
            .sortedWith { a, b -> a.title.compareTo(b.title, ignoreCase = true) }
            .map { it.id }
            .toList()
        if (added.isNotEmpty()) order.addAll(added)

        if (removed || added.isNotEmpty()) preferences.setManualOrderFor(scope, order)
    }

    /**
     * 把"当前队列 + 播到第几首"写进偏好设置。
     *
     * 每次切歌写一次，代价是可以接受的（一首歌才一次），换来的好处是
     * 进程被系统杀掉之后还能把队列恢复出来 —— 否则桌面插件的按钮会对一个空队列下命令。
     */
    private fun persistQueueIndex() {
        val controller = connection.controller ?: return
        if (controller.mediaItemCount == 0) return

        val ids = (0 until controller.mediaItemCount).mapNotNull { index ->
            controller.getMediaItemAt(index).mediaId.toLongOrNull()
        }
        if (ids.isEmpty()) return

        preferences.queueSongIds = ids
        preferences.queueIndex = controller.currentMediaItemIndex.coerceAtLeast(0)
    }

    /**
     * 歌曲被删掉后，把歌单里失效的 id 清掉，避免歌单里挂着永远播不了的条目。
     */
    private fun dropMissingSongsFromPlaylists(all: List<Song>) {
        val validIds = all.mapTo(HashSet()) { it.id }
        var changed = false
        val cleaned = _library.value.playlists.map { playlist ->
            val kept = playlist.songIds.filter { it in validIds }
            if (kept.size != playlist.songIds.size) {
                changed = true
                playlist.copy(songIds = kept)
            } else {
                playlist
            }
        }
        if (!changed) return
        preferences.playlists = cleaned
        _library.update { it.copy(playlists = cleaned) }
    }

    /** 按 扫描范围 -> 搜索词 -> 排序 重新算出展示列表 */
    private fun recompute() {
        val state = _library.value
        val query = state.query.trim()

        // 只看某个歌单时，按歌单里的 id 过滤；歌单里已经不存在的歌（被删了/不在扫描范围）自动忽略
        val playlistSongIds = state.activePlaylistId
            ?.let { active -> state.playlists.firstOrNull { it.id == active }?.songIds }
            ?.toHashSet()

        val filtered = state.allSongs.filter { song ->
            val folderOk = !state.folderFilterEnabled || song.folderKey in state.selectedFolders
            val playlistOk = playlistSongIds == null || song.id in playlistSongIds
            val queryOk = query.isEmpty() ||
                song.title.contains(query, ignoreCase = true) ||
                song.artist?.contains(query, ignoreCase = true) == true ||
                song.album?.contains(query, ignoreCase = true) == true
            folderOk && playlistOk && queryOk
        }

        // 三种排序都用 sortedWith + compareTo，不用 sortedBy/compareBy：
        // 后者会把选择器的返回值装箱，标题那一项还会为**每一次比较**新建一个
        // lowercase() 字符串。排序是 N log N，几千首歌就是几万次分配，全部堆在
        // 主线程上（scope 是 Dispatchers.Main.immediate）扫描刚结束的那一瞬间，
        // 正好砸在用户开始拖列表的时候。
        // String.compareTo(other, ignoreCase = true) 与 Long.compareTo 都不分配。
        val ordered = when (state.sortMode) {
            SortMode.TITLE -> filtered.sortedWith { a, b ->
                a.title.compareTo(b.title, ignoreCase = true)
            }

            SortMode.DATE_ADDED -> filtered.sortedWith { a, b ->
                a.dateAddedMs.compareTo(b.dateAddedMs)
            }

            SortMode.MANUAL -> {
                // 手动顺序是每个视图各自一份的：全部 / 每个歌单互不影响
                val orderIndex = currentManualOrder()
                    .withIndex()
                    .associate { (index, id) -> id to index }
                filtered.sortedWith { a, b ->
                    val byOrder = (orderIndex[a.id] ?: Int.MAX_VALUE)
                        .compareTo(orderIndex[b.id] ?: Int.MAX_VALUE)
                    if (byOrder != 0) {
                        byOrder
                    } else {
                        a.title.compareTo(b.title, ignoreCase = true)
                    }
                }
            }
        }

        // 手动顺序自带方向，不再额外反转
        val displayed = if (state.sortMode == SortMode.MANUAL || state.sortAscending) {
            ordered
        } else {
            ordered.reversed()
        }

        _library.update { it.copy(songs = displayed) }
    }

    fun setQuery(query: String) {
        _library.update { it.copy(query = query) }
        recompute()
    }

    /** 设置默认主题色（只在歌曲没有封面时生效） */
    fun setDefaultAccent(argb: Int?) {
        preferences.defaultAccentArgb = argb
        _library.update { it.copy(defaultAccentArgb = argb) }
    }

    /** 显示/隐藏歌曲详细信息（码率、采样率等） */
    fun setShowSongDetails(show: Boolean) {
        preferences.showSongDetails = show
        _library.update { it.copy(showSongDetails = show) }
    }

    /** 只看某个歌单；传 null 表示看全部 */
    fun setActivePlaylist(playlistId: Long?) {
        // 用户点了哪个歌单，就是"现在停留在这里"：立刻落盘，冷启动才知道该回哪。
        // 传 null（「全部」）时写哨兵 -1，读出来就是"没有歌单"。
        preferences.activePlaylistId = playlistId ?: NO_ACTIVE_PLAYLIST_ID
        applyActivePlaylist(playlistId)
    }

    /**
     * 切换当前歌单的公共部分：更新状态 + 补齐当前作用域的手动顺序 + 重算列表。
     *
     * 用户点歌单（[setActivePlaylist]）和冷启动恢复（[restoreActivePlaylistOnce]）都走这里，
     * 保证两条路的副作用完全一致 —— 尤其是 per-scope 手动顺序的同步不能漏。
     */
    private fun applyActivePlaylist(playlistId: Long?) {
        _library.update { it.copy(activePlaylistId = playlistId) }
        // 切到另一个作用域：它的顺序可能从来没排过（新歌单 / 第一次进），
        // 这里先补齐并落盘，手动模式下才有可用的顺序；已经排过的歌单顺序原样保留。
        syncManualOrder(_library.value.allSongs)
        recompute()
    }

    // --------------------------------------------------------- 列表落点

    /**
     * 上次离开时列表停在的位置（首项下标, 首项已滚出的像素），给界面做首次组合的初始值。
     *
     * 界面只在启动后的**第一次组合**里读它一次；之后的落盘由 [rememberListPosition] 负责，
     * 不会反过来再喂回 `rememberLazyListState`（那会让每次保存都把列表弹回去）。
     */
    fun savedListPosition(): Pair<Int, Int> =
        preferences.listFirstVisibleIndex to preferences.listFirstVisibleScrollOffset

    /**
     * 列表滚到新位置时调用（界面用 `snapshotFlow` 上报每次变化）。
     *
     * 滚动时这个回调每帧都可能被调，直接写 SharedPreferences 太浪费，所以做 [LIST_POSITION_DEBOUNCE_MS]
     * 防抖：每次取消上一个任务，停下来之后才真正落盘。用户切歌、切歌单都不需要特殊处理 ——
     * 列表本身的位置变了，这里自然会把"新的停留点"记下来。
     *
     * 进程被系统直接杀掉时这里当然来不及跑，但 400ms 的窗口足够小，正常退出还会由
     * [onCleared] 立刻补写一次。
     */
    fun rememberListPosition(index: Int, offset: Int) {
        pendingListFirstVisibleIndex = index
        pendingListFirstVisibleOffset = offset
        listPositionPersistJob?.cancel()
        listPositionPersistJob = scope.launch {
            delay(LIST_POSITION_DEBOUNCE_MS)
            preferences.listFirstVisibleIndex = index
            preferences.listFirstVisibleScrollOffset = offset
        }
    }

    /**
     * 用当前选中的歌曲新建歌单（[songIds] 为空时只建一个空歌单）。
     * 返回新歌单的 id。名称会去掉首尾空格，空名回退成"新建歌单"。
     */
    fun createPlaylist(name: String, songIds: List<Long>): Long {
        val cleanName = name.trim().ifEmpty { "新建歌单" }
        val playlists = _library.value.playlists.toMutableList()
        // 用当前最大 id + 1，避免和已存在的撞号
        val newId = (playlists.maxOfOrNull { it.id } ?: 0L) + 1L
        playlists += Playlist(id = newId, name = cleanName, songIds = songIds.distinct())
        applyPlaylists(playlists)
        return newId
    }

    /** 把歌曲加入歌单（已经在里面的不重复加） */
    fun addSongsToPlaylist(playlistId: Long, songIds: List<Long>) {
        val playlists = _library.value.playlists.map { playlist ->
            if (playlist.id == playlistId) {
                playlist.copy(songIds = (playlist.songIds + songIds).distinct())
            } else {
                playlist
            }
        }
        applyPlaylists(playlists)
    }

    /** 把歌曲从歌单里移除 */
    fun removeSongsFromPlaylist(playlistId: Long, songIds: List<Long>) {
        val removing = songIds.toHashSet()
        val playlists = _library.value.playlists.map { playlist ->
            if (playlist.id == playlistId) {
                playlist.copy(songIds = playlist.songIds.filterNot { it in removing })
            } else {
                playlist
            }
        }
        applyPlaylists(playlists)
    }

    fun renamePlaylist(playlistId: Long, name: String) {
        val cleanName = name.trim().ifEmpty { return }
        val playlists = _library.value.playlists.map { playlist ->
            if (playlist.id == playlistId) playlist.copy(name = cleanName) else playlist
        }
        applyPlaylists(playlists)
    }

    fun deletePlaylist(playlistId: Long) {
        val playlists = _library.value.playlists.filterNot { it.id == playlistId }
        // 这个歌单自己的手动顺序一起丢掉：作用域是 "playlist:<id>"，删掉之后再也没有
        // 任何视图会读它，留着只是 JSON 里的孤儿条目（也不会串到别的视图去）
        forgetManualOrderForPlaylist(playlistId)
        // 正在看这个歌单时，删掉后自动退回"全部"
        if (_library.value.activePlaylistId == playlistId) {
            _library.update { it.copy(activePlaylistId = null) }
            // 磁盘上也不能再留着"停留在已删除的歌单"：否则每次冷启动都要靠
            // "这个 id 不存在"的兜底判断才退回「全部」。
            preferences.activePlaylistId = NO_ACTIVE_PLAYLIST_ID
        }
        // 统一走 applyPlaylists：落盘 + 更新状态 + 按新作用域补齐顺序 + 重算列表
        applyPlaylists(playlists)
    }

    /** 删掉某个歌单的手动顺序（内存缓存 + 磁盘），不碰其他作用域 */
    private fun forgetManualOrderForPlaylist(playlistId: Long) {
        val scope = "playlist:$playlistId"
        manualOrders.remove(scope)
        preferences.setManualOrderFor(scope, emptyList())
    }

    /** 歌单改动统一走这里：落盘 + 更新状态 + 补齐当前作用域的手动顺序 + 重算列表 */
    private fun applyPlaylists(playlists: List<Playlist>) {
        preferences.playlists = playlists
        _library.update { it.copy(playlists = playlists) }
        // 歌单内容变了：当前视图（很可能就是这个歌单）的手动顺序要跟着补新歌 / 删旧歌
        syncManualOrder(_library.value.allSongs)
        recompute()
    }

    fun setSortMode(mode: SortMode, ascending: Boolean) {
        preferences.sortMode = mode
        preferences.sortAscending = ascending
        _library.update {
            it.copy(sortMode = mode, sortAscending = ascending, manualEditing = false)
        }
        recompute()
    }

    /** 进入手动排序：列表变成可长按拖动；同时退出多选，避免两种模式打架 */
    fun startManualSort() {
        preferences.sortMode = SortMode.MANUAL
        _library.update {
            it.copy(
                sortMode = SortMode.MANUAL,
                manualEditing = true,
                selectionMode = false,
                selectedSongIds = emptySet(),
            )
        }
        recompute()
    }

    /** 结束手动排序：顺序保留，退出拖动状态 */
    fun finishManualSort() {
        commitManualOrder()
        _library.update { it.copy(manualEditing = false) }
    }

    /**
     * 拖动排序：把 [draggedId] 插到 [targetId] 当前所在的位置。
     *
     * 拖动时每跨过一行就会调用一次，所以这里刻意不做整表重算、也不写磁盘，
     * 只改内存里的展示列表和手动顺序，松手时再由 [commitManualOrder] 落盘。
     */
    fun moveSongTo(draggedId: Long, targetId: Long) {
        val displayed = _library.value.songs.toMutableList()
        val from = displayed.indexOfFirst { it.id == draggedId }
        val to = displayed.indexOfFirst { it.id == targetId }
        if (from < 0 || to < 0 || from == to) return

        displayed.add(to, displayed.removeAt(from))

        // 用"当前显示顺序 + 没显示出来的歌曲原顺序"重建**当前作用域**的手动顺序，
        // 这样即使开着搜索或只扫描了部分文件夹，也不会把没显示的歌曲搞乱；
        // 也只动这个作用域 —— 其他歌单和「全部」的顺序一点不变。
        val order = currentManualOrder()
        val displayedIds = displayed.mapTo(HashSet()) { it.id }
        val next = displayed.map { it.id } + order.filter { it !in displayedIds }
        order.clear()
        order.addAll(next)

        _library.update { it.copy(sortMode = SortMode.MANUAL, songs = displayed) }
    }

    /** 把当前作用域的手动顺序写进 SharedPreferences */
    fun commitManualOrder() {
        preferences.setManualOrderFor(manualOrderScope, currentManualOrder())
        preferences.sortMode = SortMode.MANUAL
    }

    // -------------------------------------------------------- 扫描范围

    fun setFolderSelected(folderKey: String, selected: Boolean) {
        val allKeys = _library.value.folders.mapTo(HashSet()) { it.key }
        if (allKeys.isEmpty()) return

        val current = if (_library.value.folderFilterEnabled) {
            _library.value.selectedFolders.toMutableSet()
        } else {
            allKeys.toMutableSet()
        }
        if (selected) current += folderKey else current -= folderKey

        // 全部勾选等价于不限制，直接关掉过滤，避免存一份没意义的全集
        val scanningAll = current.size == allKeys.size && current.containsAll(allKeys)

        preferences.folderFilterEnabled = !scanningAll
        preferences.selectedFolders = current
        _library.update {
            it.copy(folderFilterEnabled = !scanningAll, selectedFolders = current)
        }
        recompute()
    }

    fun scanAllFolders() {
        preferences.folderFilterEnabled = false
        preferences.selectedFolders = emptySet()
        _library.update { it.copy(folderFilterEnabled = false, selectedFolders = emptySet()) }
        recompute()
    }

    // ------------------------------------------------------------ 多选

    fun startSelection(songId: Long) {
        _library.update { it.copy(selectionMode = true, selectedSongIds = setOf(songId)) }
    }

    fun toggleSelection(songId: Long) {
        val current = _library.value.selectedSongIds
        val next = if (songId in current) current - songId else current + songId
        _library.update { it.copy(selectionMode = next.isNotEmpty(), selectedSongIds = next) }
    }

    fun selectAllVisible() {
        _library.update { it.copy(selectedSongIds = it.songs.mapTo(HashSet()) { song -> song.id }) }
    }

    fun clearSelection() {
        _library.update { it.copy(selectionMode = false, selectedSongIds = emptySet()) }
    }

    // ------------------------------------------------------------ 删除

    fun requestDeleteSelection() {
        val selected = _library.value.allSongs.filter { it.id in _library.value.selectedSongIds }
        if (selected.isEmpty()) return
        pendingDeleteSongs = selected
        _pendingDelete.value = selected
    }

    /** 界面已经拿去发起删除请求了，清掉状态避免重复触发；结果由 onDeleteResult 收尾 */
    fun consumeDeleteRequest() {
        _pendingDelete.value = emptyList()
    }

    /** 系统确认框的结果（或低版本直接删除的结果） */
    fun onDeleteResult(success: Boolean) {
        val deleted = pendingDeleteSongs
        pendingDeleteSongs = emptyList()
        _pendingDelete.value = emptyList()
        if (!success || deleted.isEmpty()) return

        removeDeletedFromQueue(deleted.mapTo(HashSet()) { it.id })
        clearSelection()
        // 删除改变了媒体库。先把缓存里的指纹抹掉（用 UNKNOWN 覆盖写一次），再去重新扫描。
        // 顺序不能反，而且必须等写盘完成：
        //  - 若这次扫描失败（没权限 / MediaStore 异常），或者期间进程被杀，磁盘上留下的是
        //    "旧歌单 + 未知指纹"：UNKNOWN 永远不会通过下面的指纹判断，所以用户下一次
        //    手动扫盘（下拉刷新）一定会真的去扫，被删掉的歌也就一定能清掉。
        //    （冷启动已经不自动扫盘了，所以这种情况下要等用户下拉一次，而不是下次启动就好。）
        //  - 反过来先扫描再抹指纹，一旦扫描失败，磁盘上仍是"旧歌单 + 能对上的旧指纹"，
        //    之后连手动扫盘都会被指纹判断挡住，被删掉的歌就再也删不掉了。
        scope.launch {
            // 删掉的歌曲：立刻 best-effort 清掉它们的匹配文件（歌词 + 信息覆盖 + 封面）。
            // 后面的强制扫描还会按扫描结果再 prune 一次；这里先清是为了「媒体库里已经没有歌了」
            // 这种扫到空表、prune 又不敢删的边界情况，文件也不会留下来。
            deleted.forEach { song ->
                val raw = rawSongs.firstOrNull { it.id == song.id } ?: song
                runMatchCall {
                    MatchRepository.clear(getApplication<Application>(), raw)
                }
            }

            // 缓存只存原始扫描结果：allSongs 可能是套了歌曲信息覆盖的显示用列表
            val rawForCache = rawSongs.ifEmpty { _library.value.allSongs }
            LibraryCache.save(
                getApplication<Application>(),
                rawForCache,
                MediaStoreFingerprint.UNKNOWN,
            )
            // 内存里那份（为了"手动扫描秒回"而留着的）指纹也要一起作废：
            // 否则媒体库刚被删过、而 fingerprint 碰巧还是旧值时，扫描会被跳过，
            // 已经删掉的歌又回到列表里。删歌必须真扫，所以这里走 forceScan。
            cachedFingerprint = null
            loadLibrary(forceScan = true)
        }
    }

    /**
     * Android 10 及以下没有 createDeleteRequest，只能直接删：
     * 9 及以下需要 WRITE_EXTERNAL_STORAGE；10 可能抛 RecoverableSecurityException，这里按失败处理。
     */
    fun deleteDirectly(uris: List<Uri>) {
        scope.launch {
            val anyDeleted = withContext(Dispatchers.IO) {
                var any = false
                uris.forEach { uri ->
                    try {
                        if (getApplication<Application>().contentResolver.delete(uri, null, null) > 0) {
                            any = true
                        }
                    } catch (_: Throwable) {
                        // 权限不足或文件被占用；下面统一报失败
                    }
                }
                any
            }
            if (!anyDeleted) {
                Toast.makeText(
                    getApplication<Application>(),
                    R.string.delete_failed,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            onDeleteResult(anyDeleted)
        }
    }

    private fun removeDeletedFromQueue(deletedIds: Set<Long>) {
        val controller = connection.controller ?: return
        // 倒着删，避免索引位移
        for (index in controller.mediaItemCount - 1 downTo 0) {
            val id = controller.getMediaItemAt(index).mediaId.toLongOrNull()
            if (id != null && id in deletedIds) controller.removeMediaItem(index)
        }
    }

    override fun onCleared() {
        // 防抖任务很可能还没等到 400ms 就被取消；退出前把最后看到的位置立刻补写一次。
        // best-effort：进程被系统直接杀掉时 onCleared 根本不会跑，那种情况只能靠 400ms 的防抖。
        listPositionPersistJob?.cancel()
        preferences.listFirstVisibleIndex = pendingListFirstVisibleIndex
        preferences.listFirstVisibleScrollOffset = pendingListFirstVisibleOffset

        connection.controller?.removeListener(playerListener)
        scope.cancel()
        connection.release()
        super.onCleared()
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 500L

        /**
         * 播放进度落盘的最小间隔。
         *
         * [syncPlayback] 在播放中每 500ms 跑一次，每次都写 SharedPreferences 太浪费；
         * 5 秒一次足以让冷启动恢复到"大致同一处"，而切歌/暂停/停止时另有立即写入，
         * 那些才是真正需要精确的时刻。
         */
        const val POSITION_PERSIST_INTERVAL_MS = 5_000L

        /** 列表落点的落盘防抖：滚动停下来这么久才写一次 */
        const val LIST_POSITION_DEBOUNCE_MS = 400L

        /** 必须和 [LibraryPreferences] 里 `activePlaylistId` 的「全部」哨兵一致 */
        const val NO_ACTIVE_PLAYLIST_ID = -1L
    }
}
