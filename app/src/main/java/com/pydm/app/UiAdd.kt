package com.pydm.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

data class VarRow(val name: String, val start: String = "1", val end: String = "10", val step: String = "1", val pad: String = "")

@Composable
fun AddScreen(sharedText: String, goQueue: () -> Unit) {
    val prefs = Manager.prefs
    var tab by remember { mutableIntStateOf(0) }
    var folder by remember { mutableStateOf("") }
    var startNow by remember { mutableStateOf(prefs.startNow) }
    val sched = remember { ScheduleState() }
    var msg by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("افزودن دانلود")
        TabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("لینک مستقیم") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("دسته‌ای (متغیر)") })
        }
        Field(folder, { folder = it }, "زیرپوشه در Download/PyDownloadManager (اختیاری)")
        CheckRow("بلافاصله شروع شود", startNow) { startNow = it; prefs.startNow = it }
        SchedulePicker(sched)

        fun done(added: Int) {
            msg = "$added دانلود به صف اضافه شد."
            sched.reset()
            goQueue()
        }

        if (tab == 0) {
            var text by remember(sharedText) { mutableStateOf(sharedText) }
            Hint("یک یا چند لینک مستقیم (http / https) بچسبانید؛ هر خط یکی.")
            Field(text, { text = it }, "لینک‌ها", singleLine = false, minLines = 6)
            val (good, bad) = parseUrls(text)
            Hint("${good.size} لینک معتبر" + if (bad.isNotEmpty()) " · ${bad.size} نامعتبر (نادیده گرفته می‌شود)" else "")
            Btn("افزودن به صف", {
                if (good.isNotEmpty()) {
                    done(Manager.addHttp(good.map { BatchEntry(it) }, folder.trim(), startNow, sched.millis()))
                    text = ""
                }
            }, primary = true, enabled = good.isNotEmpty())
        } else {
            BatchTab(folder.trim(), startNow, sched, ::done)
        }
        if (msg.isNotEmpty()) Hint(msg)
    }
}

@Composable
private fun BatchTab(folder: String, startNow: Boolean, sched: ScheduleState, done: (Int) -> Unit) {
    var template by remember { mutableStateOf("") }
    var fname by remember { mutableStateOf("") }
    val vars: SnapshotStateList<VarRow> = remember { mutableStateListOf() }
    var preview by remember { mutableStateOf<List<BatchEntry>>(emptyList()) }
    var warnings by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }

    fun detect() {
        val known = vars.map { it.name.trim() }.toMutableSet()
        for (m in PLACEHOLDER_RE.findAll("$template $fname")) {
            val n = m.groupValues[1]
            if (known.add(n)) vars.add(VarRow(n))
        }
    }

    Hint("لینک الگو با متغیر، مثلاً  https://example.com/season_{S}/episode_{E}.mp4  — ردیف اول متغیر اصلی است (کندترین تغییر).")
    Field(template, { template = it; detect() }, "الگوی URL")
    Field(fname, { fname = it; detect() }, "نام فایل (اختیاری) مثل S{S}E{E}.mp4")

    Text("متغیرها", style = MaterialTheme.typography.titleSmall)
    vars.forEachIndexed { i, v ->
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}", Modifier.padding(end = 8.dp), color = MaterialTheme.colorScheme.primary)
                    Field(v.name, { vars[i] = v.copy(name = it) }, "نام", Modifier.weight(1f))
                    TextButton(onClick = { if (i > 0) { val t = vars[i]; vars[i] = vars[i - 1]; vars[i - 1] = t } }) { Text("▲") }
                    TextButton(onClick = { if (i < vars.size - 1) { val t = vars[i]; vars[i] = vars[i + 1]; vars[i + 1] = t } }) { Text("▼") }
                    TextButton(onClick = { vars.removeAt(i) }) { Text("🗑") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Field(v.start, { vars[i] = v.copy(start = it) }, "شروع", Modifier.weight(1.2f))
                    Field(v.end, { vars[i] = v.copy(end = it) }, "پایان", Modifier.weight(1f))
                    Field(v.step, { vars[i] = v.copy(step = it) }, "گام", Modifier.weight(0.8f), number = true)
                    Field(v.pad, { vars[i] = v.copy(pad = it) }, "پد", Modifier.weight(0.8f), number = true)
                }
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn("+ متغیر", { vars.add(VarRow(listOf("S", "E", "X", "Y", "N").firstOrNull { c -> vars.none { it.name == c } } ?: "V${vars.size + 1}")) })
        Btn("ساخت پیش‌نمایش", {
            error = ""
            try {
                val list = vars.map { Variable(it.name.trim(), it.start.trim(), it.end.trim(), it.step.trim().ifEmpty { "1" }, it.pad.toIntOrNull() ?: 0) }
                val (entries, w) = generateBatch(template, list, fname)
                if (entries.any { !isValidUrl(it.url) }) throw TemplateError("لینک‌های ساخته‌شده باید با http:// یا https:// شروع شوند.")
                preview = entries
                warnings = w.joinToString(" ")
            } catch (e: TemplateError) { error = e.message ?: ""; preview = emptyList() }
        }, primary = true)
    }
    if (vars.size >= 2) Hint("ترتیب: " + vars.joinToString("  →  ") { it.name } + "   (اولی اصلی است، آخری سریع‌ترین تغییر)")
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)

    if (preview.isNotEmpty()) {
        Text("پیش‌نمایش — ${preview.size} دانلود. آیتم‌های ناخواسته را با ✖ حذف کنید.", style = MaterialTheme.typography.titleSmall)
        if (warnings.isNotEmpty()) Hint("⚠ $warnings")
        Card(Modifier.fillMaxWidth().height(300.dp)) {
            LazyColumn(Modifier.padding(4.dp)) {
                itemsIndexed(preview) { i, e ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
                        Column(Modifier.weight(1f)) {
                            Text(e.filename.ifEmpty { filenameFromUrl(e.url) }, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(e.url, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { preview = preview.filterIndexed { j, _ -> j != i } }) { Text("✖") }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("معکوس", { preview = preview.reversed() })
            Btn("پاک کردن", { preview = emptyList() })
            Btn("افزودن ${preview.size} به صف", {
                done(Manager.addHttp(preview, folder, startNow, sched.millis()))
                preview = emptyList()
            }, primary = true)
        }
    }
}
