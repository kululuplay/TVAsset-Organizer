package tv.kstream.app.kululu.playback

import androidx.media3.common.Player
import tv.kstream.app.kululu.playback.core.FailureSignal
import tv.kstream.app.kululu.playback.core.PlaybackContentKind
import tv.kstream.app.kululu.playback.core.PlaybackEndReason
import tv.kstream.app.kululu.playback.core.PlaybackEngineKind
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackFailureClassifier
import tv.kstream.app.kululu.playback.core.PlaybackObservation
import tv.kstream.app.kululu.playback.core.PlaybackSessionId
import tv.kstream.app.kululu.playback.core.PlaybackStartupClock
import tv.kstream.app.kululu.playback.core.PlaybackTransportKind
import tv.kstream.app.kululu.playback.core.PlaybackVideoFormat
import java.util.Locale

/** What a play request asked for. [label] is the title as shown; it is reduced to a safe label before it is stored. */
internal class PlayContent(val kind: PlaybackContentKind, val transport: PlaybackTransportKind, val label: String?, val key: String?) {
    val live get() = kind == PlaybackContentKind.LIVE_TV || kind == PlaybackContentKind.RADIO
}

/** Only the file extension of the address is read. */
internal fun transportOf(url: String?): PlaybackTransportKind {
    val path = url.orEmpty().substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
    return when {
        path.endsWith(".m3u8") -> PlaybackTransportKind.HLS
        path.endsWith(".mpd") -> PlaybackTransportKind.DASH
        path.endsWith(".ts") -> PlaybackTransportKind.MPEG_TS
        path.isNotBlank() -> PlaybackTransportKind.PROGRESSIVE
        else -> PlaybackTransportKind.UNKNOWN
    }
}

/**
 * Turns what one player does into playback sessions: one per play request. It knows no player class beyond the state
 * numbers, so the rules can be tested; [PlayerProbe] feeds it. Everything is called on the player's thread, except the
 * three transfer calls, which come from loader threads.
 *
 * A session ends REPLACED by the next play request, COMPLETED at the end of a film, FATAL_FAILURE when the app shows
 * its error text, BACKGROUND when the app leaves the screen and USER_STOP when the player is released. After
 * BACKGROUND, and after a fatal error on a channel, the player may play again without a new request (the viewer comes
 * back): that opens a new session for the same content.
 */
internal class SessionTracker(private val runtime: PlaybackQoeRuntime, private val clock: () -> Long) {
    private val startup = PlaybackStartupClock(clock)
    private var content: PlayContent? = null
    var session: PlaybackSessionId? = null
        private set
    /** Called when a session opens, so the owner can start sampling. */
    var onOpen: () -> Unit = {}

    private var openedAt = 0L
    private var loading = false      // the player has begun to load for this session
    private var stopped = false      // ... and has stopped since: the next loading is a restart with a fresh decoder
    private var shown = false        // a first picture (or, without video, first sound) has been counted
    private var seeking = false      // loading that a seek of the viewer asked for: not a stall
    private var prepared = false     // the session opened on a player that already held this content
    private var resumable = false    // the session ended without the viewer asking; playing again opens a new one
    private val failedAt = HashMap<PlaybackFailure.Code, Long>()

    val phase: PlaybackFailure.Phase get() = if (shown) PlaybackFailure.Phase.PLAYBACK else PlaybackFailure.Phase.STARTUP

    /** A play request: a channel tuned, a film, an episode or a catch-up programme opened. What played before is REPLACED. */
    fun begin(next: PlayContent, playWhenReady: Boolean) {
        end(PlaybackEndReason.REPLACED)
        content = next
        open(playWhenReady, idle = true)
    }

    private fun open(playWhenReady: Boolean, idle: Boolean) {
        val c = content ?: return
        resumable = false; shown = false; seeking = false; stopped = false
        failedAt.clear()
        loading = !idle; prepared = !idle
        openedAt = clock()
        val id = runtime.start(c.kind, PlaybackEngineKind.EXO_PLAYER, c.transport, c.label, c.key)
        session = id
        // Source timing is that of opening the content. A player that already holds it only fetches more of it.
        if (idle) startup.reset() else startup.stop()
        if (!playWhenReady) runtime.setPaused(id, true)
        onOpen()
    }

