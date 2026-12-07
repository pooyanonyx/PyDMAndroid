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
        Title("یوتیوب")
        when {
            ready == "loading" -> Hint("در حال آماده‌سازی yt-dlp و ffmpeg (بار اول چند ثانیه طول می‌کشد)…")
            ready.startsWith("error") -> Text("yt-dlp آماده نشد: ${ready.removePrefix("error: ")}", color = MaterialTheme.colorScheme.error)
            else -> Hint("yt-dlp آماده است.")
        }
        TabRow(selectedTabIndex = mode) {
            Tab(mode == 0, { mode = 0 }, text = { Text("پلی‌لیست / تک ویدیو") })
            Tab(mode == 1, { mode = 1 }, text = { Text("چند لینک") })
            Tab(mode == 2, { mode = 2 }, text = { Text("چند پلی‌لیست") })
        }
        when (mode) {
            0 -> { Hint("لینک پلی‌لیست یا یک ویدیو. لینک ویدیویی که &list=… دارد کل پلی‌لیست حساب می‌شود."); Field(single, { single = it }, "https://www.youtube.com/playlist?list=…") }
            1 -> { Hint("هر خط یک لینک ویدیو."); Field(links, { links = it }, "لینک‌ها", singleLine = false, minLines = 4) }
            else -> { Hint("هر خط یک لینک پلی‌لیست."); Field(lists, { lists = it }, "پلی‌لیست‌ها", singleLine = false, minLines = 4) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Drop("حداکثر کیفیت:", listOf("360", "480", "720", "1080").map { it to "${it}p" }, res) { res = it; prefs.ytResolution = it }
        }
        CheckRow("توضیحات ویدیو به‌صورت فایل .txt ذخیره شود", desc) { desc = it; prefs.ytDescription = it }
        CheckRow("بلافاصله شروع شود", startNow) { startNow = it; prefs.startNow = it }
        SchedulePicker(sched)
        Hint("پروکسی (در صورت نیاز) از «تنظیمات» تعیین می‌شود.")

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (fetching) "در حال خواندن…" else "خواندن ویدیوها", {
                val source = listOf(single, links, lists)[mode]
                val m = listOf("playlist", "links", "playlists")[mode]
                if (source.isBlank()) return@Btn
                fetching = true
                Manager.log("--- خواندن $m ---")
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        try { youtubeExpand(m, source, prefs.proxy) { Manager.log(it) } }
                        catch (e: Throwable) { Manager.log("خطا: ${e.message}"); emptyList() }
                    }
                    entries = result
                    fetching = false
                    if (result.isEmpty()) { Manager.log("چیزی پیدا نشد — لینک و اتصال (پروکسی) را بررسی کنید."); showLog = true }
                }
            }, primary = true, enabled = !fetching && ready == "ready")
            Btn(if (showLog) "پنهان کردن گزارش" else "گزارش", { showLog = !showLog })
        }

        if (entries.isNotEmpty()) {
            Text("${entries.size} ویدیو آماده است. ناخواسته‌ها را با ✖ حذف کنید.", style = MaterialTheme.typography.titleSmall)
            Card(Modifier.fillMaxWidth().height(300.dp)) {
                LazyColumn(Modifier.padding(4.dp)) {
                    itemsIndexed(entries) { i, e ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
                            Column(Modifier.weight(1f)) {
                                Text(e.title.ifEmpty { "(هنگام دانلود خوانده می‌شود)" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(e.playlist ?: e.url, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { entries = entries.filterIndexed { j, _ -> j != i } }) { Text("✖") }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("پاک کردن", { entries = emptyList() })
                Btn("افزودن ${entries.size} به صف", {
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
