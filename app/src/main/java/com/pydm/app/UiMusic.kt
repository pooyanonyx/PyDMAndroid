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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The Music tab has two modes: "By artist" (every song of one artist) and "Hits ★" (only the famous songs of many artists). */
@Composable
fun MusicScreen(goQueue: () -> Unit) {
    var mode by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("By artist", { mode = 0 }, primary = mode == 0)
            Btn("Hits ★", { mode = 1 }, primary = mode == 1)
        }
        // both stay composed while hidden, so searches, lists and typed text survive switching
        Box(Modifier.weight(1f)) {
            ModePane(mode == 0) { ArtistPanel(goQueue) }
            ModePane(mode == 1) { HitsPanel(goQueue) }
        }
    }
}

@Composable
private fun ModePane(visible: Boolean, content: @Composable () -> Unit) {
    val m = if (visible) Modifier.fillMaxSize() else Modifier.layout { _, _ -> layout(0, 0) { } }
    Box(m) { content() }
}

@Composable
private fun ArtistPanel(goQueue: () -> Unit) {
    val prefs = Manager.prefs
    val scope = rememberCoroutineScope()
    val ready by App.ytReady.collectAsState()
    val log by Manager.ytLog.collectAsState()
    var query by remember { mutableStateOf("") }
    var groups by remember { mutableStateOf<List<ArtistGroup>>(emptyList()) }
    var current by remember { mutableStateOf<ArtistGroup?>(null) }
    var songs by remember { mutableStateOf<List<Song>>(emptyList()) }
    var busy by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var hideVersions by remember { mutableStateOf(prefs.musicHideVersions) }
    var useYt by remember { mutableStateOf(prefs.musicYoutube) }
    var disco by remember { mutableStateOf(prefs.musicDiscography) }
    var topN by remember { mutableStateOf(prefs.musicTopN.toString()) }
    var format by remember { mutableStateOf(prefs.musicFormat) }
    var artistFolder by remember { mutableStateOf(prefs.musicArtistFolder) }
    var numbered by remember { mutableStateOf(prefs.musicNumbered) }
    var strictLength by remember { mutableStateOf(prefs.musicStrictLength) }
    var skipExisting by remember { mutableStateOf(prefs.musicSkipExisting) }
    var startNow by remember { mutableStateOf(prefs.startNow) }
    var showLog by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }   // song signatures
    val sched = remember { ScheduleState() }

    fun api() = MusicApi(prefs.proxyCfg())
    fun sig(s: Song) = songSignature(s.artist, s.title)

    fun loadSongs(g: ArtistGroup) {
        current = g; songs = emptyList(); selected.clear(); busy = "Loading songs for ${g.name}…"
        Manager.log("--- Songs of ${g.name} ---")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try { api().fetchSongs(g, disco, useYt, Manager::log) } catch (e: Throwable) { Manager.log("Error: ${e.message}"); emptyList() }
            }
            songs = result; busy = ""
            info = if (result.isEmpty()) "No songs found; check the spelling/proxy or pick another artist." else "${result.size} songs for ${g.name}"
            if (result.isEmpty()) showLog = true
        }
    }

    val visible = songs.filter {
        !(hideVersions && it.variant) && (filter.isBlank() || normText("${it.title} ${it.album}").contains(normText(filter)))
    }

    fun queue(list: List<Song>) {
        val g = current ?: return
        if (list.isEmpty()) return
        prefs.musicFormat = format; prefs.musicArtistFolder = artistFolder; prefs.musicNumbered = numbered; prefs.musicSkipExisting = skipExisting
        val rank = songs.filter { !(hideVersions && it.variant) }.withIndex().associate { sig(it.value) to it.index + 1 }
        val entries = list.map { s ->
            Manager.MusicEntry(g.name, s.title, s.album, s.year, s.duration, s.url, rank[sig(s)] ?: 1, songs.size,
                listOf(g.name, query.trim()).filter { it.isNotEmpty() }.distinct(), s.extra)
        }
        val (added, skipped) = Manager.addMusic(entries, startNow, sched.millis())
        info = "$added song(s) added to the queue" + if (skipped > 0) " · $skipped duplicate(s) skipped" else ""
        sched.reset()
        if (added > 0) goQueue()
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("Music")
        if (ready == "loading") Hint("Preparing yt-dlp and ffmpeg…")
        if (ready.startsWith("error")) Text("yt-dlp is not ready: ${ready.removePrefix("error: ")}", color = MaterialTheme.colorScheme.error)
        Field(query, { query = it }, "Artist name — any spelling, any language (Googoosh, Mohsen Chavoshi, The Weeknd…)")
        CheckRow("Also search YouTube (for artists missing from the catalogs)", useYt) { useYt = it; prefs.musicYoutube = it }
        CheckRow("Read the full discography (slower, more complete)", disco) { disco = it; prefs.musicDiscography = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (busy.isNotEmpty() && groups.isEmpty()) "Searching…" else "Search artist", {
                val q = query.trim()
                if (q.isEmpty()) return@Btn
                busy = "Searching…"; groups = emptyList(); songs = emptyList(); current = null
                Manager.log("--- Search: $q ---")
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        try { api().searchArtists(q, Manager::log) } catch (e: Throwable) { Manager.log("Error: ${e.message}"); emptyList() }
                    }
                    groups = res; busy = ""
                    val real = res.filter { !it.youtubeOnly }
                    if (real.isNotEmpty() && real[0].relevance >= 0.85) loadSongs(real[0])
                    else info = if (real.isEmpty()) "The catalogs don't know this name — choose the 'YouTube only' option." else "Select the correct artist."
                }
            }, primary = true, enabled = busy.isEmpty() && ready == "ready")
            Btn(if (showLog) "Hide log" else "Log", { showLog = !showLog })
        }
        if (busy.isNotEmpty()) Hint(busy)
        if (info.isNotEmpty()) Hint(info)

        groups.forEach { g ->
            Card(Modifier.fillMaxWidth().clickable(enabled = busy.isEmpty()) { loadSongs(g) }) {
                Column(Modifier.padding(10.dp)) {
                    Text(if (g.youtubeOnly) "'${g.name}' — YouTube search only" else g.name, style = MaterialTheme.typography.titleSmall)
                    Hint(g.sources.joinToString(" · ") + (if (g.fans > 0) " · ${g.fans} fans" else "") + (if (g.albums > 0) " · ${g.albums} albums" else ""))
                }
            }
        }

        if (songs.isNotEmpty()) {
            HorizontalDivider()
            Field(filter, { filter = it }, "Filter songs")
            CheckRow("Hide live / remix / karaoke versions", hideVersions) { hideVersions = it; prefs.musicHideVersions = it }
            Hint("${visible.size} song(s) shown · ${selected.size} selected")
            Card(Modifier.fillMaxWidth().height(340.dp)) {
                LazyColumn(Modifier.padding(4.dp)) {
                    itemsIndexed(visible) { i, s ->
                        val key = sig(s)
                        Row(Modifier.fillMaxWidth().clickable { if (key in selected) selected.remove(key) else selected.add(key) },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(key in selected, { if (it) selected.add(key) else selected.remove(key) })
                            Column(Modifier.weight(1f)) {
                                Text("${i + 1}. ${s.title}", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(listOf(s.album, s.year, if (s.duration > 0) "${s.duration / 60}:${(s.duration % 60).toString().padStart(2, '0')}" else "").filter { it.isNotEmpty() }.joinToString(" · ") +
                                    "  ·  popularity ${s.popularity}", style = MaterialTheme.typography.bodySmall, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("Select all", { selected.clear(); selected.addAll(visible.map { sig(it) }) })
                Btn("Select top ${topN.toIntOrNull() ?: 0}", {
                    selected.clear(); selected.addAll(visible.take(topN.toIntOrNull() ?: 0).map { sig(it) })
                })
                Btn("None", { selected.clear() })
            }

            Text("Download", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(topN, { topN = it.filter { c -> c.isDigit() }.take(4); prefs.musicTopN = topN.toIntOrNull() ?: 40 }, "Top count", Modifier.width(150.dp), number = true)
                Btn("Download top", { queue(visible.take(topN.toIntOrNull() ?: 0)) }, primary = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("Download selected", { queue(visible.filter { sig(it) in selected }) }, enabled = selected.isNotEmpty())
                Btn("Download all shown", { queue(visible) })
            }
            Drop("Format:", listOf("mp3_128" to "MP3 128", "mp3_192" to "MP3 192", "mp3_256" to "MP3 256", "mp3_320" to "MP3 320", "m4a" to "M4A original"), format) { format = it; prefs.musicFormat = it }
            CheckRow("Original version only (no live / cover / remix; another length of the same song is fine)", strictLength) { strictLength = it; prefs.musicStrictLength = it }
            CheckRow("Separate folder per artist", artistFolder) { artistFolder = it }
            CheckRow("Number files by popularity (01, 02…)", numbered) { numbered = it }
            CheckRow("Skip songs already downloaded / in the queue", skipExisting) { skipExisting = it }
            CheckRow("Start immediately", startNow) { startNow = it; prefs.startNow = it }
            SchedulePicker(sched)
            Hint("Songs are saved in the Music folder set in Settings (default Download/PyDMAndroid/Music) with name, artist, album and cover. For personal use only, with music you have the right to copy.")
        } else if (current?.youtubeOnly == false || groups.isNotEmpty()) {
            Hint("Select an artist to see its songs.")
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
