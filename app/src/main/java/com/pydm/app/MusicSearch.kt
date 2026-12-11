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
    val extra: Map<String, String> = emptyMap(),
    val hitScore: Int = 0            // 0-100, only set by the Hits page
)

/** Options of the Hits page. [threshold]: share of the artist's biggest song a hit must reach (0.4 / 0.2 / 0.1). */
data class HitOptions(val perArtist: Int, val threshold: Double, val useYoutube: Boolean)

/** The famous songs of one artist; [artist] is the catalogue entry the typed [query] was matched to. */
data class HitResult(val query: String, val artist: ArtistGroup, val hits: List<Song>, val total: Int)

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

    // ---- hits: only the famous songs that really belong to the artist ----
    /** Picks the catalogue artist for a typed name (any spelling); a YouTube-only entry when none fits. */
    private fun resolveHitArtist(name: String, variants: List<String>, log: (String) -> Unit): ArtistGroup {
        val gid = IranianArtists.groupOf(name)
        val found = ArrayList<ArtistGroup>()
        for (v in variants.take(3)) {
            try { found.addAll(searchArtists(v, log).filter { !it.youtubeOnly }) } catch (e: Exception) { log("Search failed: ${e.message}") }
        }
        fun rel(g: ArtistGroup): Double {
            if (gid != null && IranianArtists.groupOf(g.name) == gid) return 1.0
            return variants.maxOfOrNull { relevance(it, g.name) } ?: 0.0
        }
        val best = found.map { it.copy(relevance = rel(it)) }
            .filter { it.relevance >= 0.6 }
            .maxByOrNull { it.relevance + minOf(0.4, Math.log10(it.fans + 1.0) / 20) }
        if (best == null) return ArtistGroup(name, listOf("YouTube"), youtubeOnly = true)
        // the same artist may be known by Deezer and by iTunes under different spellings: join the ids
        val sameDeezer = found.firstOrNull { it.deezerId.isNotEmpty() && rel(it) >= 0.85 }
        val sameItunes = found.firstOrNull { it.itunesId.isNotEmpty() && rel(it) >= 0.85 }
        return best.copy(
            deezerId = best.deezerId.ifEmpty { sameDeezer?.deezerId ?: "" },
            itunesId = best.itunesId.ifEmpty { sameItunes?.itunesId ?: "" }
        )
    }

    /** The hits of one artist typed by the user (any spelling). Never throws for a single failing source. */
    fun hitsFor(typed: String, opt: HitOptions, log: (String) -> Unit): HitResult {
        val variants = IranianArtists.variants(typed)
        val say = { m: String -> log("[$typed] $m") }
        val g = resolveHitArtist(typed, variants, say)
        say("-> ${g.name}" + if (g.youtubeOnly) "  (YouTube only)" else "")
        val allNames = (variants + g.name).distinct()
        val raw = HashMap<String, MutableList<RawSong>>()
        if (g.deezerId.isNotEmpty()) {
            val list = raw.getOrPut("Deezer") { ArrayList() }
            try {
                val top = getJson("https://api.deezer.com/artist/${g.deezerId}/top?limit=100").optJSONArray("data") ?: JSONArray()
                for (i in 0 until top.length()) {
                    val t = top.getJSONObject(i)
                    if (t.optJSONObject("artist")?.optString("id") != g.deezerId) continue   // songs of other singers
                    deezerSong(t, "")?.let { list.add(it) }
                }
                val artistQuery = "artist:\"" + g.name.replace('"', ' ') + "\""
                val found = getJson("https://api.deezer.com/search?q=${q(artistQuery)}&limit=100&order=RANKING")
                    .optJSONArray("data") ?: JSONArray()
                for (i in 0 until found.length()) {
                    val t = found.getJSONObject(i)
                    if (t.optJSONObject("artist")?.optString("id") != g.deezerId) continue
                    deezerSong(t, "")?.let { list.add(it) }
                }
                say("Deezer: ${list.size} popular tracks")
            } catch (e: Exception) { say("Deezer failed: ${e.message}") }
        }
        if (g.itunesId.isNotEmpty()) {
            val list = raw.getOrPut("iTunes") { ArrayList() }
            try {
                val res = getJson("https://itunes.apple.com/lookup?id=${g.itunesId}&entity=song&limit=200&country=US").optJSONArray("results") ?: JSONArray()
                for (i in 0 until res.length()) {
                    val t = res.getJSONObject(i)
                    if (t.optString("wrapperType") != "track" || t.optString("trackName").isEmpty()) continue
                    list.add(RawSong("iTunes", t.optString("trackName"), t.optString("collectionName"),
                        t.optString("releaseDate").take(4), t.optInt("trackTimeMillis") / 1000, 0.0, "",
                        nonEmpty("cover" to itunesCover(t.optString("artworkUrl100")), "track_no" to t.optString("trackNumber"),
                            "track_total" to t.optString("trackCount"), "disc_no" to t.optString("discNumber"),
                            "genre" to t.optString("primaryGenreName"), "album_artist" to t.optString("collectionArtistName"))))
                }
            } catch (e: Exception) { say("iTunes failed: ${e.message}") }
        }
        if (opt.useYoutube || raw["Deezer"].isNullOrEmpty()) {
            try { raw["YouTube"] = youtubeHitSongs(allNames, say).toMutableList() } catch (e: Exception) { say("YouTube failed: ${e.message}") }
        }
        return pickHits(typed, g, raw, opt, say)
    }

    /** YouTube search where a video counts ONLY when its title or channel names the artist. */
    private fun youtubeHitSongs(names: List<String>, log: (String) -> Unit): List<RawSong> {
        val keys = names.map { normText(it) }.filter { it.isNotEmpty() }
        val searchNames = ArrayList<String>()
        names.firstOrNull()?.let { searchNames.add(it) }
        names.firstOrNull { hasPersian(it) != hasPersian(names[0]) }?.let { searchNames.add(it) }
        val queries = ArrayList<Pair<String, Int>>()
        for (n in searchNames) {
            queries.add(n to 50); queries.add("$n official audio" to 30)
            if (hasPersian(n)) queries.add("$n آهنگ" to 30)
        }
        val compilation = Regex("\\b(mix|megamix|nonstop|non stop|full album|compilation|playlist|best of|top \\d+|greatest hits|collection|reaction|tutorial|karaoke|instrumental)\\b|گلچین|میکس|مجموعه|بهترین ها", RegexOption.IGNORE_CASE)
        val out = ArrayList<RawSong>()
        val seen = HashSet<String>()
        for ((qtext, n) in queries) {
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
                if (compilation.containsMatchIn(title)) continue
                val channel = e.optString("channel").ifEmpty { e.optString("uploader") }
                val hay = " " + normText("$title $channel") + " "
                if (keys.none { hay.contains(" $it ") }) continue      // not named: not this artist's video
                val shown = names.firstOrNull { normText(it) in keys } ?: names[0]
                out.add(RawSong("YouTube", cleanTitle(title, shown), "", "", dur, e.optDouble("view_count", 0.0),
                    "https://www.youtube.com/watch?v=$id", nonEmpty("yt_duration" to if (dur > 0) dur.toString() else "")))
            }
        }
        log("YouTube: ${out.size} songs")
        return out
    }

    /**
     * Hit = a song listened to a lot COMPARED WITH THE ARTIST'S OWN BEST SONG, by real numbers
     * (Deezer rank, YouTube views). Score 0-100 = the mean of the song's shares of the best song in each
     * source it has, +5 for every extra source that knows it.
     */
    private fun pickHits(typed: String, g: ArtistGroup, raw: Map<String, List<RawSong>>, opt: HitOptions, log: (String) -> Unit): HitResult {
        class Acc(var title: String, var album: String, var year: String, var duration: Int, var url: String, val persian: Boolean) {
            val metrics = HashMap<String, Double>()
            val sources = LinkedHashSet<String>()
            val extra = HashMap<String, String>()
            var variant = false
        }
        val accs = ArrayList<Acc>()
        val index = HashMap<String, Acc>()
        for (source in listOf("Deezer", "iTunes", "YouTube")) {
            for (t in (raw[source] ?: continue).sortedByDescending { it.metric }) {
                val key = titleKey(t.title) + "|" + isDistinctVersion(t.title)
                if (key.startsWith("|")) continue
                // the same recording written in the other script (Persian / Latin) with the same length
                val found: Acc? = index[key] ?: accs.firstOrNull { o ->
                    o.persian != hasPersian(t.title) && o.duration > 0 && t.duration > 0 &&
                        Math.abs(o.duration - t.duration) <= 4 && o.variant == isDistinctVersion(t.title)
                }
                val a: Acc = found ?: Acc(t.title, t.album, t.year, t.duration, t.url, hasPersian(t.title)).also {
                    it.variant = isDistinctVersion(t.title)
                    accs.add(it)
                }
                index[key] = a
                if (t.metric > 0) a.metrics[source] = maxOf(t.metric, a.metrics[source] ?: 0.0)
                a.sources.add(source)
                if (a.album.isEmpty()) a.album = t.album
                val sameAlbum = t.album.isNotEmpty() && normText(t.album) == normText(a.album)
                if (sameAlbum) t.extra.forEach { (k, v) -> if (k != "yt_duration") a.extra.putIfAbsent(k, v) }
                if (a.url.isEmpty() || a.url == t.url) t.extra["yt_duration"]?.let { a.extra["yt_duration"] = it }
                if (a.duration == 0) a.duration = t.duration
                if (t.year.isNotEmpty() && (a.year.isEmpty() || t.year < a.year)) a.year = t.year
                if (a.url.isEmpty()) a.url = t.url
            }
        }
        val pool = accs.filter { !it.variant }.ifEmpty { accs }
        val best = HashMap<String, Double>()
        for (src in listOf("Deezer", "YouTube")) best[src] = pool.maxOfOrNull { it.metrics[src] ?: 0.0 } ?: 0.0
        val scored = pool.map { a ->
            val ratios = listOf("Deezer", "YouTube").filter { (best[it] ?: 0.0) > 0 && (a.metrics[it] ?: 0.0) > 0 }
                .map { a.metrics[it]!! / best[it]!! }
            val score = minOf(1.0, (if (ratios.isEmpty()) 0.0 else ratios.average()) + 0.05 * (a.sources.size - 1))
            a to Math.round(score * 100).toInt()
        }.sortedWith(compareBy({ -it.second }, { it.first.title }))
        var chosen = scored.filter { it.second >= opt.threshold * 100 }.take(opt.perArtist)
        val floor = minOf(3, opt.perArtist)
        if (chosen.size < floor) chosen = scored.filter { it.second > 0 }.take(floor)
        val hits = chosen.map { (a, score) ->
            Song(a.title, g.name, a.album, a.year, a.duration, score, a.sources.toList(), a.url, a.variant, a.extra.toMap(), hitScore = score)
        }
        log("${hits.size} hit(s) out of ${pool.size} song(s)")
        return HitResult(typed, g, hits, pool.size)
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
