package com.pydm.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private fun statusColor(s: Status, cs: ColorScheme): Color = when (s) {
    Status.DOWNLOADING, Status.CONNECTING -> cs.primary
    Status.COMPLETED -> Green
    Status.PAUSED -> Amber
    Status.FAILED -> Red
    else -> cs.onSurfaceVariant
}

private const val ALL_ITEMS = "*all*"

@Composable
fun QueueScreen() {
    val items by Manager.items.collectAsState()
    val sizeInfo by Manager.sizeInfo.collectAsState()
    var scheduleFor by remember { mutableStateOf<String?>(null) }
    val sched = remember { ScheduleState() }

    val listState = rememberLazyListState()
    val uiScope = rememberCoroutineScope()

    LaunchedEffect(items.size) { Manager.refreshSizeInfo() }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("Download queue")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("🕒 Schedule all", { scheduleFor = ALL_ITEMS }, primary = true)
            Btn("Resume all", { Manager.resumeAll() })
            Btn("Pause all", { Manager.pauseAll() })
            Btn("Clear finished", { Manager.clearFinished() })
            Btn("⤓ Go to end", { if (items.isNotEmpty()) uiScope.launch { listState.scrollToItem(items.lastIndex) } })
            Btn("Calculate size", { Manager.measure(Manager.items.value.filter { it.status !in listOf(Status.COMPLETED, Status.CANCELLED, Status.FAILED) }, gate = false, force = true) })
        }
        if (sizeInfo.isNotEmpty()) Text("Queue: $sizeInfo", style = MaterialTheme.typography.bodyMedium)
        if (items.isEmpty()) Hint("The queue is empty. Add downloads from Add, YouTube or Music.")

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f), state = listState) {
            items(items, key = { it.id }) { it -> ItemCard(it) { scheduleFor = it.id } }
        }
    }

    scheduleFor?.let { id ->
        AlertDialog(
            onDismissRequest = { scheduleFor = null },
            title = { Text(if (id == ALL_ITEMS) "Schedule all" else "Schedule download") },
            text = { Column { Text(if (id == ALL_ITEMS) "Start ALL waiting downloads at the selected time (the app must stay open/active):" else "Start this download at the selected time (the app must stay open/active):"); SchedulePicker(sched) } },
            confirmButton = {
                TextButton(onClick = {
                    val ms = sched.millis()
                    if (ms > 0) { if (id == ALL_ITEMS) Manager.scheduleAll(ms) else Manager.scheduleAt(listOf(id), ms) }
                    sched.reset(); scheduleFor = null
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { scheduleFor = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun ItemCard(it: Item, onSchedule: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val busy = it.status == Status.DOWNLOADING || it.status == Status.CONNECTING
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(it.filename, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            val p = when {
                it.status == Status.COMPLETED -> 100
                it.percent >= 0 -> it.percent
                it.total > 0 -> (it.downloaded * 100 / it.total).toInt().coerceIn(0, 100)
                else -> -1
            }
            if (p >= 0) LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth(), color = statusColor(it.status, cs))
            else if (busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

            val sizeText = when {
                it.total > 0 -> (if (it.opts["size_est"] == "1") "≈ " else "") + fmtSize(it.total)
                it.downloaded > 0 -> fmtSize(it.downloaded)
                else -> "—"
            }
            val extra = buildString {
                if (it.status == Status.DOWNLOADING && it.speed > 0) append("  ·  ${fmtSpeed(it.speed)}")
                if (it.status == Status.DOWNLOADING && it.speed > 0 && it.total > it.downloaded)
                    append("  ·  ${fmtEta((it.total - it.downloaded) / it.speed)}")
                if (p >= 0 && !(it.status == Status.COMPLETED)) append("  ·  $p%")
            }
            val statusText = when {
                it.pending == "pause" -> "Pausing…"
                it.pending == "cancel" -> "Cancelling…"
                it.pending == "remove" -> "Removing…"
                it.status == Status.SCHEDULED -> "Scheduled — ${fmtWhen(it.scheduled)}"
                it.status == Status.DOWNLOADING && it.note.isNotEmpty() -> it.note
                it.status == Status.FAILED && it.error.isNotEmpty() -> "Failed — ${it.error}"
                else -> it.status.label
            }
            Text("$sizeText$extra", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Text(statusText, style = MaterialTheme.typography.bodySmall, color = statusColor(it.status, cs), maxLines = 2, overflow = TextOverflow.Ellipsis)

            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (it.status in listOf(Status.PAUSED, Status.SCHEDULED)) TextButton({ Manager.resume(listOf(it.id)) }) { Text("▶ Resume") }
                if ((busy || it.status in listOf(Status.QUEUED, Status.SCHEDULED)) && it.pending.isEmpty()) TextButton({ Manager.pause(listOf(it.id)) }) { Text("⏸ Pause") }
                if (it.status in listOf(Status.FAILED, Status.CANCELLED)) TextButton({ Manager.retry(listOf(it.id)) }) { Text("↻ Retry") }
                if (it.status !in listOf(Status.COMPLETED, Status.CANCELLED)) TextButton({ Manager.cancel(listOf(it.id)) }) { Text("✖ Cancel") }
                if (it.status !in listOf(Status.COMPLETED, Status.CONNECTING, Status.DOWNLOADING)) TextButton(onSchedule) { Text("🕒 Schedule") }
                TextButton({ Manager.move(it.id, -1) }) { Text("▲") }
                TextButton({ Manager.move(it.id, 1) }) { Text("▼") }
                TextButton({ Manager.remove(listOf(it.id)) }) { Text("🗑 Delete") }
            }
            if (it.status == Status.COMPLETED) Hint(Storage.folderFor(it))
        }
    }
}

@Composable
fun HistoryScreen() {
    val hist by Manager.history.collectAsState()
    var q by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val shown = hist.reversed().filter { q.isBlank() || "${it.name} ${it.url}".lowercase().contains(q.lowercase()) }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("History")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(q, { q = it }, "Search name or link", Modifier.weight(1f))
            Btn("Clear all", { confirm = true })
        }
        if (shown.isEmpty()) Hint("History is empty.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(shown) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text(fmtWhen(r.time) + (if (r.size > 0) " · ${fmtSize(r.size)}" else "") + " · " + (if (r.ok) "Completed" else "Failed — ${r.error}"),
                            style = MaterialTheme.typography.bodySmall, color = if (r.ok) Green else Red, maxLines = 2)
                        Hint(r.folder)
                        Row {
                            TextButton({ Manager.redownload(r) }) { Text("↻ Download again") }
                            TextButton({ Manager.removeHistory(listOf(r)) }) { Text("🗑 Delete") }
                        }
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Clear history") },
        text = { Text("Clear the entire history? (Downloaded files are not touched)") },
        confirmButton = { TextButton({ Manager.clearHistory(); confirm = false }) { Text("Yes") } },
        dismissButton = { TextButton({ confirm = false }) { Text("No") } }
    )
}

@Composable
fun SettingsScreen() {
    val p = Manager.prefs
    var conc by remember { mutableStateOf(p.maxConcurrent.toString()) }
    var retries by remember { mutableStateOf(p.retries.toString()) }
    var timeout by remember { mutableStateOf(p.timeout.toString()) }
    var limit by remember { mutableStateOf(p.speedLimitKb.toString()) }
    var headers by remember { mutableStateOf(p.headers) }
    var forever by remember { mutableStateOf(p.ytRetryForever) }
    var pre by remember { mutableStateOf(p.preflight) }
    var updMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var ioMsg by remember { mutableStateOf("") }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            ioMsg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val n = Manager.exportableCount()
                    val text = Manager.exportQueueJson()
                    ctx.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                        ?: throw java.io.IOException("Cannot open the file for writing")
                    "Exported $n item(s)."
                } catch (e: Throwable) { "Export failed: ${e.message}" }
            }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            ioMsg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val text = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
                        ?: throw java.io.IOException("Cannot open the file for reading")
                    val (added, skipped) = Manager.importQueueJson(text)
                    "Imported $added item(s)" + (if (skipped > 0) ", skipped $skipped (duplicates or invalid)" else "") +
                        (if (added > 0) ". They are paused — press \"Resume all\" in the queue to start." else ".")
                } catch (e: Throwable) { "Import failed: ${e.message}" }
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("Settings")
        Hint("Changes are saved immediately and apply to later downloads. Files are saved in Download/PyDMAndroid: YouTube (video and audio) in YouTube, songs in Music.")
        Field(conc, { conc = it.filter(Char::isDigit).take(2); p.maxConcurrent = (conc.toIntOrNull() ?: 3).coerceIn(1, 10) }, "Concurrent downloads (1–10)", number = true)
        Field(retries, { retries = it.filter(Char::isDigit).take(2); p.retries = (retries.toIntOrNull() ?: 3).coerceIn(0, 20) }, "Automatic retry count", number = true)
        Field(timeout, { timeout = it.filter(Char::isDigit).take(3); p.timeout = (timeout.toIntOrNull() ?: 30).coerceIn(5, 300) }, "Connection timeout (seconds)", number = true)
        Field(limit, { limit = it.filter(Char::isDigit).take(7); p.speedLimitKb = limit.toIntOrNull() ?: 0 }, "Speed limit per download (KB/s; 0 = unlimited)", number = true)
        HorizontalDivider()
        ProxySettings()
        HorizontalDivider()
        Field(headers, { headers = it; p.headers = it }, "Custom HTTP headers (one per line, e.g. Referer: …)", singleLine = false, minLines = 3)
        CheckRow("Keep retrying YouTube network errors until success", forever) { forever = it; p.ytRetryForever = it }
        CheckRow("Measure and show the total size of new downloads before starting", pre) { pre = it; p.preflight = it }
        HorizontalDivider()
        Text("Queue backup", style = MaterialTheme.typography.titleSmall)
        Hint("Export saves the unfinished queue to a JSON file. Import adds the items of such a file to the current queue (duplicates are skipped, progress is not transferred).")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("Export queue", {
                if (Manager.exportableCount() == 0) ioMsg = "The queue is empty — nothing to export."
                else exportLauncher.launch("pydm_queue.json")
            })
            Btn("Import queue", { importLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream", "*/*")) })
        }
        if (ioMsg.isNotEmpty()) Hint(ioMsg)
        HorizontalDivider()
        YoutubeHealthSettings()
        HorizontalDivider()
        Text("Update yt-dlp", style = MaterialTheme.typography.titleSmall)
        Hint("yt-dlp now updates itself every 12 hours and after a YouTube error, so this is only needed if you want it right now.")
        Btn("Update yt-dlp", {
            updMsg = "Updating…"
            scope.launch {
                updMsg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val st = ProxyUtil.withDefaultProxy(p.proxyCfg()) {
                            com.yausername.youtubedl_android.YoutubeDL.getInstance()
                                .updateYoutubeDL(ctx, com.yausername.youtubedl_android.YoutubeDL.UpdateChannel.STABLE)
                        }
                        "Result: $st".also { YtUpdater.readVersion() }
                    } catch (e: Throwable) { "Failed: ${e.message}" }
                }
            }
        })
        Hint("Nightly has the newest fixes for YouTube errors such as HTTP 403.")
        Btn("Update yt-dlp (nightly)", {
            updMsg = "Updating…"
            scope.launch {
                updMsg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val st = ProxyUtil.withDefaultProxy(p.proxyCfg()) {
                            com.yausername.youtubedl_android.YoutubeDL.getInstance()
                                .updateYoutubeDL(ctx, com.yausername.youtubedl_android.YoutubeDL.UpdateChannel.NIGHTLY)
                        }
                        "Result: $st".also { YtUpdater.readVersion() }
                    } catch (e: Throwable) { "Failed: ${e.message}" }
                }
            }
        })
        if (updMsg.isNotEmpty()) Hint(updMsg)
    }
}
