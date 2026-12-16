package tv.kstream.app.kululu

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp
import tv.kstream.app.Category
import tv.kstream.app.Repo
import tv.kstream.app.Store
import tv.kstream.app.Stream
import tv.kstream.app.t
import kotlin.math.exp

/** Category id of the "Recommended" row in the film and series browsers, beside FAVORITES and CONTINUE in Xtream.kt. */
const val RECOMMENDED = "!"

/** Category id of the "Latest additions" row in the film and series browsers: the screen opens on it. */
const val NEWEST = ">"

/** "Latest additions": the newest titles of the whole catalogue (owner's request, 14 Dec 2026: the last 25 added). */
object Newest {
    const val LIMIT = 25

    /** The newest [limit] of [items] by the date the panel gives, newest first. Undated titles and those in [closed] stay out. */
    fun pick(items: List<Stream>, closed: Set<String>, limit: Int = LIMIT): List<Stream> =
        items.filter { it.added > 0 && it.categoryId !in closed }.sortedByDescending { it.added }.take(limit)

    /** The row in the category column: there is none for a panel that gives no dates. */
    fun row(newest: List<Stream>): List<Category> = if (newest.isEmpty()) emptyList() else listOf(Category(NEWEST, t("newest")))

    /** What the row lists on this device: not the adult categories while the lock is on, not the categories the viewer hid. type: vod | series */
    fun forViewer(sec: Repo.Section, type: String, locked: Boolean): List<Stream> =
        pick(sec.items, (if (locked) sec.adult else emptySet()) + Store.catHidden(type))
}

/**
 * "Recommended": films or series the viewer has not started, chosen from what they played and marked as favourite.
 * The old app's ranking (RecommendationRanker) with the data this app has: it learns categories, where the old app
 * also learned genres, and it counts titles, where the old app counted minutes watched.
 */
object Recommend {
    /** Material "thumb up", built like the icons in Icons.kt. */
    val Icon: ImageVector by lazy {
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f).addPath(
            addPathNodes(
                "M1,21h4L5,9L1,9v12zM23,10c0,-1.1 -0.9,-2 -2,-2h-6.31l0.95,-4.57 0.03,-0.32c0,-0.41 -0.17,-0.79 -0.44,-1.06L14.17,1 " +
                    "7.59,7.59C7.22,7.95 7,8.45 7,9v10c0,1.1 0.9,2 2,2h9c0.83,0 1.54,-0.5 1.84,-1.22l3.02,-7.05c0.09,-0.23 0.14,-0.47 0.14,-0.73v-2z",
            ),
            fill = SolidColor(Color.White),
        ).build()
    }

    /**
     * Up to [limit] of [items], best first. Empty when the viewer has given nothing to go by: then there is no row.
     *
     * Every title in [started] or [favorites] gives its category one point (two when it is in both). Only categories
     * with points are drawn from, and never one in [closed] (adult while the parental lock is on, and the categories the
     * viewer hid). A title scores its quality, 80 % rating and 20 % how new it is, plus up to 1.5 for its category.
     * Every fifth place goes to the best title by quality alone, so a category seen once still gets a turn.
     */
    fun pick(
        items: List<Stream>, started: Set<Int>, favorites: Set<Int>, closed: Set<String>, nowMs: Long, limit: Int = 50,
    ): List<Stream> {
        val points = HashMap<String, Int>()
        for (s in items) {
            val n = (if (s.id in started) 1 else 0) + (if (s.id in favorites) 1 else 0)
            if (n > 0 && s.categoryId !in closed) points[s.categoryId] = (points[s.categoryId] ?: 0) + n
        }
        val most = points.values.maxOrNull() ?: return emptyList()
        val now = nowMs / 1000
        fun quality(s: Stream): Double {
            // no rating counts as a middling one, so an unrated title is neither first nor last
            val rating = s.rating.toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() }?.coerceAtMost(10.0) ?: 5.0
            val fresh = if (s.added in 1..now) exp(-(now - s.added) / 86_400.0 / 30) else 0.0
            return rating / 10 * 0.8 + fresh * 0.2
        }
        val pool = items.filter { it.categoryId in points && it.id !in started && it.id !in favorites }.map { it to quality(it) }
        // sorting is stable: equal scores keep the catalogue's order, newest first
        val byTaste = pool.sortedByDescending { (s, q) -> q + 1.5 * points.getValue(s.categoryId) / most }.iterator()
        val byQuality = pool.sortedByDescending { it.second }.iterator()
        val out = LinkedHashSet<Stream>()
        while (out.size < limit && (byTaste.hasNext() || byQuality.hasNext())) {
            val fifth = out.size % 5 == 4
            out += (if (byQuality.hasNext() && (fifth || !byTaste.hasNext())) byQuality else byTaste).next().first
        }
        return out.toList()
    }

    /** The row in the category column: there is none while there is nothing to recommend. */
    fun row(picks: List<Stream>): List<Category> = if (picks.isEmpty()) emptyList() else listOf(Category(RECOMMENDED, t("recommended")))

    /** What the row lists for this device's viewer. type: vod | series */
    fun forViewer(sec: Repo.Section, type: String, locked: Boolean): List<Stream> = pick(
        sec.items,
        // titles in "Continue watching" count as started even when they were begun before this list existed
        Store.started(type).toSet() + Store.resumeList(type).map { it.id },
        Store.favoriteIds(type),
        (if (locked) sec.adult else emptySet()) + Store.catHidden(type),
        System.currentTimeMillis(),
    )
}
