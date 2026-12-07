package com.pydm.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONObject
import java.io.File

private val PERMANENT_ERRORS = listOf(
    "private video", "video unavailable", "has been removed", "is not available",
    "no longer available", "account associated", "terminated", "copyright",
    "members-only", "join this channel", "does not exist", "been deleted",
    "requested format is not available", "unsupported url"
)

fun isPermanentError(msg: String): Boolean {
    val low = msg.lowercase()
    return PERMANENT_ERRORS.any { low.contains(it) }
}

/** Up to 1080p: H.264 MP4 (plays everywhere). 1440p / 2160p only exist as VP9 / AV1 on YouTube, so above
 *  1080p prefer VP9 (much better supported than AV1), then anything up to that height. */
fun formatSelector(h: Int) =
    if (h > 1080)
        "bestvideo[height<=$h][vcodec~='^vp0?9']+bestaudio/bestvideo[height<=$h]+bestaudio/best[height<=$h]/best"
    else
        "bestvideo[height<=$h][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$h]+bestaudio/best[height<=$h]/best"

/** One YouTube video (or one song as audio) through yt-dlp. Blocking - run on a worker thread. */
class YtEngine(
    private val ctx: Context,
    private val item: Item,
    private val workDir: File,
    private val cfg: EngineConfig,
    private val cb: EngineCallbacks
) {
    @Volatile private var stopReason = ""

    fun requestStop(reason: String) {
        stopReason = reason
        try { YoutubeDL.getInstance().destroyProcessById(item.id) } catch (_: Exception) { }
    }

    private fun checkStop() { if (stopReason.isNotEmpty()) throw StopDownload(stopReason) }

    private fun sleepStop(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { checkStop(); Thread.sleep(100) }
    }

    fun run(): EngineResult {
        workDir.mkdirs()
        var attempt = 0
        while (true) {
            val message: String
            try {
                checkStop()
                return EngineResult("completed", files = download())
            } catch (s: StopDownload) {
                return stopped(s.reason)
            } catch (e: Throwable) {
                if (stopReason.isNotEmpty()) return stopped(stopReason)
                val text = (e.message ?: e.toString()).trim()
                // yt-dlp error text: keep the line that says "ERROR:" if there is one
                message = (text.lines().lastOrNull { it.contains("ERROR", true) } ?: text.lines().firstOrNull() ?: "error").take(200)
            }
            if (isPermanentError(message)) return EngineResult("failed", message)
            attempt++
            if (!cfg.ytRetryForever && attempt > cfg.retries) return EngineResult("failed", message)
            val wait = minOf(5L * attempt, 120L)
            cb.onNote("Retry $attempt in ${wait}s…")
            try { sleepStop(wait * 1000) } catch (s: StopDownload) { return stopped(s.reason) }
        }
    }

    private fun stopped(reason: String) =
        if (reason == "pause") EngineResult("paused") else EngineResult("cancelled")

    private fun baseRequest(url: String): YoutubeDLRequest {
        val r = YoutubeDLRequest(url)
        r.addOption("--no-playlist")
        r.addOption("--continue")
        r.addOption("--no-mtime")
        r.addOption("--retries", "10")
        r.addOption("--fragment-retries", "10")
        r.addOption("--socket-timeout", "30")
        r.addOption("--concurrent-fragments", "4")
        r.addOption("--trim-filenames", "150")
        if (cfg.proxy.isNotBlank()) r.addOption("--proxy", cfg.proxy.trim())
        return r
    }

    private fun download(): List<File> =
        if (item.kind == "music") downloadMusic() else downloadVideo()

    private fun progress(): (Float, Long, String) -> Unit = { p, _, line ->
        if (stopReason.isEmpty()) {
            val dest = Regex("\\[download] Destination: (.+)").find(line)?.groupValues?.get(1)
            if (dest != null) cb.onNote("")
            if (p >= 0) cb.onPercent(p.toInt().coerceIn(0, 100), 0)
            when {
                line.contains("[Merger]") -> cb.onNote("Merging…")
                line.contains("[ExtractAudio]") -> cb.onNote("Converting…")
            }
        }
    }

    /** mp3_128 / mp3_192 / mp3_256 / mp3_320 -> MP3 at that bitrate; m4a -> M4A. */
    private fun addAudioFormat(r: YoutubeDLRequest, fmt: String) {
        if (fmt == "m4a") {
            r.addOption("--audio-format", "m4a")
        } else {
            r.addOption("--audio-format", "mp3")
            r.addOption("--audio-quality", "${fmt.removePrefix("mp3_").toIntOrNull() ?: 192}K")
        }
    }

    /** A YouTube link downloaded as sound only. */
    private fun downloadYoutubeAudio(): List<File> {
        val prefix = item.opts["prefix"] ?: ""
        val r = baseRequest(item.url)
        r.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
        r.addOption("-x")
        addAudioFormat(r, item.opts["audio_format"] ?: "mp3_192")
        r.addOption("--embed-metadata")
        if (cfg.saveDescription) r.addOption("--write-description")
        r.addOption("-o", File(workDir, prefix.replace("%", "%%") + "%(title)s.%(ext)s").absolutePath)
        cb.onStarted(item.filename, 0)
        cb.onNote("")
        YoutubeDL.getInstance().execute(r, processId = item.id, callback = progress())
        checkStop()
        return collect()
    }

    private fun downloadVideo(): List<File> {
        if (item.opts["media"] == "audio") return downloadYoutubeAudio()
        val prefix = item.opts["prefix"] ?: ""
        val r = baseRequest(item.url)
        r.addOption("-f", formatSelector(item.opts["resolution"]?.toIntOrNull() ?: cfg.ytResolution))
        r.addOption("--merge-output-format", "mp4")
        // Opus-in-MP4 is silent in many players -> convert to AAC
        r.addOption("--postprocessor-args", "Merger:-c:v copy -c:a aac -b:a 192k")
        if (cfg.saveDescription) r.addOption("--write-description")
        r.addOption("-o", File(workDir, prefix.replace("%", "%%") + "%(title)s.%(ext)s").absolutePath)
        cb.onStarted(item.filename, 0)
        cb.onNote("")
        YoutubeDL.getInstance().execute(r, processId = item.id, callback = progress())
        checkStop()
        return collect()
    }

    private fun downloadMusic(): List<File> {
        val fmt = item.opts["audio_format"] ?: "mp3_192"
        val artist = item.opts["artist"] ?: ""
        val title = item.opts["title"] ?: ""
        val album = item.opts["album"] ?: ""
        val base = musicBasename(item.opts)
        cb.onStarted(item.filename, 0)
        cb.onNote(if (item.url.startsWith("http")) "" else "Searching…")
        val source = if (item.url.startsWith("http")) item.url else pickMusicSource()
        checkStop()
        cb.onNote("")
        val r = baseRequest(source)
        r.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
        r.addOption("-x")
        addAudioFormat(r, fmt)
        r.addOption("--embed-metadata")
        // tags come from the song list, not from the YouTube title (literal text -> regex group)
        fun tag(value: String, field: String) {
            val v = value.replace(":", " ").replace("%", "").trim()
            if (v.isNotEmpty()) r.addOption("--parse-metadata", "$v:(?P<$field>.+)")
        }
        tag(title, "title"); tag(artist, "artist"); tag(album, "album")
        r.addOption("-o", File(workDir, base.replace("%", "%%") + ".%(ext)s").absolutePath)
        YoutubeDL.getInstance().execute(r, processId = item.id, callback = progress())
        checkStop()
        return collect()
    }

    /** No direct link: search YouTube and pick the entry that fits best (title, artist, length). */
    private fun pickMusicSource(): String {
        val query = item.opts["query"] ?: "${item.opts["artist"]} ${item.opts["title"]}"
        val r = YoutubeDLRequest("ytsearch8:$query")
        r.addOption("--flat-playlist")
        r.addOption("-J")
        r.addOption("--no-warnings")
        if (cfg.proxy.isNotBlank()) r.addOption("--proxy", cfg.proxy.trim())
        val out = YoutubeDL.getInstance().execute(r, processId = item.id + "-s").out
        val entries = JSONObject(out.substring(out.indexOf('{'))).optJSONArray("entries")
        val list = ArrayList<JSONObject>()
        if (entries != null) for (i in 0 until entries.length()) entries.optJSONObject(i)?.let { list.add(it) }
        val variants = (item.opts["artist_variants"] ?: item.opts["artist"] ?: "").split("|").filter { it.isNotBlank() }
        val best = pickBestCandidate(list, variants, item.opts["title"] ?: "", (item.opts["duration"] ?: "0").toIntOrNull() ?: 0)
            ?: throw RuntimeException("video unavailable: no matching YouTube result for this song")
        val u = best.optString("url")
        return if (u.startsWith("http")) u else "https://www.youtube.com/watch?v=${best.optString("id")}"
    }

    /** Finished media files (and the description) in the work folder. */
    private fun collect(): List<File> {
        val files = workDir.listFiles()?.filter {
            it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") &&
                !it.name.endsWith(".temp") && !Regex("\\.f\\d+\\.\\w+$").containsMatchIn(it.name)
        } ?: emptyList()
        if (files.isEmpty()) throw RuntimeException("no output file was produced")
        return files
    }
}

