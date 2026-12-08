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
        var updatedThisRun = false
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
                // yt-dlp always says "video data", even for a song / audio stream
                val raw = (text.lines().lastOrNull { it.contains("ERROR", true) } ?: text.lines().firstOrNull() ?: "error").take(200)
                message = if (item.kind == "music" || item.opts["media"] == "audio") raw.replace("video data", "audio data") else raw
                Manager.log("yt-dlp error (${item.filename}): ${text.take(800)}")
            }
            if (looksLikeYoutubeBreakage(message) && !updatedThisRun) {
                updatedThisRun = true
                cb.onNote("Updating yt-dlp…")
                if (YtUpdater.onFailure(ctx)) { cb.onNote(""); continue }   // newer yt-dlp installed -> try again at once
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

    private fun baseRequest(url: String, light: Boolean = false): YoutubeDLRequest {
        val r = YoutubeDLRequest(url)
        r.addOption("--no-playlist")
        r.addOption("--continue")
        r.addOption("--no-mtime")
        r.addOption("--retries", "10")
        r.addOption("--fragment-retries", "10")
        r.addOption("--socket-timeout", "30")
        if (!light) r.addOption("--concurrent-fragments", "4")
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
    private fun addAudioFormat(r: YoutubeDLRequest, fmt: String, withQuality: Boolean = true) {
        if (fmt == "m4a") {
            r.addOption("--audio-format", "m4a")
        } else {
            r.addOption("--audio-format", "mp3")
            if (withQuality) r.addOption("--audio-quality", "${fmt.removePrefix("mp3_").toIntOrNull() ?: 192}K")
        }
    }

    /** yt-dlp treats a plain word in "FROM:TO" as the NAME OF A FIELD (so "Eminem" would be looked up as a
     *  field and the tag became "NA"). A trailing space makes it a literal text; the regex trims it again. */
    private fun addTag(r: YoutubeDLRequest, value: String, field: String) {
        val v = value.replace(":", " ").replace("%", "").replace(Regex("[\\r\\n]+"), " ").trim()
        if (v.isEmpty()) return
        // same form as the old working version; only a lone plain word (read as a field name) gets the space trick
        if (Regex("[A-Za-z_]+").matches(v)) r.addOption("--parse-metadata", "$v :(?P<$field>.+?)\\s*$")
        else r.addOption("--parse-metadata", "$v:(?P<$field>.+)")
    }

    private fun looksLikeNetworkError(msg: String): Boolean {
        val low = msg.lowercase()
        return listOf("timed out", "timeout", "unable to download", "connection", "temporary failure", "name resolution",
            "network is unreachable", "http error 5", "http error 429", "ssl", "proxy").any { low.contains(it) }
    }

    /** A failed conversion / tagging step is worth another try with simpler settings; network and
     *  "video is gone" errors are not (the normal retry logic handles those). */
    private fun shouldFallback(msg: String): Boolean {
        val low = msg.lowercase()
        // HTTP 403 = YouTube refused THIS stream / client; another format or client usually works
        if (low.contains("403") || low.contains("forbidden")) return true
        if (looksLikeNetworkError(msg)) return false
        if (low.contains("requested format is not available")) return true
        return !isPermanentError(msg)
    }

    /**
     * Audio-only download, shared by "YouTube -> Audio only" and "Music". Four attempts, so a missing
     * encoder / tagging problem never leaves the user with nothing:
     *  1. full: best m4a stream -> convert to the chosen format + tags
     *  2. simple: any audio stream -> convert (no tags, no bitrate flag)
     *  3. other YouTube clients, then 4. raw: keep the audio stream exactly as YouTube delivers it (no ffmpeg at all)
     */
    private fun downloadAudio(source: String, outTemplate: String, fmt: String, tags: List<Pair<String, String>>, description: Boolean): List<File> {
        val preferExt = if (fmt == "m4a") "m4a" else "mp3"
        // (use other YouTube client, simple settings, keep raw stream)
        val plan = listOf(Triple(false, false, false), Triple(true, false, false), Triple(false, true, false),
            Triple(true, true, false), Triple(true, true, true))
        var last: Throwable? = null
        for ((level, step) in plan.withIndex()) {
            val (otherClient, simple, raw) = step
            checkStop()
            val r = baseRequest(source, light = otherClient)
            r.addOption("-f", if (simple) (if (raw) "ba[ext=m4a]/ba/b" else "ba/b") else "bestaudio[ext=m4a]/bestaudio/best")
            // the normal client can get HTTP 403 (the desktop app solves YouTube's JS challenge, Android cannot);
            // android_vr / web_safari / tv need no such challenge
            if (otherClient) r.addOption("--extractor-args", "youtube:player_client=android_vr,web_safari,tv")
            if (!raw) {
                r.addOption("-x")
                addAudioFormat(r, fmt, withQuality = !simple)
            }
            if (!simple) {
                r.addOption("--embed-metadata")
                tags.forEach { (field, value) -> addTag(r, value, field) }
            }
            if (description) r.addOption("--write-description")
            r.addOption("-o", outTemplate)
            cb.onNote(if (level == 0) "" else "Trying another way (${level + 1}/${plan.size})…")
            try {
                YoutubeDL.getInstance().execute(r, processId = item.id, callback = progress())
                checkStop()
                return collect(preferExt)
            } catch (s: StopDownload) {
                throw s
            } catch (e: Throwable) {
                if (stopReason.isNotEmpty()) throw StopDownload(stopReason)
                val msg = (e.message ?: e.toString()).trim()
                Manager.log("[yt-dlp ${App.ytVersion.value}] Audio attempt ${level + 1}/${plan.size} failed (${item.filename}): ${msg.lines().lastOrNull { it.contains("ERROR", true) } ?: msg.take(300)}")
                if (level == plan.lastIndex || !shouldFallback(msg)) throw e
                last = e
            }
        }
        throw last ?: RuntimeException("audio download failed")
    }

    /** A YouTube link downloaded as sound only. */
    private fun downloadYoutubeAudio(): List<File> {
        val prefix = item.opts["prefix"] ?: ""
        cb.onStarted(item.filename, 0)
        cb.onNote("")
        return downloadAudio(
            item.url, File(workDir, prefix.replace("%", "%%") + "%(title)s.%(ext)s").absolutePath,
            item.opts["audio_format"] ?: "mp3_192", emptyList(), cfg.saveDescription
        )
    }

    private fun downloadVideo(): List<File> {
        if (item.opts["media"] == "audio") return downloadYoutubeAudio()
        val prefix = item.opts["prefix"] ?: ""
        cb.onStarted(item.filename, 0)
        var last: Throwable? = null
        for (level in 0..1) {
            checkStop()
            val r = baseRequest(item.url, light = level == 1)
            r.addOption("-f", formatSelector(item.opts["resolution"]?.toIntOrNull() ?: cfg.ytResolution))
            if (level == 1) r.addOption("--extractor-args", "youtube:player_client=android_vr,web_safari,tv")
            r.addOption("--merge-output-format", "mp4")
            // Opus-in-MP4 is silent in many players -> convert to AAC
            r.addOption("--postprocessor-args", "Merger:-c:v copy -c:a aac -b:a 192k")
            if (cfg.saveDescription) r.addOption("--write-description")
            r.addOption("-o", File(workDir, prefix.replace("%", "%%") + "%(title)s.%(ext)s").absolutePath)
            cb.onNote(if (level == 0) "" else "Trying another way…")
            try {
                YoutubeDL.getInstance().execute(r, processId = item.id, callback = progress())
                checkStop()
                return collect()
            } catch (s: StopDownload) {
                throw s
            } catch (e: Throwable) {
                if (stopReason.isNotEmpty()) throw StopDownload(stopReason)
                val msg = (e.message ?: e.toString()).trim()
                if (level == 1 || !shouldFallback(msg)) throw e
                last = e
            }
        }
        throw last ?: RuntimeException("video download failed")
    }

    private fun downloadMusic(): List<File> {
        val fmt = item.opts["audio_format"] ?: "mp3_192"
        val base = musicBasename(item.opts)
        cb.onStarted(item.filename, 0)
        cb.onNote(if (item.url.startsWith("http")) "" else "Searching…")
        val source = if (item.url.startsWith("http")) item.url else pickMusicSource()
        checkStop()
        cb.onNote("")
        // tags come from the song list, not from the YouTube title
        val tags = listOf("title" to (item.opts["title"] ?: ""), "artist" to (item.opts["artist"] ?: ""), "album" to (item.opts["album"] ?: ""))
        return downloadAudio(source, File(workDir, base.replace("%", "%%") + ".%(ext)s").absolutePath, fmt, tags, false)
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

    /** Finished media files (and the description) in the work folder; the wanted extension comes first. */
    private fun collect(preferExt: String? = null): List<File> {
        val files = workDir.listFiles()?.filter {
            it.isFile && it.length() > 0 &&
                !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp") &&
                !it.name.contains(".temp.") &&                       // ffmpeg's half-written conversion
                !Regex("\\.f\\d+\\.\\w+$").containsMatchIn(it.name)    // unmerged video / audio pieces
        } ?: emptyList()
        if (files.isEmpty()) throw RuntimeException("no output file was produced")
        return files.sortedWith(
            compareBy<File> { it.name.endsWith(".description") }
                .thenBy { if (preferExt != null && it.extension.equals(preferExt, true)) 0 else 1 }
                .thenByDescending { it.length() }
        )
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
