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
            } catch (e: Throwable) {
                ytReady.value = "error: ${e.message}"
                Manager.log("خطا در آماده‌سازی yt-dlp: ${e.message}")
            }
        }
    }

    companion object {
        /** "loading" | "ready" | "error: …" */
        val ytReady = MutableStateFlow("loading")
    }
}
