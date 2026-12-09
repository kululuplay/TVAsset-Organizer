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
 *
 * 2.0.1 in the field (5-6 Dec 2026): on such a stick the software decoder played 720 lines for three hours without a
 * dropped frame, and showed 7 of 30 and of 60 frames a second at 1080 lines. So it is measured: a software decoder that
 * drops more than it shows ([slow]) hands that picture size back to the hardware decoder, which is then reopened at each
 * trouble.
 *
 * 2.0.2 in the field (6 Dec 2026, DAZN and beIN match evenings): on those sticks the software decoder failed too
 * (IllegalStateException within 10-20 s at 1080 lines), and a decoder error arrives after the player has dropped its
 * video format, so its height was read as 0 and the hardware decoder of a "too slow" picture counted as software in
 * use: the second trouble within a minute ended the channel with the unsupported-format text (46 hours of live TV on 21
 * such sticks: 44 sessions ended in an error text, on 13 sticks). A reopen brings the picture back, the text does not, so
 * those sticks never give up: a software decoder in trouble again within a minute hands that picture size to the
 * hardware decoder instead.
 * The same sticks played 1080 lines on the hardware decoder for 7 hours that day without one error in app 1.6.5, which
 * reads live TS with media3 1.11.1 and FLAG_DETECT_ACCESS_UNITS | FLAG_ALLOW_NON_IDR_KEYFRAMES.
 * shortcut: the cause inside the hardware decoder is not known; 2.0.4 feeds it as 1.6.5 does (tsLikeApp165 in
 * PlayerScreen.kt), not tested on such a stick: the field data after that release decides.
 */
object VideoRescue {
    enum class Step { REOPEN, SOFTWARE, GIVE_UP }

    private val FREEZING = setOf("AFTKA", "AFTKM", "AFTKRT", "AFTMA08C15")

    @Volatile var software = false
        private set
    @Volatile private var slowFrom = Int.MAX_VALUE // pictures this tall or taller were too much for the software decoder
    private var lastAt = 0L // time of the previous trouble, 0 for none

    /** One of the four sticks above: the live player reads TS as app 1.6.5 does there (tsLikeApp165 in PlayerScreen.kt). */
    fun freezing(model: String = Build.MODEL): Boolean = model in FREEZING

    /** The decoder choice of the live player (PlayerScreen.kt): software first for a picture [lines] high? */
    fun softwareFor(lines: Int): Boolean = software && lines < slowFrom

    /** The software decoder could not keep up at [lines]: until the app is closed it gets no picture this tall again. */
    fun slow(lines: Int) { if (lines > 0) slowFrom = minOf(slowFrom, lines) }

    internal fun forget() { software = false; slowFrom = Int.MAX_VALUE; lastAt = 0L } // tests

    /** A channel was tuned: each one gets its own tries, except on the sticks where the trouble is the device's. */
    @Synchronized
    fun tuned(model: String = Build.MODEL) {
        if (model in FREEZING) return
        software = false
        lastAt = 0L
    }

    /**
     * [nowMs] on a clock that never jumps, [lines] the height of the picture (0: not known). GIVE_UP: the software decoder was
     * in use and froze again within a minute; never on the freezing sticks. A picture the software decoder is too slow for gets a fresh hardware decoder:
     * on the freezing sticks every time, a short freeze now and then beats no picture; elsewhere GIVE_UP at the second
     * trouble within a minute, as before 2.0.1.
     */
    @Synchronized
    fun next(nowMs: Long, model: String = Build.MODEL, lines: Int = 0): Step {
        val since = if (lastAt == 0L) Long.MAX_VALUE else nowMs - lastAt
        lastAt = nowMs
        return when {
            lines >= slowFrom -> if (model in FREEZING || since >= 60_000) Step.REOPEN else Step.GIVE_UP
            software && model in FREEZING -> { if (since < 60_000) slow(lines); Step.REOPEN }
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
