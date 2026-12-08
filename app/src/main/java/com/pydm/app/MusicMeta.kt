package com.pydm.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Keys of Item.opts that describe the song (copied from the song list to the queue and the history). */
val SONG_EXTRA_KEYS = listOf(
    "album_artist", "track_no", "track_total", "disc_no", "genre", "cover", "dz_track", "dz_album", "yt_duration"
)

/** Collects the details and the cover picture of one song right before it is tagged. */
class MusicMeta(proxyCfg: ProxyCfg) {
    private val client: OkHttpClient =
        ProxyUtil.applyTo(OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS), proxyCfg).build()

    private fun bytes(url: String): ByteArray? = try {
        client.newCall(Request.Builder().url(url).header("User-Agent", "PyDownloadManager/1.0").build()).execute().use {
            if (it.isSuccessful) it.body?.bytes() else null
        }
    } catch (e: Exception) { Manager.log("Could not load ${url.substringBefore('?')}: ${e.message}"); null }

    private fun json(url: String): JSONObject? =
        bytes(url)?.let { runCatching { JSONObject(String(it, Charsets.UTF_8)) }.getOrNull() }

    private fun q(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun same(wantedTitle: String, wantedArtist: String, duration: Int, title: String, artist: String, seconds: Int) =
        titleKey(title) == titleKey(wantedTitle) && isDistinctVersion(title) == isDistinctVersion(wantedTitle) &&
            normText(artist).replace(" ", "") == normText(wantedArtist).replace(" ", "") &&
            MusicMatch.durationOk(duration, seconds)

    /** Returns the song details: what the list said, completed from Deezer / iTunes. */
    fun resolve(opts: Map<String, String>): Map<String, String> {
        val out = HashMap(opts)
        fun fill(key: String, value: String?) {
            if (!value.isNullOrBlank() && value != "0" && out[key].isNullOrBlank()) out[key] = value
        }
        val title = opts["title"].orEmpty()
        val artist = opts["artist"].orEmpty()
        val duration = opts["duration"]?.toIntOrNull() ?: 0

        // a song known only from YouTube: look it up in the catalogues, and take their spelling
        if (out["dz_track"].isNullOrBlank() && out["cover"].isNullOrBlank()) {
            val found = json("https://api.deezer.com/search?q=${q("$artist $title")}&limit=10")?.optJSONArray("data") ?: JSONArray()
            for (i in 0 until found.length()) {
                val t = found.optJSONObject(i) ?: continue
                val a = t.optJSONObject("artist")?.optString("name").orEmpty()
                if (!same(title, artist, duration, t.optString("title"), a, t.optInt("duration"))) continue
                out["dz_track"] = t.optString("id")
                out["title"] = t.optString("title")
                out["artist"] = a
                break
            }
        }
        out["dz_track"]?.takeIf { it.isNotBlank() }?.let { id ->
            json("https://api.deezer.com/track/$id")?.let { t ->
                val al = t.optJSONObject("album")
                fill("album", al?.optString("title"))
                fill("dz_album", al?.optString("id"))
                fill("cover", al?.optString("cover_xl"))
                fill("track_no", t.optString("track_position"))
                fill("disc_no", t.optString("disk_number"))
                fill("year", t.optString("release_date").take(4))
            }
        }
        out["dz_album"]?.takeIf { it.isNotBlank() }?.let { id ->
            json("https://api.deezer.com/album/$id")?.let { al ->
                fill("cover", al.optString("cover_xl"))
                fill("album_artist", al.optJSONObject("artist")?.optString("name"))
                fill("track_total", al.optString("nb_tracks"))
                fill("genre", al.optJSONObject("genres")?.optJSONArray("data")?.optJSONObject(0)?.optString("name"))
                // the year of THIS album, not of another release of the song
                al.optString("release_date").take(4).takeIf { it.length == 4 }?.let { out["year"] = it }
            }
        }
        if (out["cover"].isNullOrBlank()) {
            val found = json("https://itunes.apple.com/search?term=${q("$artist $title")}&entity=song&limit=10&country=US")
                ?.optJSONArray("results") ?: JSONArray()
            for (i in 0 until found.length()) {
                val t = found.optJSONObject(i) ?: continue
                if (!same(title, artist, duration, t.optString("trackName"), t.optString("artistName"), t.optInt("trackTimeMillis") / 1000)) continue
                fill("album", t.optString("collectionName"))
                // album details only if they belong to the album we are going to write
                if (normText(t.optString("collectionName")) == normText(out["album"].orEmpty())) {
                    fill("cover", itunesCover(t.optString("artworkUrl100")))
                    fill("track_no", t.optString("trackNumber"))
                    fill("track_total", t.optString("trackCount"))
                    fill("year", t.optString("releaseDate").take(4))
                }
                fill("genre", t.optString("primaryGenreName"))
                break
            }
        }
        return out
    }

    /** Square JPEG: the album cover, otherwise the picture of the YouTube video. */
    fun cover(coverUrl: String, youtubeUrl: String): ByteArray? {
        if (coverUrl.startsWith("http")) bytes(coverUrl)?.let { raw -> square(raw, false)?.let { return it } }
        val id = youtubeVideoId(youtubeUrl)
        if (id.isEmpty()) return null
        for (name in listOf("maxresdefault", "sddefault", "hqdefault")) {
            val raw = bytes("https://i.ytimg.com/vi/$id/$name.jpg") ?: continue
            square(raw, true)?.let { return it }
        }
        return null
    }

    private fun square(raw: ByteArray, videoThumb: Boolean): ByteArray? = try {
        BitmapFactory.decodeByteArray(raw, 0, raw.size)?.let { b ->
            // 4:3 video thumbnails carry black bars above and below the 16:9 picture
            val usableHeight = if (videoThumb && b.width * 3 == b.height * 4) b.width * 9 / 16 else b.height
            val side = minOf(b.width, usableHeight)
            var c = Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
            if (side > 1000) c = Bitmap.createScaledBitmap(c, 1000, 1000, true)
            ByteArrayOutputStream().also { c.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        }
    } catch (e: Throwable) { null }
}

fun itunesCover(url100: String) = if (url100.isBlank()) "" else url100.replace("100x100bb", "1000x1000bb")
