package com.pydm.app

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Manager.init(this)
        // the bundled python / yt-dlp / ffmpeg must be unpacked once (takes a few seconds)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                YoutubeDL.getInstance().init(this@App)
                FFmpeg.getInstance().init(this@App)
                ytReady.value = "ready"
                try {
                    val r = com.yausername.youtubedl_android.YoutubeDLRequest(emptyList<String>())
                    r.addOption("--version")
                    ytVersion.value = YoutubeDL.getInstance().execute(r).out.trim().lines().firstOrNull() ?: "?"
                    Manager.log("yt-dlp version: ${ytVersion.value}")
                } catch (e: Throwable) { Manager.log("Could not read the yt-dlp version: ${e.message}") }
                // keep yt-dlp fresh on its own (the desktop version does this through pip)
                YtUpdater.autoOnStart(this@App)
            } catch (e: Throwable) {
                ytReady.value = "error: ${e.message}"
                Manager.log("Error preparing yt-dlp: ${e.message}")
            }
        }
    }

    companion object {
        /** "loading" | "ready" | "error: …" */
        val ytReady = MutableStateFlow("loading")
        val ytVersion = MutableStateFlow("?")
    }
}
