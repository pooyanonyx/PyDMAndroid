package com.pydm.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class Status(val label: String) {
    QUEUED("Queued"), SCHEDULED("Scheduled"), CONNECTING("Connecting"),
    DOWNLOADING("Downloading"), PAUSED("Paused"), COMPLETED("Completed"),
    FAILED("Failed"), CANCELLED("Cancelled")
}

/** kind: "http" (direct link), "youtube" (video) or "music" (song, audio only). */
data class Item(
    val id: String = UUID.randomUUID().toString(),
    val kind: String,
    val url: String,
    val subDir: String = "",          // folder below the section folder (playlist, artist ...)
    val filename: String,
    val autoName: Boolean = true,
    val status: Status = Status.QUEUED,
    val downloaded: Long = 0,
    val total: Long = 0,
    val speed: Long = 0,
    val percent: Int = -1,
    val error: String = "",
    val note: String = "",
    val scheduled: Long = 0,          // epoch millis
    val added: Long = System.currentTimeMillis(),
    val opts: Map<String, String> = emptyMap(),
    val pending: String = ""          // pause | cancel | remove while the worker stops
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("kind", kind); put("url", url); put("subDir", subDir)
        put("filename", filename); put("autoName", autoName); put("status", status.name)
        put("downloaded", downloaded); put("total", total); put("error", error)
        put("scheduled", scheduled); put("added", added)
        put("opts", JSONObject(opts as Map<*, *>))
    }

    companion object {
        fun fromJson(o: JSONObject): Item {
            val opts = HashMap<String, String>()
            o.optJSONObject("opts")?.let { oo -> oo.keys().forEach { k -> opts[k] = oo.optString(k) } }
            return Item(
                id = o.optString("id", UUID.randomUUID().toString()),
                kind = o.optString("kind", "http"), url = o.getString("url"),
                subDir = o.optString("subDir"), filename = o.getString("filename"),
                autoName = o.optBoolean("autoName", true),
                status = runCatching { Status.valueOf(o.optString("status")) }.getOrDefault(Status.PAUSED),
                downloaded = o.optLong("downloaded"), total = o.optLong("total"),
                error = o.optString("error"), scheduled = o.optLong("scheduled"),
                added = o.optLong("added", System.currentTimeMillis()), opts = opts
            )
        }
    }
}

data class HistoryRec(
    val name: String, val url: String, val folder: String, val size: Long,
    val ok: Boolean, val error: String, val time: Long, val kind: String, val opts: Map<String, String>
) {
    fun toJson() = JSONObject().apply {
        put("name", name); put("url", url); put("folder", folder); put("size", size)
        put("ok", ok); put("error", error); put("time", time); put("kind", kind)
        put("opts", JSONObject(opts as Map<*, *>))
    }

    companion object {
        fun fromJson(o: JSONObject): HistoryRec {
            val opts = HashMap<String, String>()
            o.optJSONObject("opts")?.let { oo -> oo.keys().forEach { k -> opts[k] = oo.optString(k) } }
            return HistoryRec(o.optString("name"), o.optString("url"), o.optString("folder"), o.optLong("size"),
                o.optBoolean("ok"), o.optString("error"), o.optLong("time"), o.optString("kind", "http"), opts)
        }
    }
}

/** Simple JSON-file persistence for the queue and the history. */
object Store {
    private fun read(f: File): JSONArray = try { JSONArray(f.readText()) } catch (e: Exception) { JSONArray() }
    private fun write(f: File, a: JSONArray) {
        try {
            val tmp = File(f.path + ".tmp")
            tmp.writeText(a.toString())
            tmp.renameTo(f)
        } catch (_: Exception) { }
    }

    fun loadQueue(ctx: Context): List<Item> {
        val a = read(File(ctx.filesDir, "queue.json"))
        val out = ArrayList<Item>()
        for (i in 0 until a.length()) runCatching { out.add(Item.fromJson(a.getJSONObject(i))) }
        return out
    }

    fun saveQueue(ctx: Context, items: List<Item>) {
        val a = JSONArray()
        items.filter { it.status != Status.COMPLETED && it.status != Status.CANCELLED }.forEach { a.put(it.toJson()) }
        write(File(ctx.filesDir, "queue.json"), a)
    }

    fun loadHistory(ctx: Context): List<HistoryRec> {
        val a = read(File(ctx.filesDir, "history.json"))
        val out = ArrayList<HistoryRec>()
        for (i in 0 until a.length()) runCatching { out.add(HistoryRec.fromJson(a.getJSONObject(i))) }
        return out
    }

    fun saveHistory(ctx: Context, recs: List<HistoryRec>) {
        val a = JSONArray()
        recs.takeLast(3000).forEach { a.put(it.toJson()) }
        write(File(ctx.filesDir, "history.json"), a)
    }
}

/** App settings (SharedPreferences). */
/** Every setting is written to disk immediately (commit), so nothing is lost when the app is closed or killed. */
private fun SharedPreferences.Editor.persist() { commit() }

