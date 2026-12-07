package com.pydm.app

import android.content.ContentValues
import android.content.Context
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
}
