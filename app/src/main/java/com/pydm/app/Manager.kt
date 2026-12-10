package com.pydm.app

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.io.File
import java.util.concurrent.TimeUnit

private interface Stoppable { fun stop(reason: String) }

/** The download queue: model + scheduler. One instance for the whole app. */
object Manager {
    lateinit var app: Context
        private set
    lateinit var prefs: Prefs
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: StateFlow<List<Item>> = _items
    private val _history = MutableStateFlow<List<HistoryRec>>(emptyList())
    val history: StateFlow<List<HistoryRec>> = _history
    private val _sizeInfo = MutableStateFlow("")
    val sizeInfo: StateFlow<String> = _sizeInfo
    val ytLog = MutableStateFlow<List<String>>(emptyList())

    private val workers = HashMap<String, Stoppable>()
    @Volatile private var measuring = HashSet<String>()
    private var started = false

    fun init(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        prefs = Prefs(app)
        _history.value = Store.loadHistory(app)
        // nothing auto-starts after a restart
        _items.value = Store.loadQueue(app).map {
            when {
                it.status == Status.FAILED -> it
                it.status == Status.SCHEDULED && it.scheduled > 0 -> it
                else -> it.copy(status = Status.PAUSED)
            }
        }
        scope.launch {
            while (true) {
                delay(1000)
                tick()
            }
        }
    }

    fun log(text: String) {
        ytLog.update { (it + text).takeLast(400) }
    }

    // ---- helpers ----
    private fun update(id: String, f: (Item) -> Item) {
        _items.update { l -> l.map { if (it.id == id) f(it) else it } }
    }

    private fun get(id: String) = _items.value.firstOrNull { it.id == id }

    private fun persist() = Store.saveQueue(app, _items.value)

    private fun initialStatus(start: Boolean, scheduled: Long) =
        if (scheduled > System.currentTimeMillis()) Status.SCHEDULED else if (start) Status.QUEUED else Status.PAUSED

