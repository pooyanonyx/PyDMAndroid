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
            Drop("Max quality:", listOf("360", "480", "720", "1080").map { it to "${it}p" }, res) { res = it; prefs.ytResolution = it }
        }
        CheckRow("Save the video description as a .txt file", desc) { desc = it; prefs.ytDescription = it }
        CheckRow("Start immediately", startNow) { startNow = it; prefs.startNow = it }
        SchedulePicker(sched)
        Hint("Set a proxy (if needed) in Settings.")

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
