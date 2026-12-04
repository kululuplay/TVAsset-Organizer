package tv.kstream.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.tv.TvContract
import android.media.tv.TvContract.WatchNextPrograms as W
import android.os.Build
import android.provider.BaseColumns
import java.util.concurrent.Executors

/**
 * The "Continue watching" row on the Android TV home screen. One entry per film or series, kept in step with the
 * resume positions in [Store]. Needs Android 8. Fire OS has no such row; a missing TV provider is logged and ignored.
 */
object WatchNext {
    const val EXTRA_TYPE = "open_type"
    const val EXTRA_ID = "open_id"

    private var app: Context? = null
    private val io = Executors.newSingleThreadExecutor() // provider calls stay off the main thread and in order

    fun init(ctx: Context) { app = ctx.applicationContext }

    private fun run(block: (Context) -> Unit) {
        val ctx = app ?: return
        if (Build.VERSION.SDK_INT < 26) return
        io.execute { runCatching { block(ctx) }.onFailure { logFailure("watch next", it) } }
    }

    private fun id(r: Store.Resume) = "${r.type}:${r.id}"

    /** Row of our entry with this id. The provider shows an app only its own rows and does not accept a selection. */
    private fun find(ctx: Context, providerId: String): Long? =
        ctx.contentResolver.query(W.CONTENT_URI, arrayOf(BaseColumns._ID, W.COLUMN_INTERNAL_PROVIDER_ID), null, null, null)?.use { c ->
            var row: Long? = null
            while (row == null && c.moveToNext()) if (c.getString(1) == providerId) row = c.getLong(0)
            row
        }

    fun update(r: Store.Resume) = run { ctx ->
        if (r.type != "vod" && r.type != "series") return@run // catch-up programmes are not offered on the home screen
        val open = Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_TYPE, r.type).putExtra(EXTRA_ID, r.id)
        val v = ContentValues().apply {
            put(W.COLUMN_INTERNAL_PROVIDER_ID, id(r))
            put(W.COLUMN_TYPE, if (r.type == "series") W.TYPE_TV_EPISODE else W.TYPE_MOVIE)
            put(W.COLUMN_WATCH_NEXT_TYPE, W.WATCH_NEXT_TYPE_CONTINUE)
            put(W.COLUMN_TITLE, r.name)
            if (r.label.isNotBlank()) put(W.COLUMN_EPISODE_TITLE, r.label)
            if (r.icon.isNotBlank()) {
                put(W.COLUMN_POSTER_ART_URI, r.icon)
                put(W.COLUMN_POSTER_ART_ASPECT_RATIO, W.ASPECT_RATIO_2_3)
            }
            put(W.COLUMN_LAST_PLAYBACK_POSITION_MILLIS, r.pos.toInt())
            put(W.COLUMN_DURATION_MILLIS, r.dur.toInt())
            put(W.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, r.time)
            put(W.COLUMN_INTENT_URI, open.toUri(Intent.URI_INTENT_SCHEME))
        }
        val row = find(ctx, id(r))
        if (row == null) ctx.contentResolver.insert(W.CONTENT_URI, v)
        else ctx.contentResolver.update(TvContract.buildWatchNextProgramUri(row), v, null, null)
        if (BuildConfig.DEBUG) android.util.Log.d("Kstream", "watch next: ${if (row == null) "added" else "updated"} ${id(r)} at ${r.pos / 1000} s")
    }

    fun remove(r: Store.Resume) = run { ctx ->
        find(ctx, id(r))?.let { ctx.contentResolver.delete(TvContract.buildWatchNextProgramUri(it), null, null) }
        if (BuildConfig.DEBUG) android.util.Log.d("Kstream", "watch next: removed ${id(r)}")
    }

    /** Sign-out: every row of ours. */
    fun clear() = run { ctx -> ctx.contentResolver.delete(W.CONTENT_URI, null, null) }
}