    private fun wakeService() {
        val busy = _items.value.any { it.status in listOf(Status.QUEUED, Status.SCHEDULED, Status.CONNECTING, Status.DOWNLOADING) }
        if (busy) {
            try { ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java)) } catch (_: Exception) { }
        }
    }

    // ---- adding ----
    fun addHttp(entries: List<BatchEntry>, subDir: String, start: Boolean, scheduled: Long = 0): Int {
        val taken = _items.value.map { it.filename }.toMutableSet()
        val new = entries.map { (url, name) ->
            val urlName = filenameFromUrl(url)
            val auto = name.isEmpty() && (urlName.isEmpty() || !urlName.contains('.'))
            var fn = name.ifEmpty { urlName.ifEmpty { "download" } }
            if (fn in taken) {
                val stem = fn.substringBeforeLast('.', fn)
                val ext = if (fn.contains('.')) "." + fn.substringAfterLast('.') else ""
                var i = 1
                while ("$stem ($i)$ext" in taken) i++
                fn = "$stem ($i)$ext"
            }
            taken.add(fn)
            Item(kind = "http", url = url, subDir = subDir, filename = fn, autoName = auto,
                status = initialStatus(start, scheduled), scheduled = if (scheduled > System.currentTimeMillis()) scheduled else 0)
        }
        return insert(new)
    }

    fun addYoutube(entries: List<YtEntry>, subDir: String, start: Boolean, scheduled: Long = 0): Int {
        val p = prefs
        val new = entries.map { e ->
            val width = maxOf(2, e.plen.toString().length)
            val prefix = if (e.playlist != null) e.index.toString().padStart(width, '0') + " - " else ""
            val audio = p.ytFormat == "audio"
            val ext = if (!audio) "mp4" else if (p.ytAudioFormat == "m4a") "m4a" else "mp3"
            val name = if (e.title.isNotEmpty()) prefix + sanitizeFilename(e.title) + "." + ext
            else "YouTube ${youtubeVideoId(e.url)}".trim()
            val folder = listOf(subDir, e.playlist?.let { sanitizeFilename(it, "playlist") } ?: "").filter { it.isNotEmpty() }.joinToString("/")
            Item(kind = "youtube", url = e.url, subDir = folder, filename = name, autoName = false,
                status = initialStatus(start, scheduled), scheduled = if (scheduled > System.currentTimeMillis()) scheduled else 0,
                opts = mapOf("prefix" to prefix, "resolution" to p.ytResolution,
                    "media" to (if (audio) "audio" else "video"), "audio_format" to p.ytAudioFormat))
        }
        return insert(new)
    }

    data class MusicEntry(
        val artist: String, val title: String, val album: String, val year: String, val duration: Int,
        val url: String, val index: Int, val plen: Int, val variants: List<String>,
        val extra: Map<String, String> = emptyMap()        // SONG_EXTRA_KEYS
    )

    private val lastSkipped = MutableStateFlow(0)

    /** Returns (added, skipped). Songs already queued / downloaded earlier / repeated are skipped. */
    fun addMusic(entries: List<MusicEntry>, start: Boolean, scheduled: Long = 0): Pair<Int, Int> {
        val p = prefs
        val queued = _items.value.filter { it.kind == "music" && it.status != Status.CANCELLED }
            .map { songSignature(it.opts["artist"] ?: "", it.opts["title"] ?: "") }.toMutableSet()
        val done = _history.value.filter { it.ok && it.kind == "music" }
            .map { songSignature(it.opts["artist"] ?: "", it.opts["title"] ?: "") }.toSet()
        val batch = HashSet<String>()
        var skipped = 0
        val new = ArrayList<Item>()
        for (e in entries) {
            val sig = songSignature(e.artist, e.title)
            if (!batch.add(sig)) { skipped++; continue }
            if (p.musicSkipExisting && (sig in queued || sig in done)) { skipped++; continue }
            queued.add(sig)
            val ext = if (p.musicFormat == "m4a") "m4a" else "mp3"
            val opts = mapOf(
                "artist" to e.artist, "title" to e.title, "album" to e.album, "year" to e.year,
                "duration" to e.duration.toString(), "audio_format" to p.musicFormat,
                "index" to e.index.toString(), "plen" to e.plen.toString(),
                "numbered" to (if (p.musicNumbered) "1" else "0"),
                "query" to "${e.artist} ${e.title}", "artist_variants" to e.variants.joinToString("|"),
                "strict" to (if (p.musicStrictLength) "1" else "0")
            ) + e.extra
            val name = musicBasename(opts) + "." + ext
            new.add(Item(kind = "music", url = if (e.url.startsWith("http")) e.url else "ytsearch:${e.artist} ${e.title}",
                subDir = "Music" + if (p.musicArtistFolder && e.artist.isNotEmpty()) "/" + sanitizeFilename(e.artist, "music") else "",
                filename = name, autoName = false, status = initialStatus(start, scheduled),
                scheduled = if (scheduled > System.currentTimeMillis()) scheduled else 0, opts = opts))
        }
        lastSkipped.value = skipped
        return insert(new) to skipped
    }

    private fun insert(new: List<Item>): Int {
        if (new.isEmpty()) return 0
        _items.update { it + new }
        persist()
        if (prefs.preflight) measure(new, gate = true)
        schedule()
        wakeService()
        return new.size
    }

    // ---- queue import / export ----
    private fun exportable() = _items.value.filter { it.status != Status.COMPLETED && it.status != Status.CANCELLED }

    fun exportableCount(): Int = exportable().size

    /** The unfinished queue as a JSON document (a backup that can be imported again). */
    fun exportQueueJson(): String {
        val arr = JSONArray()
        exportable().forEach { arr.put(it.toJson()) }
        return JSONObject().put("app", "PyDownloadManager").put("version", 1)
            .put("exported", System.currentTimeMillis()).put("items", arr).toString(2)
    }

    /** Adds the items of an exported queue file. Returns (added, skipped); items already in the queue
     *  (same link, folder and file name) are skipped. Imported items start paused. */
    fun importQueueJson(text: String): Pair<Int, Int> {
        val arr = try {
            val t = text.trim().removePrefix("\uFEFF")
            if (t.startsWith("[")) JSONArray(t) else JSONObject(t).getJSONArray("items")
        } catch (e: Exception) { throw IllegalArgumentException("This is not a valid queue file.") }
        val seen = _items.value.map { Triple(it.url, it.subDir, it.filename) }.toMutableSet()
        val now = System.currentTimeMillis()
        val fresh = ArrayList<Item>()
        var skipped = 0
        for (i in 0 until arr.length()) {
            val item = runCatching { Item.fromJson(arr.getJSONObject(i)) }.getOrNull()
            if (item == null || item.url.isBlank() || item.status == Status.COMPLETED || item.status == Status.CANCELLED ||
                !seen.add(Triple(item.url, item.subDir, item.filename))) { skipped++; continue }
            val keep = item.scheduled > now
            fresh.add(item.copy(
                id = UUID.randomUUID().toString(), status = if (keep) Status.SCHEDULED else Status.PAUSED,
                downloaded = 0, speed = 0, percent = -1, error = "", note = "", pending = "",
                scheduled = if (keep) item.scheduled else 0, added = now
            ))
        }
        return insert(fresh) to skipped
    }

    // ---- size check ----
    fun measure(items: List<Item>, gate: Boolean = false, force: Boolean = false) {
        val todo = items.filter {
            it.status !in listOf(Status.COMPLETED, Status.CANCELLED, Status.CONNECTING, Status.DOWNLOADING) &&
                (force || it.total <= 0)
        }
        if (todo.isEmpty()) { refreshSizeInfo(); return }
        if (gate) synchronized(this) { todo.forEach { measuring.add(it.id) } }
        scope.launch {
            val deadline = System.currentTimeMillis() + 90_000
            val pc = prefs.proxyCfg()
            val client = ProxyUtil.applyTo(OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS), pc, enabled = pc.forDirect).build()
            var done = 0
            for (it in todo) {
                if (System.currentTimeMillis() > deadline) break
                if (it.kind == "http") {
                    val size = probeHttp(client, it.url)
                    if (size > 0) update(it.id) { x -> if (x.status == Status.DOWNLOADING) x else x.copy(total = size) }
                } else if (it.kind == "music") {
                    val d = (it.opts["duration"]?.toIntOrNull() ?: 0).let { v -> if (v == 0) 240 else v }
                    val fm = it.opts["audio_format"] ?: "mp3_192"
                    val rate = if (fm == "m4a") 16500 else (fm.removePrefix("mp3_").toIntOrNull() ?: 192) * 125
                    update(it.id) { x -> x.copy(total = (d * rate * 1.03).toLong(), opts = x.opts + ("size_est" to "1")) }
                }
                done++
                _sizeInfo.value = "Measuring size… $done / ${todo.size}"
            }
            synchronized(this@Manager) { todo.forEach { measuring.remove(it.id) } }
            refreshSizeInfo()
            persist()
            schedule()
        }
    }

    private fun probeHttp(client: OkHttpClient, url: String): Long {
        for (method in listOf("HEAD", "GET")) {
            try {
                val b = Request.Builder().url(url).header("User-Agent", "PyDownloadManager/1.0")
                    .header("Accept-Encoding", "identity")
                if (method == "GET") b.header("Range", "bytes=0-0").get() else b.head()
                client.newCall(b.build()).execute().use { r ->
                    val cr = r.header("Content-Range")
                    Regex("/(\\d+)\\s*$").find(cr ?: "")?.let { m -> return m.groupValues[1].toLong() }
                    val len = r.header("Content-Length")?.toLongOrNull() ?: 0L
                    if (len > 1 || (method == "HEAD" && len > 0)) return len
                }
            } catch (_: Exception) { }
        }
        return 0
    }

    fun refreshSizeInfo() {
        val pend = _items.value.filter { it.status !in listOf(Status.COMPLETED, Status.CANCELLED, Status.FAILED) }
        if (pend.isEmpty()) { _sizeInfo.value = ""; return }
        val total = pend.sumOf { maxOf(it.total, it.downloaded) }
        val unknown = pend.count { it.total <= 0 }
        val est = pend.count { it.opts["size_est"] == "1" }
        val notes = listOfNotNull(if (est > 0) "$est estimated" else null, if (unknown > 0) "$unknown unknown" else null)
        _sizeInfo.value = (if (unknown > 0) "at least " else if (est > 0) "≈ " else "") + fmtSize(total) +
            " for ${pend.size} file(s)" + if (notes.isNotEmpty()) " (${notes.joinToString(", ")})" else ""
    }

    // ---- scheduler ----
    fun schedule() {
        val limit = maxOf(1, prefs.maxConcurrent)
        synchronized(this) {
            for (item in _items.value) {
                if (workers.size >= limit) break
                // YouTube / music wait while yt-dlp is being prepared or replaced
                if (item.kind != "http" && (App.ytReady.value == "loading" || YtUpdater.busy.value)) continue
                if (item.status == Status.QUEUED && item.id !in measuring && item.id !in workers) startWorker(item)
            }
        }
    }

    private fun config(): EngineConfig = EngineConfig(
        timeout = prefs.timeout, retries = prefs.retries, speedLimitBytes = prefs.speedLimitKb * 1024L,
        headers = parseHeaders(prefs.headers), proxy = prefs.proxy, proxyCfg = prefs.proxyCfg(),
        ytResolution = prefs.ytResolution.toIntOrNull() ?: 720, ytRetryForever = prefs.ytRetryForever,
        saveDescription = prefs.ytDescription
    )

    private fun startWorker(item: Item) {
        update(item.id) { it.copy(status = Status.CONNECTING, error = "", note = "", speed = 0, pending = "") }
        val id = item.id
        val cfg = config()
        val work = Storage.workDir(app, id)
        val cb = object : EngineCallbacks {
            override fun onStarted(name: String, total: Long) = update(id) {
                it.copy(filename = name, total = if (total > 0) total else it.total, status = Status.DOWNLOADING)
            }
            override fun onProgress(done: Long, total: Long, speed: Long) = update(id) {
                it.copy(downloaded = done, speed = speed, total = if (total > 0) total else it.total,
                    percent = if (total > 0) (done * 100 / total).toInt() else -1)
            }
            override fun onPercent(percent: Int, speed: Long) = update(id) { it.copy(percent = percent, status = Status.DOWNLOADING) }
            override fun onNote(text: String) = update(id) { it.copy(note = text) }
            override fun onOpts(changes: Map<String, String>) = update(id) { it.copy(opts = it.opts + changes) }
        }
        val engine: Stoppable
        val runner: () -> EngineResult
        if (item.kind == "http") {
            val e = HttpEngine(item.url, work, item.filename, item.autoName, cfg, cb)
            engine = object : Stoppable { override fun stop(reason: String) = e.requestStop(reason) }
            runner = { e.run() }
        } else {
            val e = YtEngine(app, item, work, cfg, cb)
            engine = object : Stoppable { override fun stop(reason: String) = e.requestStop(reason) }
            runner = { e.run() }
        }
        workers[id] = engine
        scope.launch {
            val result = try { runner() } catch (t: Throwable) { EngineResult("failed", t.message ?: t.toString()) }
            onOutcome(id, result, work)
        }
    }

    private fun onOutcome(id: String, r: EngineResult, work: File) {
        synchronized(this) { workers.remove(id) }
        val item = get(id)
        if (item == null) { work.deleteRecursively(); schedule(); return }
        val pending = item.pending
        when {
            pending == "remove" -> {
                work.deleteRecursively()
                _items.update { l -> l.filter { it.id != id } }
            }
            r.outcome == "completed" -> {
                try {
                    var size = 0L
                    var shownName = item.filename
                    if (item.kind == "http") {
                        val f = File(work, r.message)
                        size = f.length()
                        Storage.publish(app, f, Storage.folderFor(item), f.name)
                        shownName = f.name
                    } else {
                        val media = r.files.firstOrNull { !it.name.endsWith(".description") } ?: r.files.first()
                        size = media.length()
                        shownName = if (item.kind == "music") musicBasename(item.opts) + "." + media.extension else media.name
                        // a "sound only" fallback may arrive in an .mp4 container
                        if (Storage.isAudioItem(item) && shownName.endsWith(".mp4", true)) shownName = shownName.dropLast(4) + ".m4a"
                        val folder = Storage.folderFor(item)
                        Storage.publish(app, media, folder, shownName)
                        r.files.filter { it.name.endsWith(".description") }.forEach {
                            Storage.publish(app, it, folder, shownName.substringBeforeLast('.') + ".txt")
                        }
                    }
                    work.deleteRecursively()
                    update(id) { it.copy(status = Status.COMPLETED, filename = shownName, downloaded = size, total = size, speed = 0, note = "", percent = 100, pending = "") }
                    addHistory(item.copy(filename = shownName), true, "", size)
                } catch (e: Exception) {
                    update(id) { it.copy(status = Status.FAILED, error = "Saving the file failed: ${e.message}", speed = 0, note = "", pending = "") }
                    addHistory(item, false, e.message ?: "", item.downloaded)
                }
            }
            r.outcome == "paused" -> update(id) { it.copy(status = Status.PAUSED, speed = 0, note = "", pending = "") }
            r.outcome == "cancelled" -> {
                work.deleteRecursively()
                update(id) { it.copy(status = Status.CANCELLED, downloaded = 0, percent = -1, speed = 0, note = "", pending = "") }
            }
            else -> {
                update(id) { it.copy(status = Status.FAILED, error = r.message, speed = 0, note = "", pending = "") }
                addHistory(item, false, r.message, item.downloaded)
            }
        }
        persist()
        refreshSizeInfo()
        schedule()
    }

    private fun addHistory(item: Item, ok: Boolean, error: String, size: Long) {
        val rec = HistoryRec(item.filename, item.url, Storage.folderFor(item),
            size, ok, error, System.currentTimeMillis(), item.kind, item.opts + mapOf("subDir" to item.subDir))
        _history.update { it + rec }
        Store.saveHistory(app, _history.value)
    }

    // ---- scheduled start ----
    private fun tick() {
        val now = System.currentTimeMillis()
        val due = _items.value.filter { it.status == Status.SCHEDULED && it.scheduled in 1..now }
        if (due.isNotEmpty()) {
            _items.update { l -> l.map { if (it in due) it.copy(status = Status.QUEUED, scheduled = 0) else it } }
            persist()
            schedule()
            wakeService()
        }
    }

    fun isBusy() = _items.value.any { it.status in listOf(Status.QUEUED, Status.SCHEDULED, Status.CONNECTING, Status.DOWNLOADING) } || workers.isNotEmpty()

    // ---- user actions ----
    fun resume(ids: Collection<String>) {
        _items.update { l -> l.map { if (it.id in ids && it.status in listOf(Status.PAUSED, Status.SCHEDULED) && it.id !in workers) it.copy(status = Status.QUEUED, scheduled = 0) else it } }
        persist(); schedule(); wakeService()
    }

    fun pause(ids: Collection<String>) {
        for (id in ids) {
            val it = get(id) ?: continue
            val w = workers[id]
            if (w != null && it.pending.isEmpty()) { update(id) { x -> x.copy(pending = "pause") }; w.stop("pause") }
            else if (w == null && it.status in listOf(Status.QUEUED, Status.SCHEDULED)) update(id) { x -> x.copy(status = Status.PAUSED, scheduled = 0) }
        }
        persist()
    }

    fun cancel(ids: Collection<String>) {
        for (id in ids) {
            val it = get(id) ?: continue
            val w = workers[id]
            if (w != null) { if (it.pending != "remove") update(id) { x -> x.copy(pending = "cancel") }; w.stop("cancel") }
            else if (it.status in listOf(Status.QUEUED, Status.SCHEDULED, Status.PAUSED, Status.FAILED)) {
                Storage.workDir(app, id).deleteRecursively()
                update(id) { x -> x.copy(status = Status.CANCELLED, downloaded = 0, percent = -1, speed = 0) }
            }
        }
        persist(); schedule()
    }

    fun retry(ids: Collection<String>) {
        _items.update { l -> l.map {
            if (it.id in ids && it.status in listOf(Status.FAILED, Status.CANCELLED) && it.id !in workers)
                it.copy(status = Status.QUEUED, error = "", downloaded = if (it.status == Status.CANCELLED) 0 else it.downloaded) else it
        } }
        persist(); schedule(); wakeService()
    }

    fun remove(ids: Collection<String>) {
        for (id in ids) {
            val it = get(id) ?: continue
            val w = workers[id]
            if (w != null) { update(id) { x -> x.copy(pending = "remove") }; w.stop("cancel"); continue }
            if (it.status != Status.COMPLETED) Storage.workDir(app, id).deleteRecursively()
            _items.update { l -> l.filter { x -> x.id != id } }
        }
        persist(); schedule(); refreshSizeInfo()
    }

    fun scheduleAt(ids: Collection<String>, whenMs: Long) {
        _items.update { l -> l.map {
            if (it.id in ids && it.status !in listOf(Status.COMPLETED, Status.CONNECTING, Status.DOWNLOADING) && it.id !in workers)
                it.copy(status = Status.SCHEDULED, scheduled = whenMs, error = "") else it
        } }
        persist(); wakeService()
    }

    /** Schedules every unfinished item that is not running right now for the same start time. */
    fun scheduleAll(whenMs: Long): Int {
        val ids = _items.value.filter { it.status in listOf(Status.QUEUED, Status.PAUSED, Status.SCHEDULED) && it.id !in workers }.map { it.id }
        if (ids.isNotEmpty()) scheduleAt(ids, whenMs)
        return ids.size
    }

    fun clearFinished() {
        _items.update { l -> l.filter { it.status != Status.COMPLETED && it.status != Status.CANCELLED } }
        persist(); refreshSizeInfo()
    }

    fun pauseAll() = pause(_items.value.map { it.id })
    fun resumeAll() = resume(_items.value.map { it.id })

    fun move(id: String, delta: Int) {
        _items.update { l ->
            val i = l.indexOfFirst { it.id == id }
            val j = i + delta
            if (i < 0 || j < 0 || j >= l.size) l else l.toMutableList().also { m -> val x = m.removeAt(i); m.add(j, x) }
        }
        persist()
    }

    fun removeHistory(recs: Collection<HistoryRec>) {
        _history.update { l -> l.filter { it !in recs } }
        Store.saveHistory(app, _history.value)
    }

    fun clearHistory() { _history.value = emptyList(); Store.saveHistory(app, emptyList()) }

    fun redownload(rec: HistoryRec) {
        val sub = rec.opts["subDir"] ?: ""
        when (rec.kind) {
            "music" -> {
                val o = rec.opts
                val e = MusicEntry(o["artist"] ?: "", o["title"] ?: "", o["album"] ?: "", o["year"] ?: "",
                    o["duration"]?.toIntOrNull() ?: 0, if (rec.url.startsWith("http")) rec.url else "", o["index"]?.toIntOrNull() ?: 1,
                    o["plen"]?.toIntOrNull() ?: 1, (o["artist_variants"] ?: "").split("|").filter { it.isNotEmpty() },
                    o.filterKeys { it in SONG_EXTRA_KEYS })
                val old = prefs.musicSkipExisting
                prefs.musicSkipExisting = false
                addMusic(listOf(e), true)
                prefs.musicSkipExisting = old
            }
            "youtube" -> insert(listOf(Item(kind = "youtube", url = rec.url, subDir = sub, filename = rec.name, autoName = false,
                opts = mapOf("prefix" to (rec.opts["prefix"] ?: ""), "resolution" to (rec.opts["resolution"] ?: "720"),
                    "media" to (rec.opts["media"] ?: "video"), "audio_format" to (rec.opts["audio_format"] ?: "mp3_192")))))
            else -> insert(listOf(Item(kind = "http", url = rec.url, subDir = sub, filename = rec.name, autoName = true)))
        }
    }

    fun shutdownSave() = persist()
}