class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var maxConcurrent: Int get() = sp.getInt("maxConcurrent", 3); set(v) = sp.edit().putInt("maxConcurrent", v).persist()
    var retries: Int get() = sp.getInt("retries", 3); set(v) = sp.edit().putInt("retries", v).persist()
    var timeout: Int get() = sp.getInt("timeout", 30); set(v) = sp.edit().putInt("timeout", v).persist()
    var speedLimitKb: Int get() = sp.getInt("speedLimitKb", 0); set(v) = sp.edit().putInt("speedLimitKb", v).persist()
    var headers: String get() = sp.getString("headers", "") ?: ""; set(v) = sp.edit().putString("headers", v).persist()
    // ---- proxy (type / server / port / user / password / secret) ----
    var proxyType: String get() = sp.getString("proxyType", ProxyUtil.NONE) ?: ProxyUtil.NONE; set(v) = sp.edit().putString("proxyType", v).persist()
    fun proxyCfg() = ProxyCfg(
        type = proxyType, server = sp.getString("proxyServer", "") ?: "", port = sp.getInt("proxyPort", 0),
        user = sp.getString("proxyUser", "") ?: "", password = sp.getString("proxyPass", "") ?: "",
        secret = sp.getString("proxySecret", "") ?: "", forDirect = sp.getBoolean("proxyDirect", false)
    )
    fun saveProxy(c: ProxyCfg) = sp.edit().putString("proxyType", c.type).putString("proxyServer", c.server).putInt("proxyPort", c.port)
        .putString("proxyUser", c.user).putString("proxyPass", c.password).putString("proxySecret", c.secret)
        .putBoolean("proxyDirect", c.forDirect).persist()
    /** The proxy as a URL for yt-dlp ("" = direct; MTProto cannot be used for downloads). */
    val proxy: String get() = ProxyUtil.ytUrl(proxyCfg())

    init {
        // older versions had one free-text field "proxy" (a URL)
        if (!sp.contains("proxyType")) {
            val old = sp.getString("proxy", "")?.trim().orEmpty()
            val c = if (old.isNotEmpty()) ProxyUtil.parseLink(old).cfg else null
            if (c != null) saveProxy(c) else sp.edit().putString("proxyType", ProxyUtil.NONE).persist()
        }
    }
    // ---- where each kind of download is saved; written to disk at once, kept after the app is closed ----
    fun folderRel(s: Section): String = sp.getString("folder_${s.key}", null) ?: s.defaultRel
    fun setFolderRel(s: Section, v: String) { sp.edit().putString("folder_${s.key}", v).persist() }
    fun treeUri(s: Section): String = sp.getString("tree_${s.key}", "") ?: ""
    fun setTreeUri(s: Section, v: String) { sp.edit().putString("tree_${s.key}", v).persist() }
    var ytResolution: String get() = sp.getString("ytResolution", "720") ?: "720"; set(v) = sp.edit().putString("ytResolution", v).persist()
    var ytFormat: String get() = sp.getString("ytFormat", "video") ?: "video"; set(v) = sp.edit().putString("ytFormat", v).persist()
    var ytAudioFormat: String get() = sp.getString("ytAudioFormat", "mp3_192") ?: "mp3_192"; set(v) = sp.edit().putString("ytAudioFormat", v).persist()
    var ytDescription: Boolean get() = sp.getBoolean("ytDescription", true); set(v) = sp.edit().putBoolean("ytDescription", v).persist()
    var ytRetryForever: Boolean get() = sp.getBoolean("ytRetryForever", false); set(v) = sp.edit().putBoolean("ytRetryForever", v).persist()
    var startNow: Boolean get() = sp.getBoolean("startNow", true); set(v) = sp.edit().putBoolean("startNow", v).persist()
    var preflight: Boolean get() = sp.getBoolean("preflight", true); set(v) = sp.edit().putBoolean("preflight", v).persist()
    var musicFormat: String get() = sp.getString("musicFormat", "mp3_192") ?: "mp3_192"; set(v) = sp.edit().putString("musicFormat", v).persist()
    var musicTopN: Int get() = sp.getInt("musicTopN", 40); set(v) = sp.edit().putInt("musicTopN", v).persist()
    var musicHideVersions: Boolean get() = sp.getBoolean("musicHideVersions", true); set(v) = sp.edit().putBoolean("musicHideVersions", v).persist()
    var musicArtistFolder: Boolean get() = sp.getBoolean("musicArtistFolder", true); set(v) = sp.edit().putBoolean("musicArtistFolder", v).persist()
    var musicNumbered: Boolean get() = sp.getBoolean("musicNumbered", false); set(v) = sp.edit().putBoolean("musicNumbered", v).persist()
    var musicSkipExisting: Boolean get() = sp.getBoolean("musicSkipExisting", true); set(v) = sp.edit().putBoolean("musicSkipExisting", v).persist()
    var musicYoutube: Boolean get() = sp.getBoolean("musicYoutube", true); set(v) = sp.edit().putBoolean("musicYoutube", v).persist()
    var musicStrictLength: Boolean get() = sp.getBoolean("musicStrictLength", true); set(v) = sp.edit().putBoolean("musicStrictLength", v).persist()
    var ytSelfTest: Boolean get() = sp.getBoolean("ytSelfTest", true); set(v) = sp.edit().putBoolean("ytSelfTest", v).persist()
    var hitsNames: String get() = sp.getString("hitsNames", "") ?: ""; set(v) = sp.edit().putString("hitsNames", v).persist()
    var hitsPerArtist: Int get() = sp.getInt("hitsPerArtist", 15); set(v) = sp.edit().putInt("hitsPerArtist", v).persist()
    var hitsLevel: String get() = sp.getString("hitsLevel", "balanced") ?: "balanced"; set(v) = sp.edit().putString("hitsLevel", v).persist()
    var hitsAuto: Boolean get() = sp.getBoolean("hitsAuto", false); set(v) = sp.edit().putBoolean("hitsAuto", v).persist()
    var musicDiscography: Boolean get() = sp.getBoolean("musicDiscography", true); set(v) = sp.edit().putBoolean("musicDiscography", v).persist()
}
