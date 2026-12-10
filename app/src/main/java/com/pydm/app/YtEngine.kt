package com.pydm.app

import android.content.Context
import android.media.MediaMetadataRetriever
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
                YtRuntime.clearCache(ctx)       // a stale solved player also gives 403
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
        YtRuntime.apply(ctx, r)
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
     * Audio-only download, shared by "YouTube -> Audio only" and "Music". Tags and cover are written
     * afterwards by the app (AudioTagger). Fallbacks, so a missing encoder never leaves nothing:
     *  normal -> other YouTube clients -> any audio stream -> keep the stream as delivered (no ffmpeg)
     */
    private fun downloadAudio(source: String, outTemplate: String, fmt: String, description: Boolean, info: Boolean): List<File> {
        val preferExt = if (fmt == "m4a") "m4a" else "mp3"
        // (use other YouTube client, simple settings, keep raw stream)
        val plan = listOf(Triple(false, false, false), Triple(true, false, false), Triple(false, true, false),
            Triple(true, true, false), Triple(true, true, true))
        var last: Throwable? = null
        for ((level, step) in plan.withIndex()) {
            val (otherClient, simple, raw) = step
            checkStop()
            if (level > 0) deletePartial()       // another stream must not be appended to an old piece
            val r = baseRequest(source, light = otherClient)
            r.addOption("-f", if (simple) (if (raw) "ba[ext=m4a]/ba/b" else "ba/b") else "bestaudio[ext=m4a]/bestaudio/best")
            if (otherClient) r.addOption("--extractor-args", "youtube:player_client=android_vr,web_safari,tv")
            if (!raw) {
                r.addOption("-x")
                addAudioFormat(r, fmt, withQuality = !simple)
            }
            if (description) r.addOption("--write-description")
            if (info) r.addOption("--write-info-json")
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

    private fun deletePartial() {
        workDir.listFiles()?.filter { it.name.endsWith(".part") || it.name.endsWith(".ytdl") }?.forEach { it.delete() }
    }

    /** A YouTube link downloaded as sound only. */
    private fun downloadYoutubeAudio(): List<File> {
        val prefix = item.opts["prefix"] ?: ""
        cb.onStarted(item.filename, 0)
        cb.onNote("")
        val files = downloadAudio(
            item.url, File(workDir, prefix.replace("%", "%%") + "%(title).180B.%(ext)s").absolutePath,
            item.opts["audio_format"] ?: "mp3_192", cfg.saveDescription, info = true
        )
        tagYoutubeAudio(files.first())
        return files
    }

    /** Name, singer and cover of a plain YouTube video, taken from what yt-dlp knows about it. */
    private fun tagYoutubeAudio(media: File) {
        try {
            val infoFile = workDir.listFiles()?.firstOrNull { it.name.endsWith(".info.json") } ?: return
            val j = JSONObject(infoFile.readText())
            fun s(k: String) = if (j.isNull(k)) "" else j.optString(k)
            var title = s("track")
            var artist = s("artist").ifEmpty { s("creator") }
            val videoTitle = s("title")
            val channel = s("channel").ifEmpty { s("uploader") }.removeSuffix(" - Topic").removeSuffix("VEVO").trim()
            if (title.isEmpty()) {
                val parts = videoTitle.split(Regex("\\s[-–—]\\s"), limit = 2)
                if (artist.isEmpty() && parts.size == 2) { artist = parts[0].trim(); title = parts[1].trim() }
                else title = videoTitle
            }
            val t = AudioTagger.Tags()
            t.title = title
            t.artist = artist.ifEmpty { channel }
            t.albumArtist = t.artist
            t.album = s("album")
            t.year = s("release_year").ifEmpty { s("release_date").ifEmpty { s("upload_date") }.take(4) }
            cb.onNote("Adding cover and tags…")
            t.coverJpeg = MusicMeta(cfg.proxyCfg).cover("", item.url)
            writeTags(media, t)
        } catch (e: Exception) {
            Manager.log("Tags could not be written (${media.name}): ${e.message}")
        }
    }

    private fun writeTags(media: File, t: AudioTagger.Tags) {
        if (!AudioTagger.write(media, t))
            Manager.log("${media.name}: a .${media.extension} file cannot hold tags / a cover; saved without them.")
        else if (t.coverJpeg == null) Manager.log("${media.name}: no cover picture was found.")
    }

    private fun downloadVideo(): List<File> {
        if (item.opts["media"] == "audio") return downloadYoutubeAudio()
        val prefix = item.opts["prefix"] ?: ""
        cb.onStarted(item.filename, 0)
        var last: Throwable? = null
        for (level in 0..1) {
            checkStop()
            if (level > 0) deletePartial()
            val r = baseRequest(item.url, light = level == 1)
            r.addOption("-f", formatSelector(item.opts["resolution"]?.toIntOrNull() ?: cfg.ytResolution))
            if (level == 1) r.addOption("--extractor-args", "youtube:player_client=android_vr,web_safari,tv")
            r.addOption("--merge-output-format", "mp4")
            // Opus-in-MP4 is silent in many players -> convert to AAC
            r.addOption("--postprocessor-args", "Merger:-c:v copy -c:a aac -b:a 192k")
            if (cfg.saveDescription) r.addOption("--write-description")
            r.addOption("-o", File(workDir, prefix.replace("%", "%%") + "%(title).180B.%(ext)s").absolutePath)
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

    /** A YouTube video that may be the song: its link, whether its length agrees with the catalogue, its length. */
    private class Source(val url: String, val exact: Boolean, val length: Int)

    private fun downloadMusic(): List<File> {
        val fmt = item.opts["audio_format"] ?: "mp3_192"
        val base = musicBasename(item.opts)
        val template = File(workDir, base.replace("%", "%%") + ".%(ext)s").absolutePath
        val expected = item.opts["duration"]?.toIntOrNull() ?: 0
        val originalOnly = item.opts["strict"] != "0"
        cb.onStarted(item.filename, 0)

        val direct = item.url.takeIf { it.startsWith("http") }
        val directLen = item.opts["yt_duration"]?.toIntOrNull() ?: 0
        val queue = ArrayList<Source>()
        // a half-finished download continues with the SAME video
        item.opts["pick_url"]?.takeIf { it.startsWith("http") }
            ?.let { queue.add(Source(it, true, item.opts["pick_len"]?.toIntOrNull() ?: 0)) }
        // the link of the song list, when its length agrees with the catalogue
        if (direct != null && MusicMatch.durationOk(expected, directLen) && queue.none { it.url == direct })
            queue.add(Source(direct, true, directLen))
        val tried = HashSet<String>()
        var searched = false
        var problem = "no matching YouTube video was found for this song"
        while (tried.size < 5) {
            checkStop()
            if (queue.isEmpty()) {
                if (searched) break
                searched = true
                cb.onNote("Searching…")
                queue.addAll(searchMusicSources(expected, originalOnly).filter { it.url !in tried })
                // the song list's own link has another length than the catalogue: still the song, last resort
                if (direct != null && direct !in tried && queue.none { it.url == direct }) queue.add(Source(direct, false, directLen))
                if (queue.isEmpty()) break
            }
            val src = queue.removeAt(0)
            if (!tried.add(src.url)) continue
            useSource(src.url)
            cb.onOpts(mapOf("pick_url" to src.url, "pick_len" to src.length.toString()))
            cb.onNote("")
            val files = try {
                downloadAudio(src.url, template, fmt, description = false, info = false)
            } catch (s: StopDownload) {
                throw s
            } catch (e: Throwable) {
                val msg = e.message ?: e.toString()
                if (stopReason.isNotEmpty() || !isPermanentError(msg)) throw e
                problem = msg.lines().lastOrNull { it.contains("ERROR", true) } ?: msg.take(150)
                cb.onOpts(mapOf("pick_url" to ""))
                continue                                  // this upload is gone: try the next one
            }
            val actual = secondsOf(files.first())
            // the file must be as long as the video said, otherwise the download was cut short
            if (src.length > 0 && actual > 0 && !MusicMatch.durationOk(src.length, actual)) {
                problem = "incomplete download (${clock(actual)} instead of ${clock(src.length)})"
                Manager.log("${item.filename}: ${src.url} - $problem")
                workDir.listFiles()?.forEach { it.delete() }
                cb.onOpts(mapOf("pick_url" to ""))
                continue
            }
            val real = if (actual > 0) actual else src.length
            if (expected > 0 && real > 0 && !MusicMatch.durationOk(expected, real)) {
                // the same song, only another length (video intro / outro, radio edit …):
                // what was found replaces the catalogue length, there is nothing to reject
                Manager.log("${item.filename}: using the version found on YouTube (${clock(real)} instead of ${clock(expected)})")
                cb.onOpts(mapOf("duration" to real.toString()))
            }
            tagSong(files.first(), src.url)
            return files
        }
        // "video unavailable" = permanent: retrying the same search would not help
        throw RuntimeException("ERROR: video unavailable for this song: $problem" +
            if (originalOnly) ". Live / cover / remix versions are skipped; turn off \"Original version only\" to allow them." else "")
    }

    /** A partial file of another upload must never be continued. */
    private fun useSource(source: String) {
        val marker = File(workDir, "source.txt")
        if (marker.exists() && marker.readText() != source) workDir.listFiles()?.forEach { it.delete() }
        workDir.mkdirs()
        marker.writeText(source)
    }

    private fun tagSong(media: File, source: String) {
        try {
            cb.onNote("Adding cover and tags…")
            val api = MusicMeta(cfg.proxyCfg)
            val m = api.resolve(item.opts)
            val t = AudioTagger.Tags()
            t.title = m["title"].orEmpty()
            t.artist = m["artist"].orEmpty()
            t.albumArtist = m["album_artist"].orEmpty().ifEmpty { t.artist }
            t.album = m["album"].orEmpty()
            t.year = m["year"].orEmpty()
            t.genre = m["genre"].orEmpty()
            t.track = m["track_no"]?.toIntOrNull() ?: 0
            t.trackTotal = m["track_total"]?.toIntOrNull() ?: 0
            t.disc = m["disc_no"]?.toIntOrNull() ?: 0
            t.coverJpeg = api.cover(m["cover"].orEmpty(), source)
            writeTags(media, t)
        } catch (e: Exception) {
            Manager.log("Tags could not be written (${media.name}): ${e.message}")
        }
    }

    private fun secondsOf(f: File): Int {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(f.absolutePath)
            ((r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000).toInt()
        } catch (e: Exception) { 0 } finally { r.release() }
    }

    private fun clock(s: Int) = "${s / 60}:${(s % 60).toString().padStart(2, '0')}"

    /** One flat YouTube search. */
    private fun flatSearch(text: String): List<MusicMatch.Cand> {
        val r = YoutubeDLRequest("ytsearch10:$text")
        r.addOption("--flat-playlist")
        r.addOption("-J")
        r.addOption("--no-warnings")
        if (cfg.proxy.isNotBlank()) r.addOption("--proxy", cfg.proxy.trim())
        val out = YoutubeDL.getInstance().execute(r, processId = item.id + "-s").out
        val entries = JSONObject(out.substring(out.indexOf('{'))).optJSONArray("entries") ?: return emptyList()
        return (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }.map { e ->
            val u = e.optString("url").takeIf { it.startsWith("http") }
                ?: "https://www.youtube.com/watch?v=${e.optString("id")}"
            val channel = e.optString("channel").ifEmpty { e.optString("uploader") }
            MusicMatch.Cand(u, normText(e.optString("title")), normText(channel), e.optInt("duration", 0), e.optLong("view_count", 0))
        }
    }

    /**
     * Searches YouTube with several different questions (singer + title, "official audio", the auto-generated
     * "Topic" channel, album name, every spelling of the singer) and judges all answers together.
     * Returns the videos that really are the song: the ones of the right length first, then the same song
     * with another length.
     */
    private fun searchMusicSources(expected: Int, originalOnly: Boolean): List<Source> {
        val title = item.opts["title"].orEmpty()
        val artist = item.opts["artist"].orEmpty()
        val album = item.opts["album"].orEmpty()
        val names = ((item.opts["artist_variants"] ?: "") + "|" + artist).split("|")
            .map { it.trim() }.filter { it.isNotBlank() }.distinctBy { normText(it) }
        val queries = LinkedHashSet<String>()
        queries.add("$artist $title")
        queries.add("$artist $title official audio")
        queries.add("$title $artist topic")
        if (album.isNotBlank()) queries.add("$artist $title $album")
        names.filter { normText(it) != normText(artist) }.forEach { queries.add("$it $title") }

        val seen = LinkedHashMap<String, MusicMatch.Cand>()
        var picks = emptyList<MusicMatch.Pick>()
        var failure: Throwable? = null
        for (text in queries.map { it.trim() }.distinct().take(5)) {
            checkStop()
            try {
                flatSearch(text).forEach { seen.putIfAbsent(it.url, it) }
            } catch (e: StopDownload) {
                throw e
            } catch (e: Throwable) {
                failure = e
                continue
            }
            picks = MusicMatch.rank(ArrayList(seen.values), titleKey(title), normText(title),
                names.map { normText(it) }, expected, originalOnly)
            val best = picks.firstOrNull()
            if (best != null && best.exact && best.score >= 8.5) break   // title, singer and length all agree
        }
        if (picks.isEmpty() && seen.isEmpty() && failure != null) throw failure   // no answer at all: a network problem
        return picks.map { Source(it.cand.url, it.exact, it.cand.duration) }
    }

    /** Finished media files (and the description) in the work folder; the wanted extension comes first. */
    private fun collect(preferExt: String? = null): List<File> {
        val files = workDir.listFiles()?.filter {
            it.isFile && it.length() > 0 &&
                !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") && !it.name.endsWith(".temp") &&
                !it.name.endsWith(".info.json") && it.name != "source.txt" &&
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
