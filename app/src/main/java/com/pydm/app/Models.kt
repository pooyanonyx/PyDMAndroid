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
    val subDir: String = "",          // folder inside Download/PyDMAndroid/<YouTube|Music>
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
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var maxConcurrent: Int get() = sp.getInt("maxConcurrent", 3); set(v) = sp.edit().putInt("maxConcurrent", v).apply()
    var retries: Int get() = sp.getInt("retries", 3); set(v) = sp.edit().putInt("retries", v).apply()
    var timeout: Int get() = sp.getInt("timeout", 30); set(v) = sp.edit().putInt("timeout", v).apply()
    var speedLimitKb: Int get() = sp.getInt("speedLimitKb", 0); set(v) = sp.edit().putInt("speedLimitKb", v).apply()
    var headers: String get() = sp.getString("headers", "") ?: ""; set(v) = sp.edit().putString("headers", v).apply()
    // ---- proxy (type / server / port / user / password / secret) ----
    var proxyType: String get() = sp.getString("proxyType", ProxyUtil.NONE) ?: ProxyUtil.NONE; set(v) = sp.edit().putString("proxyType", v).apply()
    fun proxyCfg() = ProxyCfg(
        type = proxyType, server = sp.getString("proxyServer", "") ?: "", port = sp.getInt("proxyPort", 0),
        user = sp.getString("proxyUser", "") ?: "", password = sp.getString("proxyPass", "") ?: "",
        secret = sp.getString("proxySecret", "") ?: "", forDirect = sp.getBoolean("proxyDirect", false)
    )
    fun saveProxy(c: ProxyCfg) = sp.edit().putString("proxyType", c.type).putString("proxyServer", c.server).putInt("proxyPort", c.port)
        .putString("proxyUser", c.user).putString("proxyPass", c.password).putString("proxySecret", c.secret)
        .putBoolean("proxyDirect", c.forDirect).apply()
    /** The proxy as a URL for yt-dlp ("" = direct; MTProto cannot be used for downloads). */
    val proxy: String get() = ProxyUtil.ytUrl(proxyCfg())

    init {
        // older versions had one free-text field "proxy" (a URL)
        if (!sp.contains("proxyType")) {
            val old = sp.getString("proxy", "")?.trim().orEmpty()
            val c = if (old.isNotEmpty()) ProxyUtil.parseLink(old).cfg else null
            if (c != null) saveProxy(c) else sp.edit().putString("proxyType", ProxyUtil.NONE).apply()
        }
    }
    var ytResolution: String get() = sp.getString("ytResolution", "720") ?: "720"; set(v) = sp.edit().putString("ytResolution", v).apply()
    var ytFormat: String get() = sp.getString("ytFormat", "video") ?: "video"; set(v) = sp.edit().putString("ytFormat", v).apply()
    var ytAudioFormat: String get() = sp.getString("ytAudioFormat", "mp3_192") ?: "mp3_192"; set(v) = sp.edit().putString("ytAudioFormat", v).apply()
    var ytDescription: Boolean get() = sp.getBoolean("ytDescription", true); set(v) = sp.edit().putBoolean("ytDescription", v).apply()
    var ytRetryForever: Boolean get() = sp.getBoolean("ytRetryForever", false); set(v) = sp.edit().putBoolean("ytRetryForever", v).apply()
    var startNow: Boolean get() = sp.getBoolean("startNow", true); set(v) = sp.edit().putBoolean("startNow", v).apply()
    var preflight: Boolean get() = sp.getBoolean("preflight", true); set(v) = sp.edit().putBoolean("preflight", v).apply()
    var musicFormat: String get() = sp.getString("musicFormat", "mp3_192") ?: "mp3_192"; set(v) = sp.edit().putString("musicFormat", v).apply()
    var musicTopN: Int get() = sp.getInt("musicTopN", 40); set(v) = sp.edit().putInt("musicTopN", v).apply()
    var musicHideVersions: Boolean get() = sp.getBoolean("musicHideVersions", true); set(v) = sp.edit().putBoolean("musicHideVersions", v).apply()
    var musicArtistFolder: Boolean get() = sp.getBoolean("musicArtistFolder", true); set(v) = sp.edit().putBoolean("musicArtistFolder", v).apply()
    var musicNumbered: Boolean get() = sp.getBoolean("musicNumbered", false); set(v) = sp.edit().putBoolean("musicNumbered", v).apply()
    var musicSkipExisting: Boolean get() = sp.getBoolean("musicSkipExisting", true); set(v) = sp.edit().putBoolean("musicSkipExisting", v).apply()
    var musicYoutube: Boolean get() = sp.getBoolean("musicYoutube", true); set(v) = sp.edit().putBoolean("musicYoutube", v).apply()
    var musicStrictLength: Boolean get() = sp.getBoolean("musicStrictLength", true); set(v) = sp.edit().putBoolean("musicStrictLength", v).apply()
    var ytSelfTest: Boolean get() = sp.getBoolean("ytSelfTest", true); set(v) = sp.edit().putBoolean("ytSelfTest", v).apply()
    var musicDiscography: Boolean get() = sp.getBoolean("musicDiscography", true); set(v) = sp.edit().putBoolean("musicDiscography", v).apply()
}
