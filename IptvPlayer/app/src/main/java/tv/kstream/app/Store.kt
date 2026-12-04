package tv.kstream.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import androidx.core.content.edit // Kululu edition
import tv.kstream.app.kululu.Migration

/** Everything that survives a restart: account, settings, favourites, resume positions. */
object Store {
    private lateinit var p: SharedPreferences

    /** Safe to call more than once: the application and the search provider both do, whichever is created first. */
    fun init(ctx: Context) {
        if (::p.isInitialized) return
        p = ctx.getSharedPreferences("kstream", Context.MODE_PRIVATE)
        Migration.run(ctx, p) // Kululu edition: the first start after the update from the old app
        Xtream.account = account
        Xtream.cacheDir = File(ctx.cacheDir, "lists").apply { mkdirs() }
        favorites = p.getStringSet("favorites", emptySet())!!.toSet()
        watched = p.getString("watched", "")!!.split(',').mapNotNull { it.toIntOrNull() }.toSet()
        WatchNext.init(ctx)
    }

    var account: Account?
        get() {
            val h = p.getString("host", null) ?: return null
            return Account(h, p.getString("user", "")!!, p.getString("pass", "")!!)
        }
        set(v) {
            p.edit().apply {
                if (v == null) { remove("host"); remove("user"); remove("pass") }
                else { putString("host", v.host); putString("user", v.user); putString("pass", v.pass) }
            }.apply()
            Xtream.account = v
        }

    /** "auto" or a language code */
    var langPref: String
        get() = p.getString("lang", "auto")!!
        set(v) = p.edit().putString("lang", v).apply()

    var detectedLang: String
        get() = p.getString("lang_detected", "")!!
        set(v) = p.edit().putString("lang_detected", v).apply()

    /** "ts" or "m3u8" */
    var liveFormat: String
        get() = p.getString("live_format", "ts")!!
        set(v) = p.edit().putString("live_format", v).apply()

    /** Open the channel watched last when the app starts. */
    var autoStart: Boolean
        get() = p.getBoolean("auto_start", false)
        set(v) = p.edit().putBoolean("auto_start", v).apply()

    /** Order of the movie and series grids: "new", "az" or "rating" */
    var sort: String
        get() = p.getString("sort", "new")!!
        set(v) = p.edit().putString("sort", v).apply()

    /** Parental PIN, four digits. Ships as 0000 until the owner changes it in Settings. */
    var pin: String
        get() = p.getString("pin", "0000")!!
        set(v) = p.edit().putString("pin", v).apply()

    var lockAdult: Boolean
        get() = p.getBoolean("lock_adult", true)
        set(v) = p.edit().putBoolean("lock_adult", v).apply()

    // Kululu edition: minutes without a key press before the screensaver starts, 0 for never. 10 as in the old app.
    var screensaverMin: Int
        get() = p.getInt("screensaver_min", 10)
        set(v) = p.edit { putInt("screensaver_min", v) }

    // Kululu edition: films and series the viewer has played, newest first. A film watched to the end keeps no resume
    // position, and the recommendations must still know it. type: vod | series
    fun started(type: String): List<Int> = p.getString("started_$type", "")!!.split(',').mapNotNull { it.toIntOrNull() }
    private fun noteStarted(r: Resume) {
        if (r.type != "vod" && r.type != "series") return // not catch-up
        val list = started(r.type)
        if (list.firstOrNull() != r.id) p.edit { putString("started_${r.type}", (listOf(r.id) + (list - r.id)).take(300).joinToString(",")) }
    }

    /** Keys like "live:12", "vod:7", "series:3". Compose state, so stars and the Favourites row update at once. */
    var favorites by mutableStateOf<Set<String>>(emptySet())
        private set

    fun isFavorite(type: String, id: Int) = "$type:$id" in favorites
    fun favoriteIds(type: String): Set<Int> = favorites.mapNotNull { k -> k.substringAfter("$type:", "").toIntOrNull() }.toSet()
    fun toggleFavorite(type: String, id: Int) {
        val key = "$type:$id"
        favorites = if (key in favorites) favorites - key else favorites + key
        p.edit().putStringSet("favorites", favorites).apply()
    }

