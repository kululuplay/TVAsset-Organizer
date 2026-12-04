package tv.kstream.app.kululu.playback

import androidx.media3.common.Player
import tv.kstream.app.kululu.playback.core.PlaybackContentIdentity
import tv.kstream.app.kululu.playback.core.PlaybackContentKind
import tv.kstream.app.kululu.playback.core.PlaybackMonotonicClock
import tv.kstream.app.kululu.playback.core.PlaybackQoeRecorder
import tv.kstream.app.kululu.playback.core.PlaybackVideoCodec
import tv.kstream.app.kululu.playback.core.PlaybackVideoDecoder
import tv.kstream.app.kululu.playback.core.PlaybackVideoFormat

/** The app's own measuring code on a clock the test moves: tracker, runtime and recorder as the player screens use them. */
internal class Rig(private val epochBase: Long = System.currentTimeMillis()) {
    var elapsed = 0L
    /** One envelope the runtime asked for: its rows, the incident of an incident window, and when. */
    class Capture(val rows: List<Map<String, Any>>, val incident: Map<String, Any>?, val atEpochMs: Long)
    val captures = mutableListOf<Capture>()
    val runtime = PlaybackQoeRuntime(PlaybackQoeRecorder(clock = PlaybackMonotonicClock { elapsed }), { elapsed }, { epochBase + elapsed }) { rows, incident ->
        synchronized(captures) { captures += Capture(rows, incident, epochBase + elapsed) }
    }
    val tracker = SessionTracker(runtime) { elapsed }

    /** The open session as the next snapshot would carry it. */
    fun row(): Map<String, Any> = runtime.supportSnapshot().single()

    /** The closing row of the session that ended last. */
    fun ended(): Map<String, Any> = synchronized(captures) { captures.flatMap { it.rows }.last { it["final"] == true } }

    fun at(ms: Long): Rig { elapsed = ms; return this }

    /** A play request the way the screens make it: begin, then the player is stopped, loaded and started. */
    fun open(content: PlayContent) {
        tracker.begin(content, playWhenReady = true)
        tracker.state(Player.STATE_IDLE, playWhenReady = true, hasVideo = false)
        tracker.state(Player.STATE_BUFFERING, playWhenReady = true, hasVideo = false)
    }

    /** First picture and ready, [ms] after now. */
    fun picture(ms: Long = 0) {
        elapsed += ms
        tracker.firstFrame(elapsed)
        ready()
    }

    fun ready() = tracker.state(Player.STATE_READY, playWhenReady = true, hasVideo = true)
    fun buffering() = tracker.state(Player.STATE_BUFFERING, playWhenReady = true, hasVideo = true)
    fun idle() = tracker.state(Player.STATE_IDLE, playWhenReady = true, hasVideo = true)

    fun frames(rendered: Long, dropped: Long = 0, run: Int = 1) = tracker.observe("exo-$run", rendered, dropped, 4_000, false, HD)

    companion object {
        // user and pass are the placeholders of the secret scan; no real line is involved
        fun channel(id: Int = 42, radio: Boolean = false, title: String = "Channel $id"): PlayContent {
            val kind = if (radio) PlaybackContentKind.RADIO else PlaybackContentKind.LIVE_TV
            val url = "https://example.test/live/user/pass/$id.ts"
            return PlayContent(kind, transportOf(url), title, PlaybackContentIdentity.forStream(url, kind))
        }

        fun film(id: Int = 7): PlayContent {
            val url = "https://example.test/movie/user/pass/$id.mkv"
            return PlayContent(PlaybackContentKind.VOD_MOVIE, transportOf(url), "Film $id", PlaybackContentIdentity.forStream(url, PlaybackContentKind.VOD_MOVIE))
        }

        val HD = PlaybackVideoFormat(PlaybackVideoCodec.H264, PlaybackVideoDecoder.HARDWARE, 1920, 1080, 29.97f)
    }
}
