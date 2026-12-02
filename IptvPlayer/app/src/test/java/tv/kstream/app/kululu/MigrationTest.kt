package tv.kstream.app.kululu

import android.content.SharedPreferences
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.kstream.app.TRANSLATIONS

class MigrationTest {
    private fun old(
        sourceType: String? = "XTREAM", serverUrl: String = "https://kululu.live", username: String = "u1", password: String = "p1",
        favourites: List<String> = emptyList(), recent: List<String> = emptyList(), radio: Set<String> = emptySet(),
        watched: List<String> = emptyList(), resumes: List<OldData.Resume> = emptyList(), language: String? = null, pin: String = "",
    ) = OldData(
        sourceType, serverUrl, username, password, pin, lockAdult = true, language = language,
        hidden = mapOf("live" to setOf("12", "40"), "vod" to emptySet(), "series" to emptySet()),
        order = mapOf("live" to "40\n12\n7", "vod" to null, "series" to ""),
        favourites = favourites, recent = recent, radioChannels = radio, watched = watched, resumes = resumes,
    )

    @Test fun onlyALineOfThisPortalIsCarried() {
        assertEquals("u1" to "p1", MigrationMap.account(old()))
        // the address customers typed years ago, and its port, are the same portal
        assertEquals("u1" to "p1", MigrationMap.account(old(serverUrl = "http://kululu.live:8080")))
        assertEquals("u1" to "p1", MigrationMap.account(old(serverUrl = "HTTPS://Kululu.Live/")))
        // another provider added through the old profile screen cannot be signed in to with a fixed server
        assertNull(MigrationMap.account(old(serverUrl = "http://other.example:8080")))
        assertNull(MigrationMap.account(old(serverUrl = "https://kululu.live.evil.example")))
        assertNull(MigrationMap.account(old(sourceType = "M3U")))
        assertNull(MigrationMap.account(old(sourceType = null)))
        assertNull(MigrationMap.account(old(password = ""))) // a value that could not be decrypted comes back empty
    }

    @Test fun favouritesKeepTheirKind() {
        // the old app's channel ids carry a prefix; a list from a playlist file ("m3u_...") has no place in the new app
        val data = old(
            favourites = listOf("xt_live_48", "vod_9475", "series_12", "xt_live_900", "m3u_abc", "vod_abc", "7"),
            radio = setOf("xt_live_900"),
        )
        assertEquals(setOf("live:48", "vod:9475", "series:12", "radio:900", "live:7"), MigrationMap.favourites(data))
    }

    @Test fun recentChannelsSplitIntoTvAndRadio() {
        val data = old(recent = listOf("xt_live_5", "xt_live_900", "xt_live_5", "xt_live_6"), radio = setOf("xt_live_900"))
        assertEquals(listOf(5, 6), MigrationMap.recent(data, radio = false))
        assertEquals(listOf(900), MigrationMap.recent(data, radio = true))
    }

    @Test fun positionsOfFilmsAndEpisodesAreRewritten() {
        val film = OldData.Resume("vod_9475", 291_044, 5_566_126, 1_795_596_400_594, "A film", "https://img/p.jpg",
            "https://files.example/films/9475.mkv", "9475", null, 0, 0)
        val episode = OldData.Resume("ep_771", 60_000, 2_400_000, 5, "A series", "", "http://files.example/episodes/771.mp4?x=1", null, "33", 2, 4)
        val list = MigrationMap.resumes(old(resumes = listOf(
            film, episode,
            film.copy(contentId = "vod_1", vodId = "1", positionMs = 0),      // never started
            episode.copy(contentId = "ep_9", seriesId = null),                 // no series to hang it on
            film.copy(contentId = "catchup_3"),                                // the new app keeps no catch-up positions
        )))
        assertEquals(2, list.size)
        val f = list[0]
        assertEquals("vod:9475", f.getString("key")); assertEquals("vod", f.getString("type")); assertEquals(9475, f.getInt("id"))
        assertEquals("mkv", f.getString("ext")); assertEquals(291_044L, f.getLong("pos")); assertEquals(5_566_126L, f.getLong("dur"))
        assertEquals(0, f.getInt("episodeId"))
        val e = list[1]
        assertEquals("ep:771", e.getString("key")); assertEquals("series", e.getString("type")); assertEquals(33, e.getInt("id"))
        assertEquals(771, e.getInt("episodeId")); assertEquals("S2 E4", e.getString("label")); assertEquals("mp4", e.getString("ext"))
    }

    @Test fun everythingLandsUnderTheNewStoresKeys() {
        val editor = FakeEditor()
        MigrationMap.write(old(favourites = listOf("xt_live_48"), watched = listOf("ep_7", "vod_3", "ep_x"), pin = "4711", language = "tr"), editor)
        val v = editor.values
        assertEquals(Edition.SERVER, v["host"]); assertEquals("u1", v["user"]); assertEquals("p1", v["pass"])
        assertEquals(setOf("live:48"), v["favorites"])
        assertEquals("7", v["watched"])
        assertEquals(setOf("12", "40"), v["cat_hidden_live"])
        assertEquals("40,12,7", v["cat_order_live"])
        assertFalse("cat_order_series" in v); assertFalse("cat_hidden_vod" in v)
        assertEquals("4711", v["pin"]); assertEquals(true, v["lock_adult"]); assertEquals("tr", v["lang"])
    }

    @Test fun withoutAnAccountTheRestStillMoves() {
        val editor = FakeEditor()
        MigrationMap.write(old(serverUrl = "http://other.example", favourites = listOf("xt_live_48"), pin = "12"), editor)
        assertFalse("host" in editor.values); assertFalse("user" in editor.values)
        assertEquals(setOf("live:48"), editor.values["favorites"])
        assertFalse("a PIN that is not four digits is not taken", "pin" in editor.values)
        assertEquals("the old app started in German", "de", editor.values["lang"])
        assertEquals(0, JSONArray(editor.values["resume"] as? String ?: "[]").length())
    }

    @Test fun everyLanguageHasEveryEditionString() {
        val languages = TRANSLATIONS.keys
        Edition.TEXT.forEachIndexed { i, table ->
            assertEquals("languages of edition table $i", languages, table.keys)
            val keys = table.getValue("en").keys
            table.forEach { (lang, lines) ->
                assertEquals("keys of $lang in edition table $i", keys, lines.keys)
                lines.forEach { (k, text) -> assertTrue("$lang.$k is empty", text.isNotBlank()) }
            }
        }
    }

    /** Records what a migration writes; only the calls MigrationMap makes are implemented. */
    private class FakeEditor : SharedPreferences.Editor {
        val values = HashMap<String, Any?>()
        override fun putString(key: String, value: String?) = apply { values[key] = value }
        override fun putStringSet(key: String, value: MutableSet<String>?) = apply { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { values[key] = value }
        override fun putInt(key: String, value: Int) = apply { values[key] = value }
        override fun putLong(key: String, value: Long) = apply { values[key] = value }
        override fun putFloat(key: String, value: Float) = apply { values[key] = value }
        override fun remove(key: String) = apply { values.remove(key) }
        override fun clear() = apply { values.clear() }
        override fun commit() = true
        override fun apply() = Unit
    }
}
