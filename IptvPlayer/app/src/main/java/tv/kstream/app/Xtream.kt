package tv.kstream.app

import android.net.Uri
import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import tv.kstream.app.kululu.Edition

const val USER_AGENT = Edition.USER_AGENT // Kululu edition

// Category ids for the rows the app adds on top of the panel's own categories
const val ALL = "*"
const val SEARCH = "?"
const val FAVORITES = "+"
const val RECENT = "<"
const val CONTINUE = "~"

private val ADULT = Regex("adult|erotik|erotic|porn|xxx|18\\s*\\+|\\+\\s*18", RegexOption.IGNORE_CASE)

/** Categories the parental lock covers, recognised by name: Adults, Erotik, 18+, +18, porn/porno, xxx. */
fun isAdultCategory(name: String): Boolean = ADULT.containsMatchIn(name)

private val MARKS = Regex("\\p{Mn}+")

/** Lower case without accents, so typing "teskilat" finds "Teşkilat". */
fun fold(s: String): String =
    MARKS.replace(java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD), "").lowercase(java.util.Locale.ROOT).replace('ı', 'i')

data class Account(val host: String, val user: String, val pass: String)
data class AccountInfo(val auth: Boolean, val status: String = "", val expiry: Long = 0, val maxConnections: String = "", val activeConnections: String = "")
data class Category(val id: String, val name: String)

private val TMDB_SIZE = Regex("""(://image\.tmdb\.org/t/p/)[^/]+/""")

/**
 * A TMDB image address at the width a view needs; other hosts come back unchanged. Panels store posters as w400 or even
 * "original" (about 2000x3000, a megabyte or more), which a TV stick then downloads and decodes for a cell 200 pixels wide.
 * Widths TMDB serves: 92, 154, 185, 342, 500, 780, 1280.
 */
fun sized(url: String, width: Int): String = TMDB_SIZE.replace(url, "$1w$width/")

/** [cats] in the viewer's [order] without the [hidden] ones. Categories the viewer never placed follow in the panel's order. */
fun arrangeCategories(cats: List<Category>, order: List<String>, hidden: Set<String> = emptySet()): List<Category> {
    val place = order.withIndex().associate { (i, id) -> id to i }
    return cats.filter { it.id !in hidden }.sortedBy { place[it.id] ?: Int.MAX_VALUE }
}

/** A live channel, radio station, movie or series, depending on the list it came from. */
data class Stream(
    val id: Int, val name: String, val icon: String = "", val categoryId: String = "",
    val added: Long = 0, val ext: String = "", val rating: String = "", val radio: Boolean = false,
    /** Days of catch-up the server keeps for this channel; 0 when it records none. */
    val archive: Int = 0,
)

/** [raw] is the start as the server writes it ("2026-12-01 20:00:00", in the server's own time zone); catch-up needs it back. */
data class Epg(val title: String, val desc: String, val start: Long, val end: Long, val raw: String = "")

/** The start time in the form a timeshift address takes: "2026-12-01 20:00:00" becomes "2026-12-01:20-00". */
fun archiveStart(raw: String): String = if (raw.length < 16) "" else raw.substring(0, 10) + ":" + raw.substring(11, 16).replace(':', '-')
data class Info(
    val plot: String = "", val cast: String = "", val director: String = "", val genre: String = "",
    val release: String = "", val rating: String = "", val duration: String = "",
    val backdrop: String = "", val cover: String = "", val ext: String = "",
    val trailer: String = "", // Kululu edition: youtube_trailer as the portal sends it, for kululu/Trailer.kt
)

data class Episode(val id: Int, val season: Int, val num: Int, val title: String, val ext: String, val plot: String, val image: String, val duration: String)
data class SeriesInfo(val info: Info = Info(), val seasons: List<Int> = emptyList(), val episodes: Map<Int, List<Episode>> = emptyMap())

/** [reason] is the server's own error code when its answer carried one (serverCode in Errors.kt). */
class HttpError(val code: Int, val reason: String? = null) : IOException("HTTP $code" + reason?.let { " $it" }.orEmpty())

