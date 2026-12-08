package com.pydm.app

import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Music catalogue search: Deezer + iTunes (+ YouTube through yt-dlp for songs the catalogues miss). */
data class ArtistGroup(
    val name: String,
    val sources: List<String>,
    val deezerId: String = "",
    val itunesId: String = "",
    val fans: Long = 0,
    val albums: Int = 0,
    val youtubeOnly: Boolean = false,
    val relevance: Double = 0.0
)

data class Song(
    val title: String,
    val artist: String,
    val album: String,
    val year: String,
    val duration: Int,
    val popularity: Int,
    val sources: List<String>,
    val url: String,
    val variant: Boolean,
    val extra: Map<String, String> = emptyMap()
)

private class RawSong(
    val source: String, val title: String, val album: String, val year: String,
    val duration: Int, val metric: Double, val url: String,
    val extra: Map<String, String> = emptyMap()
)

class MusicApi(private val proxyCfg: ProxyCfg = ProxyCfg()) {
    private val proxy: String = ProxyUtil.ytUrl(proxyCfg)    // for yt-dlp

    private val client: OkHttpClient by lazy {
        ProxyUtil.applyTo(OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS), proxyCfg).build()
    }

    private fun getJson(url: String): JSONObject {
        val req = Request.Builder().url(url).header("User-Agent", "PyDownloadManager/1.0").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            return JSONObject(r.body?.string() ?: "{}")
        }
    }

    private fun q(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---- artists ----
    fun searchArtists(query: String, log: (String) -> Unit): List<ArtistGroup> {
        val raw = ArrayList<ArtistGroup>()
        try {
            val arr = getJson("https://api.deezer.com/search/artist?q=${q(query)}&limit=8").optJSONArray("data") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                raw.add(ArtistGroup(a.optString("name"), listOf("Deezer"), deezerId = a.optString("id"),
                    fans = a.optLong("nb_fan"), albums = a.optInt("nb_album")))
            }
            log("Deezer: ${arr.length()} artists")
        } catch (e: Exception) { log("Deezer unavailable: ${e.message}") }
        try {
            val arr = getJson("https://itunes.apple.com/search?term=${q(query)}&entity=musicArtist&limit=8&country=US").optJSONArray("results") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                raw.add(ArtistGroup(a.optString("artistName"), listOf("iTunes"), itunesId = a.optString("artistId")))
            }
            log("iTunes: ${arr.length()} artists")
        } catch (e: Exception) { log("iTunes unavailable: ${e.message}") }

        // merge the same artist found in several sources
        val merged = ArrayList<ArtistGroup>()
        for (c in raw) {
            val key = normText(c.name)
            if (key.isEmpty()) continue
            val i = merged.indexOfFirst { normText(it.name) == key }
            if (i < 0) merged.add(c.copy(relevance = relevance(query, c.name)))
            else {
                val m = merged[i]
                merged[i] = m.copy(
                    sources = (m.sources + c.sources).distinct(),
                    deezerId = m.deezerId.ifEmpty { c.deezerId }, itunesId = m.itunesId.ifEmpty { c.itunesId },
                    fans = maxOf(m.fans, c.fans), albums = maxOf(m.albums, c.albums)
                )
            }
        }
        val sorted = merged.sortedByDescending { it.relevance + minOf(0.4, Math.log10(it.fans + 1.0) / 20) }.take(10).toMutableList()
        // always offered: finds artists no catalogue knows
        sorted.add(ArtistGroup(query, listOf("YouTube"), youtubeOnly = true))
        return sorted
    }

    private fun relevance(query: String, name: String): Double {
        val a = normText(query)
        val b = normText(name)
        if (a == b) return 1.0
        if (a.isNotEmpty() && b.contains(a)) return 0.9
        val ta = a.split(" ").toSet()
        val tb = b.split(" ").toSet()
        return if (ta.isEmpty()) 0.0 else ta.intersect(tb).size.toDouble() / ta.union(tb).size
    }

    // ---- songs ----
    fun fetchSongs(g: ArtistGroup, discography: Boolean, useYoutube: Boolean, log: (String) -> Unit): List<Song> {
        val raw = HashMap<String, MutableList<RawSong>>()
        if (g.deezerId.isNotEmpty()) {
            val list = raw.getOrPut("Deezer") { ArrayList() }
            try {
                val top = getJson("https://api.deezer.com/artist/${g.deezerId}/top?limit=100").optJSONArray("data") ?: JSONArray()
                for (i in 0 until top.length()) deezerSong(top.getJSONObject(i), "")?.let { list.add(it) }
                log("Deezer: ${top.length()} top songs")
                if (discography) {
                    var url: String? = "https://api.deezer.com/artist/${g.deezerId}/albums?limit=100"
                    val albums = ArrayList<JSONObject>()
                    while (url != null && albums.size < 150) {
                        val d = getJson(url)
                        val data = d.optJSONArray("data") ?: JSONArray()
                        for (i in 0 until data.length()) albums.add(data.getJSONObject(i))
                        url = d.optString("next").ifEmpty { null }
                    }
                    albums.sortByDescending { it.optString("release_date") }
                    albums.take(150).forEachIndexed { n, al ->
                        try {
                            val year = al.optString("release_date").take(4)
                            val tr = getJson("https://api.deezer.com/album/${al.optString("id")}/tracks?limit=100").optJSONArray("data") ?: JSONArray()
                            for (i in 0 until tr.length()) {
                                val t = tr.getJSONObject(i)
                                if (t.optJSONObject("artist")?.optString("id") != g.deezerId) continue
                                t.put("album", JSONObject().put("title", al.optString("title"))
                                    .put("id", al.optString("id")).put("cover_xl", al.optString("cover_xl")))
                                deezerSong(t, year)?.let { list.add(it) }
                            }
                        } catch (_: Exception) { }
                        if ((n + 1) % 10 == 0) log("Deezer: ${n + 1} albums read…")
                    }
                }
            } catch (e: Exception) { log("Deezer failed: ${e.message}") }
        }
        if (g.itunesId.isNotEmpty()) {
            val list = raw.getOrPut("iTunes") { ArrayList() }
            try {
                val res = getJson("https://itunes.apple.com/lookup?id=${g.itunesId}&entity=song&limit=200&country=US").optJSONArray("results") ?: JSONArray()
                for (i in 0 until res.length()) {
                    val t = res.getJSONObject(i)
                    if (t.optString("wrapperType") != "track" || t.optString("trackName").isEmpty()) continue
                    list.add(RawSong("iTunes", t.optString("trackName"), t.optString("collectionName"),
                        t.optString("releaseDate").take(4), t.optInt("trackTimeMillis") / 1000, -i.toDouble(), "",
                        nonEmpty("cover" to itunesCover(t.optString("artworkUrl100")), "track_no" to t.optString("trackNumber"),
                            "track_total" to t.optString("trackCount"), "disc_no" to t.optString("discNumber"),
                            "genre" to t.optString("primaryGenreName"), "album_artist" to t.optString("collectionArtistName"))))
                }
                log("iTunes: ${list.size} songs")
            } catch (e: Exception) { log("iTunes failed: ${e.message}") }
        }
        val noCatalogue = raw.values.all { it.isEmpty() }
        if (useYoutube || noCatalogue) {
            try { raw["YouTube"] = youtubeSongs(g.name, log).toMutableList() } catch (e: Exception) { log("YouTube failed: ${e.message}") }
        }
        val songs = mergeSongs(raw, g.name)
        log("Total: ${songs.size} unique songs")
        return songs
    }

    private fun deezerSong(t: JSONObject, year: String): RawSong? {
        val title = t.optString("title")
        if (title.isEmpty()) return null
        val al = t.optJSONObject("album")
        return RawSong("Deezer", title, al?.optString("title") ?: "", year,
            t.optInt("duration"), t.optDouble("rank", 0.0), "",
            nonEmpty("dz_track" to t.optString("id"), "dz_album" to (al?.optString("id") ?: ""),
                "cover" to (al?.optString("cover_xl") ?: ""), "track_no" to t.optString("track_position"),
                "disc_no" to t.optString("disk_number")))
    }

    private fun nonEmpty(vararg pairs: Pair<String, String>) =
        pairs.filter { it.second.isNotBlank() && it.second != "null" }.toMap()

    private fun youtubeSongs(name: String, log: (String) -> Unit): List<RawSong> {
        val out = ArrayList<RawSong>()
        val seen = HashSet<String>()
        for ((qtext, n) in listOf(name to 50, "$name official audio" to 30)) {
            log("YouTube: searching '$qtext'…")
            val r = YoutubeDLRequest("ytsearch$n:$qtext")
            r.addOption("--flat-playlist"); r.addOption("-J"); r.addOption("--no-warnings")
            if (proxy.isNotBlank()) r.addOption("--proxy", proxy.trim())
            val text = YoutubeDL.getInstance().execute(r).out
            val arr = JSONObject(text.substring(text.indexOf('{'))).optJSONArray("entries") ?: continue
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val id = e.optString("id")
                val title = e.optString("title")
                val dur = e.optInt("duration")
                if (id.length != 11 || title.isEmpty() || !seen.add(id)) continue
                if (dur != 0 && dur !in 60..720) continue
                if (Regex("\\b(mix|megamix|nonstop|full album|compilation|playlist|best of|greatest hits|karaoke)\\b|گلچین|میکس", RegexOption.IGNORE_CASE).containsMatchIn(title)) continue
                val channel = e.optString("channel").ifEmpty { e.optString("uploader") }
                if (!normText("$title $channel").contains(normText(name))) continue
                out.add(RawSong("YouTube", cleanTitle(title, name), "", "", dur, e.optDouble("view_count", 0.0),
                    "https://www.youtube.com/watch?v=$id", nonEmpty("yt_duration" to if (dur > 0) dur.toString() else "")))
            }
        }
        log("YouTube: ${out.size} songs")
        return out
    }

    private fun cleanTitle(title: String, artist: String): String {
        var t = title.replace(Regex("[\\(\\[\\{][^\\)\\]\\}]*?(official|video|audio|lyric|lyrics|hd|4k|mv|clip|music|visualizer|ویدیو|ویدئو|کلیپ|متن|آهنگ|موزیک|رسمی|جدید)[^\\)\\]\\}]*?[\\)\\]\\}]", RegexOption.IGNORE_CASE), " ")
        val parts = t.split(Regex("\\s[-–—|:·•]\\s")).map { it.trim(' ', '-', '"', '\'', '«', '»') }.filter { it.isNotEmpty() }
        val rest = parts.filter { !normText(it).contains(normText(artist)) }
        t = (if (rest.isNotEmpty()) rest else parts).maxByOrNull { it.length } ?: title
        return t.trim().ifEmpty { title }
    }

    /** One list of unique songs, most popular first. */
    private fun mergeSongs(raw: Map<String, List<RawSong>>, artist: String): List<Song> {
        class Acc(var title: String, var album: String, var year: String, var duration: Int, var url: String) {
            val pcts = HashMap<String, Double>()
            val sources = ArrayList<String>()
            val extra = HashMap<String, String>()
        }
        val index = LinkedHashMap<String, Acc>()
        for (source in listOf("Deezer", "iTunes", "YouTube")) {
            val tracks = raw[source] ?: continue
            if (tracks.isEmpty()) continue
            val ordered = tracks.sortedByDescending { it.metric }
            val n = maxOf(ordered.size, 20)
            val best = LinkedHashMap<String, Pair<RawSong, Double>>()
            ordered.forEachIndexed { pos, t ->
                val key = titleKey(t.title) + "|" + isDistinctVersion(t.title)
                if (key.startsWith("|")) return@forEachIndexed
                val prev = best[key]
                // a song is as popular as its best ranked version
                best[key] = if (prev == null) t to (1.0 - pos.toDouble() / n) else prev
            }
            for ((key, pair) in best) {
                val (t, pct) = pair
                val acc = index.getOrPut(key) { Acc(t.title, t.album, t.year, t.duration, t.url) }
                acc.pcts[source] = maxOf(pct, acc.pcts[source] ?: 0.0)
                if (source !in acc.sources) acc.sources.add(source)
                if (acc.album.isEmpty()) acc.album = t.album
                // cover, track number … must belong to the album that is written, never to another one
                val sameAlbum = t.album.isNotEmpty() && normText(t.album) == normText(acc.album)
                if (sameAlbum) t.extra.forEach { (k, v) -> if (k != "yt_duration") acc.extra.putIfAbsent(k, v) }
                if (acc.url.isEmpty() || acc.url == t.url) t.extra["yt_duration"]?.let { acc.extra["yt_duration"] = it }
                if (acc.duration == 0) acc.duration = t.duration
                if (t.year.isNotEmpty() && (acc.year.isEmpty() || t.year < acc.year)) acc.year = t.year
                if (acc.url.isEmpty()) acc.url = t.url
            }
        }
        return index.values.map { a ->
            val score = (a.pcts.values.maxOrNull() ?: 0.0) + 0.15 * (a.sources.size - 1)
            Song(a.title, artist, a.album, a.year, a.duration,
                maxOf(1, minOf(100, Math.round(100 * score / 1.3).toInt())), a.sources.toList(), a.url, isDistinctVersion(a.title), a.extra.toMap())
        }.sortedWith(compareBy({ -it.popularity }, { it.title }))
    }
}
