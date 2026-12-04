package tv.kstream.app

import android.app.SearchManager
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.BaseColumns
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Calendar

/**
 * The search box on the Android TV home screen asks this provider for matches (res/xml/searchable.xml). A result opens
 * the film's or series' page, or tunes the channel, through a kstream://open/<type>/<id> link that MainActivity reads.
 * The manifest lets only the system's search app read it.
 *
 * Checked on 2026-12-01: asked directly, the provider answers (films, series, channels, about 1.2 s from a cold start) and
 * its links open the right page. But the Google search app on a Mi TV Stick 4K (Android TV 11, Katniss 7.55) listed the
 * app under "Apps for search", switched on, and still never called this provider in four searches, so nothing shows there.
 */
class SearchProvider : ContentProvider() {
    // A query can arrive on a binder thread before Application.onCreate has run, so the provider prepares the stores itself
    override fun onCreate(): Boolean {
        context?.let { Store.init(it.applicationContext ?: it); I18n.init() }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val out = MatrixCursor(COLUMNS)
        val q = (selectionArgs?.firstOrNull() ?: uri.lastPathSegment.orEmpty()).trim()
        if (Store.account == null || q.length < 2 || q == SearchManager.SUGGEST_URI_PATH_QUERY) return out
        val thisYear = Calendar.getInstance().get(Calendar.YEAR)
        runCatching {
            runBlocking {
                withTimeout(5_000) {
                    for ((type, label) in listOf("vod" to "movies", "series" to "series", "live" to "live")) {
                        // Adult titles stay out whenever the parental lock is on: the home screen cannot ask for the PIN
                        Repo.section(type).list(SEARCH, Store.lockAdult, q).take(12).forEach { s ->
                            out.addRow(arrayOf<Any?>(
                                out.count, s.name, t(label), s.icon.ifBlank { null }, "video/mp4",
                                YEAR.find(s.name)?.groupValues?.get(1)?.toInt() ?: thisYear, 0L, if (type == "live") 1 else 0,
                                "kstream://open/$type/${s.id}",
                            ))
                        }
                    }
                }
            }
        }.onFailure { logFailure("search provider", it) }
        return out
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    private companion object {
        /** "Title (2024)": the year the TV's search wants; the catalogue list carries no other. */
        val YEAR = Regex("""\(((?:19|20)\d\d)\)""")
        val COLUMNS = arrayOf(
            BaseColumns._ID, SearchManager.SUGGEST_COLUMN_TEXT_1, SearchManager.SUGGEST_COLUMN_TEXT_2,
            SearchManager.SUGGEST_COLUMN_RESULT_CARD_IMAGE, SearchManager.SUGGEST_COLUMN_CONTENT_TYPE,
            SearchManager.SUGGEST_COLUMN_PRODUCTION_YEAR, SearchManager.SUGGEST_COLUMN_DURATION, SearchManager.SUGGEST_COLUMN_IS_LIVE,
            SearchManager.SUGGEST_COLUMN_INTENT_DATA,
        )
    }
}