/** Debug builds only (adb logcat -s Kstream). URLs are cut out of the message because they carry the password. */
fun logFailure(what: String, e: Throwable?) {
    tv.kstream.app.kululu.AppLog.failure(what, e) // Kululu edition: failures also go into the log the support reports attach
    if (BuildConfig.DEBUG && e != null) {
        android.util.Log.w("Kstream", "$what: ${e.javaClass.simpleName}: ${e.message?.replace(Regex("https?://\\S+"), "<url>")}")
    }
}

/** Accepts "host:port", full URLs and pasted playlist links; returns scheme://host[:port]. */
fun normalizeHost(input: String): String {
    var h = input.trim()
    if (h.isEmpty()) return ""
    if (!h.startsWith("http://", true) && !h.startsWith("https://", true)) h = "http://$h"
    val slash = h.indexOf('/', h.indexOf("://") + 3)
    return if (slash >= 0) h.substring(0, slash) else h
}

// Xtream panels are loose with JSON types (numbers as strings, [] for empty objects), so every read is tolerant.
private fun JsonReader.str(): String = when (peek()) {
    JsonToken.NULL -> { nextNull(); "" }
    JsonToken.STRING, JsonToken.NUMBER -> nextString()
    JsonToken.BOOLEAN -> nextBoolean().toString()
    else -> { skipValue(); "" }
}

private inline fun JsonReader.obj(field: (String) -> Unit) {
    if (peek() != JsonToken.BEGIN_OBJECT) { skipValue(); return }
    beginObject(); while (hasNext()) field(nextName()); endObject()
}

private inline fun JsonReader.arr(item: () -> Unit) {
    if (peek() != JsonToken.BEGIN_ARRAY) { skipValue(); return }
    beginArray(); while (hasNext()) item(); endArray()
}

private fun b64(s: String): String = try {
    String(Base64.decode(s, Base64.DEFAULT), Charsets.UTF_8).trim()
} catch (e: IllegalArgumentException) { s }

object Xtream {
    @Volatile var account: Account? = null
    private val epgCache = ConcurrentHashMap<Int, Pair<Long, List<Epg>>>()

    private fun acc() = account ?: throw IOException("Not signed in")
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun api(a: Account, action: String? = null, extra: String = "") =
        "${a.host}/player_api.php?username=${enc(a.user)}&password=${enc(a.pass)}" + (action?.let { "&action=$it" } ?: "") + extra

    /** Folder for the downloaded lists. Null in unit tests, which then always take the network path. */
    var cacheDir: File? = null

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 60_000
        setRequestProperty("User-Agent", USER_AGENT)
    }

    /** The refused answer as an error; at most 2 KB of its body are read for the server's code. */
    private fun failed(c: HttpURLConnection): HttpError {
        val head = runCatching {
            c.errorStream?.use { input ->
                val buffer = ByteArray(2048)
                var n = 0
                while (n < buffer.size) { val r = input.read(buffer, n, buffer.size - n); if (r < 0) break; n += r }
                String(buffer, 0, n, Charsets.UTF_8)
            }
        }.getOrNull()
        return HttpError(c.responseCode, serverCode(head))
    }

    private fun <T> read(input: java.io.InputStream, parse: (JsonReader) -> T): T =
        JsonReader(InputStreamReader(input, Charsets.UTF_8)).use { it.isLenient = true; parse(it) }

    /**
     * A category or stream list, kept as the raw response on disk so the next start does not wait for the network.
     * With [refresh] it is downloaded again; if that fails and an older copy exists, the older copy is served.
     */
    private fun <T> list(name: String, url: String, refresh: Boolean, parse: (JsonReader) -> T): T {
        val file = File(cacheDir ?: return get(url, parse), name)
        if (refresh || !file.exists()) {
            try {
                val c = open(url)
                try {
                    if (c.responseCode !in 200..299) throw failed(c)
                    val tmp = File(file.path + ".tmp")
                    c.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    if (!tmp.renameTo(file)) { tmp.copyTo(file, overwrite = true); tmp.delete() }
                } finally {
                    c.disconnect()
                }
            } catch (e: IOException) {
                if (!file.exists()) throw e
                logFailure("using saved $name", e)
            }
        }
        return try {
            read(file.inputStream(), parse)
        } catch (e: Exception) {
            file.delete() // a half-written or non-JSON answer must not be served again
            throw IOException("Unexpected response", e)
        }
    }

    /** Milliseconds since the list was downloaded; 0 when there is no disk cache. */
    fun listAge(kind: String): Long =
        cacheDir?.let { File(it, "${kind}_streams.json") }?.takeIf { it.exists() }?.let { System.currentTimeMillis() - it.lastModified() } ?: 0

    fun forget(kind: String) { cacheDir?.listFiles()?.filter { it.name.startsWith("${kind}_") }?.forEach { it.delete() } }

    // Streams the response through JsonReader: VOD lists can be tens of MB, too big to hold as one string on a TV stick.
    private fun <T> get(url: String, parse: (JsonReader) -> T): T {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) throw failed(c)
            return read(c.inputStream, parse)
        } catch (e: IllegalStateException) {
            throw IOException("Unexpected response", e)
        } finally {
            c.disconnect()
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    /** Kululu edition: the account's state in the last sign-in answer ("Active", "Expired", "Banned", "Disabled"; "" when unknown). */
    @Volatile var status: String = ""
        private set

    suspend fun login(a: Account): AccountInfo = io { signIn(a).also { status = it.status } }

    private fun signIn(a: Account): AccountInfo =
        try {
            get(api(a)) { r ->
                var auth = false; var status = ""; var exp = 0L; var max = ""; var active = ""
                r.obj { name ->
                    if (name == "user_info") r.obj {
                        when (it) {
                            "auth" -> auth = r.str() == "1"
                            "status" -> status = r.str()
                            "exp_date" -> exp = r.str().toLongOrNull() ?: 0
                            "max_connections" -> max = r.str()
                            "active_cons" -> active = r.str()
                            else -> r.skipValue()
                        }
                    } else r.skipValue()
                }
                AccountInfo(auth, status, exp, max, active)
            }
        } catch (e: EOFException) {
            AccountInfo(false) // panels answer bad credentials with an empty body
        } catch (e: HttpError) {
            // a 403 with a code of ours is a refusal (blocked network, country), not a wrong password: LoginScreen shows it
            if (e.code == 401 || (e.code == 403 && e.reason == null)) AccountInfo(false) else throw e
        }

    /** kind: live | vod | series */
    suspend fun categories(kind: String, refresh: Boolean): List<Category> = io {
        list("${kind}_categories.json", api(acc(), "get_${kind}_categories"), refresh) { r ->
            val out = ArrayList<Category>()
            r.arr {
                var id = ""; var name = ""
                r.obj {
                    when (it) {
                        "category_id" -> id = r.str()
                        "category_name" -> name = r.str().trim()
                        else -> r.skipValue()
                    }
                }
                if (id.isNotEmpty()) out += Category(id, name)
            }
            out
        }
    }

    suspend fun streams(kind: String, refresh: Boolean): List<Stream> = io {
        list("${kind}_streams.json", api(acc(), if (kind == "series") "get_series" else "get_${kind}_streams"), refresh) { r ->
            val out = ArrayList<Stream>()
            r.arr {
                var id = 0; var name = ""; var icon = ""; var cat = ""; var added = 0L; var ext = ""; var rating = ""; var type = ""
                var archived = false; var days = 0
                r.obj {
                    when (it) {
                        "stream_id", "series_id" -> id = r.str().toIntOrNull() ?: 0
                        "name" -> name = r.str().trim()
                        "stream_icon", "cover" -> icon = r.str()
                        "category_id" -> cat = r.str()
                        "added", "last_modified" -> added = r.str().toLongOrNull() ?: 0
                        "container_extension" -> ext = r.str()
                        "rating" -> rating = r.str()
                        "stream_type" -> type = r.str()
                        "tv_archive" -> archived = r.str() == "1"
                        "tv_archive_duration" -> days = r.str().toIntOrNull() ?: 0
                        else -> r.skipValue()
                    }
                }
                if (id != 0) out += Stream(id, name, icon, cat, added, ext, rating, type.startsWith("radio"), if (archived) days.coerceAtLeast(1) else 0)
            }
            out
        }
    }

    fun cachedEpg(id: Int): List<Epg>? =
        epgCache[id]?.takeIf { System.currentTimeMillis() - it.first < 5 * 60_000 }?.second

    private fun listings(r: JsonReader): List<Epg> {
        val out = ArrayList<Epg>()
        r.obj { name ->
            if (name == "epg_listings") r.arr {
                var title = ""; var desc = ""; var start = 0L; var end = 0L; var raw = ""
                r.obj {
                    when (it) {
                        "title" -> title = b64(r.str())
                        "description" -> desc = b64(r.str())
                        "start" -> raw = r.str()
                        "start_timestamp" -> start = (r.str().toLongOrNull() ?: 0) * 1000
                        "stop_timestamp" -> end = (r.str().toLongOrNull() ?: 0) * 1000
                        else -> r.skipValue()
                    }
                }
                if (end > start) out += Epg(title, desc, start, end, raw)
            } else r.skipValue()
        }
        return out.sortedBy { it.start }
    }

    suspend fun shortEpg(id: Int): List<Epg> = io {
        val list = get(api(acc(), "get_short_epg", "&stream_id=$id&limit=6"), ::listings)
        epgCache[id] = System.currentTimeMillis() to list
        list
    }

    /** Programmes of the last [days] days that have started, newest first: what the channel's catch-up archive can play. */
    suspend fun archiveEpg(id: Int, days: Int): List<Epg> = io {
        val now = System.currentTimeMillis()
        get(api(acc(), "get_simple_data_table", "&stream_id=$id"), ::listings)
            .filter { it.start < now && it.start >= now - days * 86_400_000L && it.raw.length >= 16 }
            .sortedByDescending { it.start }
    }

    private fun firstString(r: JsonReader): String {
        if (r.peek() != JsonToken.BEGIN_ARRAY) return r.str()
        var first = ""
        r.arr { val v = r.str(); if (first.isEmpty()) first = v }
        return first
    }

    private fun info(r: JsonReader): Info {
        var plot = ""; var cast = ""; var director = ""; var genre = ""; var release = ""
        var rating = ""; var duration = ""; var backdrop = ""; var cover = ""
        var trailer = "" // Kululu edition
        r.obj {
            when (it) {
                "youtube_trailer" -> trailer = r.str().trim() // Kululu edition
                "plot", "description" -> r.str().let { v -> if (v.isNotBlank()) plot = v.trim() }
                "cast", "actors" -> r.str().let { v -> if (v.isNotBlank()) cast = v.trim() }
                "director" -> director = r.str().trim()
                "genre" -> genre = r.str().trim()
                "releasedate", "releaseDate", "release_date" -> r.str().let { v -> if (v.isNotBlank()) release = v.trim() }
                "rating" -> rating = r.str()
                "duration" -> duration = r.str()
                "movie_image", "cover", "cover_big" -> r.str().let { v -> if (v.isNotBlank()) cover = v }
                "backdrop_path" -> backdrop = firstString(r)
                else -> r.skipValue()
            }
        }
        return Info(plot, cast, director, genre, release, rating, duration, backdrop, cover, trailer = trailer) // Kululu edition: trailer
    }

    suspend fun vodInfo(id: Int): Info = io {
        get(api(acc(), "get_vod_info", "&vod_id=$id")) { r ->
            var info = Info(); var ext = ""
            r.obj { name ->
                when (name) {
                    "info" -> info = info(r)
                    "movie_data" -> r.obj { if (it == "container_extension") ext = r.str() else r.skipValue() }
                    else -> r.skipValue()
                }
            }
            info.copy(ext = ext)
        }
    }

    private fun episode(r: JsonReader, seasonKey: Int): Episode? {
        var id = 0; var season = seasonKey; var num = 0; var title = ""; var ext = ""; var plot = ""; var image = ""; var duration = ""
        r.obj { name ->
            when (name) {
                "id" -> id = r.str().toIntOrNull() ?: 0
                "episode_num" -> num = r.str().toFloatOrNull()?.toInt() ?: 0
                "title" -> title = r.str().trim()
                "container_extension" -> ext = r.str()
                "season" -> r.str().toIntOrNull()?.let { s -> season = s }
                "info" -> r.obj {
                    when (it) {
                        "plot" -> plot = r.str().trim()
                        "movie_image" -> image = r.str()
                        "duration" -> duration = r.str()
                        else -> r.skipValue()
                    }
                }
                else -> r.skipValue()
            }
        }
        return if (id == 0) null else Episode(id, season, num, title, ext, plot, image, duration)
    }

    suspend fun seriesInfo(id: Int): SeriesInfo = io {
        get(api(acc(), "get_series_info", "&series_id=$id")) { r ->
            var info = Info()
            val eps = ArrayList<Episode>()
            r.obj { name ->
                when (name) {
                    "info" -> info = info(r)
                    // {"1":[...],"2":[...]} normally, but some panels send [[...],[...]]
                    "episodes" -> if (r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.obj { season -> r.arr { episode(r, season.toIntOrNull() ?: 0)?.let(eps::add) } }
                    } else {
                        r.arr { if (r.peek() == JsonToken.BEGIN_ARRAY) r.arr { episode(r, 0)?.let(eps::add) } else episode(r, 0)?.let(eps::add) }
                    }
                    else -> r.skipValue()
                }
            }
            val bySeason = eps.groupBy { it.season }.toSortedMap().mapValues { e -> e.value.sortedBy { it.num } }
            SeriesInfo(info, bySeason.keys.toList(), bySeason)
        }
    }

    private fun base(kind: String) = acc().let { "${it.host}/$kind/${Uri.encode(it.user)}/${Uri.encode(it.pass)}" }
    fun liveUrl(id: Int) = "${base("live")}/$id.${Store.liveFormat}"

    /**
     * A past programme from the channel's archive: /timeshift/user/pass/minutes/start/id.m3u8. Always HLS, whatever the
     * live format setting: as .ts the same programme has no length and cannot be wound forward or back.
     */
    fun archiveUrl(id: Int, e: Epg) = "${base("timeshift")}/${(e.end - e.start) / 60_000}/${archiveStart(e.raw)}/$id.m3u8"
    fun vodUrl(id: Int, ext: String) = "${base("movie")}/$id.${ext.ifBlank { "mp4" }}"
    fun episodeUrl(id: Int, ext: String) = "${base("series")}/$id.${ext.ifBlank { "mp4" }}"

    /** Drops the guide cache and every saved list. */
    fun clearCache() {
        epgCache.clear()
        cacheDir?.listFiles()?.forEach { it.delete() }
    }
}

