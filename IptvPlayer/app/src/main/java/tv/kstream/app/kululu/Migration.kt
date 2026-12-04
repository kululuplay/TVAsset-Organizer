package tv.kstream.app.kululu

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * One-time move from the old Kululu IPTV app (up to 1.6.x) into this app's store, on the first start after the update.
 * The update keeps the data folder, so the old files are still there: the account in a preferences DataStore
 * ("settings", fields encrypted with a Keystore-wrapped AES key), favourites, positions and watched episodes in the
 * Room database "iptv.db". Nobody has to sign in again. What the new app has no place for (extra profiles, sources on
 * other servers, player settings) is not carried.
 *
 * The decision of what goes where is in [OldData] and [MigrationMap], which need no device and are unit-tested.
 */
object Migration {
    private const val TAG = "Migration"
    private const val DONE = "kululu_migrated"
    private const val TRIES = "kululu_migration_tries"

    /** Called at the top of Store.init, before anything reads the new store. Never throws. */
    fun run(ctx: Context, prefs: SharedPreferences) {
        if (prefs.getBoolean(DONE, false)) return
        val tries = prefs.getInt(TRIES, 0)
        val old = try {
            readOld(ctx)
        } catch (e: Throwable) {
            // A Keystore or disk hiccup must not cost the viewer the sign-in: try again on the next starts, then give up.
            Log.w(TAG, "old data not readable (try ${tries + 1}): ${e.javaClass.simpleName}")
            if (tries < 2) { prefs.edit().putInt(TRIES, tries + 1).apply(); return }
            null
        }
        val edit = prefs.edit()
        if (old != null) MigrationMap.write(old, edit)
        // commit, not apply: the old database is deleted right after, and only once the new store is on disk
        if (edit.putBoolean(DONE, true).remove(TRIES).commit() && old != null) cleanUp(ctx)
    }

    /** null: there is no old app data (a fresh install). */
    private fun readOld(ctx: Context): OldData? {
        val file = File(ctx.filesDir, "datastore/settings.preferences_pb")
        if (!file.exists()) return null
        val job = Job()
        val settings: Preferences = try {
            runBlocking {
                PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) { file }.data.first()
            }
        } finally {
            job.cancel()
        }
        val secrets = OldSecrets(ctx)
        fun text(key: String) = settings[stringPreferencesKey(key)]
        fun set(key: String) = settings[stringSetPreferencesKey(key)].orEmpty()
        val profile = settings[longPreferencesKey("active_profile")] ?: -1L

        var favourites = emptyList<String>()
        var recent = emptyList<String>()
        var radio = emptySet<String>()
        var watched = emptyList<String>()
        var played = emptyList<String>()
        var resumes = emptyList<OldData.Resume>()
        val dbFile = ctx.getDatabasePath("iptv.db")
        if (dbFile.exists()) {
            // Read-write without create: a read-only open of a database left in WAL mode can fail on recovery.
            SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                fun column(sql: String, args: Array<String> = emptyArray()): List<String> =
                    runCatching {
                        db.rawQuery(sql, args).use { c -> buildList { while (c.moveToNext()) c.getString(0)?.let(::add) } }
                    }.getOrDefault(emptyList())
                favourites = column("SELECT channelId FROM favorites ORDER BY addedAt")
                recent = column("SELECT channelId FROM recent ORDER BY watchedAt DESC LIMIT 60")
                radio = column("SELECT id FROM channels WHERE isRadio = 1").toSet()
                // Rows of the active profile; a database from before profiles has them under 0 or 1.
                val owner = arrayOf(profile.toString())
                watched = column("SELECT contentId FROM watched WHERE profileId = ?", owner)
                // what the old app's recommendations went by: "movie:<id>" and "series:<id>", last watched first
                played = column("SELECT kind || ':' || itemId FROM watch_signals WHERE profileId = ? ORDER BY lastWatchedAt DESC LIMIT 300", owner)
                resumes = runCatching {
                    db.rawQuery(
                        "SELECT contentId, positionMs, durationMs, updatedAt, title, posterUrl, streamUrl, vodId, seriesId, " +
                            "seasonNumber, episodeNumber FROM resume WHERE profileId = ? ORDER BY updatedAt DESC LIMIT 300",
                        owner,
                    ).use { c ->
                        buildList {
                            while (c.moveToNext()) add(
                                OldData.Resume(
                                    contentId = c.getString(0).orEmpty(), positionMs = c.getLong(1), durationMs = c.getLong(2),
                                    updatedAt = c.getLong(3), title = c.getString(4).orEmpty(), posterUrl = c.getString(5).orEmpty(),
                                    streamUrl = secrets.decrypt(c.getString(6)), vodId = c.getString(7), seriesId = c.getString(8),
                                    season = c.getInt(9), episode = c.getInt(10),
                                ),
                            )
                        }
                    }
                }.getOrDefault(emptyList())
            }
        }
        return OldData(
            sourceType = text("source_type"),
            serverUrl = secrets.decrypt(text("server_url")),
            username = secrets.decrypt(text("username")),
            password = secrets.decrypt(text("password")),
            pin = secrets.decrypt(text("parental_pin")),
            lockAdult = settings[booleanPreferencesKey("lock_adult")],
            language = text("language"),
            hidden = mapOf("live" to set("hidden_cats_live"), "vod" to set("hidden_cats_vod"), "series" to set("hidden_cats_series")),
            order = mapOf("live" to text("cat_order_live"), "vod" to text("cat_order_vod"), "series" to text("cat_order_series")),
            favourites = favourites, recent = recent, radioChannels = radio, watched = watched, resumes = resumes,
            played = played, screensaverMin = settings[intPreferencesKey("screensaver_min")],
        )
    }

    /** The old catalogue database is tens of megabytes on sticks that have little room; nothing reads it again. */
    private fun cleanUp(ctx: Context) {
        runCatching {
            val db = ctx.getDatabasePath("iptv.db")
            listOf("", "-wal", "-shm", "-journal").forEach { File(db.path + it).delete() }
        }
    }
}

