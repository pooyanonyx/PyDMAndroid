package com.pydm.app

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

class StopDownload(val reason: String) : Exception(reason)
class FatalDownloadError(msg: String) : Exception(msg)

data class EngineConfig(
    val timeout: Int = 30,
    val retries: Int = 3,
    val speedLimitBytes: Long = 0,
    val headers: Map<String, String> = emptyMap(),
    val proxy: String = "",
    val proxyCfg: ProxyCfg = ProxyCfg(),
    val ytResolution: Int = 720,
    val ytRetryForever: Boolean = false,
    val saveDescription: Boolean = true
)

interface EngineCallbacks {
    fun onStarted(name: String, total: Long)
    fun onProgress(done: Long, total: Long, speed: Long)
    fun onPercent(percent: Int, speed: Long)
    fun onNote(text: String)
    /** The engine learned something about the item that must be kept (the real length of a song, the chosen video). */
    fun onOpts(changes: Map<String, String>) {}
}

/** Result of an engine: outcome is completed | paused | cancelled | failed. */
data class EngineResult(val outcome: String, val message: String = "", val files: List<File> = emptyList())

/** Downloads ONE file with resume support (HTTP Range). Blocking - run on a worker thread. */
class HttpEngine(
    private val url: String,
    private val workDir: File,
    private var filename: String,
    private val autoName: Boolean,
    private val cfg: EngineConfig,
    private val cb: EngineCallbacks
) {
    @Volatile private var stopReason = ""
    @Volatile private var call: Call? = null
    private val part = File(workDir, "data.part")

    fun requestStop(reason: String) {
        stopReason = reason
        call?.cancel()   // wakes up a blocking read
    }

    private fun checkStop() { if (stopReason.isNotEmpty()) throw StopDownload(stopReason) }

    private fun sleepStop(ms: Long) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            checkStop()
            Thread.sleep(minOf(100, maxOf(1, end - System.currentTimeMillis())))
        }
    }

    private fun client(): OkHttpClient = ProxyUtil.applyTo(
        OkHttpClient.Builder()
            .connectTimeout(cfg.timeout.toLong(), TimeUnit.SECONDS)
            .readTimeout(cfg.timeout.toLong(), TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true),
        cfg.proxyCfg, enabled = cfg.proxyCfg.forDirect
    ).build()

    fun run(): EngineResult {
        workDir.mkdirs()
        var attempt = 0
        while (true) {
            var message: String
            val retryable: Boolean
            try {
                checkStop()
                return EngineResult("completed", download())
            } catch (s: StopDownload) {
                return stopped(s.reason)
            } catch (f: FatalDownloadError) {
                return EngineResult("failed", f.message ?: "error")
            } catch (h: HttpStatusError) {
                retryable = h.code == 408 || h.code == 425 || h.code == 429 || h.code >= 500
                message = "HTTP ${h.code}"
            } catch (e: Exception) {
                if (stopReason.isNotEmpty()) return stopped(stopReason)
                retryable = true
                message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            }
            attempt++
            if (!retryable || attempt > cfg.retries) return EngineResult("failed", message)
            cb.onNote("Retry $attempt/${cfg.retries}…")
            try { sleepStop(minOf(1L shl attempt, 20L) * 1000) } catch (s: StopDownload) { return stopped(s.reason) }
        }
    }

    private fun stopped(reason: String) =
        if (reason == "pause") EngineResult("paused") else EngineResult("cancelled")

    private class HttpStatusError(val code: Int) : IOException("HTTP $code")

    private fun download(allowRestart: Boolean = true): String {
        val existing = if (part.isFile) part.length() else 0L
        val rb = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) PyDownloadManager/1.0")
            .header("Accept", "*/*")
            .header("Accept-Encoding", "identity")
        cfg.headers.forEach { (k, v) -> rb.header(k, v) }
        if (existing > 0) rb.header("Range", "bytes=$existing-")
        val c = client().newCall(rb.build())
        call = c
        try {
            c.execute().use { resp ->
                if (resp.code == 416 && existing > 0) {
                    val total = Regex("/(\\d+)\\s*$").find(resp.header("Content-Range") ?: "")?.groupValues?.get(1)?.toLongOrNull()
                    if (total == existing) return finalizeFile()
                    part.delete()
                    if (allowRestart) return download(false)
                }
                if (!resp.isSuccessful) throw HttpStatusError(resp.code)
                return transfer(resp, existing)
            }
        } finally {
            call = null
        }
    }

    private fun transfer(resp: okhttp3.Response, existing: Long): String {
        val length = resp.header("Content-Length")?.toLongOrNull() ?: 0L
        var resume = false
        var total = length
        if (existing > 0 && resp.code == 206) {
            val m = Regex("\\s*bytes\\s+(\\d+)-(\\d+)?/(\\d+|\\*)").find(resp.header("Content-Range") ?: "")
            if (m == null || m.groupValues[1].toLong() != existing) {
                part.delete()
                throw IOException("Unexpected byte range - restarting")
            }
            resume = true
            total = m.groupValues[3].toLongOrNull() ?: if (length > 0) existing + length else 0L
        }
        if (!resume && part.exists()) part.delete()   // server ignored Range: start over

        if (!resume && autoName) {
            var better = filenameFromDisposition(resp.header("Content-Disposition"))
            if (better.isEmpty()) {
                val finalName = filenameFromUrl(resp.request.url.toString())
                if (finalName.contains('.') && !filename.contains('.')) better = finalName
            }
            if (better.isNotEmpty()) filename = better
        }
        cb.onStarted(filename, total)
        cb.onNote("")

        var done = if (resume) existing else 0L
        val limit = cfg.speedLimitBytes
        val chunk = if (limit > 0) minOf(65536L, maxOf(1024L, limit / 4)).toInt() else 65536
        val buf = ByteArray(chunk)
        val body = resp.body ?: throw IOException("Empty response")
        val tStart = System.nanoTime()
        var tWin = tStart
        var winBytes = 0L
        var sessionBytes = 0L
        var speed = 0.0
        cb.onProgress(done, total, 0)
        RandomAccessFile(part, "rw").use { raf ->
            if (resume) raf.seek(existing) else raf.setLength(0)
            body.byteStream().use { input ->
                while (true) {
                    checkStop()
                    val n = try { input.read(buf) } catch (e: IOException) { checkStop(); throw e }
                    if (n < 0) break
                    try { raf.write(buf, 0, n) } catch (e: IOException) { throw FatalDownloadError("Disk error: ${e.message}") }
                    done += n; sessionBytes += n; winBytes += n
                    val now = System.nanoTime()
                    if (now - tWin >= 500_000_000L) {
                        val cur = winBytes / ((now - tWin) / 1e9)
                        speed = if (speed == 0.0) cur else 0.6 * speed + 0.4 * cur
                        cb.onProgress(done, total, speed.toLong())
                        tWin = now; winBytes = 0
                    }
                    if (limit > 0) {
                        val ahead = sessionBytes.toDouble() / limit - (System.nanoTime() - tStart) / 1e9
                        if (ahead > 0) sleepStop((ahead * 1000).toLong())
                    }
                }
            }
        }
        checkStop()
        if (total > 0 && done != total) throw IOException("Connection closed early (${fmtSize(done)} of ${fmtSize(total)})")
        cb.onProgress(done, if (total > 0) total else done, 0)
        return finalizeFile()
    }

    private fun finalizeFile(): String {
        val name = filename
        val target = File(workDir, name)
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) throw FatalDownloadError("Could not save the file")
        return name
    }
}
