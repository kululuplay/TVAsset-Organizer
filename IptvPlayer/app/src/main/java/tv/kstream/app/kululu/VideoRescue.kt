package tv.kstream.app.kululu

import android.content.Context
import android.os.Build
import kotlinx.coroutines.runBlocking
import tv.kstream.app.BuildConfig

/**
 * What the live player does when the picture freezes or the video decoder fails.
 *
 * 2.0.0 in the field (support desk, 5 Dec 2026): on the MediaTek 4K Fire TV sticks the hardware H.264 decoder stops giving
 * frames while the sound plays on, or fails, again and again on every channel (29 sticks, 168 sessions in 70 hours; 4 on
 * all other devices in 170 hours). The old app moved such a device to its second player. This one has none, so H.264 moves
 * to the platform's software decoder instead: on those sticks at the first trouble and until the app is closed, elsewhere
 * on the second trouble within ten minutes and for that channel only.
 * shortcut: the cause inside the hardware decoder is not known; once a report from such a stick names it, fix that instead.
 */
object VideoRescue {
    enum class Step { REOPEN, SOFTWARE, GIVE_UP }

    private val FREEZING = setOf("AFTKA", "AFTKM", "AFTKRT", "AFTMA08C15")

    /** Read by the decoder choice of the live player (buildPlayer). */
    @Volatile var software = false
        private set
    private var lastAt = 0L // time of the previous trouble, 0 for none

    /** A channel was tuned: each one gets its own tries, except on the sticks where the trouble is the device's. */
    @Synchronized
    fun tuned(model: String = Build.MODEL) {
        if (model in FREEZING) return
        software = false
        lastAt = 0L
    }

    /** [nowMs] on a clock that never jumps. GIVE_UP: the software decoder was in use and froze again within a minute. */
    @Synchronized
    fun next(nowMs: Long, model: String = Build.MODEL): Step {
        val since = if (lastAt == 0L) Long.MAX_VALUE else nowMs - lastAt
        lastAt = nowMs
        return when {
            software -> if (since < 60_000) Step.GIVE_UP else Step.REOPEN
            model in FREEZING || since < 600_000 -> { software = true; Step.SOFTWARE }
            else -> Step.REOPEN
        }
    }

    /**
     * One automatic report per installed version when the hardware decoder is given up, and one when the player's thread
     * hangs ([hung]): the log then holds what the decoder said, from a device nobody can attach a cable to.
     * shortcut: a failed upload is not tried again; the playback measurements still show the switch.
     */
    fun report(context: Context, step: Step, hung: Boolean = false) {
        if (step == Step.REOPEN) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("video_rescue", Context.MODE_PRIVATE)
        val key = (if (hung) "hung_" else "reported_") + BuildConfig.VERSION_CODE
        val what = if (hung) "oynatıcı yanıt vermiyor" else "görüntü dondu, $step"
        if (prefs.getBoolean(key, false)) return
        prefs.edit().putBoolean(key, true).apply()
        Thread {
            runCatching {
                runBlocking {
                    SupportClient.uploadDiagnostic(
                        app, "Otomatik rapor: $what (${Build.MODEL})", AppLog.recentText(), mapOf("engine" to "media3"),
                    )
                }
            }
        }.apply { isDaemon = true; name = "video-rescue-report"; start() }
    }
}