/** What the old app had stored, already decrypted. Values stay in memory only: never logged, never written to a file as text. */
data class OldData(
    val sourceType: String?, val serverUrl: String, val username: String, val password: String,
    val pin: String, val lockAdult: Boolean?, val language: String?,
    val hidden: Map<String, Set<String>>, val order: Map<String, String?>,
    val favourites: List<String>, val recent: List<String>, val radioChannels: Set<String>,
    val watched: List<String>, val resumes: List<Resume>,
    val played: List<String> = emptyList(), val screensaverMin: Int? = null,
) {
    data class Resume(
        val contentId: String, val positionMs: Long, val durationMs: Long, val updatedAt: Long, val title: String,
        val posterUrl: String, val streamUrl: String, val vodId: String?, val seriesId: String?, val season: Int, val episode: Int,
    )
}

object MigrationMap {
    private val portalHost = Regex("^https?://kululu\\.live(:\\d+)?(/.*)?$", RegexOption.IGNORE_CASE)
    private val languages = setOf("en", "tr", "fr", "de", "nl", "ar")

    /** The account is carried only when it is a line of this portal: the new app has one fixed server. */
    fun account(old: OldData): Pair<String, String>? =
        if (old.sourceType == "XTREAM" && portalHost.matches(old.serverUrl.trim()) && old.username.isNotBlank() && old.password.isNotEmpty()) {
            old.username to old.password
        } else {
            null
        }

    /** The old app named a portal channel "xt_live_<stream id>" (TV and radio alike); the new one uses the stream id. */
    private fun channelId(id: String): Int? = id.removePrefix("xt_live_").toIntOrNull()

    /** Old ids: "xt_live_<id>", "vod_<id>" or "series_<id>". New keys: "live:<id>", "radio:<id>", "vod:<id>", "series:<id>". */
    fun favourites(old: OldData): Set<String> = old.favourites.mapNotNull { id ->
        when {
            id.startsWith("vod_") -> id.removePrefix("vod_").toIntOrNull()?.let { "vod:$it" }
            id.startsWith("series_") -> id.removePrefix("series_").toIntOrNull()?.let { "series:$it" }
            else -> channelId(id)?.let { if (id in old.radioChannels) "radio:$it" else "live:$it" }
        }
    }.toSet()

    fun recent(old: OldData, radio: Boolean): List<Int> =
        old.recent.filter { (it in old.radioChannels) == radio }.mapNotNull(::channelId).distinct().take(30)

    fun watchedEpisodes(old: OldData): Set<Int> =
        old.watched.mapNotNull { it.takeIf { id -> id.startsWith("ep_") }?.removePrefix("ep_")?.toIntOrNull() }.toSet()

