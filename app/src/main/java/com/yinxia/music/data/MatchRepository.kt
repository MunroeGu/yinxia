package com.yinxia.music.data

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Process
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * 匹配仓库：歌词和歌曲信息共用的一套「搜索 → 选候选 → 应用勾选字段 → 本地保存」逻辑。
 *
 * 合并了原来的 LyricsRepository 和 MetadataRepository：两者用的是同一个网易云网页端接口
 * （同样的 UA + Referer），以前一次匹配要分别搜两遍、存两份、读两份；现在只搜索一次。
 *
 * 数据层分工：
 *  - [search] 联网 + 解析，任何异常都收敛成空表，绝不把网络错误抛到界面上；
 *  - [parse] 纯内存的 LRC 解析，非挂起、不做 IO；
 *  - [apply] 只落盘用户勾选的字段（[MatchField]），没勾的字段原样保留；
 *  - [load] / [loadOverrides] / [clearLyrics] / [clearMetadata] / [clear] / [prune] 只管
 *    filesDir 下 `matches/` 的 JSON 和 `match_covers/` 的封面。
 *
 * 旧版本的 `lyrics/`、`metadata/`、`metadata_covers/` 目录不再读写（文件留在磁盘上也不会导致
 * 崩溃或影响新数据）；格式化后需要重新匹配一次，旧的歌词/歌曲信息覆盖不会自动迁移。
 *
 * **存储键**：文件名和内容身份都基于「原始歌曲」（未经歌曲信息覆盖的 [Song]），
 * 而不是界面上显示的 [Song]。调用方必须传入原始歌曲（PlayerViewModel 会从 rawSongs 里取）。
 * 否则用户一旦覆盖了歌名/歌手，下一次按新标题算出来的键就找不到已经匹配好的歌词了。
 */
object MatchRepository {

    // ---- 匹配源（非官方接口，改源只改这一段）------------------------------------------

    /** 搜索：`?s=<关键词>&type=1&limit=n`，返回歌曲列表，不含歌词，也不含封面 picUrl */
    private const val SEARCH_BASE = "https://music.163.com/api/search/get/web"

    /** 批量详情：`?ids=[id1,id2]`，返回 `songs[].album.picUrl`（搜索接口实测只给 picId） */
    private const val DETAIL_BASE = "https://music.163.com/api/song/detail"

    /** 单曲歌词：`?id=<songId>&lv=1&kv=1&tv=-1`。原文在 `lrc.lyric`，译文在 `tlyric.lyric` */
    private const val LYRIC_BASE = "https://music.163.com/api/song/lyric"

    /** 这个接口对浏览器 UA + Referer 有校验，缺了会返回错误页而不是 JSON */
    private const val USER_AGENT = "Mozilla/5.0"
    private const val REFERER = "https://music.163.com/"

    /** 候选 id 的源前缀，同时用于回查远程 id（`netease:123` → 123） */
    private const val SOURCE = "netease"

    /** 网络超时：移动网络下 10s 还没连上/读完，就当这次请求失败 */
    private const val TIMEOUT_MS = 10_000

    /** 搜索接口一次最多要几条（这个接口 limit 上限是 100，10 条够挑了） */
    private const val SEARCH_LIMIT = 10

    /** 最多为几条搜索命中回查歌词。歌词是第二条请求，条数直接等于面板的等待时长 */
    private const val MAX_LYRIC_FETCH = 5

    /** 有歌词的候选最多留几条，再多用户也挑不动 */
    private const val MAX_RESULTS = 5

    /** 时长匹配的容忍度（秒）：同名不同版本（live/伴奏）通常差得比这个多 */
    private const val DURATION_TOLERANCE_S = 5L

    /** 原文/译文按时间戳对齐的容差（毫秒）：多数文件精确相等，少数会差几毫秒 */
    private const val TRANSLATION_TOLERANCE_MS = 120L

    // ---- 本地存储 ---------------------------------------------------------------------

    /** 一首歌一份 JSON：歌词和歌曲信息都在这一个文件里 */
    private const val DIR_NAME = "matches"

    /** 应用过的封面文件；文件名 `<songId>_<title|artist hash>.img` */
    internal const val COVER_DIR_NAME = "match_covers"

    private const val FILE_VERSION = 2

    // ---- 面板候选封面的内存缓存 --------------------------------------------------------

    private const val PREVIEW_CACHE_SIZE = 48
    private const val PREVIEW_TARGET_PX = 160
    private val previewCache = LruCache<String, ImageBitmap>(PREVIEW_CACHE_SIZE)

    // ===================================================================================
    // 对外接口
    // ===================================================================================

