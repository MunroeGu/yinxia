package com.yinxia.music.data

import android.content.Context
import android.os.Process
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
 * 歌词仓库：联网找候选歌词，把用户选中的那一份存到本地，再把 LRC 解析成可高亮的行。
 *
 * **歌词源是网易云音乐网页端的非官方 JSON 接口**（不是公开 API，没有文档，字段和可用性
 * 都可能随时变，也没有 SLA）。之所以用它：LRCLIB 在本机所在网络完全不通（DNS 能解析，
 * TCP 443 直接超时），这个接口还能正常返回。地址和请求头全部集中在下面几个常量里 ——
 * 将来换源或接口失效，只改这一个文件，UI 和本地存储格式都不用动。
 *
 * 三层刻意分开，因为它们的"错误后果"完全不同：
 *  - [search] 联网 + 解析，任何异常都收敛成空表，绝不把网络错误抛到界面上；
 *  - [parse] 纯内存的 LRC 解析，非挂起、不做 IO，可以在主线程直接调（现在就是这么用的：
 *    用户选中候选立刻看到歌词，落盘异步做）；
 *  - [save] / [loadSaved] / [clearSaved] 只管 filesDir 下那一个 JSON 文件。
 */
object LyricsRepository {

    // ---- 歌词源（非官方，改源只改这一段）------------------------------------------------

    /** 搜索：`?s=<关键词>&type=1&limit=n`，返回歌曲列表，不含歌词 */
    private const val SEARCH_BASE = "https://music.163.com/api/search/get/web"

    /** 单曲歌词：`?id=<songId>&lv=1&kv=1&tv=-1`。原文在 `lrc.lyric`，译文在 `tlyric.lyric`（时间戳一一对应） */
    private const val LYRIC_BASE = "https://music.163.com/api/song/lyric"

    /** 这个接口对浏览器 UA + Referer 有校验，缺了会返回错误页而不是 JSON */
    private const val USER_AGENT = "Mozilla/5.0"
    private const val REFERER = "https://music.163.com/"

    /** 候选 id 的源前缀，同时用于回查远程 id（`netease:123` → 123） */
    private const val SOURCE = "netease"

    /** 网络超时：移动网络下 10s 还没连上/读完，就当这次搜索失败，让用户重试 */
    private const val TIMEOUT_MS = 10_000

    /** 搜索接口一次最多要几条（这个接口 limit 上限是 100，10 条够挑了） */
    private const val SEARCH_LIMIT = 10

    /** 最多为几条搜索命中回查歌词。歌词是第二条请求，条数直接等于面板的等待时长 */
    private const val MAX_LYRIC_FETCH = 5

    /** 有歌词的候选最多留几条，再多用户也挑不动 */
    private const val MAX_RESULTS = 5

    // ---- 本地存储 ---------------------------------------------------------------------

    private const val DIR_NAME = "lyrics"
    private const val FILE_VERSION = 1

    /** 时长匹配的容忍度（秒）：同名不同版本（live/伴奏）通常差得比这个多 */
    private const val DURATION_TOLERANCE_S = 5L

    /** 原文/译文按时间戳对齐的容差（毫秒）：多数文件精确相等，少数会差几毫秒 */
    private const val TRANSLATION_TOLERANCE_MS = 120L

    // ===================================================================================
    // 对外接口
    // ===================================================================================