    /** The new app's resume entries (see Store.Resume): films under their own id, episodes under the series id. */
    fun resumes(old: OldData): List<JSONObject> = old.resumes.mapNotNull { r ->
        if (r.positionMs <= 0) return@mapNotNull null
        val ext = r.streamUrl.substringBefore('?').substringAfterLast('/', "").substringAfterLast('.', "")
            .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }.orEmpty()
        val entry = JSONObject().put("name", r.title).put("icon", r.posterUrl).put("ext", ext)
            .put("pos", r.positionMs).put("dur", r.durationMs).put("time", r.updatedAt)
        when {
            r.contentId.startsWith("vod_") -> {
                val id = (r.vodId ?: r.contentId.removePrefix("vod_")).toIntOrNull() ?: return@mapNotNull null
                entry.put("key", "vod:$id").put("type", "vod").put("id", id).put("label", "").put("episodeId", 0)
            }
            r.contentId.startsWith("ep_") -> {
                val episode = r.contentId.removePrefix("ep_").toIntOrNull() ?: return@mapNotNull null
                val series = r.seriesId?.toIntOrNull() ?: return@mapNotNull null
                val label = if (r.season > 0 && r.episode > 0) "S${r.season} E${r.episode}" else ""
                entry.put("key", "ep:$episode").put("type", "series").put("id", series).put("label", label).put("episodeId", episode)
            }
            else -> null
        }
    }

    /**
     * Films or series the viewer played in the old app, last watched first, for Store.started: the recommendations leave
     * them out and learn from them. A film watched to the end is in the old "watched" list as well. type: vod | series
     */
    fun started(old: OldData, type: String): List<Int> {
        val kind = if (type == "vod") "movie:" else "series:"
        val finished = if (type == "vod") old.watched.filter { it.startsWith("vod_") }.map { it.removePrefix("vod_") } else emptyList()
        return (old.played.filter { it.startsWith(kind) }.map { it.removePrefix(kind) } + finished).mapNotNull { it.toIntOrNull() }.distinct().take(300)
    }

    /** The old app offered off, 5, 10, 15 and 30 minutes; this one has no 15. null: never set, the default applies. */
    fun screensaverMinutes(old: OldData): Int? = old.screensaverMin?.let { m -> Screensaver.CHOICES.lastOrNull { it <= m } ?: 0 }

    /** Writes everything into the new store's editor (the "kstream" preferences, keys as in Store.kt). */
    fun write(old: OldData, edit: SharedPreferences.Editor) {
        account(old)?.let { (user, pass) ->
            edit.putString("host", Edition.SERVER).putString("user", user).putString("pass", pass)
        }
        favourites(old).takeIf { it.isNotEmpty() }?.let { edit.putStringSet("favorites", it) }
        recent(old, radio = false).takeIf { it.isNotEmpty() }?.let { edit.putString("recent_live", it.joinToString(",")) }
        recent(old, radio = true).takeIf { it.isNotEmpty() }?.let { edit.putString("recent_radio", it.joinToString(",")) }
        watchedEpisodes(old).takeIf { it.isNotEmpty() }?.let { edit.putString("watched", it.joinToString(",")) }
        resumes(old).takeIf { it.isNotEmpty() }?.let { list -> edit.putString("resume", JSONArray(list).toString()) }
        for (type in listOf("vod", "series")) started(old, type).takeIf { it.isNotEmpty() }?.let { edit.putString("started_$type", it.joinToString(",")) }
        screensaverMinutes(old)?.let { edit.putInt("screensaver_min", it) }
        for (type in listOf("live", "vod", "series")) {
            old.hidden[type]?.takeIf { it.isNotEmpty() }?.let { edit.putStringSet("cat_hidden_$type", it) }
            // the old order is one id per line; an id can hold neither a comma nor a line break
            old.order[type]?.split('\n')?.filter { it.isNotEmpty() && ',' !in it }?.takeIf { it.isNotEmpty() }
                ?.let { edit.putString("cat_order_$type", it.joinToString(",")) }
        }
        old.pin.takeIf { it.length == 4 && it.all(Char::isDigit) }?.let { edit.putString("pin", it) }
        old.lockAdult?.let { edit.putBoolean("lock_adult", it) }
        // The old app started in German unless the viewer chose another language.
        edit.putString("lang", (old.language ?: "de").takeIf { it in languages } ?: "de")
    }
}

/**
 * Reads values the old app encrypted (SecureValueCodec there): "encv1:<iv>:<ciphertext>", AES-GCM with a random key
 * that is kept RSA-wrapped in the "secure_key_material" preferences, the RSA key being in the Android Keystore.
 * Read-only: it never creates or replaces a key. A value that cannot be read comes back empty.
 */
internal class OldSecrets(private val ctx: Context) {
    private val key: SecretKeySpec? by lazy {
        val wrapped = ctx.getSharedPreferences("secure_key_material", Context.MODE_PRIVATE).getString("wrapped_aes_v1", null)
            ?: return@lazy null
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val private = store.getKey("kululu_secure_values_rsa_v1", null) ?: return@lazy null
        val raw = Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.DECRYPT_MODE, private)
            doFinal(Base64.decode(wrapped, Base64.NO_WRAP))
        }
        SecretKeySpec(raw, KeyProperties.KEY_ALGORITHM_AES)
    }

    /** Throws when the key itself cannot be used (the caller retries on a later start); a single bad value gives "". */
    fun decrypt(value: String?): String {
        if (value.isNullOrEmpty() || !value.startsWith("encv1:")) return value.orEmpty()
        val aes = key ?: return ""
        val parts = value.removePrefix("encv1:").split(':', limit = 2)
        if (parts.size != 2) return ""
        return runCatching {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
                String(doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
            }
        }.getOrDefault("")
    }
}
