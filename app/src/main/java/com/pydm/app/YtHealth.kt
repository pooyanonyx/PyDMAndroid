package com.pydm.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class Health { UNKNOWN, TESTING, OK, UPDATING, WARNING, BROKEN, BLOCKED, NETWORK }

data class HealthState(val health: Health = Health.UNKNOWN, val message: String = "", val report: String = "")

/**
 * Start-up self test: really downloads the smallest audio stream of a 19-second video. If YouTube is
 * broken, yt-dlp is updated and the test repeated, before the user's own downloads run into it.
 */
object YtHealth {
    val state = MutableStateFlow(HealthState())
    private val running = AtomicBoolean(false)
    private const val SKIP_AFTER_OK_MS = 60L * 60 * 1000
    private val TEST_VIDEOS = listOf(
        "https://www.youtube.com/watch?v=jNQXAC9IVRw",      // "Me at the zoo", the first YouTube video
        "https://www.youtube.com/watch?v=BaW_jenozKc"
    )

    private class Probe(val ok: Boolean, val jsOk: Boolean, val error: String, val report: String)

    fun runAsync(ctx: Context, force: Boolean) {
        CoroutineScope(Dispatchers.IO).launch { run(ctx.applicationContext, force) }
    }

    /** Blocking. */
    fun run(ctx: Context, force: Boolean) {
        if (App.ytReady.value != "ready" || !running.compareAndSet(false, true)) return
        try {
            val sp = ctx.getSharedPreferences("ytdlp_auto", Context.MODE_PRIVATE)
            if (!force && System.currentTimeMillis() - sp.getLong("healthOk", 0L) < SKIP_AFTER_OK_MS) {
                state.value = HealthState(Health.OK, "YouTube was tested less than an hour ago and worked.")
                return
            }
            state.value = HealthState(Health.TESTING, "Testing YouTube…")
            var p = probe(ctx)
            if ((!p.ok || !p.jsOk) && !isNetwork(p.error) && !isBotCheck(p.error)) {
                state.value = HealthState(Health.UPDATING, "YouTube test failed — updating yt-dlp…", p.report)
                YtRuntime.clearCache(ctx)
                YtUpdater.updateNow(ctx)
                state.value = HealthState(Health.TESTING, "Testing YouTube again…", p.report)
                p = probe(ctx)
            }
            val result = when {
                p.ok && p.jsOk -> HealthState(Health.OK, "YouTube works.", p.report)
                p.ok -> HealthState(Health.WARNING, "A test download worked, but the JavaScript challenge was not solved; some videos may fail (HTTP 403).", p.report)
                isBotCheck(p.error) -> HealthState(Health.BLOCKED, "YouTube asks this connection to sign in (bot check). An update cannot fix that — try another network or proxy.", p.report)
                isNetwork(p.error) -> HealthState(Health.NETWORK, "YouTube cannot be reached. Check the internet connection / proxy.", p.report)
                else -> HealthState(Health.BROKEN, "YouTube still fails after updating: ${p.error.take(160)}", p.report)
            }
            if (result.health == Health.OK) sp.edit().putLong("healthOk", System.currentTimeMillis()).apply()
            else sp.edit().remove("healthOk").apply()
            Manager.log("YouTube self-test: ${result.health} ${result.message}")
            state.value = result
        } finally {
            running.set(false)
        }
    }

    private fun isNetwork(e: String): Boolean {
        val low = e.lowercase()
        if (low.contains("403")) return false
        return listOf("timed out", "timeout", "connection", "name resolution", "unreachable", "no address associated",
            "failed to resolve", "proxy", "ssl", "eof occurred", "http error 429").any { low.contains(it) }
    }

    private fun isBotCheck(e: String) = e.lowercase().let { it.contains("sign in to confirm") && it.contains("bot") }

    private fun probe(ctx: Context): Probe {
        var last = Probe(false, false, "not tested", "")
        for (video in TEST_VIDEOS) {
            last = probeOne(ctx, video)
            if (last.ok || !last.error.lowercase().contains("unavailable")) break
        }
        return last
    }

    private fun probeOne(ctx: Context, video: String): Probe {
        val dir = File(ctx.cacheDir, "healthcheck")
        dir.deleteRecursively()
        dir.mkdirs()
        var log = ""
        var error = ""
        try {
            val r = YoutubeDLRequest(video)
            r.addOption("-v")
            r.addOption("--no-playlist")
            r.addOption("-f", "wa/w")
            r.addOption("--retries", "2")
            r.addOption("--socket-timeout", "20")
            val proxy = Manager.prefs.proxy
            if (proxy.isNotBlank()) r.addOption("--proxy", proxy.trim())
            YtRuntime.apply(ctx, r)
            r.addOption("-o", File(dir, "test.%(ext)s").absolutePath)
            val resp = YoutubeDL.getInstance().execute(r, processId = "healthcheck")
            log = resp.out + "\n" + resp.err
            if (dir.listFiles()?.none { it.length() > 1000 } != false) error = "the test produced no file"
        } catch (e: Throwable) {
            log = e.message ?: e.toString()
            error = (log.lines().lastOrNull { it.startsWith("ERROR") } ?: log.trim().lines().lastOrNull() ?: "error").take(300)
        } finally {
            dir.deleteRecursively()
        }
        if (log.contains("no such option") && !YtRuntime.unsupported) {
            YtRuntime.unsupported = true        // very old yt-dlp: run without the new options, the update brings them
        }
        val runtimes = log.lines().firstOrNull { it.contains("JS runtimes:") }?.substringAfter("JS runtimes:")?.trim().orEmpty()
        val jsOk = runtimes.contains("quickjs", true) &&
            !log.contains("challenge solving failed", true) && !log.contains("No supported JavaScript runtime", true)
        // the report can be copied by the user: no proxy password in it
        val interesting = log.lines().filter { l ->
            listOf("yt-dlp version", "JS runtimes", "Optional libraries", "WARNING", "ERROR", "[jsc", "challenge").any { l.contains(it) }
        }.joinToString("\n").replace(Regex("://[^\\s/@]+@"), "://***@").take(4000)
        val report = "yt-dlp ${App.ytVersion.value}\nQuickJS file: ${YtRuntime.quickJs(ctx)?.name ?: "MISSING"}\n" +
            "Runtime seen by yt-dlp: ${runtimes.ifEmpty { "none" }}\nTest download: ${if (error.isEmpty()) "OK" else error}\n\n$interesting"
        return Probe(error.isEmpty(), jsOk, error, report)
    }
}
