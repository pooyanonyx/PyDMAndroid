package com.pydm.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

@Composable
fun QueueScreen() {
    val items by Manager.items.collectAsState()
    val sizeInfo by Manager.sizeInfo.collectAsState()
    var scheduleFor by remember { mutableStateOf<String?>(null) }
    val sched = remember { ScheduleState() }

    LaunchedEffect(items.size) { Manager.refreshSizeInfo() }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("صف دانلود")
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("ادامهٔ همه", { Manager.resumeAll() }, primary = true)
            Btn("توقف همه", { Manager.pauseAll() })
            Btn("پاک‌سازی تمام‌شده‌ها", { Manager.clearFinished() })
            Btn("محاسبهٔ حجم", { Manager.measure(Manager.items.value.filter { it.status !in listOf(Status.COMPLETED, Status.CANCELLED, Status.FAILED) }, gate = false, force = true) })
        }
        if (sizeInfo.isNotEmpty()) Text("صف: $sizeInfo", style = MaterialTheme.typography.bodyMedium)
        if (items.isEmpty()) Hint("صف خالی است. از «افزودن» یا «یوتیوب» یا «موزیک» دانلود اضافه کنید.")

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(items, key = { it.id }) { it -> ItemCard(it) { scheduleFor = it.id } }
        }
    }

    scheduleFor?.let { id ->
        AlertDialog(
            onDismissRequest = { scheduleFor = null },
            title = { Text("زمان‌بندی دانلود") },
            text = { Column { Text("این دانلود در زمان انتخاب‌شده شروع شود (برنامه باید باز/فعال بماند):"); SchedulePicker(sched) } },
            confirmButton = {
                TextButton(onClick = {
                    val ms = sched.millis()
                    if (ms > 0) Manager.scheduleAt(listOf(id), ms)
                    sched.reset(); scheduleFor = null
                }) { Text("تایید") }
            },
            dismissButton = { TextButton(onClick = { scheduleFor = null }) { Text("لغو") } }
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
                it.pending == "pause" -> "در حال توقف…"
                it.pending == "cancel" -> "در حال لغو…"
                it.pending == "remove" -> "در حال حذف…"
                it.status == Status.SCHEDULED -> "زمان‌بندی‌شده — ${fmtWhen(it.scheduled)}"
                it.status == Status.DOWNLOADING && it.note.isNotEmpty() -> it.note
                it.status == Status.FAILED && it.error.isNotEmpty() -> "ناموفق — ${it.error}"
                else -> it.status.label
            }
            Text("$sizeText$extra", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
            Text(statusText, style = MaterialTheme.typography.bodySmall, color = statusColor(it.status, cs), maxLines = 2, overflow = TextOverflow.Ellipsis)

            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (it.status in listOf(Status.PAUSED, Status.SCHEDULED)) TextButton({ Manager.resume(listOf(it.id)) }) { Text("▶ ادامه") }
                if ((busy || it.status in listOf(Status.QUEUED, Status.SCHEDULED)) && it.pending.isEmpty()) TextButton({ Manager.pause(listOf(it.id)) }) { Text("⏸ توقف") }
                if (it.status in listOf(Status.FAILED, Status.CANCELLED)) TextButton({ Manager.retry(listOf(it.id)) }) { Text("↻ تلاش مجدد") }
                if (it.status !in listOf(Status.COMPLETED, Status.CANCELLED)) TextButton({ Manager.cancel(listOf(it.id)) }) { Text("✖ لغو") }
                if (it.status !in listOf(Status.COMPLETED, Status.CONNECTING, Status.DOWNLOADING)) TextButton(onSchedule) { Text("🕒 زمان‌بندی") }
                TextButton({ Manager.move(it.id, -1) }) { Text("▲") }
                TextButton({ Manager.move(it.id, 1) }) { Text("▼") }
                TextButton({ Manager.remove(listOf(it.id)) }) { Text("🗑 حذف") }
            }
            if (it.status == Status.COMPLETED) Hint("Download/${Storage.ROOT}" + if (it.subDir.isNotEmpty()) "/${it.subDir}" else "")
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
        Title("تاریخچه")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(q, { q = it }, "جستجوی نام یا لینک", Modifier.weight(1f))
            Btn("پاک‌کردن همه", { confirm = true })
        }
        if (shown.isEmpty()) Hint("تاریخچه خالی است.")
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
            items(shown) { r ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                        Text(fmtWhen(r.time) + (if (r.size > 0) " · ${fmtSize(r.size)}" else "") + " · " + (if (r.ok) "کامل" else "ناموفق — ${r.error}"),
                            style = MaterialTheme.typography.bodySmall, color = if (r.ok) Green else Red, maxLines = 2)
                        Hint(r.folder)
                        Row {
                            TextButton({ Manager.redownload(r) }) { Text("↻ دانلود دوباره") }
                            TextButton({ Manager.removeHistory(listOf(r)) }) { Text("🗑 حذف") }
                        }
                    }
                }
            }
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("پاک‌کردن تاریخچه") },
        text = { Text("کل تاریخچه پاک شود؟ (فایل‌های دانلودشده دست نمی‌خورند)") },
        confirmButton = { TextButton({ Manager.clearHistory(); confirm = false }) { Text("بله") } },
        dismissButton = { TextButton({ confirm = false }) { Text("خیر") } }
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
    var proxy by remember { mutableStateOf(p.proxy) }
    var forever by remember { mutableStateOf(p.ytRetryForever) }
    var pre by remember { mutableStateOf(p.preflight) }
    var updMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("تنظیمات")
        Hint("تغییرها بلافاصله ذخیره می‌شوند و برای دانلودهای بعدی اعمال می‌شوند. فایل‌ها در پوشهٔ Download/PyDownloadManager ذخیره می‌شوند.")
        Field(conc, { conc = it.filter(Char::isDigit).take(2); p.maxConcurrent = (conc.toIntOrNull() ?: 3).coerceIn(1, 10) }, "تعداد دانلود همزمان (۱ تا ۱۰)", number = true)
        Field(retries, { retries = it.filter(Char::isDigit).take(2); p.retries = (retries.toIntOrNull() ?: 3).coerceIn(0, 20) }, "تعداد تلاش مجدد خودکار", number = true)
        Field(timeout, { timeout = it.filter(Char::isDigit).take(3); p.timeout = (timeout.toIntOrNull() ?: 30).coerceIn(5, 300) }, "زمان‌انتظار اتصال (ثانیه)", number = true)
        Field(limit, { limit = it.filter(Char::isDigit).take(7); p.speedLimitKb = limit.toIntOrNull() ?: 0 }, "محدودیت سرعت هر دانلود (KB/s؛ ۰ = نامحدود)", number = true)
        Field(proxy, { proxy = it; p.proxy = it.trim() }, "پروکسی برای یوتیوب/موزیک (مثلاً socks5://127.0.0.1:10808؛ خالی = مستقیم)")
        Field(headers, { headers = it; p.headers = it }, "هدرهای HTTP سفارشی (هر خط یکی، مثل Referer: …)", singleLine = false, minLines = 3)
        CheckRow("خطاهای شبکهٔ یوتیوب تا موفقیت دوباره تلاش شود", forever) { forever = it; p.ytRetryForever = it }
        CheckRow("قبل از شروع، حجم کل دانلودهای جدید اندازه‌گیری و نمایش داده شود", pre) { pre = it; p.preflight = it }
        HorizontalDivider()
        Text("به‌روزرسانی yt-dlp", style = MaterialTheme.typography.titleSmall)
        Hint("اگر یوتیوب یا موزیک ناگهان خطا داد، معمولاً با به‌روزرسانی yt-dlp درست می‌شود.")
        Btn("به‌روزرسانی yt-dlp", {
            updMsg = "در حال به‌روزرسانی…"
            scope.launch {
                updMsg = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    try {
                        val st = com.yausername.youtubedl_android.YoutubeDL.getInstance()
                            .updateYoutubeDL(ctx, com.yausername.youtubedl_android.YoutubeDL.UpdateChannel.STABLE)
                        "نتیجه: $st"
                    } catch (e: Throwable) { "ناموفق: ${e.message}" }
                }
            }
        })
        if (updMsg.isNotEmpty()) Hint(updMsg)
    }
}
