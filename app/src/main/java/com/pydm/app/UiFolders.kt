package com.pydm.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

private const val TREE_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/** Gives the permission of a folder back, unless another section still saves there. */
private fun releaseFolder(ctx: Context, old: String) {
    if (old.isBlank() || Section.values().count { Manager.prefs.treeUri(it) == old } > 1) return
    try { ctx.contentResolver.releasePersistableUriPermission(Uri.parse(old), TREE_FLAGS) } catch (e: Exception) { }
}

/** Settings: where YouTube, Music and direct downloads are saved. Every choice is stored at once and kept for good. */
@Composable
fun FolderSettings() {
    val p = Manager.prefs
    val ctx = LocalContext.current
    var refresh by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf<Section?>(null) }
    var message by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val section = pending
        pending = null
        if (uri != null && section != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(uri, TREE_FLAGS)
                val old = p.treeUri(section)
                p.setTreeUri(section, uri.toString())
                if (old != uri.toString()) releaseFolder(ctx, old)
                message = ""
            } catch (e: Exception) {
                message = "This folder cannot be used: ${e.message}"
            }
            refresh++
        }
    }
    val tick = refresh   // reading it makes the texts below update after a choice

    Text("Download folders", style = MaterialTheme.typography.titleSmall)
    Hint("Choose where each kind of download is saved. A choice is kept for good — also after the app is closed and opened again — and is used for every later download.")
    for (s in Section.values()) {
        key(s.key, tick) {
            val tree = p.treeUri(s)
            var rel by remember { mutableStateOf(p.folderRel(s)) }
            Text(s.label, style = MaterialTheme.typography.titleSmall)
            if (tree.isBlank()) Field(rel, { rel = it; p.setFolderRel(s, it) }, "Folder inside Downloads")
            Hint("Saved to: " + Storage.describe(s) + if (s == Section.DIRECT) "" else "/…")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn("Choose another folder…", { pending = s; picker.launch(null) })
                if (tree.isNotBlank() || rel != s.defaultRel) Btn("Use default", {
                    releaseFolder(ctx, tree)
                    p.setTreeUri(s, "")
                    p.setFolderRel(s, s.defaultRel)
                    message = ""
                    refresh++
                })
            }
        }
    }
    if (message.isNotEmpty()) Hint(message)
    Hint("\"Choose another folder…\" opens the system folder picker: any folder on the phone or SD card works (Android does not allow the top-level Downloads folder itself — pick a folder inside it). If a chosen folder disappears, files are saved in Downloads instead of being lost.")
}
