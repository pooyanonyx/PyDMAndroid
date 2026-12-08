package com.pydm.app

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun YoutubeScreen(goQueue: () -> Unit) {
    val prefs = Manager.prefs
    val scope = rememberCoroutineScope()
    val ready by App.ytReady.collectAsState()
    val log by Manager.ytLog.collectAsState()
    var mode by remember { mutableIntStateOf(0) }
    var single by remember { mutableStateOf("") }
    var links by remember { mutableStateOf("") }
    var lists by remember { mutableStateOf("") }
    var res by remember { mutableStateOf(prefs.ytResolution) }
    var fmt by remember { mutableStateOf(prefs.ytFormat) }
    var aq by remember { mutableStateOf(prefs.ytAudioFormat) }
    var desc by remember { mutableStateOf(prefs.ytDescription) }
    var startNow by remember { mutableStateOf(prefs.startNow) }
    var entries by remember { mutableStateOf<List<YtEntry>>(emptyList()) }
    var fetching by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    val sched = remember { ScheduleState() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("YouTube")
        when {
            ready == "loading" -> Hint("Preparing yt-dlp and ffmpeg (takes a few seconds the first time)…")
            ready.startsWith("error") -> Text("yt-dlp is not ready: ${ready.removePrefix("error: ")}", color = MaterialTheme.colorScheme.error)
            else -> Hint("yt-dlp is ready.")
        }
        TabRow(selectedTabIndex = mode) {
            Tab(mode == 0, { mode = 0 }, text = { Text("Playlist / single video") })
            Tab(mode == 1, { mode = 1 }, text = { Text("Multiple links") })
            Tab(mode == 2, { mode = 2 }, text = { Text("Multiple playlists") })
        }
        when (mode) {
            0 -> { Hint("A playlist link or a single video. A video link that contains &list=… is treated as the whole playlist."); Field(single, { single = it }, "https://www.youtube.com/playlist?list=…") }
            1 -> { Hint("One video link per line."); Field(links, { links = it }, "Links", singleLine = false, minLines = 4) }
            else -> { Hint("One playlist link per line."); Field(lists, { lists = it }, "Playlists", singleLine = false, minLines = 4) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Drop("Format:", listOf("video" to "MP4 (video)", "audio" to "Audio only"), fmt) { fmt = it; prefs.ytFormat = it }
            if (fmt == "video") {
                Drop("Max quality:", listOf("144", "240", "360", "480", "720", "1080", "1440", "2160").map {
                    it to when (it) { "1440" -> "1440p (2K)"; "2160" -> "2160p (4K)"; else -> "${it}p" }
                }, res) { res = it; prefs.ytResolution = it }
            } else {
                Drop("Quality:", listOf("mp3_128" to "MP3 128 kbps", "mp3_192" to "MP3 192 kbps", "mp3_256" to "MP3 256 kbps",
                    "mp3_320" to "MP3 320 kbps", "m4a" to "M4A (original)"), aq) { aq = it; prefs.ytAudioFormat = it }
            }
        }
        if (fmt == "video" && (res.toIntOrNull() ?: 0) > 1080)
            Hint("2K / 4K: files are large and need free space of about 2–3 times the video size while downloading and merging. YouTube offers these resolutions only as VP9, so the video must be played in a player that supports it (VLC, MX Player, most current phones). If a video has no 2K/4K version, the best lower quality is downloaded.")
        if (fmt == "audio") Hint("Only the sound is downloaded. YouTube's own audio is roughly 128–160 kbps, so MP3 320 mainly makes bigger files; M4A usually keeps the original stream without re-encoding.")
        CheckRow("Save the video description as a .txt file", desc) { desc = it; prefs.ytDescription = it }
        CheckRow("Start immediately", startNow) { startNow = it; prefs.startNow = it }
        SchedulePicker(sched)
        Hint("Proxy: ${ProxyUtil.describe(prefs.proxyCfg())} (change it in Settings).")

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (fetching) "Reading…" else "Read videos", {
                val source = listOf(single, links, lists)[mode]
                val m = listOf("playlist", "links", "playlists")[mode]
                if (source.isBlank()) return@Btn
                fetching = true
                Manager.log("--- Reading $m ---")
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        try { youtubeExpand(m, source, prefs.proxy) { Manager.log(it) } }
                        catch (e: Throwable) { Manager.log("Error: ${e.message}"); emptyList() }
                    }
                    entries = result
                    fetching = false
                    if (result.isEmpty()) { Manager.log("Nothing found — check the link and connection (proxy)."); showLog = true }
                }
            }, primary = true, enabled = !fetching && ready == "ready")
            Btn(if (showLog) "Hide log" else "Log", { showLog = !showLog })
        }

        if (entries.isNotEmpty()) {
            Text("${entries.size} video(s) ready. Remove unwanted ones with ✖.", style = MaterialTheme.typography.titleSmall)
            Card(Modifier.fillMaxWidth().height(300.dp)) {
                LazyColumn(Modifier.padding(4.dp)) {
                    itemsIndexed(entries) { i, e ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
                            Column(Modifier.weight(1f)) {
                                Text(e.title.ifEmpty { "(read during download)" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(e.playlist ?: e.url, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { entries = entries.filterIndexed { j, _ -> j != i } }) { Text("✖") }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("Clear", { entries = emptyList() })
                Btn("Add ${entries.size} to queue", {
                    Manager.addYoutube(entries, "YouTube", startNow, sched.millis())
                    entries = emptyList(); sched.reset(); goQueue()
                }, primary = true)
            }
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
