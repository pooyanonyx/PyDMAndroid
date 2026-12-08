package com.pydm.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Keeps yt-dlp current without the user opening Settings (the desktop version gets this from
 * `pip install -U`). YouTube changes often; an old yt-dlp is the usual cause of HTTP 403.
 */
object YtUpdater {
    private val lock = Any()
    private const val CHECK_EVERY_MS = 12L * 3600 * 1000
    private const val FAILURE_COOLDOWN_MS = 20L * 60 * 1000
    @Volatile private var lastFailureTry = 0L
    /** YouTube / music items are not started while the yt-dlp file is being replaced. */
    val busy = MutableStateFlow(false)

    fun readVersion() {
        try {
            val r = YoutubeDLRequest(emptyList<String>())
            r.addOption("--version")
            App.ytVersion.value = YoutubeDL.getInstance().execute(r).out.trim().lines().firstOrNull() ?: "?"
            Manager.log("yt-dlp version: ${App.ytVersion.value}")
        } catch (e: Throwable) { Manager.log("Could not read the yt-dlp version: ${e.message}") }
    }

    private fun sp(ctx: Context) = ctx.getSharedPreferences("ytdlp_auto", Context.MODE_PRIVATE)

    /** Runs the update (blocking). True only when a newer yt-dlp was really installed. */
    fun updateNow(ctx: Context): Boolean = synchronized(lock) {
        busy.value = true
        try {
            val st = ProxyUtil.withDefaultProxy(Manager.prefs.proxyCfg()) {
                YoutubeDL.getInstance().updateYoutubeDL(ctx, YoutubeDL.UpdateChannel.NIGHTLY)
            }
            sp(ctx).edit().putLong("last", System.currentTimeMillis()).apply()
            Manager.log("yt-dlp auto-update: $st")
            val done = st?.toString()?.contains("DONE", ignoreCase = true) == true
            if (done) { YtRuntime.unsupported = false; readVersion() }
            done
        } catch (e: Throwable) {
            Manager.log("yt-dlp auto-update failed: ${e.message}")
            false
        } finally {
            busy.value = false
            Manager.schedule()
        }
    }

    /** At app start: update when the last check is older than 12 hours. */
    fun autoOnStart(ctx: Context) {
        if (System.currentTimeMillis() - sp(ctx).getLong("last", 0L) >= CHECK_EVERY_MS) updateNow(ctx)
    }

    /** After a YouTube-style failure: update once (at most every 20 minutes). True = retry now. */
    fun onFailure(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastFailureTry < FAILURE_COOLDOWN_MS) return false
        lastFailureTry = now
        return updateNow(ctx)
    }
}

/** Errors that mean "YouTube changed / refused", i.e. an updated yt-dlp may fix them. */
fun looksLikeYoutubeBreakage(msg: String): Boolean {
    val low = msg.lowercase()
    return listOf("403", "forbidden", "requested format is not available", "sign in to confirm", "nsig",
        "n challenge", "unable to extract", "po token", "signature", "player response").any { low.contains(it) }
}
