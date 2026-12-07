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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun MusicScreen(goQueue: () -> Unit) {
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
    var skipExisting by remember { mutableStateOf(prefs.musicSkipExisting) }
    var startNow by remember { mutableStateOf(prefs.startNow) }
    var showLog by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf("") }
    val selected = remember { mutableStateListOf<String>() }   // song signatures
    val sched = remember { ScheduleState() }

    fun api() = MusicApi(prefs.proxy)
    fun sig(s: Song) = songSignature(s.artist, s.title)

    fun loadSongs(g: ArtistGroup) {
        current = g; songs = emptyList(); selected.clear(); busy = "در حال خواندن آهنگ‌های ${g.name}…"
        Manager.log("--- آهنگ‌های ${g.name} ---")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try { api().fetchSongs(g, disco, useYt, Manager::log) } catch (e: Throwable) { Manager.log("خطا: ${e.message}"); emptyList() }
            }
            songs = result; busy = ""
            info = if (result.isEmpty()) "آهنگی پیدا نشد؛ املا/پروکسی را بررسی یا هنرمند دیگری را انتخاب کنید." else "${result.size} آهنگ برای ${g.name}"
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
            Manager.MusicEntry(g.name, s.title, s.album, s.year, s.duration, s.url, rank[sig(s)] ?: 1, songs.size, listOf(g.name))
        }
        val (added, skipped) = Manager.addMusic(entries, startNow, sched.millis())
        info = "$added آهنگ به صف اضافه شد" + if (skipped > 0) " · $skipped تکراری رد شد" else ""
        sched.reset()
        if (added > 0) goQueue()
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Title("موزیک")
        if (ready == "loading") Hint("در حال آماده‌سازی yt-dlp و ffmpeg…")
        if (ready.startsWith("error")) Text("yt-dlp آماده نشد: ${ready.removePrefix("error: ")}", color = MaterialTheme.colorScheme.error)
        Field(query, { query = it }, "نام خواننده — هر املا و هر زبان (گوگوش، Mohsen Chavoshi، The Weeknd…)")
        CheckRow("در یوتیوب هم جستجو شود (برای خواننده‌های ایرانی که کاتالوگ‌ها ندارند)", useYt) { useYt = it; prefs.musicYoutube = it }
        CheckRow("کل دیسکوگرافی خوانده شود (کندتر، کامل‌تر)", disco) { disco = it; prefs.musicDiscography = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn(if (busy.isNotEmpty() && groups.isEmpty()) "در حال جستجو…" else "جستجوی هنرمند", {
                val q = query.trim()
                if (q.isEmpty()) return@Btn
                busy = "در حال جستجو…"; groups = emptyList(); songs = emptyList(); current = null
                Manager.log("--- جستجو: $q ---")
                scope.launch {
                    val res = withContext(Dispatchers.IO) {
                        try { api().searchArtists(q, Manager::log) } catch (e: Throwable) { Manager.log("خطا: ${e.message}"); emptyList() }
                    }
                    groups = res; busy = ""
                    val real = res.filter { !it.youtubeOnly }
                    if (real.isNotEmpty() && real[0].relevance >= 0.85) loadSongs(real[0])
                    else info = if (real.isEmpty()) "کاتالوگ‌ها این نام را نمی‌شناسند — گزینهٔ «فقط یوتیوب» را بزنید." else "هنرمند درست را انتخاب کنید."
                }
            }, primary = true, enabled = busy.isEmpty() && ready == "ready")
            Btn(if (showLog) "پنهان کردن گزارش" else "گزارش", { showLog = !showLog })
        }
        if (busy.isNotEmpty()) Hint(busy)
        if (info.isNotEmpty()) Hint(info)

        groups.forEach { g ->
            Card(Modifier.fillMaxWidth().clickable(enabled = busy.isEmpty()) { loadSongs(g) }) {
                Column(Modifier.padding(10.dp)) {
                    Text(if (g.youtubeOnly) "«${g.name}» — فقط جستجو در یوتیوب" else g.name, style = MaterialTheme.typography.titleSmall)
                    Hint(g.sources.joinToString(" · ") + (if (g.fans > 0) " · ${g.fans} طرفدار" else "") + (if (g.albums > 0) " · ${g.albums} آلبوم" else ""))
                }
            }
        }

        if (songs.isNotEmpty()) {
            HorizontalDivider()
            Field(filter, { filter = it }, "فیلتر آهنگ‌ها")
            CheckRow("نسخه‌های live / remix / karaoke پنهان شوند", hideVersions) { hideVersions = it; prefs.musicHideVersions = it }
            Hint("${visible.size} آهنگ نمایش داده می‌شود · ${selected.size} انتخاب‌شده")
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
                                    "  ·  محبوبیت ${s.popularity}", style = MaterialTheme.typography.bodySmall, maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("انتخاب همه", { selected.clear(); selected.addAll(visible.map { sig(it) }) })
                Btn("انتخاب ${topN.toIntOrNull() ?: 0} برتر", {
                    selected.clear(); selected.addAll(visible.take(topN.toIntOrNull() ?: 0).map { sig(it) })
                })
                Btn("هیچ", { selected.clear() })
            }

            Text("دانلود", style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Field(topN, { topN = it.filter { c -> c.isDigit() }.take(4); prefs.musicTopN = topN.toIntOrNull() ?: 40 }, "تعداد برترین‌ها", Modifier.width(150.dp), number = true)
                Btn("دانلود برترین‌ها", { queue(visible.take(topN.toIntOrNull() ?: 0)) }, primary = true)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("دانلود انتخاب‌شده‌ها", { queue(visible.filter { sig(it) in selected }) }, enabled = selected.isNotEmpty())
                Btn("دانلود همهٔ نمایش‌داده‌شده", { queue(visible) })
            }
            Drop("فرمت:", listOf("mp3_192" to "MP3 192", "mp3_320" to "MP3 320", "m4a" to "M4A اصلی"), format) { format = it; prefs.musicFormat = it }
            CheckRow("پوشهٔ جدا برای هر خواننده", artistFolder) { artistFolder = it }
            CheckRow("فایل‌ها بر اساس محبوبیت شماره‌گذاری شوند (01، 02…)", numbered) { numbered = it }
            CheckRow("آهنگ‌های قبلاً دانلودشده / داخل صف رد شوند", skipExisting) { skipExisting = it }
            CheckRow("بلافاصله شروع شود", startNow) { startNow = it; prefs.startNow = it }
            SchedulePicker(sched)
            Hint("آهنگ‌ها به‌صورت صوتی گرفته و با عنوان / خواننده / آلبوم تگ می‌شوند. فقط برای استفادهٔ شخصی از موسیقی‌ای که حق کپی آن را دارید.")
        } else if (current?.youtubeOnly == false || groups.isNotEmpty()) {
            Hint("برای دیدن آهنگ‌ها یک هنرمند را انتخاب کنید.")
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