fun musicBasename(o: Map<String, String>): String {
    val artist = o["artist"] ?: ""
    val title = o["title"]?.ifEmpty { null } ?: "song"
    var base = sanitizeFilename(if (artist.isNotEmpty()) "$artist - $title" else title)
    if (o["numbered"] == "1") {
        val width = maxOf(2, (o["plen"] ?: "1").length)
        base = (o["index"] ?: "1").padStart(width, '0') + " - " + base
    }
    return base
}

private val COMPILATION_RE = Regex(
    "\\b(mix|megamix|nonstop|non stop|full album|compilation|playlist|best of|top \\d+|greatest hits|collection|reaction|tutorial|karaoke|instrumental)\\b|گلچین|میکس|مجموعه|بهترین ها",
    RegexOption.IGNORE_CASE
)
private val BAD_VERSION_RE = Regex(
    "\\b(live|cover|remix|karaoke|reaction|slowed|reverb|nightcore|8d|concert|instrumental|sped up)\\b|ریمیکس|کارائوکه|اجرای زنده",
    RegexOption.IGNORE_CASE
)

fun pickBestCandidate(entries: List<JSONObject>, artistVariants: List<String>, title: String, duration: Int): JSONObject? {
    val titleTokens = normText(title).split(" ").filter { it.isNotEmpty() }.toSet()
    val wantsVersion = BAD_VERSION_RE.containsMatchIn(normText(title))
    var best: JSONObject? = null
    var bestScore = Double.NEGATIVE_INFINITY
    for (e in entries) {
        val et = e.optString("title")
        if (et.isEmpty() || COMPILATION_RE.containsMatchIn(et)) continue
        val channel = e.optString("channel").ifEmpty { e.optString("uploader") }
        val text = normText("$et $channel")
        val tokens = text.split(" ").toSet()
        var score = 0.0
        if (titleTokens.isNotEmpty()) score += 4.0 * titleTokens.count { it in tokens } / titleTokens.size
        if (artistVariants.any { v -> v.isNotBlank() && " $text ".contains(" ${normText(v)} ") }) score += 2.0
        val ed = e.optInt("duration", 0)
        if (duration > 0 && ed > 0) {
            val d = Math.abs(ed - duration)
            score += if (d <= 3) 3.0 else if (d <= 8) 2.0 else if (d <= 20) 0.5 else -3.0
        } else if (ed > 0) score += if (ed in 120..420) 0.5 else -1.0
        if (!wantsVersion && BAD_VERSION_RE.containsMatchIn(normText(et))) score -= 3.0
        if ("topic" in tokens) score += 1.5
        if (Regex("official|رسمی", RegexOption.IGNORE_CASE).containsMatchIn(et)) score += 0.5
        score += minOf(2.0, Math.log10(e.optLong("view_count", 0) + 1.0) / 4)
        if (score > bestScore) { best = e; bestScore = score }
    }
    return best
}

