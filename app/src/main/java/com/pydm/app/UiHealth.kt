package com.pydm.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp

/** One line under the title, only while YouTube is being tested / updated or when something is wrong. */
@Composable
fun HealthBanner() {
    val s by YtHealth.state.collectAsState()
    val ctx = LocalContext.current
    if (s.health == Health.UNKNOWN || s.health == Health.OK) return
    val busy = s.health == Health.TESTING || s.health == Health.UPDATING
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(s.message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = if (busy) Amber else Red)
        if (!busy) TextButton({ YtHealth.runAsync(ctx, force = true) }) { Text("Test again") }
    }
}

@Composable
fun YoutubeHealthSettings() {
    val s by YtHealth.state.collectAsState()
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var auto by remember { mutableStateOf(Manager.prefs.ytSelfTest) }
    val busy = s.health == Health.TESTING || s.health == Health.UPDATING
    Text("YouTube self-test", style = MaterialTheme.typography.titleSmall)
    CheckRow("Test YouTube when the app starts (and update yt-dlp if it fails)", auto) { auto = it; Manager.prefs.ytSelfTest = it }
    if (s.message.isNotEmpty()) Hint(s.message)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn(if (busy) "Testing…" else "Run test now", { YtHealth.runAsync(ctx, force = true) }, enabled = !busy)
        if (s.report.isNotEmpty()) Btn("Copy report", { clipboard.setText(AnnotatedString(s.report)) })
    }
    if (s.report.isNotEmpty()) Hint(s.report.lines().take(4).joinToString("\n"))
}