    /**
     * 联网按歌名（+ 歌手）搜索：一次搜索 + 一次（按需）批量详情补封面 + 最多 5 条顺序歌词请求。
     *
     * 歌词原文为空的候选（纯音乐/未收录）直接丢掉，不留一条点进去没有词的候选。
     * 搜索接口偶尔会把同一首歌返回两次，按 id 去重。任何网络/解析异常都收敛成空表。
     *
     * [song] 用原始歌曲（原始歌名/歌手）做搜索词和匹配度打分。
     */
    suspend fun search(context: Context, song: Song): List<SongMatch> = withContext(Dispatchers.IO) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)

        val raw = runCatching { request(searchUrl(song)) }.getOrNull() ?: return@withContext emptyList()
        val rows = runCatching { parseCandidates(raw) }.getOrDefault(emptyList())
        if (rows.isEmpty()) return@withContext emptyList()

        val result = ArrayList<SongMatch>(MAX_RESULTS)
        for (row in rows.take(MAX_LYRIC_FETCH)) {
            val remoteId = remoteIdOf(row) ?: continue
            // 一次只取一首：这是网页端自用的接口，并发一批请求容易被限流/风控。
            // 顺序取几条大约一秒出头，面板上反正也是转圈状态。
            val lyrics = runCatching { fetchLyrics(remoteId) }.getOrNull()
                ?.takeIf { it.original.isNotBlank() }
                // 原文为空（纯音乐、未收录）就直接丢掉；只有译文、没有原文也按没歌词处理
                ?: continue
            result += row.copy(
                syncedLyrics = lyrics.original,
                translatedLyrics = lyrics.translated?.takeIf { it.isNotBlank() },
            )
            if (result.size >= MAX_RESULTS) break
        }
        if (result.isEmpty()) return@withContext emptyList()

        // 搜索接口实测只给 album.picId（数字），没有 picUrl；用一次 song/detail 批量查
        // 缺封面的候选（最多 5 个 id，不是每首歌一条）。失败就当没有封面。
        val missingCoverIds = result.asSequence()
            .filter { it.coverUrl == null }
            .mapNotNull { remoteIdOf(it) }
            .toList()
        val coverUrls: Map<Long, String> = if (missingCoverIds.isEmpty()) {
            emptyMap()
        } else {
            runCatching { fetchCoverUrls(missingCoverIds) }.getOrDefault(emptyMap())
        }

        result.map { match ->
            if (match.coverUrl != null) {
                match
            } else {
                match.copy(coverUrl = remoteIdOf(match)?.let(coverUrls::get))
            }
        }
            .distinctBy { it.id }
            .sortedWith(compareByDescending<SongMatch> { score(it, song) })
    }

    /**
     * 把候选解析成可显示的歌词文档。非挂起、不做 IO，选完候选立刻能显示，不用等落盘。
     *
     * 优先同步歌词：能逐行高亮 + 自动滚动。译文按时间戳挂到原文行上；
     * 没有时间戳的 LRC 退回纯文本；连正文都没有才返回 null（界面显示「还没歌词」）。
     */
    fun parse(match: SongMatch): LyricsDoc? {
        val synced = match.syncedLyrics
        if (!synced.isNullOrBlank()) {
            val lines = parseLrc(synced)
            if (lines.isNotEmpty()) {
                val translations = match.translatedLyrics
                    ?.takeIf { it.isNotBlank() }
                    ?.let { parseLrc(it) }
                    .orEmpty()
                val merged = if (translations.isEmpty()) lines else mergeTranslations(lines, translations)
                return LyricsDoc.Synced(merged)
            }
            // 有原文但一条带时间戳的行都解析不出来（极少见的纯文本 LRC）：按纯文本显示，
            // 否则用户选了候选却看到「还没歌词」。界面上的「纯文本」标签也是指这种情况。
            val plain = synced.lineSequence()
                .map { TAG_REGEX.replace(it, "").trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
            if (plain.isNotBlank()) return LyricsDoc.Plain(plain)
        }
        return null
    }

    /**
     * 应用用户勾选的字段。
     *
     * 只改 [fields] 里包含的字段：只勾歌词时歌曲信息段原样保留，只勾封面时歌名/歌手/专辑和
     * 已保存的歌词都不动。选「封面」时会下载封面；下载失败保留旧封面（best-effort），
     * 其余已勾字段照常保存。写盘失败会抛异常（ViewModel 提示用户）。
     *
     * @param song 原始歌曲（存储键），不是界面上已经套过覆盖的 Song
     */
    suspend fun apply(
        context: Context,
        song: Song,
        match: SongMatch,
        fields: Set<MatchField>,
    ) {
        if (fields.isEmpty()) return
        withContext(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)

            val dir = matchesDir(context)
            if (!dir.isDirectory && !dir.mkdirs()) error("无法创建匹配目录：$dir")

            val file = fileFor(context, song)
            val existing = readFor(context, song)
            var lyrics = existing?.lyrics
            var metadataCandidateId = existing?.metadataCandidateId
            var metadata = existing?.metadata?.let { sanitizeMetadata(context, it) }?.takeUnless { it.isEmpty }

            if (MatchField.LYRICS in fields) {
                lyrics = match
            }

            if (fields.any { it != MatchField.LYRICS }) {
                var next = metadata ?: MetadataOverride(
                    originalTitle = song.title,
                    originalArtist = song.artist,
                )
                if (MatchField.TITLE in fields) {
                    next = next.copy(title = match.trackName.trim().takeIf { it.isNotEmpty() })
                }
                if (MatchField.ARTIST in fields) {
                    next = next.copy(artist = match.artistName.trim().takeIf { it.isNotEmpty() })
                }
                if (MatchField.ALBUM in fields) {
                    next = next.copy(album = match.albumName?.trim()?.takeIf { it.isNotEmpty() })
                }
                if (MatchField.COVER in fields) {
                    val url = match.coverUrl?.trim()?.takeIf { it.isNotEmpty() }
                    if (url == null) {
                        // 候选没有封面：勾了「封面」等价于回到系统封面
                        val old = next.coverFile
                        if (old != null) deleteCoverFile(context, old)
                        next = next.copy(coverFile = null)
                    } else {
                        val downloaded = runCatching { saveCover(context, song, url) }.getOrNull()
                        if (downloaded != null) {
                            val old = next.coverFile
                            next = next.copy(coverFile = downloaded)
                            if (old != null && old != downloaded) deleteCoverFile(context, old)
                        }
                        // 下载失败：保留旧封面，其余勾选字段照常保存
                    }
                }
                metadataCandidateId = match.id
                metadata = next.takeUnless { it.isEmpty }
                if (metadata == null) metadataCandidateId = null
            }

            if (lyrics == null && metadata == null) {
                runCatching { file.delete() }
                deleteStaleMatchesForSameSong(context, song, keep = file)
                return@withContext
            }

            writeDoc(
                file = file,
                song = song,
                lyrics = lyrics,
                metadataCandidateId = metadataCandidateId,
                metadata = metadata,
            )
            // 同一个 MediaStore id 下旧哈希命名的文件（原始标签变过）一起清掉，避免旧覆盖残留
            deleteStaleMatchesForSameSong(context, song, keep = file)
        }
    }

    /**
     * 读取这首歌已保存的匹配（原始歌曲作为存储键）。
     *
     * 没有保存过、文件损坏、内容身份对不上（id 被别的文件复用）都返回 null。
     * [SavedMatch.metadata] 非空即「歌曲信息覆盖当前生效」。
     */
    suspend fun load(context: Context, song: Song): SavedMatch? = withContext(Dispatchers.IO) {
        val parsed = readFor(context, song) ?: return@withContext null
        val lyrics = parsed.lyrics
        val metadata = parsed.metadata
            ?.let { sanitizeMetadata(context, it) }
            ?.takeUnless { it.isEmpty }
        if (lyrics == null && metadata == null) return@withContext null
        SavedMatch(
            lyrics = lyrics,
            lyricsDoc = lyrics?.let { parse(it) },
            metadata = metadata,
            metadataCandidateId = if (metadata != null) parsed.metadataCandidateId else null,
        )
    }

    /**
     * 扫描匹配目录，返回当前所有有效的歌曲信息覆盖（按歌曲 id 索引），供 ViewModel 映射显示。
     *
     * 文件名哈希、文件里存的 song id、原始标题/歌手之间必须互相对得上；损坏、截断、
     * 对不上的文件直接忽略，绝不让一个坏文件影响其它覆盖。
     */
    suspend fun loadOverrides(context: Context): Map<Long, MetadataOverride> = withContext(Dispatchers.IO) {
        val dir = matchesDir(context)
        if (!dir.isDirectory) return@withContext emptyMap()

        // 同一 id 有多份时（极端情况）优先最新的那份；listFiles 只扫一次。
        val files = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.sortedByDescending { it.lastModified() }
            ?: return@withContext emptyMap()

        val result = HashMap<Long, MetadataOverride>()
        for (file in files) {
            val parsed = runCatching { parseOverrideFile(context, file) }.getOrNull() ?: continue
            if (result.containsKey(parsed.first)) continue
            result[parsed.first] = parsed.second
        }
        result
    }

    /**
     * 只清这首歌的歌词，保留已应用的歌曲信息覆盖（以及封面文件）。
     */
    suspend fun clearLyrics(context: Context, song: Song) {
        withContext(Dispatchers.IO) {
            val file = fileFor(context, song)
            val parsed = readFor(context, song) ?: return@withContext
            val metadata = parsed.metadata?.takeUnless { it.isEmpty }
            if (metadata == null) {
                runCatching { file.delete() }
                return@withContext
            }
            writeDoc(file, song, lyrics = null, metadataCandidateId = parsed.metadataCandidateId, metadata = metadata)
        }
    }

    /**
     * 恢复原信息：只清歌曲信息覆盖及其封面，已保存的歌词不动。
     */
    suspend fun clearMetadata(context: Context, song: Song) {
        withContext(Dispatchers.IO) {
            val file = fileFor(context, song)
            val parsed = readFor(context, song) ?: return@withContext
            parsed.metadata?.coverFile?.let { deleteCoverFile(context, it) }
            val lyrics = parsed.lyrics
            if (lyrics == null) {
                runCatching { file.delete() }
                return@withContext
            }
            writeDoc(file, song, lyrics = lyrics, metadataCandidateId = null, metadata = null)
        }
    }

    /**
     * 删除一首歌的全部匹配（歌词 + 信息覆盖 + 封面），也清掉同一 id 下旧哈希命名的残留文件。
     */
    suspend fun clear(context: Context, song: Song) {
        withContext(Dispatchers.IO) {
            val file = fileFor(context, song)
            val parsed = readFor(context, song)
            parsed?.metadata?.coverFile?.let { deleteCoverFile(context, it) }
            runCatching { file.delete() }
            deleteStaleMatchesForSameSong(context, song, keep = file)
        }
    }

    /**
     * 媒体库扫描后清理已删除歌曲的匹配文件（JSON + 封面），避免它们永远占着磁盘。
     *
     * 只按「文件名里的歌曲 id」判断：不在 [liveSongIds] 里的就是已删除/已移出媒体库的。
     * 调用方只在一次真正的扫描得到非空结果后调用（扫描失败返回空表时不要调用）。
     *
     * @return 是否真的删掉了东西
     */
    suspend fun prune(context: Context, liveSongIds: Set<Long>): Boolean = withContext(Dispatchers.IO) {
        var removed = false

        val dir = matchesDir(context)
        if (dir.isDirectory) {
            val files = dir.listFiles()
                ?.filter { it.isFile && (it.name.endsWith(".json") || it.name.endsWith(".tmp")) }
                .orEmpty()
            for (file in files) {
                val songId = file.name.substringBefore('_', "").toLongOrNull()
                if (songId != null && songId in liveSongIds) continue
                val coverFile = runCatching {
                    readJson(file)?.optJSONObject("metadata")?.optNullableString("coverFile")
                }.getOrNull()
                if (runCatching { file.delete() }.getOrDefault(false)) removed = true
                coverFile?.let { deleteCoverFile(context, it) }
            }
        }

        val coverDir = coversDir(context)
        if (coverDir.isDirectory) {
            val covers = coverDir.listFiles()?.filter { it.isFile }.orEmpty()
            for (cover in covers) {
                val songId = cover.name.substringBefore('_', "").toLongOrNull()
                if (songId != null && songId in liveSongIds) continue
                if (runCatching { cover.delete() }.getOrDefault(false)) removed = true
            }
        }
        removed
    }

    /**
     * 面板里的封面缩略图。网易云图片 CDN 支持 `?param=WxH`，优先要缩略图；
     * 结果放进内存缓存，重复打开面板不再下载。失败返回 null，由界面画占位图标。
     */
    suspend fun loadCoverPreview(url: String, targetPx: Int = PREVIEW_TARGET_PX): ImageBitmap? =
        withContext(Dispatchers.IO) {
            if (url.isBlank()) return@withContext null
            previewCache.get(url)?.let { return@withContext it }

            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            val result = runCatching {
                val bytes = requestBytes(thumbnailUrl(url, targetPx))
                if (bytes.isEmpty()) return@runCatching null

                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, targetPx)
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
            }.getOrNull() ?: return@withContext null

            previewCache.put(url, result)
            result
        }

    // ===================================================================================
    // 网络（搜索 / 详情 / 歌词 / 封面）
    // ===================================================================================

    /** 搜索关键词：这个接口只有一个 `s` 参数，歌名和歌手得拼成一个字符串 */
    private fun searchUrl(song: Song): String {
        val query = buildString {
            append(song.title)
            val artist = song.artist?.trim().orEmpty()
            if (artist.isNotEmpty()) {
                append(' ')
                append(artist)
            }
        }
        // URLEncoder 把空格编成 '+'，这个接口按 %20 处理更稳（'+' 有被当成字面量的历史问题）
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return "$SEARCH_BASE?csrf_token=&s=$encoded&type=1&offset=0&total=true&limit=$SEARCH_LIMIT"
    }

    /** 批量详情地址。方括号编码成 %5B/%5D 也照样可用（和旧 MetadataRepository 一样） */
    private fun songDetailUrl(remoteIds: List<Long>): String =
        "$DETAIL_BASE?ids=%5B${remoteIds.joinToString(",")}%5D"

    /** 单曲歌词地址。`tv=-1` 顺便要翻译：`lrc` 是原文，`tlyric` 是带同样时间戳的译文 */
    private fun lyricUrl(remoteId: Long): String = "$LYRIC_BASE?id=$remoteId&lv=1&kv=1&tv=-1"

    /**
     * 请求详情并取出封面地址。任何一步失败都返回空表（search 里会保留 coverUrl=null）。
     */
    private fun fetchCoverUrls(remoteIds: List<Long>): Map<Long, String> {
        if (remoteIds.isEmpty()) return emptyMap()
        val json = JSONObject(request(songDetailUrl(remoteIds)))
        val songs: JSONArray = json.optJSONArray("songs") ?: return emptyMap()

        val out = HashMap<Long, String>(songs.length())
        for (index in 0 until songs.length()) {
            val item = songs.optJSONObject(index) ?: continue
            val id = item.optLong("id", 0L)
            if (id <= 0L) continue
            val picUrl = item.optJSONObject("album")
                ?.optString("picUrl")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (picUrl != null) out[id] = picUrl
        }
        return out
    }

    /**
     * 取一首歌的歌词：原文必取，译文尽力而为。
     *
     * 未收录/纯音乐时接口返回空串或干脆没有 `lrc` 字段，原文为空就当「没有歌词」返回 null；
     * 没有 `tlyric`（很多外语歌就是没有）只是没有译文，原文照常返回。
     */
    private fun fetchLyrics(remoteId: Long): RemoteLyrics? {
        val json = JSONObject(request(lyricUrl(remoteId)))
        val original = json.optJSONObject("lrc")?.optString("lyric").orEmpty()
        if (original.isBlank()) return null
        val translated = json.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        return RemoteLyrics(original = original, translated = translated.takeIf { it.isNotBlank() })
    }

    /** 单曲接口里和 `lrc` 并列的歌词字段；[translated] 为 null 表示这首歌没有译文 */
    private data class RemoteLyrics(val original: String, val translated: String?)

    /**
     * 发一个 GET，返回响应正文；非 200 直接抛（由调用方 runCatching 收掉）。
     *
     * 刻意不设 `Accept-Encoding`：平台自带的 HttpURLConnection 会自己加 gzip 并透明解压。
     */
    private fun request(url: String): String {
        val connection = openConnection(url, "application/json")
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code: $url")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** 下载封面/缩略图的字节；非 200 直接抛（调用方收掉） */
    private fun requestBytes(url: String): ByteArray {
        val connection = openConnection(url, "image/*")
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code: $url")
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(url: String, accept: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", accept)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Referer", REFERER)
        }

    /** 网易云图片 CDN 的缩略图参数：`?param=160y160` */
    private fun thumbnailUrl(url: String, targetPx: Int): String =
        if (url.contains('?')) url else "$url?param=${targetPx}y${targetPx}"

    // ===================================================================================
    // 搜索响应解析
    // ===================================================================================

    /**
     * 搜索响应 → 候选列表。
     *
     * 注意这里还拿不到歌词（歌词是第二条请求），所以「原文为空就丢弃」的规则
     * 放在 [search] 里、取到 LRC 之后才生效。
     */
    private fun parseCandidates(json: String): List<SongMatch> {
        val songs: JSONArray = JSONObject(json).optJSONObject("result")?.optJSONArray("songs")
            ?: return emptyList()

        val out = ArrayList<SongMatch>(songs.length())
        for (index in 0 until songs.length()) {
            val item = songs.optJSONObject(index) ?: continue
            val remoteId = item.optLong("id", 0L)
            if (remoteId <= 0L) continue

            val trackName = item.optString("name").trim()
            if (trackName.isEmpty()) continue

            // 一首歌可能是多歌手合唱，接口给的是数组，界面上按 " / " 拼起来
            val artists = item.optJSONArray("artists")
            val artistName = buildString {
                if (artists != null) {
                    for (i in 0 until artists.length()) {
                        val name = artists.optJSONObject(i)?.optString("name").orEmpty().trim()
                        if (name.isEmpty()) continue
                        if (isNotEmpty()) append(" / ")
                        append(name)
                    }
                }
            }

            val album = item.optJSONObject("album")
            val albumName = album?.optString("name")?.trim()?.takeIf { it.isNotEmpty() }
            // 有些入口/以后接口可能直接在搜索响应里给 picUrl；实测当前接口没有，留作兼容
            val searchCover = album?.optString("picUrl")?.trim()?.takeIf { it.isNotEmpty() }

            // duration 是毫秒（搜索接口给的是 261013 这种值），模型里统一用秒
            val durationMs = item.optLong("duration", -1L)
            val durationSeconds = if (durationMs > 0L) (durationMs / 1000L).toInt() else null

            out += SongMatch(
                id = "$SOURCE:$remoteId",
                trackName = trackName,
                artistName = artistName,
                albumName = albumName,
                coverUrl = searchCover,
                durationSeconds = durationSeconds,
            )
        }
        return out
    }

    // ===================================================================================
    // LRC 解析
    // ===================================================================================

    /**
     * 把 LRC 正文解析成按时间升序的行。
     *
     * 兼容性按「野歌词」实际会长什么样来写：
     *  - `[offset:±ms]` 可以出现在文件任意位置，所以先扫完再统一平移；
     *  - `[ar:]` `[ti:]` `[by:]` `[re:]` `[al:]` 这类元信息，以及歌词自带的 `[Chorus]`，
     *    都匹配不上时间戳格式，直接跳过；
     *  - 一行挂多个时间戳（副歌复用同一句）要展开成多行；
     *  - 只有时间戳没有正文的行丢掉。
     */
    private fun parseLrc(text: String): List<LyricsLine> {
        var offsetMs = 0L
        val lines = ArrayList<LyricsLine>(64)

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            val stamps = ArrayList<Long>(2)
            var lineOffsetMs = 0L
            var hasOffset = false

            for (tag in TAG_REGEX.findAll(line)) {
                val inner = tag.groupValues[1].trim()
                if (inner.isEmpty()) continue

                val offset = OFFSET_TAG_REGEX.matchEntire(inner)
                if (offset != null) {
                    lineOffsetMs = offset.groupValues[1].toLongOrNull() ?: 0L
                    hasOffset = true
                    continue
                }

                val time = TIME_TAG_REGEX.matchEntire(inner) ?: continue
                val minutes = time.groupValues[1].toLongOrNull() ?: continue
                val seconds = time.groupValues[2].toLongOrNull() ?: continue
                // 小数位可能是 .x / .xx / .xxx，统一补齐成毫秒（.5 = 500ms，.45 = 450ms）
                val fraction = time.groupValues[3]
                val fractionMs = if (fraction.isEmpty()) 0L else fraction.padEnd(3, '0').take(3).toLong()

                stamps += minutes * 60_000L + seconds * 1_000L + fractionMs
            }

            if (hasOffset) offsetMs = lineOffsetMs
            if (stamps.isEmpty()) continue

            val lyric = TAG_REGEX.replace(line, "").trim()
            if (lyric.isEmpty()) continue

            for (stamp in stamps) lines += LyricsLine(stamp, lyric)
        }

        if (offsetMs == 0L) return lines.sortedBy { it.timeMs }

        return lines
            .map { it.copy(timeMs = (it.timeMs + offsetMs).coerceAtLeast(0L)) }
            .sortedBy { it.timeMs }
    }

    /**
     * 把译文行按时间戳挂到原文行上。
     *
     * 两份列表都已是时间升序，用游标扫一遍：每行取差距最小、且落在
     * ±[TRANSLATION_TOLERANCE_MS] 内的那条译文；找不到就是 null，**绝不丢原文行**。
     */
    private fun mergeTranslations(
        original: List<LyricsLine>,
        translated: List<LyricsLine>,
    ): List<LyricsLine> {
        var cursor = 0
        return original.map { line ->
            while (cursor < translated.size &&
                translated[cursor].timeMs < line.timeMs - TRANSLATION_TOLERANCE_MS
            ) {
                cursor++
            }

            var best: LyricsLine? = null
            var index = cursor
            while (index < translated.size &&
                translated[index].timeMs <= line.timeMs + TRANSLATION_TOLERANCE_MS
            ) {
                val candidate = translated[index]
                if (best == null || abs(candidate.timeMs - line.timeMs) < abs(best.timeMs - line.timeMs)) {
                    best = candidate
                }
                index++
            }

            line.copy(translation = best?.text)
        }
    }

    // ===================================================================================
    // 匹配度
    // ===================================================================================

    /**
     * 候选匹配度。数值本身没有意义，只用来排序：
     * 有时间轴 > 时长对得上 > 歌名一模一样 > 歌手一模一样。
     */
    private fun score(candidate: SongMatch, song: Song): Int {
        var points = 0

        if (!candidate.syncedLyrics.isNullOrBlank()) points += 100

        val targetSeconds = song.durationMs / 1000L
        val durationSeconds = candidate.durationSeconds?.toLong()
        points += when {
            durationSeconds == null || durationSeconds <= 0L -> 10
            abs(durationSeconds - targetSeconds) <= DURATION_TOLERANCE_S -> 50
            else -> 0
        }

        if (normalize(candidate.trackName) == normalize(song.title)) points += 30
        val localArtist = song.artist
        if (!localArtist.isNullOrBlank() && normalize(candidate.artistName) == normalize(localArtist)) {
            points += 20
        }
        return points
    }

    /** 比较用的归一化：忽略大小写、全角/半角、空格和标点，只留下字母和数字 */
    private fun normalize(text: String): String = buildString(text.length) {
        for (ch in text) {
            val folded = when {
                ch == '\u3000' -> ' '
                ch.code in 0xFF01..0xFF5E -> (ch.code - 0xFEE0).toChar()
                else -> ch
            }
            if (folded.isLetterOrDigit()) append(folded.lowercaseChar())
        }
    }

    /** 从 `netease:123` 反查远程 id；不是这个源的 id 返回 null */
    private fun remoteIdOf(candidate: SongMatch): Long? =
        candidate.id.removePrefix("$SOURCE:").toLongOrNull()

    // ===================================================================================
    // 本地文件
    // ===================================================================================

    private fun matchesDir(context: Context): File = File(context.filesDir, DIR_NAME)
    private fun coversDir(context: Context): File = File(context.filesDir, COVER_DIR_NAME)

    /** 文件名 = `<曲目 id>_<歌名/歌手哈希>.json` */
    private fun fileFor(context: Context, song: Song): File =
        File(matchesDir(context), "${song.id}_${songHash(song.title, song.artist)}.json")

    /** 文件名 = `<曲目 id>_<歌名/歌手哈希>.img` */
    private fun coverFileFor(context: Context, song: Song): File =
        File(coversDir(context), "${song.id}_${songHash(song.title, song.artist)}.img")

    /**
     * 用歌名 + 歌手算的短哈希。必须和 song id 一起进文件名：只有 id 的话，重扫库后
     * id 被另一个文件复用，新歌就会读到旧歌的歌词/封面。
     *
     * 这里的 [title] / [artist] 必须是原始标签，绝不能是界面上已经覆盖过的歌名/歌手。
     */
    private fun songHash(title: String, artist: String?): String =
        Integer.toHexString((title + "|" + (artist ?: "")).hashCode())

    /** 读取一份文件并解析出原始歌曲身份 + 两个可选的段 */
    private fun readDoc(file: File): ParsedDoc? {
        val json = readJson(file) ?: return null
        val storedSong = json.optJSONObject("song") ?: return null
        val id = storedSong.optLong("id", -1L)
        if (id <= 0L) return null
        val title = storedSong.optString("title")
        if (title.isEmpty()) return null
        val artist = storedSong.optNullableString("artist")
        val identity = StoredIdentity(id, title, artist)

        val lyrics = json.optJSONObject("lyrics")?.let { parseCandidate(it) }

        val metadataObj = json.optJSONObject("metadata")
        var metadata: MetadataOverride? = null
        var metadataCandidateId: String? = null
        if (metadataObj != null) {
            val override = MetadataOverride(
                title = metadataObj.optNullableString("title")?.trim(),
                artist = metadataObj.optNullableString("artist")?.trim(),
                album = metadataObj.optNullableString("album")?.trim(),
                coverFile = sanitizeCoverFileName(metadataObj.optNullableString("coverFile")),
                originalTitle = title,
                originalArtist = artist,
            )
            if (!override.isEmpty) {
                metadata = override
                metadataCandidateId = metadataObj.optString("candidateId").takeIf { it.isNotBlank() }
            }
        }

        return ParsedDoc(
            identity = identity,
            lyrics = lyrics,
            metadataCandidateId = metadataCandidateId,
            metadata = metadata,
        )
    }

    /** 读取并校验「这份文件确实是给这首歌的」（原始 id + 原始标题/歌手完全一致） */
    private fun readFor(context: Context, song: Song): ParsedDoc? {
        val parsed = readDoc(fileFor(context, song)) ?: return null
        if (parsed.identity.id != song.id) return null
        if (parsed.identity.title != song.title) return null
        if ((parsed.identity.artist ?: "") != (song.artist ?: "")) return null
        return parsed
    }

    /** 全量扫描时用：从文件名取 id + 哈希，再和文件里存的原始身份互相校验 */
    private fun parseOverrideFile(context: Context, file: File): Pair<Long, MetadataOverride>? {
        val name = file.name
        if (!name.endsWith(".json")) return null
        val body = name.removeSuffix(".json")
        val separator = body.lastIndexOf('_')
        if (separator <= 0 || separator == body.lastIndex) return null

        val songId = body.substring(0, separator).toLongOrNull() ?: return null
        val fileHash = body.substring(separator + 1)

        val parsed = readDoc(file) ?: return null
        if (parsed.identity.id != songId) return null
        if (songHash(parsed.identity.title, parsed.identity.artist) != fileHash) return null

        val override = parsed.metadata?.let { sanitizeMetadata(context, it) } ?: return null
        if (override.isEmpty) return null
        return songId to override
    }

    /** 封面文件不存在时去掉引用，避免界面「以为有封面」其实文件早没了 */
    private fun sanitizeMetadata(context: Context, metadata: MetadataOverride): MetadataOverride {
        val coverFile = sanitizeCoverFileName(metadata.coverFile)
            ?.takeIf { File(coversDir(context), it).isFile }
        return if (coverFile == metadata.coverFile) metadata else metadata.copy(coverFile = coverFile)
    }

    /** 只接受纯文件名，拒绝路径分隔符、`.`、`..`，避免从 JSON 里读出一个目录外的路径 */
    private fun sanitizeCoverFileName(name: String?): String? {
        if (name.isNullOrBlank()) return null
        if (name == "." || name == "..") return null
        if (name.contains('/') || name.contains('\\')) return null
        return name
    }

    private fun saveCover(context: Context, song: Song, url: String): String {
        val dir = coversDir(context)
        if (!dir.isDirectory && !dir.mkdirs()) error("无法创建封面目录：$dir")

        val file = coverFileFor(context, song)
        val bytes = requestBytes(url)
        if (bytes.isEmpty()) error("封面为空：$url")
        writeBytesAtomically(file, bytes)
        return file.name
    }

    private fun deleteCoverFile(context: Context, name: String?) {
        sanitizeCoverFileName(name)?.let { runCatching { File(coversDir(context), it).delete() } }
    }

    /**
     * 同一首歌（同一个 MediaStore id）下旧哈希命名的匹配文件一起删掉：
     * 原始标签变了以后旧文件会算出不同的文件名，留着可能让旧的封面/信息顶掉新的。
     */
    private fun deleteStaleMatchesForSameSong(context: Context, song: Song, keep: File) {
        val dir = matchesDir(context)
        val files = dir.listFiles() ?: return
        for (other in files) {
            if (!other.isFile) continue
            if (other.name == keep.name) continue
            if (!other.name.endsWith(".json")) continue
            if (!other.name.startsWith("${song.id}_")) continue
            val coverFile = runCatching {
                readJson(other)?.optJSONObject("metadata")?.optNullableString("coverFile")
            }.getOrNull()
            runCatching { other.delete() }
            coverFile?.let { deleteCoverFile(context, it) }
        }
    }

    /** 读取 JSON；文件不存在、内容坏了、编码不对，统统返回 null（调用方按「没存过」处理） */
    private fun readJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) null else JSONObject(text)
        }.getOrNull()
    }

    /** 写一份完整的匹配文档（[lyrics] / [metadata] 哪段没有就不写哪段） */
    private fun writeDoc(
        file: File,
        song: Song,
        lyrics: SongMatch?,
        metadataCandidateId: String?,
        metadata: MetadataOverride?,
    ) {
        val dir = file.parentFile
        if (dir != null && !dir.isDirectory && !dir.mkdirs()) error("无法创建匹配目录：$dir")

        val json = JSONObject().apply {
            put("version", FILE_VERSION)
            put("song", JSONObject().apply {
                put("id", song.id)
                put("title", song.title)
                put("artist", song.artist ?: "")
            })
            lyrics?.let { put("lyrics", candidateToJson(it)) }
            metadata?.let { override ->
                put("metadata", JSONObject().apply {
                    putNullable("candidateId", metadataCandidateId)
                    putNullable("title", override.title)
                    putNullable("artist", override.artist)
                    putNullable("album", override.album)
                    putNullable("coverFile", override.coverFile)
                })
            }
        }
        writeTextAtomically(file, json.toString())
    }

    /** 保存下来的歌词段：把整条候选快照都存下来，读回来仍然是同一个 [SongMatch] */
    private fun parseCandidate(obj: JSONObject): SongMatch? {
        val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
        return SongMatch(
            id = id,
            trackName = obj.optString("trackName"),
            artistName = obj.optString("artistName"),
            albumName = obj.optNullableString("albumName"),
            coverUrl = obj.optNullableString("coverUrl"),
            durationSeconds = if (obj.has("durationSeconds") && !obj.isNull("durationSeconds")) {
                obj.optInt("durationSeconds").takeIf { it > 0 }
            } else {
                null
            },
            syncedLyrics = obj.optNullableString("syncedLyrics"),
            translatedLyrics = obj.optNullableString("translatedLyrics"),
        )
    }

    private fun candidateToJson(match: SongMatch): JSONObject = JSONObject().apply {
        put("id", match.id)
        put("trackName", match.trackName)
        put("artistName", match.artistName)
        putNullable("albumName", match.albumName)
        putNullable("coverUrl", match.coverUrl)
        val seconds = match.durationSeconds
        if (seconds == null) put("durationSeconds", JSONObject.NULL) else put("durationSeconds", seconds)
        putNullable("syncedLyrics", match.syncedLyrics)
        putNullable("translatedLyrics", match.translatedLyrics)
    }

    /** 先写临时文件再改名：写到一半被杀进程时，宁可保留旧的完整文件，也不要留下半截 JSON */
    private fun writeTextAtomically(file: File, text: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        renameTemp(tmp, file)
    }

    private fun writeBytesAtomically(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(bytes)
        renameTemp(tmp, file)
    }

    private fun renameTemp(tmp: File, file: File) {
        if (!tmp.renameTo(file)) {
            // 个别文件系统上目标已存在会让 rename 失败，删掉旧的再试一次
            file.delete()
            if (!tmp.renameTo(file)) {
                tmp.delete()
                error("无法写入文件：$file")
            }
        }
    }

    private fun sampleSizeFor(width: Int, height: Int, target: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= target && height / (sample * 2) >= target) {
            sample *= 2
        }
        return sample
    }

    // ===================================================================================
    // 小工具
    // ===================================================================================

    /** org.json 的 `put(key, null)` 是「删掉这个 key」，要存显式 null 得用 [JSONObject.NULL] */
    private fun JSONObject.putNullable(key: String, value: String?) {
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    /** 对应 [putNullable]；空串也当 null，因为歌词/歌曲信息的「空」和「没有」在业务上没有区别 */
    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    /** 一份匹配文件里保存的原始歌曲身份，用来校验文件确实属于当前这首歌 */
    private data class StoredIdentity(val id: Long, val title: String, val artist: String?)

    /** 读出来的一份匹配文件：原始身份 + 歌词段 + 歌曲信息段 */
    private data class ParsedDoc(
        val identity: StoredIdentity,
        val lyrics: SongMatch?,
        val metadataCandidateId: String?,
        val metadata: MetadataOverride?,
    )

    /** 一个 `[...]` 标签（标签内部不允许再出现方括号） */
    private val TAG_REGEX = Regex("""\[([^\[\]]*)]""")

    /** `[mm:ss]` / `[mm:ss.xx]` / `[mm:ss.xxx]`；小数分隔符也兼容冒号（野 LRC 很常见） */
    private val TIME_TAG_REGEX = Regex("""(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?""")

    /** `[offset:±ms]`：整份歌词的时间轴统一平移 */
    private val OFFSET_TAG_REGEX = Regex("""offset\s*:\s*([+-]?\d+)""", RegexOption.IGNORE_CASE)
}