/** Reads a playlist / video link -> list of entries (title may be empty for flat results). */
data class YtEntry(val url: String, val title: String, val playlist: String?, val index: Int, val plen: Int)

fun youtubeExpand(mode: String, source: String, proxy: String, log: (String) -> Unit): List<YtEntry> {
    if (mode == "links") return parseLinkLines(source).map { YtEntry(it, "", null, 1, 1) }
    val urls = if (mode == "playlist") listOf(source.trim()) else parseLinkLines(source)
    val out = ArrayList<YtEntry>()
    for (u in urls) {
        val url = normalizeYoutubeUrl(u)
        val r = YoutubeDLRequest(url)
        r.addOption("--flat-playlist"); r.addOption("-J"); r.addOption("--no-warnings")
        if (proxy.isNotBlank()) r.addOption("--proxy", proxy.trim())
        val resp = YoutubeDL.getInstance().execute(r)
        val text = resp.out
        val start = text.indexOf('{')
        if (start < 0) { log("Could not read: $url"); continue }
        val info = JSONObject(text.substring(start))
        val title = info.optString("title").ifEmpty { "playlist" }
        val arr = info.optJSONArray("entries")
        if (arr != null && arr.length() > 0) {
            val raw = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            raw.forEachIndexed { i, e ->
                val link = e.optString("url").takeIf { it.startsWith("http") }
                    ?: "https://www.youtube.com/watch?v=${e.optString("id")}"
                out.add(YtEntry(link, e.optString("title"), title, i + 1, raw.size))
            }
            log("$title (${raw.size} videos)")
        } else {
            out.add(YtEntry(info.optString("webpage_url").ifEmpty { url }, info.optString("title"), null, 1, 1))
            log(title)
        }
    }
    return out
}