    /**
     * 联网按歌名（+ 歌手）模糊搜索，返回按匹配度排序的候选。
     *
     * 失败一律返回空表，绝不抛异常：界面上"没搜到"和"网络炸了"共用同一个可重试的空状态，
     * 比让一次搜索失败崩掉整个播放页要好。
     *
     * [context] 目前没用到，但签名和 [save] / [loadSaved] 保持一致，将来要加缓存也不用改调用点。
     */
    suspend fun search(context: Context, song: Song): List<LyricsCandidate> = withContext(Dispatchers.IO) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)

        val raw = runCatching { request(searchUrl(song)) }.getOrNull() ?: return@withContext emptyList()
        val rows = runCatching { parseCandidates(raw) }.getOrDefault(emptyList())
        if (rows.isEmpty()) return@withContext emptyList()

        val result = ArrayList<LyricsCandidate>(MAX_RESULTS)
        for (row in rows.take(MAX_LYRIC_FETCH)) {
            val remoteId = remoteIdOf(row) ?: continue
            // 一次只取一首：这是网页端自用的接口，并发一批请求容易被限流/风控。
            // 顺序取几条大约一秒出头，面板上反正也是转圈状态。
            val lyrics = runCatching { fetchSyncedLyrics(remoteId) }.getOrNull()
                ?.takeIf { it.original.isNotBlank() }
                // 原文为空（纯音乐、未收录）就直接丢掉，不留一条点进去没词的候选。
                // 只有译文、没有原文的情况也按"没歌词"处理：时间轴在原文那边
                ?: continue
            result += row.copy(
                syncedLyrics = lyrics.original,
                translatedLyrics = lyrics.translated?.takeIf { it.isNotBlank() },
            )
            if (result.size >= MAX_RESULTS) break
        }

        // 搜索接口偶尔会把同一首歌返回两次（不同入口的记录），按 id 去重，
        // 免得面板里出现两条一模一样、而且"当前在用"的勾同时打在两条上
        result.distinctBy { it.id }
            .sortedWith(compareByDescending<LyricsCandidate> { score(it, song) })
    }

    /**
     * 把候选解析成可显示的文档。非挂起、不做 IO、不缓存，解析一份 LRC 就是几 KB 的字符串处理，
     * 在主线程直接调也不会掉帧（选完候选立刻能看见歌词，不用等落盘）。
     *
     * 优先同步歌词：能逐行高亮 + 自动滚动，体验和纯文本不是一个档次的；解析不出任何一行
     * 才退回纯文本；两者都没有返回 null（界面显示"还没歌词"）。
     */
    fun parse(candidate: LyricsCandidate): LyricsDoc? {
        val synced = candidate.syncedLyrics
        if (!synced.isNullOrBlank()) {
            val lines = parseLrc(synced)
            if (lines.isNotEmpty()) {
                // 译文单独是一份同时间戳的 LRC：解析成行后按时间对齐挂到原文行上。
                // 没有译文、或译文解析不出行，就直接用原文行（translation 全为 null）
                val translations = candidate.translatedLyrics
                    ?.takeIf { it.isNotBlank() }
                    ?.let { parseLrc(it) }
                    .orEmpty()
                val merged = if (translations.isEmpty()) lines else mergeTranslations(lines, translations)
                return LyricsDoc.Synced(merged)
            }
        }
        val plain = candidate.plainLyrics?.trim()
        if (!plain.isNullOrEmpty()) return LyricsDoc.Plain(plain)
        return null
    }

    /**
     * 保存用户选中的候选。
     *
     * 文件名里带 `(歌名|歌手).hashCode()`：MediaStore 的 id 在重新扫描后可能被另一个文件复用，
     * 只按 id 命名会让新歌直接读到旧歌的歌词。带上文本哈希，复用 id 时文件名必然不同，
     * 最坏也只是多一个没人读的孤儿文件。
     *
     * 写入失败会抛异常（[NowPlaying] 用 `runCatching { ... }.isSuccess` 判断并提示用户），
     * 因为"以为存上了其实没存"比一句提示更糟。
     */
    suspend fun save(context: Context, song: Song, candidate: LyricsCandidate) {
        withContext(Dispatchers.IO) {
            val dir = lyricsDir(context)
            if (!dir.isDirectory && !dir.mkdirs()) error("无法创建歌词目录：$dir")

            val file = fileFor(context, song)
            val json = JSONObject().apply {
                put("version", FILE_VERSION)
                // 存下"这份歌词是给谁的"：读取时用它校验，文件名哈希只是第一道防线
                put("song", JSONObject().apply {
                    put("id", song.id)
                    put("title", song.title)
                    put("artist", song.artist ?: "")
                })
                put("candidate", JSONObject().apply {
                    put("id", candidate.id)
                    put("trackName", candidate.trackName)
                    put("artistName", candidate.artistName)
                    putNullable("albumName", candidate.albumName)
                    // 时长可能未知（接口没给），未知就存显式 null，读回来还是 null
                    val seconds = candidate.durationSeconds
                    if (seconds == null) put("durationSeconds", JSONObject.NULL) else put("durationSeconds", seconds)
                    putNullable("syncedLyrics", candidate.syncedLyrics)
                    putNullable("translatedLyrics", candidate.translatedLyrics)
                    putNullable("plainLyrics", candidate.plainLyrics)
                    put("source", candidate.source)
                })
            }

            // 先写临时文件再改名：写到一半被杀进程时，宁可保留旧的完整文件，
            // 也不要留下半截 JSON（下次解析失败，等于把已经能用的歌词弄丢了）
            val tmp = File(dir, "${file.name}.tmp")
            tmp.writeText(json.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                // 个别文件系统上目标已存在会让 rename 失败，删掉旧的再试一次
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.delete()
                    error("无法写入歌词文件：$file")
                }
            }
        }
    }

    /** 读回这首歌之前确认过的候选。没存过、文件坏了、内容对不上，统一返回 null（界面当"没歌词"） */
    suspend fun loadSaved(context: Context, song: Song): LyricsCandidate? = withContext(Dispatchers.IO) {
        val json = readJson(fileFor(context, song)) ?: return@withContext null
        val storedSong = json.optJSONObject("song") ?: return@withContext null

        // 文件名已经带了 id + 哈希，这里再校验一次内容：rescan 之后 id 被别的文件复用时，
        // 宁可当"没存过"让用户重选，也不要拿另一首歌的歌词顶着显示
        if (storedSong.optLong("id", -1L) != song.id) return@withContext null
        val storedHash = songHash(storedSong.optString("title"), storedSong.optString("artist"))
        if (storedHash != songHash(song.title, song.artist)) return@withContext null

        val candidate = json.optJSONObject("candidate") ?: return@withContext null
        val id = candidate.optString("id").takeIf { it.isNotBlank() } ?: return@withContext null

        LyricsCandidate(
            id = id,
            trackName = candidate.optString("trackName"),
            artistName = candidate.optString("artistName"),
            albumName = candidate.optNullableString("albumName"),
            durationSeconds = if (candidate.has("durationSeconds") && !candidate.isNull("durationSeconds")) {
                candidate.optInt("durationSeconds").takeIf { it > 0 }
            } else {
                null
            },
            syncedLyrics = candidate.optNullableString("syncedLyrics"),
            translatedLyrics = candidate.optNullableString("translatedLyrics"),
            plainLyrics = candidate.optNullableString("plainLyrics"),
            source = candidate.optString("source").ifBlank { SOURCE },
        )
    }

    /** 清掉这首歌已保存的歌词。删不掉（文件被占用等）也不该炸调用方，这只是一次清理 */
    suspend fun clearSaved(context: Context, song: Song) {
        withContext(Dispatchers.IO) {
            runCatching { fileFor(context, song).takeIf { it.exists() }?.delete() }
            Unit
        }
    }

    // ===================================================================================
    // 网络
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

    /** 单曲歌词地址。`tv=-1` 顺便要翻译：`lrc` 是原文，`tlyric` 是带同样时间戳的译文 */
    private fun lyricUrl(remoteId: Long): String = "$LYRIC_BASE?id=$remoteId&lv=1&kv=1&tv=-1"

    /**
     * 发一个 GET，返回响应正文；非 200 直接抛（由调用方 runCatching 收掉）。
     *
     * 刻意不设 `Accept-Encoding`：平台自带的 HttpURLConnection 会自己加 gzip 并透明解压，
     * 手动指定反而会拿到没解压的字节流。
     */
    private fun request(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Referer", REFERER)
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code: $url")
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 取一首歌的歌词：原文必取，译文尽力而为。
     *
     * 未收录/纯音乐时接口返回空串或干脆没有 `lrc` 字段，原文为空就当"没有歌词"返回 null；
     * 没有 `tlyric`（很多外语歌就是没有）只是没有译文，原文照常返回。
     */
    private fun fetchSyncedLyrics(remoteId: Long): RemoteLyrics? {
        val json = JSONObject(request(lyricUrl(remoteId)))
        val original = json.optJSONObject("lrc")?.optString("lyric").orEmpty()
        if (original.isBlank()) return null
        val translated = json.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        return RemoteLyrics(original = original, translated = translated.takeIf { it.isNotBlank() })
    }

    /** 单曲接口里和 `lrc` 并列的歌词字段；[translated] 为 null 表示这首歌没有译文 */
    private data class RemoteLyrics(val original: String, val translated: String?)

    // ===================================================================================
    // 解析
    // ===================================================================================

    /**
     * 搜索响应 → 候选列表。
     *
     * 注意这里还拿不到歌词（歌词是第二条请求），所以"原文为空就丢弃"的规则
     * 放在 [search] 里、取到 LRC 之后才生效。
     */
    private fun parseCandidates(json: String): List<LyricsCandidate> {
        val songs: JSONArray = JSONObject(json).optJSONObject("result")?.optJSONArray("songs")
            ?: return emptyList()

        val out = ArrayList<LyricsCandidate>(songs.length())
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

            val albumName = item.optJSONObject("album")
                ?.optString("name")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }

            // duration 是毫秒（搜索接口给的是 261013 这种值），模型里统一用秒
            val durationMs = item.optLong("duration", -1L)
            val durationSeconds = if (durationMs > 0L) (durationMs / 1000L).toInt() else null

            out += LyricsCandidate(
                id = "$SOURCE:$remoteId",
                trackName = trackName,
                artistName = artistName,
                albumName = albumName,
                durationSeconds = durationSeconds,
                syncedLyrics = null,
                plainLyrics = null,
                source = SOURCE,
            )
        }
        return out
    }

    /**
     * 把 LRC 正文解析成按时间升序的行。
     *
     * 兼容性按"野歌词"实际会长什么样来写：
     *  - `[offset:±ms]` 可以出现在文件任意位置（不少工具写在末尾），所以先扫完再统一平移；
     *  - `[ar:]` `[ti:]` `[by:]` `[re:]` `[al:]` 这类元信息，以及歌词自带的 `[Chorus]`，
     *    都匹配不上时间戳格式，直接跳过；
     *  - 一行挂多个时间戳（副歌复用同一句）要展开成多行，否则那几个时间点永远不亮；
     *  - 只有时间戳没有正文的行丢掉，免得面板里出现一堆空白行。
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

        // 负的 offset 会把开头几句推到 0 之前。这里夹到 0 而不是丢弃：
        // 丢掉会让前奏部分整段消失，夹住至少歌词还完整（只是会一起亮在 0ms）
        return lines
            .map { it.copy(timeMs = (it.timeMs + offsetMs).coerceAtLeast(0L)) }
            .sortedBy { it.timeMs }
    }

    /**
     * 把译文行按时间戳挂到原文行上。
     *
     * 两份列表都已是时间升序，用游标扫一遍而不是每行重新搜：常见歌词几百行，双指针就是 O(n)。
     * 每行取差距最小、且落在 ±[TRANSLATION_TOLERANCE_MS] 内的那条译文；
     * 找不到就是 null —— 只是这一行不显示译文，**绝不丢原文行**。
     */
    private fun mergeTranslations(
        original: List<LyricsLine>,
        translated: List<LyricsLine>,
    ): List<LyricsLine> {
        var cursor = 0
        return original.map { line ->
            // 早于容差窗口的译文不可能再匹配后面的原文行，直接跳过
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

    /**
     * 候选匹配度。数值本身没有意义，只用来排序：
     * 有时间轴 > 时长对得上 > 歌名一模一样 > 歌手一模一样。
     */
    private fun score(candidate: LyricsCandidate, song: Song): Int {
        var points = 0

        // 带时间轴的最值钱：能不能逐行高亮、自动滚动，全看这一项
        if (!candidate.syncedLyrics.isNullOrBlank()) points += 100

        val targetSeconds = song.durationMs / 1000L
        val durationSeconds = candidate.durationSeconds?.toLong()
        points += when {
            // 时长未知给个中性分：不因为它没写时长就把它压到最后
            durationSeconds == null || durationSeconds <= 0L -> 10
            abs(durationSeconds - targetSeconds) <= DURATION_TOLERANCE_S -> 50
            else -> 0
        }

        if (normalize(candidate.trackName) == normalize(song.title)) points += 30
        // 本地 artist 为空的文件很多（自己整理的、转码丢标签的），那就没得比。
        // 远端多歌手会拼成 "A / B"，和本地 "A" 不相等，所以这 20 分只是加分项，不做过滤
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
                // 全角空格和全角 ASCII 段：日文/中文歌名里非常常见
                ch == '\u3000' -> ' '
                ch.code in 0xFF01..0xFF5E -> (ch.code - 0xFEE0).toChar()
                else -> ch
            }
            if (folded.isLetterOrDigit()) append(folded.lowercaseChar())
        }
    }

    /** 从 `netease:123` 反查远程 id；不是这个源的 id 返回 null */
    private fun remoteIdOf(candidate: LyricsCandidate): Long? =
        candidate.id.removePrefix("$SOURCE:").toLongOrNull()

    // ===================================================================================
    // 本地文件
    // ===================================================================================

    private fun lyricsDir(context: Context): File = File(context.filesDir, DIR_NAME)

    /** 文件名 = `lyrics_<曲目 id>_<歌名/歌手哈希>.json`，见 [save] 里关于「id 复用」的说明 */
    private fun fileFor(context: Context, song: Song): File =
        File(lyricsDir(context), "lyrics_${song.id}_${songHash(song.title, song.artist)}.json")

    /**
     * 用歌名 + 歌手算的短哈希。必须和 [Song.id] 一起进文件名：
     * 只有 id 的话，重扫库后 id 被另一个文件复用，新歌就会读到旧歌的歌词。
     */
    private fun songHash(title: String, artist: String?): String =
        Integer.toHexString((title + "|" + (artist ?: "")).hashCode())

    /** 读 JSON；文件不存在、内容坏了、编码不对，统统返回 null（调用方按"没存过"处理） */
    private fun readJson(file: File): JSONObject? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) null else JSONObject(text)
        }.getOrNull()
    }

    // ===================================================================================
    // 小工具
    // ===================================================================================

    /** org.json 的 `put(key, null)` 是"删掉这个 key"，要存显式 null 得用 [JSONObject.NULL] */
    private fun JSONObject.putNullable(key: String, value: String?) {
        // 分开写而不是 `value ?: JSONObject.NULL`：两种类型混进一个表达式会让
        // put() 的重载选择变得依赖类型推断，显式分支更稳
        if (value == null) put(key, JSONObject.NULL) else put(key, value)
    }

    /** 对应 [putNullable]；空串也当 null，因为歌词的"空"和"没有"在业务上没有区别 */
    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() }
    }

    /** 一个 `[...]` 标签（标签内部不允许再出现方括号） */
    private val TAG_REGEX = Regex("""\[([^\[\]]*)]""")

    /** `[mm:ss]` / `[mm:ss.xx]` / `[mm:ss.xxx]`；小数分隔符也兼容冒号（`[mm:ss:xx]` 在野 LRC 里很常见） */
    private val TIME_TAG_REGEX = Regex("""(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?""")

    /** `[offset:±ms]`：整份歌词的时间轴统一平移 */
    private val OFFSET_TAG_REGEX = Regex("""offset\s*:\s*([+-]?\d+)""", RegexOption.IGNORE_CASE)
}
