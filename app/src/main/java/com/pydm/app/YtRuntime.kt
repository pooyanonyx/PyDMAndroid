package com.pydm.app

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File

/**
 * YouTube hides its stream links behind a JavaScript challenge; yt-dlp needs a JS runtime to solve it
 * (the desktop app uses Deno). youtubedl-android ships QuickJS as libqjs.so: it is named here explicitly,
 * the solver script may be fetched from GitHub when the bundled one does not fit, and the solved player
 * is cached so that QuickJS does the slow work only once per player version.
 */
object YtRuntime {
    /** Set when an old yt-dlp does not know the options yet. */
    @Volatile var unsupported = false

    fun quickJs(ctx: Context): File? =
        listOf("libqjs.so", "libqjs-cli.so").reversed()
            .map { File(ctx.applicationInfo.nativeLibraryDir, it) }.firstOrNull { it.exists() }

    private fun cacheDir(ctx: Context) = File(ctx.cacheDir, "yt-dlp")

    fun clearCache(ctx: Context) { cacheDir(ctx).deleteRecursively() }

    fun apply(ctx: Context, r: YoutubeDLRequest) {
        r.addOption("--cache-dir", cacheDir(ctx).absolutePath)
        if (unsupported) return
        quickJs(ctx)?.let { r.addOption("--js-runtimes", "quickjs:${it.absolutePath}") }
        r.addOption("--remote-components", "ejs:github")
    }
}
