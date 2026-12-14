package tv.kstream.app.kululu

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.kstream.app.Stream
import java.lang.reflect.Proxy

/** The parts of the trailer, the recommendations and the screensaver that need no device. */
class ExtrasTest {
    // ---- trailer

    @Test fun trailerIdIsFoundInWhatThePortalSends() {
        val id = "M7lc1UVf-VE"
        listOf(
            id, " $id ", "https://www.youtube.com/watch?v=$id", "http://youtube.com/watch?feature=share&v=$id&t=4",
            "https://youtu.be/$id?t=3", "https://www.youtube.com/embed/$id", "https://m.youtube.com/watch?v=$id",
            "https://www.youtube-nocookie.com/embed/$id", "https://www.youtube.com/shorts/$id",
        ).forEach { assertEquals(it, id, youtubeId(it)) }
    }

    @Test fun whatIsNotAYoutubeVideoGivesNoTrailer() {
        listOf(
            null, "", "   ", "0", "not a trailer", "https://www.youtube.com/", "https://vimeo.com/76979871",
            // a file elsewhere whose address merely holds "v=<eleven characters>"
            "https://files.example/trailers/film.mp4?v=M7lc1UVf-VE",
            "https://youtube.com.evil.example/watch?v=M7lc1UVf-VE",
        ).forEach { assertNull(it, youtubeId(it)) }
    }

    // ---- recommendations

    private val now = 1_800_000_000_000L
    private fun title(id: Int, cat: String, rating: String = "", added: Long = 0) =
        Stream(id, "Title $id", categoryId = cat, added = added, rating = rating)
    private fun pick(items: List<Stream>, started: Set<Int> = emptySet(), favorites: Set<Int> = emptySet(), closed: Set<String> = emptySet()) =
        Recommend.pick(items, started, favorites, closed, now).map { it.id }

    @Test fun aNewViewerGetsNoRecommendations() {
        val items = (1..20).map { title(it, "A", "9.0", now / 1000 - 3600) }
        assertEquals(emptyList<Int>(), pick(items))
        // ids that are not in the catalogue any more say nothing either
        assertEquals(emptyList<Int>(), pick(items, started = setOf(900), favorites = setOf(901)))
    }

    @Test fun titlesComeFromTheCategoriesTheViewerWatchedAndMarked() {
        val items = listOf(
            title(1, "A"), title(2, "A"), title(3, "A"), title(4, "A"),
            title(10, "B"), title(11, "B"),
            title(20, "C", "9.9"), title(21, "C", "9.9"),
        )
        val list = pick(items, started = setOf(1, 2), favorites = setOf(10))
        // nothing the viewer started or marked, nothing from a category they never touched, the most watched category first
        assertEquals(listOf(3, 4, 11), list)
    }

    @Test fun aTitleWatchedAndMarkedCountsTwice() {
        val items = listOf(title(1, "A"), title(2, "A"), title(10, "B"), title(11, "B"))
        assertEquals(listOf(2, 11), pick(items, started = setOf(1, 10), favorites = setOf(1)))
        assertEquals(listOf(11, 2), pick(items, started = setOf(1, 10), favorites = setOf(10)))
    }

    @Test fun inOneCategoryRatingDecidesThenHowNewATitleIs() {
        val day = 86_400L
        val items = listOf(
            title(1, "A"),
            title(2, "A", "8.0", now / 1000 - 400 * day),
            title(3, "A", "8.0", now / 1000 - day),
            title(4, "A"),                 // no rating: in the middle
            title(5, "A", "3.0"),
            title(6, "A", "0"),            // the portal's way of saying "no rating"
            title(7, "A", "N/A"),
        )
        assertEquals(listOf(3, 2, 4, 6, 7, 5), pick(items, started = setOf(1)))
    }

    @Test fun everyFifthPlaceGoesToTheBestTitleWhateverItsCategory() {
        val items = (1..3).map { title(it, "A") } + title(10, "B") +
            (20..29).map { title(it, "A", "5.0") } + title(30, "B", "9.5") + title(31, "B", "2.0")
        val list = pick(items, started = setOf(1, 2, 3), favorites = setOf(10))
        assertEquals(listOf(20, 21, 22, 23, 30), list.take(5))
        assertEquals(12, list.size)
        assertEquals(12, list.toSet().size)
        assertEquals(31, list.last())
    }

    @Test fun adultAndHiddenCategoriesStayOutWhileTheyAreClosed() {
        val items = listOf(title(1, "X"), title(2, "X", "9.0"), title(3, "A"), title(4, "A"))
        // open: an adult title the viewer watched leads to more of them, as in every other list of the app
        assertEquals(listOf(2, 4), pick(items, started = setOf(1), favorites = setOf(3)))
        assertEquals(listOf(4), pick(items, started = setOf(1), favorites = setOf(3), closed = setOf("X")))
        // and what was watched behind the lock is not a reason to show the row at all
        assertEquals(emptyList<Int>(), pick(items, started = setOf(1), closed = setOf("X")))
    }

