package com.pydm.app

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val shared = mutableStateOf("")

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Manager.init(applicationContext)
        askPermissions()
        handleIntent(intent)
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Root(shared.value)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND && i.type == "text/plain") {
            i.getStringExtra(Intent.EXTRA_TEXT)?.let { shared.value = it }
        }
    }

    private fun askPermissions() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT <= 28) need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (need.isNotEmpty()) permLauncher.launch(need.toTypedArray())
    }

    override fun onStop() {
        Manager.shutdownSave()
        super.onStop()
    }
}

@Composable
private fun Root(sharedText: String) {
    var tab by remember { mutableIntStateOf(0) }
    var settings by remember { mutableStateOf(false) }
    val items by Manager.items.collectAsState()
    val activeCount = items.count { it.status !in listOf(Status.COMPLETED, Status.CANCELLED, Status.FAILED) }
    LaunchedEffect(sharedText) { if (sharedText.isNotEmpty()) { tab = 0; settings = false } }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                val labels = listOf("⬇" to "Add", "▶" to "YouTube", "♪" to "Music",
                    "☰" to if (activeCount > 0) "Queue ($activeCount)" else "Queue", "⏱" to "History")
                labels.forEachIndexed { i, (icon, label) ->
                    NavigationBarItem(
                        selected = tab == i && !settings, onClick = { tab = i; settings = false },
                        icon = { Text(icon, style = MaterialTheme.typography.titleMedium) },
                        label = { Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                    )
                }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().statusBarsPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("PyDownloadManager", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                TextButton(onClick = { settings = !settings }) { Text(if (settings) "✕ Close" else "⚙ Settings") }
            }
            HealthBanner()
            Box(Modifier.weight(1f)) {
                // Add / YouTube / Music stay composed while hidden, so searches, lists and typed text
                // survive switching tabs (a hidden pane is simply not measured, drawn or touched).
                Pane(tab == 0 && !settings) { AddScreen(sharedText) { tab = 3 } }
                Pane(tab == 1 && !settings) { YoutubeScreen { tab = 3 } }
                Pane(tab == 2 && !settings) { MusicScreen { tab = 3 } }
                if (settings) SettingsScreen()
                else if (tab == 3) QueueScreen()
                else if (tab == 4) HistoryScreen()
            }
        }
    }
}

@Composable
private fun Pane(visible: Boolean, content: @Composable () -> Unit) {
    val m = if (visible) Modifier.fillMaxSize() else Modifier.layout { _, _ -> layout(0, 0) { } }
    Box(m) { content() }
}
