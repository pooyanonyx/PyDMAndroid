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
 *  published to the public Download/PyDownloadManager folder. */
object Storage {
    const val ROOT = "PyDownloadManager"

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

    /** Copies [src] to Download/PyDownloadManager/[subDir]/[name]. Returns the visible path. */
    fun publish(ctx: Context, src: File, subDir: String, name: String): String {
        val clean = subDir.split('/').filter { it.isNotBlank() }.joinToString("/") { sanitizeFilename(it, "folder") }
        val rel = "Download/$ROOT" + if (clean.isNotEmpty()) "/$clean" else ""
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create the file in Downloads")
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { it.copyTo(out) }
            } ?: throw IOException("Cannot write to Downloads")
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), rel.removePrefix("Download/"))
            dir.mkdirs()
            val target = File(dir, uniqueName(dir, name))
            src.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o) } }
        }
        return "$rel/$name"
    }

    private val AUDIO_MIME = mapOf(
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "opus" to "audio/ogg",
        "ogg" to "audio/ogg", "webm" to "audio/webm", "flac" to "audio/flac", "wav" to "audio/x-wav"
    )

    fun isAudioItem(item: Item) = item.kind == "music" || item.opts["media"] == "audio"

    /** Music/PyDownloadManager/… (a leading "Music" folder of the item is not repeated). */
    fun audioFolder(subDir: String): String {
        val parts = subDir.split('/').filter { it.isNotBlank() }.let { if (it.firstOrNull() == "Music") it.drop(1) else it }
        return (listOf("Music", ROOT) + parts.map { sanitizeFilename(it, "folder") }).joinToString("/")
    }

    fun folderFor(item: Item): String =
        if (isAudioItem(item)) audioFolder(item.subDir)
        else "Download/$ROOT" + if (item.subDir.isNotEmpty()) "/${item.subDir}" else ""

    /** Saves a song into the public Music folder through MediaStore, so music players list it. */
    fun publishAudio(ctx: Context, src: File, subDir: String, name: String): String {
        val rel = audioFolder(subDir)
        val type = AUDIO_MIME[name.substringAfterLast('.', "").lowercase()] ?: mime(name)
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, type)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("Cannot create the file in Music")
            try {
                resolver.openOutputStream(uri)?.use { out -> src.inputStream().use { it.copyTo(out) } }
                    ?: throw IOException("Cannot write to Music")
                // publishing makes Android read the tags and the cover from the file
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
            return "$rel/$name"
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), rel.removePrefix("Music/"))
        dir.mkdirs()
        val target = File(dir, uniqueName(dir, name))
        src.inputStream().use { i -> target.outputStream().use { o -> i.copyTo(o) } }
        MediaScannerConnection.scanFile(ctx, arrayOf(target.absolutePath), arrayOf(type), null)
        return "$rel/${target.name}"
    }
}