    @Test fun aLargeCatalogueGivesFiftyTitlesOnce() {
        val items = (1..20_000).map { title(it, "c${it % 40}", "${it % 10}.5", now / 1000 - it * 600L) }
        val list = pick(items, started = (1..60).toSet(), favorites = (30..90).toSet())
        assertEquals(50, list.size)
        assertEquals(50, list.toSet().size)
        assertTrue(list.none { it <= 90 })
    }

    // ---- latest additions

    @Test fun theLatestAdditionsAreTheNewestTwentyFive() {
        val items = (1..60).map { title(it, "c", added = 1_000L + it) }.shuffled(java.util.Random(7))
        assertEquals((60 downTo 36).toList(), Newest.pick(items, emptySet()).map { it.id })
    }

    @Test fun closedCategoriesAndUndatedTitlesAreNotAmongTheLatest() {
        val items = listOf(title(1, "adult", added = 900), title(2, "c", added = 800), title(3, "hidden", added = 700), title(4, "c"), title(5, "c", added = 600))
        assertEquals(listOf(2, 5), Newest.pick(items, setOf("adult", "hidden")).map { it.id })
        assertTrue(Newest.pick(listOf(title(1, "c"), title(2, "c")), emptySet()).isEmpty()) // a panel without dates: no row
    }

    // ---- screensaver

    @Test fun screensaverIsDueAfterTheChosenIdleTimeAndNeverWhenOff() {
        val minute = 60_000L
        assertEquals(0L, Screensaver.waitFor(10, 10 * minute))
        assertEquals(0L, Screensaver.waitFor(5, 3 * 60 * minute))
        assertEquals(1_000L, Screensaver.waitFor(10, 10 * minute - 1_000))
        assertTrue(Screensaver.waitFor(10, 0) in 1..minute)          // waits, and looks at the setting again within the minute
        assertTrue(Screensaver.waitFor(0, 3 * 60 * minute) > 0)      // off
        assertTrue(Screensaver.waitFor(30, 29 * minute) > 0)
        assertTrue("the default is one of the choices", 10 in Screensaver.CHOICES)
    }

    @Test fun theKeyPressThatClosesTheScreensaverGoesNoFurther() {
        Screensaver.showing = false
        assertFalse(Screensaver.takes(downTime = 50))
        Screensaver.showing = true
        assertTrue("the press", Screensaver.takes(downTime = 100))
        assertFalse(Screensaver.showing)
        assertTrue("its repeat", Screensaver.takes(downTime = 100))
        assertTrue("its release", Screensaver.takes(downTime = 100))
        assertFalse("the next press is the viewer's", Screensaver.takes(downTime = 180))
    }

    // ---- what the update from the old app carries for these features

    private fun old(watched: List<String> = emptyList(), played: List<String> = emptyList(), screensaverMin: Int? = null) = OldData(
        "XTREAM", "https://kululu.live", "u1", "p1", pin = "", lockAdult = null, language = null, hidden = emptyMap(), order = emptyMap(),
        favourites = emptyList(), recent = emptyList(), radioChannels = emptySet(), watched = watched, resumes = emptyList(),
        played = played, screensaverMin = screensaverMin,
    )

    @Test fun whatWasPlayedInTheOldAppCountsAsStarted() {
        val data = old(watched = listOf("vod_7", "ep_3", "vod_5", "vod_x"), played = listOf("movie:5", "series:9", "movie:abc", "series:2", "movie:5"))
        assertEquals(listOf(5, 7), MigrationMap.started(data, "vod"))
        assertEquals(listOf(9, 2), MigrationMap.started(data, "series"))
        assertEquals(emptyList<Int>(), MigrationMap.started(old(), "vod"))
    }

    @Test fun theOldScreensaverChoiceIsKept() {
        assertNull(MigrationMap.screensaverMinutes(old()))
        mapOf(0 to 0, 5 to 5, 10 to 10, 15 to 10, 30 to 30).forEach { (before, after) ->
            assertEquals("$before", after, MigrationMap.screensaverMinutes(old(screensaverMin = before)))
        }
    }

    @Test fun bothLandUnderTheKeysTheStoreReads() {
        val written = HashMap<String, Any?>()
        val editor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            if (method.name.startsWith("put")) written[args[0] as String] = args[1]
            if (method.returnType == SharedPreferences.Editor::class.java) proxy else null
        } as SharedPreferences.Editor
        MigrationMap.write(old(watched = listOf("vod_7"), played = listOf("series:9"), screensaverMin = 0), editor)
        assertEquals("7", written["started_vod"])
        assertEquals("9", written["started_series"])
        assertEquals(0, written["screensaver_min"])
        written.clear()
        MigrationMap.write(old(), editor)
        assertFalse("started_vod" in written); assertFalse("started_series" in written); assertFalse("screensaver_min" in written)
    }
}
