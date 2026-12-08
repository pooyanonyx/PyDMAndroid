package com.pydm.app

import java.io.File
import java.net.URLDecoder
import java.text.Normalizer
import java.util.Locale

fun fmtSize(n: Long): String {
    var v = n.toDouble()
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "${v.toLong()} B" else String.format(Locale.US, "%.1f %s", v, units[i])
}

fun fmtSpeed(b: Long) = fmtSize(b) + "/s"

fun fmtEta(sec: Long): String {
    if (sec < 0) return "—"
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return when {
        h > 0 -> "${h}h ${m.toString().padStart(2, '0')}m"
        m > 0 -> "${m}m ${s.toString().padStart(2, '0')}s"
        else -> "${s}s"
    }
}

private val INVALID = Regex("[<>:\"/\\\\|?*\\u0000-\\u001f]")

fun sanitizeFilename(name: String, fallback: String = "download"): String {
    var n = INVALID.replace(name, "_").trim().trim('.')
    if (n.isEmpty()) return fallback
    if (n.length > 150) {
        val ext = n.substringAfterLast('.', "")
        n = if (ext.isNotEmpty() && ext.length <= 6) n.take(150 - ext.length - 1) + "." + ext else n.take(150)
    }
    // the file system limit is 255 BYTES, and a Persian letter takes two
    if (n.toByteArray(Charsets.UTF_8).size > 200) {
        val ext = n.substringAfterLast('.', "")
        val suffix = if (n.contains('.') && ext.length <= 6) ".$ext" else ""
        var stem = n.removeSuffix(suffix)
        while (stem.isNotEmpty() && (stem + suffix).toByteArray(Charsets.UTF_8).size > 200) stem = stem.dropLast(1)
        if (stem.isNotEmpty() && stem.last().isHighSurrogate()) stem = stem.dropLast(1)
        n = stem.trim() + suffix
    }
    return n
}

fun filenameFromUrl(url: String): String {
    val path = try { java.net.URI(url).rawPath ?: "" } catch (e: Exception) { "" }
    val last = path.substringAfterLast('/')
    if (last.isEmpty()) return ""
    return try { sanitizeFilename(URLDecoder.decode(last, "UTF-8")) } catch (e: Exception) { sanitizeFilename(last) }
}

fun filenameFromDisposition(v: String?): String {
    if (v.isNullOrBlank()) return ""
    Regex("filename\\*\\s*=\\s*[^']*'[^']*'([^;]+)", RegexOption.IGNORE_CASE).find(v)?.let {
        return try { sanitizeFilename(URLDecoder.decode(it.groupValues[1].trim(), "UTF-8"), "") } catch (e: Exception) { "" }
    }
    Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(v)?.let {
        var n = it.groupValues[1].trim()
        // OkHttp decodes headers as latin-1; many servers send UTF-8
        try { n = String(n.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8) } catch (e: Exception) { }
        return sanitizeFilename(n.substringAfterLast('/'), "")
    }
    return ""
}

fun isValidUrl(u: String): Boolean {
    return try {
        val uri = java.net.URI(u)
        (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrEmpty()
    } catch (e: Exception) { false }
}

/** Split free text into (valid unique urls, invalid tokens). */
fun parseUrls(text: String): Pair<List<String>, List<String>> {
    val seen = HashSet<String>()
    val good = ArrayList<String>()
    val bad = ArrayList<String>()
    for (t in text.split(Regex("\\s+"))) {
        if (t.isEmpty() || !seen.add(t)) continue
        if (isValidUrl(t)) good.add(t) else bad.add(t)
    }
    return good to bad
}

fun parseHeaders(text: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    for (line in text.lines()) {
        val i = line.indexOf(':')
        if (i > 0) {
            val k = line.substring(0, i).trim()
            val v = line.substring(i + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) out[k] = v
        }
    }
    return out
}

fun parseLinkLines(text: String): List<String> =
    text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()

fun youtubeVideoId(url: String): String =
    Regex("(?:v=|youtu\\.be/|shorts/|embed/)([\\w-]{11})").find(url)?.groupValues?.get(1) ?: ""

fun normalizeYoutubeUrl(url: String): String {
    val m = Regex("[?&]list=([\\w-]+)").find(url)
    return if (m != null) "https://www.youtube.com/playlist?list=${m.groupValues[1]}" else url
}

fun uniqueName(dir: File, name: String, taken: Set<String> = emptySet()): String {
    val stem = name.substringBeforeLast('.', name)
    val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
    var cand = name
    var i = 1
    while (File(dir, cand).exists() || taken.contains(cand)) { cand = "$stem ($i)$ext"; i++ }
    return cand
}

// ---- text normalisation (Persian + Latin) ----
fun normText(text: String): String {
    var t = text.map { c ->
        when (c) {
            'ي', 'ى' -> 'ی'
            'ك' -> 'ک'
            'ۀ', 'ة' -> 'ه'
            'ؤ' -> 'و'
            'أ', 'إ', 'ٱ', 'آ' -> 'ا'
            '‌', '‏', '‎', 'ـ' -> ' '
            in '۰'..'۹' -> '0' + (c - '۰')
            in '٠'..'٩' -> '0' + (c - '٠')
            else -> c
        }
    }.joinToString("")
    t = Normalizer.normalize(t, Normalizer.Form.NFKD)
    t = t.filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
    return t.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
}

/** 'Song', 'Song (Remastered)' and 'Song - Live' share one key base. */
fun titleKey(title: String): String {
    var t = title.replace(Regex("[\\(\\[\\{].*?[\\)\\]\\}]"), " ")
    t = t.replace(Regex("\\s[-–—]\\s.*(live|remix|remaster|version|edit|karaoke|instrumental|acoustic|demo|mix).*$", RegexOption.IGNORE_CASE), " ")
    t = t.split(Regex("\\b(?:feat\\.?|ft\\.?|featuring)\\b", RegexOption.IGNORE_CASE))[0]
    return normText(t).ifEmpty { normText(title) }
}

private val DISTINCT_VERSION = Regex(
    "\\b(live|remix|karaoke|instrumental|acoustic|cover|demo|slowed|reverb|sped up|nightcore|unplugged)\\b|ریمیکس|کارائوکه|اجرای زنده|بی کلام",
    RegexOption.IGNORE_CASE
)

fun isDistinctVersion(title: String) = DISTINCT_VERSION.containsMatchIn(normText(title))

fun hasPersian(s: String) = s.any { it in '؀'..'ۿ' }

fun songSignature(artist: String, title: String) =
    "${normText(artist)}|${titleKey(title)}|${isDistinctVersion(title)}"