    fun state(state: Int, playWhenReady: Boolean, hasVideo: Boolean) {
        val id = session ?: return
        when (state) {
            Player.STATE_BUFFERING -> {
                if (stopped) {
                    // Reopened after an error or by a watchdog: counters, format and source timing of the first attempt no longer apply
                    stopped = false
                    runtime.resetOutputEvidence(id)
                    startup.stop()
                }
                loading = true
                stall(id, playWhenReady)
            }
            Player.STATE_READY -> {
                loading = true; seeking = false
                runtime.markReady(id)
                // Radio, or a channel without a picture: sound is all there is to wait for
                if (content?.kind == PlaybackContentKind.RADIO || !hasVideo) frame(id)
                runtime.setRebuffering(id, false)
            }
            Player.STATE_ENDED ->
                if (content?.live != true) end(PlaybackEndReason.COMPLETED)
                // A channel "ends" when the server closes the connection, and the app connects again at once. A source that
                // closes every connection would repeat this many times a second: one failure per five seconds says the same.
                else failure(PlaybackFailureClassifier.classify(FailureSignal.Network(FailureSignal.NetworkKind.END_OF_STREAM), PlaybackFailure.Phase.PLAYBACK), 5_000)
            Player.STATE_IDLE -> if (loading) stopped = true
        }
    }

    /** Loading shows as a stall only after the first picture, while the viewer wants it to play and did not ask for it with a seek. */
    private fun stall(id: PlaybackSessionId, playWhenReady: Boolean) {
        if (playWhenReady && !seeking) runtime.setRebuffering(id, true)
    }

    private fun frame(id: PlaybackSessionId) {
        if (shown) return
        shown = true
        runtime.markFirstFrame(id)
    }

    /** [renderTimeMs] on the same clock as [clock]. A frame of what played before the request can be reported late. */
    fun firstFrame(renderTimeMs: Long) {
        val id = session ?: return
        if (renderTimeMs < openedAt) return
        startup.firstFrame(renderTimeMs)
        frame(id)
    }

    /** Playback is running. For a session opened on a player that already held the content this is the first picture. */
    fun playing() {
        val id = session ?: return
        if (!prepared) return
        runtime.markReady(id)
        frame(id)
    }

    fun playWhenReady(value: Boolean, idle: Boolean) {
        val id = session
        if (id == null) {
            if (value && resumable) open(playWhenReady = true, idle = idle)
            return
        }
        runtime.setPaused(id, !value)
        if (!value) startup.interruptBeforeFirstFrame()
    }

    /** The position jumped because somebody asked: the viewer in a film, the app itself on a channel (it reconnects). */
    fun seek(idle: Boolean) {
        val id = session ?: return
        if (!idle) startup.interruptBeforeFirstFrame()
        if (content?.live == false) {
            seeking = true
            runtime.setRebuffering(id, false)
        }
    }

    /** The player stopped with an error. The picture stands still from here, whether the app tries again or gives up. */
    fun error(failure: PlaybackFailure, playWhenReady: Boolean) {
        val id = session ?: return
        runtime.recordFailure(id, failure)
        stall(id, playWhenReady)
    }

    /** A failure the app saw without an error of the player. A repeat of the same code within [atMostEveryMs] is not recorded again. */
    fun failure(failure: PlaybackFailure, atMostEveryMs: Long = 0) {
        val id = session ?: return
        val now = clock()
        val last = failedAt[failure.code]
        if (last != null && now - last < atMostEveryMs) return
        failedAt[failure.code] = now
        runtime.recordFailure(id, failure)
    }

    fun observe(source: String, rendered: Long?, dropped: Long?, bufferMs: Long, paused: Boolean, video: PlaybackVideoFormat?) {
        // While a seek loads, the picture stands still because the viewer asked: the frame counters are no evidence of a freeze
        val counted = !seeking
        runtime.observe(
            session ?: return,
            PlaybackObservation(source, rendered.takeIf { counted }, dropped.takeIf { counted }, bufferMs, paused, video, startup.snapshot()),
        )
    }

    fun end(reason: PlaybackEndReason) {
        val id = session ?: return
        session = null
        transfer = null
        startup.stop()
        resumable = reason == PlaybackEndReason.BACKGROUND || (reason == PlaybackEndReason.FATAL_FAILURE && content?.live == true)
        runtime.finish(id, reason)
    }

    /** The player is gone: the viewer left the screen. */
    fun release() {
        end(PlaybackEndReason.USER_STOP)
        content = null
        resumable = false
    }

    // ---- Source timing of the first request (loader threads) ----

    private class Transfer(val source: Any, val owner: Long, val token: Long)
    @Volatile private var transfer: Transfer? = null

    fun transferInitializing(source: Any, network: Boolean) {
        val owner = startup.generation()
        startup.initializing(owner, network)?.let { transfer = Transfer(source, owner, it) }
    }

    fun transferStart(source: Any, network: Boolean) {
        val t = transfer ?: return
        if (network && t.source === source) startup.opened(t.owner, t.token)
    }

    fun transferBytes(source: Any, network: Boolean, bytes: Int) {
        val t = transfer ?: return
        if (!network || t.source !== source || bytes <= 0) return
        startup.bytes(t.owner, t.token, bytes)
        transfer = null // the first byte is the last thing wanted from this request
    }
}
