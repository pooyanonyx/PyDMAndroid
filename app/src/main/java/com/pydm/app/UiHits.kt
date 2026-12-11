package com.pydm.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private data class HitRow(
    val key: String, val artist: String, val variants: List<String>, val song: Song,
    val rank: Int, val plen: Int, val have: Boolean
)

private val HIT_LEVELS = listOf(
    Triple("top", "Only the biggest hits", 0.40),
    Triple("balanced", "Balanced (recommended)", 0.20),
    Triple("more", "More songs", 0.10)
)

/** Hits: type several artists; only the songs that really are theirs AND listened to a lot are listed / queued. */
@Composable
fun HitsPanel(goQueue: () -> Unit) {
    val prefs = Manager.prefs
    val scope = rememberCoroutineScope()
    val ready by App.ytReady.collectAsState()
    val log by Manager.ytLog.collectAsState()
    var names by remember { mutableStateOf(prefs.hitsNames) }
    var perArtist by remember { mutableStateOf(prefs.hitsPerArtist.toString()) }
    var level by remember { mutableStateOf(prefs.hitsLevel) }
    var auto by remember { mutableStateOf(prefs.hitsAuto) }
    var useYt by remember { mutableStateOf(prefs.musicYoutube) }
    var format by remember { mutableStateOf(prefs.musicFormat) }
    var artistFolder by remember { mutableStateOf(prefs.musicArtistFolder) }
    var numbered by remember { mutableStateOf(prefs.musicNumbered) }
    var skipExisting by remember { mutableStateOf(prefs.musicSkipExisting) }
    var startNow by remember { mutableStateOf(prefs.startNow) }
    var busy by remember { mutableStateOf("") }
    var info by remember { mutableStateOf("") }
    var showLog by remember { mutableStateOf(false) }
    val rows = remember { mutableStateListOf<HitRow>() }
    val ticked = remember { mutableStateListOf<String>() }
    val sched = remember { ScheduleState() }

    fun queue(list: List<HitRow>) {
        if (list.isEmpty()) { info = "Nothing ticked."; return }
        val entries = list.map {
            Manager.MusicEntry(it.artist, it.song.title, it.song.album, it.song.year, it.song.duration, it.song.url,
                it.rank, it.plen, it.variants, it.song.extra)
        }
        val (added, skipped) = Manager.addMusic(entries, startNow, sched.millis())
        info = "$added song(s) added to the queue" + if (skipped > 0) " · $skipped duplicate(s) skipped" else ""
        sched.reset()
        if (added > 0) goQueue()
    }

    fun find() {
        val list = splitArtistNames(names)
        if (list.isEmpty()) { info = "Type at least one artist name first."; return }
        val n = (perArtist.toIntOrNull() ?: 15).coerceIn(1, 100)
        prefs.hitsNames = names; prefs.hitsPerArtist = n
        val opt = HitOptions(n, HIT_LEVELS.firstOrNull { it.first == level }?.third ?: 0.2, useYt)
        rows.clear(); ticked.clear(); info = ""
        busy = "Searching hits… 0/${list.size}"
        Manager.log("--- Finding hits: ${list.joinToString(", ")} ---")
        scope.launch {
            val api = MusicApi(prefs.proxyCfg())
            val sem = Semaphore(3)
            var finished = 0
            val results = coroutineScope {
                list.map { name ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            val r = try { api.hitsFor(name, opt, Manager::log) } catch (e: Throwable) {
                                Manager.log("[$name] failed: ${e.message}"); null
                            }
                            withContext(Dispatchers.Main) { finished++; busy = "Searching hits… $finished/${list.size}" }
                            r
                        }
                    }
                }.awaitAll()
            }
            val queued = Manager.items.value.filter { it.kind == "music" && it.status != Status.CANCELLED }
                .map { songSignature(it.opts["artist"] ?: "", it.opts["title"] ?: "") }.toSet()
            val done = Manager.history.value.filter { it.ok && it.kind == "music" }
                .map { songSignature(it.opts["artist"] ?: "", it.opts["title"] ?: "") }.toSet()
            val newRows = ArrayList<HitRow>()
            for (r in results.filterNotNull()) {
                val variants = (IranianArtists.variants(r.query) + r.artist.name + r.query).distinct().take(6)
                r.hits.forEachIndexed { i, s ->
                    val key = songSignature(s.artist, s.title)
                    newRows.add(HitRow(key, r.artist.name, variants, s, i + 1, r.hits.size, key in queued || key in done))
                }
            }
            rows.addAll(newRows)
            ticked.addAll(newRows.filter { !it.have }.map { it.key })
            busy = ""
            val failed = results.count { it == null }
            info = "${newRows.size} hit(s) from ${results.size - failed} artist(s)." +
                (if (failed > 0) " $failed artist(s) failed (see Log)." else "") +
                (if (newRows.isNotEmpty()) " Untick what you do not want, then press “Download ticked”." else " Nothing found — check the spelling or the proxy.")
            if (newRows.isEmpty()) showLog = true
            if (auto && newRows.isNotEmpty()) queue(newRows.filter { !it.have })
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("Hits ★")
        if (ready == "loading") Hint("Preparing yt-dlp and ffmpeg…")
        if (ready.startsWith("error")) Text("yt-dlp is not ready: ${ready.removePrefix("error: ")}", color = MaterialTheme.colorScheme.error)
        Hint("Type one or more artists (one per line, or separated by commas). For each artist only the songs that really are theirs and " +
            "listened to a lot (compared with their own biggest song) are listed — so you do not download 50 songs to keep 10.")
        Field(names, { names = it }, "Artists — e.g. سامی بیگی, گوگوش, Mohsen Chavoshi", singleLine = false, minLines = 3)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(perArtist, { perArtist = it.filter { c -> c.isDigit() }.take(3) }, "Max per artist", Modifier.width(150.dp), number = true)
            Drop("", HIT_LEVELS.map { it.first to it.second }, level) { level = it; prefs.hitsLevel = it }
        }
        Hint("Choosiness: only the biggest = at least 40% of the top song's listens · balanced = 20% · more songs = 10%.")
        CheckRow("Also search YouTube (views help to find the real hits; needed for artists missing from the catalogs)", useYt) { useYt = it; prefs.musicYoutube = it }
        CheckRow("Queue them automatically when found (otherwise you first see the list)", auto) { auto = it; prefs.hitsAuto = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (busy.isNotEmpty()) "Searching…" else "Find hits", { find() }, primary = true, enabled = busy.isEmpty() && ready == "ready")
            Btn("Add famous Iranian singers", {
                val have = splitArtistNames(names)
                val haveKeys = have.map { normText(it) }.toSet()
                val add = IranianArtists.famousNames().filter { normText(it) !in haveKeys }
                names = (have + add).joinToString("\n"); prefs.hitsNames = names
            }, enabled = busy.isEmpty())
            Btn(if (showLog) "Hide log" else "Log", { showLog = !showLog })
        }
        if (busy.isNotEmpty()) Hint(busy)
        if (info.isNotEmpty()) Hint(info)

        if (rows.isNotEmpty()) {
            HorizontalDivider()
            Hint("${rows.size} hit(s) · ${ticked.size} ticked")
            Card(Modifier.fillMaxWidth().height(380.dp)) {
                LazyColumn(Modifier.padding(4.dp)) {
                    itemsIndexed(rows) { _, r ->
                        Row(Modifier.fillMaxWidth().clickable { if (r.key in ticked) ticked.remove(r.key) else ticked.add(r.key) },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(r.key in ticked, { if (it) ticked.add(r.key) else ticked.remove(r.key) })
                            Column(Modifier.weight(1f)) {
                                Text("${r.artist} — ${r.song.title}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(listOf(r.song.album, r.song.year).filter { it.isNotEmpty() }.joinToString(" · ") +
                                    "  ·  hit score ${r.song.hitScore}  ·  " + r.song.sources.joinToString("/") +
                                    if (r.have) "  ·  already have" else "",
                                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("Tick all", { ticked.clear(); ticked.addAll(rows.map { it.key }) })
                Btn("Untick all", { ticked.clear() })
                Btn("Download ticked", { queue(rows.filter { it.key in ticked }) }, primary = true, enabled = ticked.isNotEmpty())
            }
            Drop("Format:", listOf("mp3_128" to "MP3 128", "mp3_192" to "MP3 192", "mp3_256" to "MP3 256", "mp3_320" to "MP3 320", "m4a" to "M4A original"), format) { format = it; prefs.musicFormat = it }
            CheckRow("Separate folder per artist", artistFolder) { artistFolder = it; prefs.musicArtistFolder = it }
            CheckRow("Number files by hit rank (01, 02…)", numbered) { numbered = it; prefs.musicNumbered = it }
            CheckRow("Skip songs already downloaded / in the queue", skipExisting) { skipExisting = it; prefs.musicSkipExisting = it }
            CheckRow("Start immediately", startNow) { startNow = it; prefs.startNow = it }
            SchedulePicker(sched)
            Hint("Songs are saved in the Music folder set in Settings, with name, artist, album and cover. For personal use only, with music you have the right to copy.")
        }

        if (showLog) {
            Card(Modifier.fillMaxWidth().height(220.dp)) {
                LazyColumn(Modifier.padding(8.dp)) {
                    itemsIndexed(log.takeLast(120)) { _, line -> Text(line, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