/** The catalogue: in memory for the session, on disk between sessions. */
object Repo {
    class Section(val categories: List<Category>, val items: List<Stream>, val byCat: Map<String, List<Stream>>) {
        /** Ids of the categories the parental lock covers. */
        val adult: Set<String> = categories.filter { isAdultCategory(it.name) }.map { it.id }.toSet()
        val byId: Map<Int, Stream> by lazy { items.associateBy { it.id } }
        private val folded: List<String> by lazy { items.map { fold(it.name) } }
        private val open: List<Stream> by lazy { items.filter { it.categoryId !in adult } }

        /**
         * What one category row shows. While [locked], adult categories are empty and their items are left out of
         * every mixed list (all, search, favourites, recent); otherwise "All" would be a way around the PIN.
         */
        fun list(catId: String, locked: Boolean, query: String = "", favorites: Set<Int> = emptySet(), recent: List<Int> = emptyList()): List<Stream> {
            val hide = locked && adult.isNotEmpty()
            fun ok(s: Stream) = !hide || s.categoryId !in adult
            return when (catId) {
                ALL -> if (hide) open else items
                SEARCH -> fold(query.trim()).let { q -> if (q.isEmpty()) emptyList() else items.filterIndexed { i, s -> q in folded[i] && ok(s) } }
                FAVORITES -> items.filter { it.id in favorites && ok(it) }
                RECENT, CONTINUE -> recent.mapNotNull { byId[it] }.filter(::ok)
                else -> if (hide && catId in adult) emptyList() else byCat[catId].orEmpty()
            }
        }
    }

