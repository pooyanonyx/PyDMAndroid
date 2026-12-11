package com.pydm.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException

/** Files are downloaded into a private work folder (so pause / resume works) and then
 *  published to the public Download/PyDMAndroid folder: YouTube/ for everything from YouTube (video and
 *  audio), Music/ for the songs of the Music page, direct links in the folder itself. */
/** The three kinds of download; each has its own folder in Settings. */
enum class Section(val key: String, val label: String, val defaultRel: String) {
    YOUTUBE("youtube", "YouTube", "PyDMAndroid/YouTube"),
    MUSIC("music", "Music", "PyDMAndroid/Music"),
    DIRECT("direct", "Direct links", "PyDMAndroid")
}

object Storage {
    const val ROOT = "PyDMAndroid"

    fun workDir(ctx: Context, id: String): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "work/$id").also { it.mkdirs() }
    }

    fun mime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
            "m4a" -> "audio/mp4"
            "mkv" -> "video/x-matroska"
            "txt", "description" -> "text/plain"
            else -> "application/octet-stream"
        }
    }

    private val AUDIO_MIME = mapOf(
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "opus" to "audio/ogg",
        "ogg" to "audio/ogg", "webm" to "audio/webm", "flac" to "audio/flac", "wav" to "audio/x-wav"
    )

    fun isAudioItem(item: Item) = item.kind == "music" || item.opts["media"] == "audio"

    /** YouTube / Music / direct link: the kind of download decides the folder, whatever the file type is. */
    fun sectionOf(item: Item) = when (item.kind) { "music" -> Section.MUSIC; "youtube" -> Section.YOUTUBE; else -> Section.DIRECT }

    private fun cleanParts(text: String): List<String> =
        text.split('/', '\\').map { it.trim() }.filter { it.isNotEmpty() && it != "." && it != ".." }.map { sanitizeFilename(it, "folder") }

    /** The folder typed in Settings, inside Downloads (a typed "Download/" in front is not repeated). */
    fun relParts(s: Section): List<String> {
        val parts = cleanParts(Manager.prefs.folderRel(s)).let {
            if (it.firstOrNull().equals("Download", true) || it.firstOrNull().equals("Downloads", true)) it.drop(1) else it
        }
        return parts.ifEmpty { cleanParts(s.defaultRel) }
    }

    /** Folders below the section folder: playlist, artist ... (old items already start with "YouTube" / "Music"). */
    private fun subParts(item: Item, s: Section): List<String> =
        item.subDir.split('/').filter { it.isNotBlank() }
            .let { if (s != Section.DIRECT && it.firstOrNull().equals(s.label, true)) it.drop(1) else it }
            .map { sanitizeFilename(it, "folder") }

    fun treeLabel(uri: Uri): String = try {
        val id = DocumentsContract.getTreeDocumentId(uri)
        val vol = id.substringBefore(':')
        val path = id.substringAfter(':', "")
        (if (vol == "primary") "Internal storage" else "Storage $vol") + (if (path.isNotEmpty()) "/$path" else "")
    } catch (e: Exception) { uri.toString() }

    /** Where a section saves, for showing: "Download/PyDMAndroid/Music" or the folder chosen with the picker. */
    fun describe(s: Section, sub: List<String> = emptyList()): String {
        val tree = Manager.prefs.treeUri(s)
        val base = if (tree.isNotBlank()) treeLabel(Uri.parse(tree)) else (listOf("Download") + relParts(s)).joinToString("/")
        return (listOf(base) + sub).joinToString("/")
    }

    /** Public folder of a finished download, e.g. Download/PyDMAndroid/Music/Googoosh. */
    fun folderFor(item: Item): String {
        val s = sectionOf(item)
        return describe(s, subParts(item, s))
    }

    /** Saves a finished file where Settings say for this kind of download. Returns the visible path. */
    fun publish(ctx: Context, src: File, item: Item, name: String): String {
        val s = sectionOf(item)
        val sub = subParts(item, s)
        val tree = Manager.prefs.treeUri(s)
        if (tree.isNotBlank()) {
            try {
                return publishToTree(ctx, Uri.parse(tree), sub, src, name)
            } catch (e: Exception) {
                // never lose a download: the chosen folder is gone / not allowed any more
                Manager.log("The folder chosen for ${s.label} cannot be used (${e.message}); saved in Downloads instead.")
            }
        }
        return publishToDownloads(ctx, src, (listOf("Download") + relParts(s) + sub).joinToString("/"), name)
    }

    /** A folder chosen with the system folder picker (any storage, kept by a permission that survives restarts). */
    private fun publishToTree(ctx: Context, tree: Uri, sub: List<String>, src: File, name: String): String {
        if (ctx.contentResolver.persistedUriPermissions.none { it.uri == tree && it.isWritePermission })
            throw IOException("the permission for the folder was lost - choose it again in Settings")
        var dir = DocumentFile.fromTreeUri(ctx, tree)?.takeIf { it.exists() && it.isDirectory }
            ?: throw IOException("the folder does not exist any more")
        for (part in sub) {
            dir = dir.findFile(part)?.takeIf { it.isDirectory } ?: dir.createDirectory(part)
                ?: throw IOException("cannot create the folder $part")
        }
        val stem = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var unique = name
        var i = 1
        while (dir.findFile(unique) != null) { unique = "$stem ($i)$ext"; i++ }
        val type = AUDIO_MIME[name.substringAfterLast('.', "").lowercase()] ?: mime(name)
        val doc = dir.createFile(type, unique) ?: throw IOException("cannot create the file")
        try {
            ctx.contentResolver.openOutputStream(doc.uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                ?: throw IOException("cannot write the file")
        } catch (e: Exception) {
            doc.delete()
            throw e
        }
        return (listOf(treeLabel(tree)) + sub + (doc.name ?: unique)).joinToString("/")
    }

    /** Copies [src] to the public Downloads: [rel] like "Download/PyDMAndroid/Music/Artist". Returns the visible path.
     *  Songs get their real audio type and are scanned when finished, so players read the tags and the cover. */
    private fun publishToDownloads(ctx: Context, src: File, rel: String, name: String): String {
        val type = AUDIO_MIME[name.substringAfterLast('.', "").lowercase()] ?: mime(name)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create the file in Downloads")
            try {
                resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                    ?: throw IOException("Cannot write to Downloads")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return "$rel/$name"
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), rel.removePrefix("Download/"))
        dir.mkdirs()
        val target = File(dir, uniqueName(dir, name))
        src.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o) } }
        MediaScannerConnection.scanFile(ctx, arrayOf(target.absolutePath), arrayOf(type), null)
        return "$rel/${target.name}"
    }
}