    /** Last tuned channels or stations, newest first. type: live | radio */
    fun recent(type: String): List<Int> = p.getString("recent_$type", "")!!.split(',').mapNotNull { it.toIntOrNull() }
    fun addRecent(type: String, id: Int) {
        p.edit().putString("recent_$type", (listOf(id) + recent(type).filter { it != id }).take(30).joinToString(",")).apply()
    }

    /** The viewer's own category order and hidden categories. type: live | radio | vod | series */
    var catsVersion by mutableIntStateOf(0) // raised on every change, so an open screen rebuilds its category column
        private set
    fun catOrder(type: String): List<String> = p.getString("cat_order_$type", "")!!.split(',').filter { it.isNotEmpty() }
    fun catHidden(type: String): Set<String> = p.getStringSet("cat_hidden_$type", emptySet())!!.toSet()
    fun saveCats(type: String, order: List<String>, hidden: Set<String>) {
        p.edit().putString("cat_order_$type", order.joinToString(",")).putStringSet("cat_hidden_$type", hidden).apply()
        catsVersion++
    }

    /** Ids of episodes watched to the end or ticked by hand. Compose state, so the ticks update at once. */
    var watched by mutableStateOf<Set<Int>>(emptySet())
        private set
    fun setWatched(episodeId: Int, on: Boolean) {
        watched = if (on) watched + episodeId else watched - episodeId
        p.edit().putString("watched", watched.joinToString(",")).apply()
    }

    /**
     * key: "vod:<movieId>" or "ep:<episodeId>". id is the movie id, or the series id for episodes,
     * so the newest entry per id is what "continue watching" shows.
     */
    data class Resume(
        val key: String, val type: String, val id: Int, val name: String, val icon: String, val ext: String,
        val label: String = "", val episodeId: Int = 0, val pos: Long = 0, val dur: Long = 0, val time: Long = 0,
    )

    private var resumes: MutableMap<String, Resume>? = null

    private fun all(): MutableMap<String, Resume> = resumes ?: LinkedHashMap<String, Resume>().also { map ->
        runCatching {
            val a = JSONArray(p.getString("resume", "[]"))
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val r = Resume(
                    o.getString("key"), o.getString("type"), o.getInt("id"), o.optString("name"), o.optString("icon"), o.optString("ext"),
                    o.optString("label"), o.optInt("episodeId"), o.optLong("pos"), o.optLong("dur"), o.optLong("time"),
                )
                map[r.key] = r
            }
        }
        resumes = map
    }

    private fun persist() {
        val map = all()
        if (map.size > 300) map.values.sortedBy { it.time }.take(map.size - 300).forEach { map.remove(it.key) }
        val a = JSONArray()
        map.values.forEach {
            a.put(JSONObject().put("key", it.key).put("type", it.type).put("id", it.id).put("name", it.name).put("icon", it.icon)
                .put("ext", it.ext).put("label", it.label).put("episodeId", it.episodeId).put("pos", it.pos).put("dur", it.dur).put("time", it.time))
        }
        p.edit().putString("resume", a.toString()).apply()
    }

    fun resume(key: String): Resume? = all()[key]
    // Every change is mirrored to the home screen's "Continue watching" row
    fun saveResume(r: Resume) { all()[r.key] = r; persist(); WatchNext.update(r); noteStarted(r) } // Kululu edition: noteStarted
    fun removeResume(key: String) { val r = all().remove(key) ?: return; persist(); WatchNext.remove(r) }

    /** Newest first, one entry per movie or series. type: vod | series */
    fun resumeList(type: String): List<Resume> =
        all().values.filter { it.type == type }.sortedByDescending { it.time }.distinctBy { it.id }

    /** Forgets the account and everything tied to its ids. Language, PIN and playback settings stay. */
    fun signOut() {
        account = null
        all().clear()
        persist()
        WatchNext.clear()
        favorites = emptySet()
        watched = emptySet()
        p.edit().remove("favorites").remove("recent_live").remove("recent_radio").remove("watched").apply {
            listOf("live", "radio", "vod", "series").forEach { remove("cat_order_$it"); remove("cat_hidden_$it") }
        }.apply()
        p.edit { remove("started_vod"); remove("started_series") } // Kululu edition
        Repo.clear()
    }
}

/** The parental lock. A correct PIN opens adult categories until the viewer is back on the home screen. */
object Parental {
    var unlocked by mutableStateOf(false)
    val locked get() = Store.lockAdult && !unlocked
}
