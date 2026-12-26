package com.yinxia.music.data

/**
 * 一条「候选匹配」：一次网易云搜索拿到的全部信息，用户从中挑一部分应用。
 *
 * 歌词和歌曲信息（歌名/歌手/专辑/封面）以前是两套模型、两套仓库、两次搜索；现在合成这一条。
 * id 带源前缀（`netease:<song id>`），描述的是远端那首歌的样子，和本地 [Song] 解耦。
 */
data class SongMatch(
    val id: String,
    val trackName: String,
    val artistName: String,
    val albumName: String? = null,
    val coverUrl: String? = null,
    val durationSeconds: Int? = null,
    /** LRC 原文（含时间戳）；纯音乐/未收录时搜索阶段就被丢弃，不会是空白 */
    val syncedLyrics: String? = null,
    /** 和原文时间戳一一对应的译文 LRC；null = 这份候选没有译文 */
    val translatedLyrics: String? = null,
)

/** 用户在一次匹配里勾选要应用哪些字段。歌词和歌曲信息互不影响，只改勾上的那几项。 */
enum class MatchField { LYRICS, TITLE, ARTIST, ALBUM, COVER }

/**
 * 用户为某首本地歌曲确认过的歌曲信息覆盖。
 *
 * 只保存「显示层」的字段，音频文件和 MediaStore 的原始标签都不改；没有覆盖到的字段为 null。
 * [originalTitle] / [originalArtist] 是保存那一刻本地歌曲的原始标题/歌手（也就是存储键里的
 * 原始身份）：MediaStore 的 id 在重新扫描后可能被别的文件复用，读取时会拿这两个值再校验一次。
 */
data class MetadataOverride(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val coverFile: String? = null,
    val originalTitle: String = "",
    val originalArtist: String? = null,
) {
    /** 四个显示字段都为 null 时，这份覆盖没有任何实际内容，不应该当作「当前生效」 */
    val isEmpty: Boolean
        get() = title == null && artist == null && album == null && coverFile == null
}

/**
 * 从本地读回来的一首歌曲的匹配。
 *
 * [lyrics] 是保存下来的歌词候选（id + LRC 原文/译文），[lyricsDoc] 是解析后的可显示文档；
 * [metadata] 是已应用的歌曲信息覆盖；[metadataCandidateId] 是最后一次贡献信息的候选 id
 * （只用于界面上的「当前使用」标记）。两者可以来自不同的候选：只重配歌词不会动信息，反之亦然。
 */
data class SavedMatch(
    val lyrics: SongMatch? = null,
    val lyricsDoc: LyricsDoc? = null,
    val metadata: MetadataOverride? = null,
    val metadataCandidateId: String? = null,
) {
    /** 是否有一份当前生效的歌曲信息覆盖（歌词可以单独存在，两者互不代表） */
    val hasMetadataOverride: Boolean
        get() = metadata != null
}

/** 一行带时间戳的歌词；[translation] 是这句对应的译文，没有就是 null（界面只显示原文行） */
data class LyricsLine(val timeMs: Long, val text: String, val translation: String? = null)

/**
 * 解析后的歌词文档。
 *
 * 用 sealed interface 而不是「一个 data class 加一堆可空字段」：界面里的 when 分支必须写全，
 * 将来加第三种形态（比如逐字歌词）时，编译器会把所有漏掉的地方都点出来。
 */
sealed interface LyricsDoc {
    /** 带时间戳，可以逐行高亮并自动滚动 */
    data class Synced(val lines: List<LyricsLine>) : LyricsDoc

    /** 只有纯文本 */
    data class Plain(val text: String) : LyricsDoc
}
