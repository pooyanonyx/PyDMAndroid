package com.pydm.app

import android.content.ContentValues
import android.content.Context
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

    /** YouTube / Music: the kind of download decides the folder, whatever the file type is (MP3 or MP4). */
    private fun category(item: Item) = when (item.kind) { "music" -> "Music"; "youtube" -> "YouTube"; else -> "" }

    /** Public folder of a finished download, e.g. Download/PyDMAndroid/Music/Googoosh. */
    fun folderFor(item: Item): String {
        val cat = category(item)
        val parts = item.subDir.split('/').filter { it.isNotBlank() }
            .let { if (cat.isNotEmpty() && it.firstOrNull().equals(cat, true)) it.drop(1) else it }   // old items already say it
        return (listOf("Download", ROOT) + listOfNotNull(cat.ifEmpty { null }) + parts.map { sanitizeFilename(it, "folder") })
            .joinToString("/")
    }

    /** Copies [src] to [rel]/[name] ([rel] like "Download/PyDMAndroid/Music/Artist"). Returns the visible path.
     *  Songs get their real audio type and are scanned when finished, so players read the tags and the cover. */
    fun publish(ctx: Context, src: File, rel: String, name: String): String {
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
