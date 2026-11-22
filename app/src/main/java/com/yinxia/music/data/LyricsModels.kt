package com.yinxia.music.data

/**
 * 一份"候选歌词"：来自某个歌词源，还没被用户确认。
 *
 * 刻意和 [Song] 解耦：这里描述的是"远端那首歌的样子"，id 也带源前缀（如 `netease:123`），
 * 因为同一首本地歌曲在换源之后可能有完全不同的 id，而 UI 只是拿 id 判断"哪一条是当前在用的"。
 */
data class LyricsCandidate(
    val id: String,
    val trackName: String,
    val artistName: String,
    val albumName: String?,
    val durationSeconds: Int?,
    val syncedLyrics: String?,
    val plainLyrics: String?,
    val source: String,
    /**
     * 和 [syncedLyrics] 时间戳一一对应的译文 LRC（当前只来自网易云 `tlyric`）。
     * null = 这份候选没有译文，界面上就只显示原文。
     */
    val translatedLyrics: String? = null,
)

/** 一行带时间戳的歌词；[translation] 是这句对应的译文，没有就是 null（界面只显示原文行） */
data class LyricsLine(val timeMs: Long, val text: String, val translation: String? = null)

/**
 * 解析后的歌词文档。
 *
 * 用 sealed interface 而不是"一个 data class 加一堆可空字段"：界面里的 when 分支必须写全，
 * 将来加第三种形态（比如逐字歌词）时，编译器会把所有漏掉的地方都点出来。
 */
sealed interface LyricsDoc {
    /** 带时间戳，可以逐行高亮并自动滚动 */
    data class Synced(val lines: List<LyricsLine>) : LyricsDoc

    /** 只有纯文本 */
    data class Plain(val text: String) : LyricsDoc
}