    private const val MAX_AGE = 6 * 60 * 60_000L
    private val cache = ConcurrentHashMap<String, Section>()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun cached(type: String): Section? = cache[type]
    fun clear() { cache.clear(); Xtream.clearCache() }

    /** type: live | radio | vod | series */
    suspend fun section(type: String): Section {
        cache[type]?.let { return it }
        val kind = if (type == "radio") "live" else type
        load(kind, refresh = false)
        // A saved list opens the screen at once. When it is older than MAX_AGE a fresh one is fetched behind the
        // scenes and shown from the next visit, so rows never shift under the cursor.
        if (Xtream.listAge(kind) > MAX_AGE) {
            background.launch { runCatching { load(kind, refresh = true) }.onFailure { logFailure("refresh $kind", it) } }
        }
        return cache.getValue(type)
    }

    private suspend fun load(kind: String, refresh: Boolean) {
        val started = System.currentTimeMillis()
        val saved = !refresh && Xtream.listAge(kind) > 0
        val cats = Xtream.categories(kind, refresh)
        val all = Xtream.streams(kind, refresh)
        if (all.isEmpty()) Xtream.forget(kind) // an empty or error answer must not stick on disk
        stats(kind, all)
        if (BuildConfig.DEBUG) android.util.Log.d("Kstream", "$kind: ${cats.count { isAdultCategory(it.name) }} adult categories of ${cats.size}, ${cats.map { it.id }.toSet().let { ids -> all.count { it.categoryId !in ids } }} items in no category; read from ${if (saved) "disk" else "network"} in ${System.currentTimeMillis() - started} ms")
        if (kind == "live") {
            // Many panels do not set stream_type=radio_streams and just file stations under a "... Radio" category,
            // so a category named radio/radyo counts as radio too.
            val radioCats = cats.filter { RADIO.containsMatchIn(it.name) }.map { it.id }.toSet()
            val (radio, tv) = all.partition { it.radio || it.categoryId in radioCats }
            cache["live"] = build(cats, tv)
            cache["radio"] = build(cats, radio)
        } else {
            // newest first, so every category opens on the latest additions
            cache[kind] = build(cats, all.sortedByDescending { it.added })
        }
    }

    private val RADIO = Regex("radio|radyo", RegexOption.IGNORE_CASE)

    /** Debug builds only: shape of what the panel sent, without names or URLs. */
    private fun stats(type: String, items: List<Stream>) {
        if (!BuildConfig.DEBUG) return
        android.util.Log.d(
            "Kstream",
            "$type: ${items.size} items, radio flag ${items.count { it.radio }}, icons https ${items.count { it.icon.startsWith("https") }}" +
                " http ${items.count { it.icon.startsWith("http:") }} none ${items.count { it.icon.isBlank() }}," +
                " ext ${items.groupingBy { it.ext }.eachCount()}, undated ${items.count { it.added == 0L }}",
        )
    }

    private fun build(cats: List<Category>, items: List<Stream>): Section {
        val grouped = items.groupBy { it.categoryId }
        return Section(listOf(Category(ALL, "")) + cats.filter { it.id in grouped }, items, grouped + (ALL to items))
    }
}
