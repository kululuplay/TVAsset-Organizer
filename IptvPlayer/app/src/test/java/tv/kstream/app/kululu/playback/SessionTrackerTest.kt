package tv.kstream.app.kululu.playback

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.kstream.app.kululu.playback.core.FailureSignal
import tv.kstream.app.kululu.playback.core.PlaybackContentKind
import tv.kstream.app.kululu.playback.core.PlaybackEndReason
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackFailureClassifier
import tv.kstream.app.kululu.playback.core.PlaybackTransportKind

/** What the player screens do, as events, against the real recorder: what becomes a session, a stall, a failure, an end. */
class SessionTrackerTest {
    private val reset = PlaybackFailureClassifier.classify(FailureSignal.Network(FailureSignal.NetworkKind.RESET), PlaybackFailure.Phase.PLAYBACK)

    @Test fun `a tuned channel is one session on the one engine with its start times`() {
        val rig = Rig()
        rig.open(Rig.channel(42, title = "Das Erste HD"))
        assertEquals("STARTING", rig.row()["state"])
        rig.at(800).tracker.firstFrame(800)
        rig.at(1_000).ready()
        val row = rig.row()
        assertEquals("PLAYING", row["state"])
        assertEquals(800L, row["time_to_first_frame_ms"])
        assertEquals(1_000L, row["time_to_ready_ms"])
        assertEquals("LIVE_TV", row["content_kind"])
        assertEquals("Das Erste HD", row["content_label"])
        assertEquals("MPEG_TS", row["transport"])
        assertEquals("EXO_PLAYER", row["initial_engine"])
        assertEquals("EXO_PLAYER", row["final_engine"])
        assertEquals(0, row["engine_switch_count"])
        assertEquals(0, row["rebuffer_count"])
        assertEquals(false, row["final"])
        // the same channel has the same key on every device and in the old app
        assertEquals(Rig.channel(42).key, row["content_key"])
        assertEquals(64, (row["content_key"] as String).length)
    }

    @Test fun `loading after the first picture is a stall and loading before it is not`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.at(3_000).buffering() // still the start
        rig.picture()
        assertEquals(0, rig.row()["rebuffer_count"])
        rig.at(10_000).buffering()
        assertEquals("BUFFERING", rig.row()["state"])
        rig.at(12_500).ready()
        assertEquals(1, rig.row()["rebuffer_count"])
        assertEquals(2_500L, rig.row()["rebuffer_duration_ms"])
        assertEquals("PLAYING", rig.row()["state"])
    }

    @Test fun `loading a seek asked for is not a stall, in a film`() {
        val rig = Rig()
        rig.open(Rig.film())
        rig.tracker.seek(idle = true) // the resume position, set before loading
        rig.picture(900)
        repeat(5) {
            rig.tracker.seek(idle = false)
            rig.buffering()
            rig.elapsed += 2_000
            rig.ready()
        }
        assertEquals(0, rig.row()["rebuffer_count"])
        assertEquals(0L, rig.row()["rebuffer_duration_ms"])
        // a stall that is nobody's seek still counts
        rig.buffering()
        rig.elapsed += 4_000
        rig.ready()
        assertEquals(1, rig.row()["rebuffer_count"])
        assertEquals(4_000L, rig.row()["rebuffer_duration_ms"])
        // and a seek during a stall ends the stall there
        rig.buffering()
        rig.elapsed += 1_000
        rig.tracker.seek(idle = false)
        rig.elapsed += 9_000
        rig.ready()
        assertEquals(2, rig.row()["rebuffer_count"])
        assertEquals(5_000L, rig.row()["rebuffer_duration_ms"])
        // while a seek loads, a picture that stands still is no freeze either
        rig.frames(100)
        rig.tracker.seek(idle = false)
        rig.buffering()
        repeat(5) {
            rig.elapsed += 2_000
            rig.frames(100)
        }
        assertEquals(false, rig.row()["frames_known"])
        assertFalse(rig.row().containsKey("last_frame_age_ms"))
        rig.ready()
        rig.frames(130)
        assertEquals(130L, rig.row()["rendered_frames"])
        assertEquals(0L, rig.row()["last_frame_age_ms"])
    }

    @Test fun `a zap replaces the session and its loading is a start, not a stall`() {
        val rig = Rig()
        rig.open(Rig.channel(1))
        rig.picture(700)
        val first = rig.row()["session_id"]
        rig.at(60_000).open(Rig.channel(2))
        val ended = rig.ended()
        assertEquals(first, ended["session_id"])
        assertEquals("REPLACED", ended["end_reason"])
        assertEquals("ENDED", ended["state"])
        assertEquals(0, ended["rebuffer_count"])
        assertEquals(60_000L, ended["session_duration_ms"])
        val next = rig.row()
        assertNotEquals(first, next["session_id"])
        assertEquals("STARTING", next["state"])
        rig.picture(400)
        assertEquals(400L, rig.row()["time_to_first_frame_ms"])
        assertEquals(0, rig.row()["rebuffer_count"])
    }

    @Test fun `a frame of the channel before, reported late, is not the first frame of this one`() {
        val rig = Rig().at(10_000)
        rig.open(Rig.channel())
        rig.tracker.firstFrame(9_990)
        assertFalse(rig.row().containsKey("time_to_first_frame_ms"))
        assertEquals("STARTING", rig.row()["state"])
        rig.at(10_600).tracker.firstFrame(10_600)
        assertEquals(600L, rig.row()["time_to_first_frame_ms"])
    }

    @Test fun `an error the app recovers from stays in the session as a failure and a stall`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.picture(500)
        rig.frames(250)
        rig.at(20_000).tracker.error(reset, playWhenReady = true)
        rig.idle()
        assertEquals("CONNECTION_RESET", rig.row()["failure_codes"])
        assertEquals("PLAYBACK", rig.row()["failure_phases"])
        assertEquals("BUFFERING", rig.row()["state"])
        assertEquals("H264", rig.row()["video_codec"]) // nothing is reopened yet
        rig.at(21_500).buffering() // the app's retry: a new connection and a new decoder
        assertFalse(rig.row().containsKey("video_codec"))
        assertEquals(false, rig.row()["frames_known"])
        rig.at(23_000).ready()
        rig.frames(40, run = 2)
        val row = rig.row()
        assertEquals("PLAYING", row["state"])
        assertEquals(false, row["final"])
        assertEquals("CONNECTION_RESET", row["failure_codes"])
        assertEquals(1, row["rebuffer_count"])
        assertEquals(3_000L, row["rebuffer_duration_ms"])
        assertEquals(290L, row["rendered_frames"]) // both decoders' frames, none twice
        assertEquals(0, row["engine_switch_count"])
    }

    @Test fun `the error text ends the session as fatal and keeps what was measured`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.picture(500)
        rig.frames(250)
        val denied = PlaybackFailureClassifier.classify(FailureSignal.Http(403), rig.tracker.phase)
        rig.at(9_000).tracker.error(denied, playWhenReady = true)
        rig.idle()
        rig.tracker.end(PlaybackEndReason.FATAL_FAILURE)
        val ended = rig.ended()
        assertEquals("FATAL_FAILURE", ended["end_reason"])
        assertEquals("FAILED", ended["state"])
        assertEquals("HTTP_FORBIDDEN", ended["failure_codes"])
        assertEquals("403", ended["failure_http_statuses"])
        assertEquals("H264", ended["video_codec"])
        assertEquals("HARDWARE", ended["video_decoder"])
        assertEquals(1080, ended["video_height"])
        assertEquals(250L, ended["rendered_frames"])
        assertTrue(rig.runtime.supportSnapshot().isEmpty())
    }

    @Test fun `a failure before the first picture is a startup failure`() {
        val rig = Rig()
        rig.open(Rig.film())
        assertEquals(PlaybackFailure.Phase.STARTUP, rig.tracker.phase)
        rig.picture(300)
        assertEquals(PlaybackFailure.Phase.PLAYBACK, rig.tracker.phase)
    }

    @Test fun `a watchdog failure is recorded without ending or stalling the session by itself`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.picture(500)
        rig.tracker.failure(PlaybackFailureClassifier.classify(FailureSignal.Output(PlaybackFailure.Component.VIDEO), rig.tracker.phase))
        assertEquals("VIDEO_OUTPUT_FAILED", rig.row()["failure_codes"])
        assertEquals("VIDEO", rig.row()["failure_components"])
        assertEquals("PLAYING", rig.row()["state"])
        // the app reopens the stream: stop, load again
        rig.idle()
        rig.buffering()
        rig.at(4_000).ready()
        assertEquals(1, rig.row()["rebuffer_count"])
    }

    @Test fun `a source that fails on every attempt is recorded in full but written to disk as a few envelopes`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.picture(500)
        val before = rig.captures.size
        repeat(20) { // opens, dies, the app retries
            rig.elapsed += 1_600
            rig.tracker.error(reset, playWhenReady = true)
            rig.idle()
            rig.buffering()
            rig.ready()
        }
        val row = rig.row()
        assertEquals(8, (row["failure_codes"] as String).split(',').size)
        assertEquals(12, row["discarded_failure_count"])
        assertEquals(20, row["rebuffer_count"])
        // 32 seconds of failures: the incident window that opens at the first, then one envelope per ten seconds
        assertTrue("${rig.captures.size - before} envelopes", rig.captures.size - before <= 5)
    }

    @Test fun `a channel the server closes reconnects inside the session, and a closing loop is not a flood`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.picture(500)
        repeat(50) { // the source closes every connection at once
            rig.elapsed += 60
            rig.tracker.state(Player.STATE_ENDED, playWhenReady = true, hasVideo = true)
            rig.tracker.seek(idle = false) // the app: seekToDefaultPosition
            rig.buffering()
        }
        val row = rig.row()
        assertEquals("END_OF_STREAM", row["failure_codes"])
        assertEquals("BUFFERING", row["state"]) // on a channel nobody asked for that seek: it is a stall
        assertEquals(1, row["rebuffer_count"])
        rig.elapsed += 5_000
        rig.tracker.state(Player.STATE_ENDED, playWhenReady = true, hasVideo = true)
        assertEquals("END_OF_STREAM,END_OF_STREAM", rig.row()["failure_codes"])
    }

    @Test fun `a film that plays to its end is completed and one the viewer leaves is stopped by the user`() {
        val rig = Rig()
        rig.open(Rig.film(1))
        rig.picture(500)
        rig.at(5_400_000).tracker.state(Player.STATE_ENDED, playWhenReady = true, hasVideo = true)
        assertEquals("COMPLETED", rig.ended()["end_reason"])
        assertNull(rig.tracker.session)
        rig.tracker.release() // the screen goes after the end: no second ending
        assertEquals(1, rig.captures.flatMap { it.rows }.count { it["final"] == true })

        val other = Rig()
        other.open(Rig.film(2))
        other.picture(500)
        other.tracker.release()
        assertEquals("USER_STOP", other.ended()["end_reason"])
    }

    @Test fun `pause is paused time, not a stall and not a freeze`() {
        val rig = Rig()
        rig.open(Rig.film())
        rig.picture(500)
        rig.tracker.playWhenReady(false, idle = false)
        assertEquals("PAUSED", rig.row()["state"])
        rig.elapsed += 30_000
        rig.tracker.playWhenReady(true, idle = false)
        assertEquals("PLAYING", rig.row()["state"])
        assertEquals(30_000L, rig.row()["paused_duration_ms"])
        assertEquals(0, rig.row()["rebuffer_count"])
    }

    @Test fun `the app leaving the screen ends the session, and a viewer who returns and plays gets a new one`() {
        val rig = Rig()
        rig.open(Rig.film())
        rig.picture(500)
        val first = rig.row()["session_id"]
        rig.at(600_000).tracker.playWhenReady(false, idle = false) // the app pauses on its way out
        rig.tracker.end(PlaybackEndReason.BACKGROUND)
        assertEquals("BACKGROUND", rig.ended()["end_reason"])
        assertTrue(rig.runtime.supportSnapshot().isEmpty())
        // back in the app, still paused: nothing plays, nothing is measured
        rig.at(900_000)
        assertNull(rig.tracker.session)
        rig.tracker.playWhenReady(true, idle = false)
        rig.tracker.playing()
        val row = rig.row()
        assertNotEquals(first, row["session_id"])
        assertEquals(Rig.film().key, row["content_key"])
        assertEquals("PLAYING", row["state"])
        assertEquals(0L, row["time_to_first_frame_ms"]) // the film was never closed: its picture is there at once
    }

    @Test fun `a channel that failed is measured again when the app comes back and reconnects, a film that failed is not`() {
        val rig = Rig()
        rig.open(Rig.channel())
        rig.tracker.error(reset, playWhenReady = true)
        rig.tracker.end(PlaybackEndReason.FATAL_FAILURE)
        rig.tracker.end(PlaybackEndReason.BACKGROUND) // nothing open: nothing ends twice
        assertEquals(1, rig.captures.flatMap { it.rows }.count { it["final"] == true })
        rig.tracker.playWhenReady(true, idle = false) // the app on return: seek to the live edge, prepare, play
        assertEquals("STARTING", rig.row()["state"])

        val film = Rig()
        film.open(Rig.film())
        film.tracker.error(reset, playWhenReady = true)
        film.tracker.end(PlaybackEndReason.FATAL_FAILURE)
        film.tracker.playWhenReady(false, idle = true)
        film.tracker.playWhenReady(true, idle = true) // the viewer presses play on the error text
        assertNull(film.tracker.session)
    }

    @Test fun `radio, and a channel without a picture, start with their sound`() {
        val radio = Rig()
        radio.open(Rig.channel(radio = true))
        radio.at(1_200).tracker.state(Player.STATE_READY, playWhenReady = true, hasVideo = true) // a station may carry a still picture
        assertEquals("RADIO", radio.row()["content_kind"])
        assertEquals("PLAYING", radio.row()["state"])
        assertEquals(1_200L, radio.row()["time_to_first_frame_ms"])

        val soundOnly = Rig()
        soundOnly.open(Rig.channel())
        soundOnly.at(900).tracker.state(Player.STATE_READY, playWhenReady = true, hasVideo = false)
        assertEquals("PLAYING", soundOnly.row()["state"])

        val picture = Rig()
        picture.open(Rig.channel())
        picture.at(900).ready() // sound is ready, the picture is not: still starting
        assertEquals("STARTING", picture.row()["state"])
    }

    @Test fun `source timing is that of the first request of the first attempt only`() {
        val rig = Rig()
        val request = Any()
        rig.open(Rig.channel())
        rig.at(50).tracker.transferInitializing(request, network = true)
        rig.at(150).tracker.transferStart(request, network = true)
        rig.at(200).tracker.transferBytes(request, network = true, bytes = 188)
        rig.at(1_000).tracker.firstFrame(1_000)
        rig.ready()
        rig.frames(10)
        val row = rig.row()
        assertEquals(100L, row["source_open_ms"])
        assertEquals(200L, row["time_to_first_byte_ms"])
        assertEquals(800L, row["first_byte_to_first_frame_ms"])
        assertEquals("INITIAL_ATTEMPT", row["source_timing_scope"])

        // a second request before the first picture (a playlist and then its segments): no single request to time
        val hls = Rig()
        hls.open(Rig.channel())
        hls.at(50).tracker.transferInitializing(request, network = true)
        hls.at(150).tracker.transferStart(request, network = true)
        hls.at(160).tracker.transferInitializing(Any(), network = true)
        hls.at(1_000).tracker.firstFrame(1_000)
        hls.ready()
        hls.frames(10)
        assertFalse(hls.row().containsKey("source_open_ms"))
        assertFalse(hls.row().containsKey("source_timing_scope"))
    }

    @Test fun `the transport is read from the file extension alone`() {
        assertEquals(PlaybackTransportKind.MPEG_TS, transportOf("https://example.test/live/user/pass/42.ts"))
        assertEquals(PlaybackTransportKind.HLS, transportOf("https://example.test/timeshift/user/pass/60/2026-12-01:20-00/42.m3u8"))
        assertEquals(PlaybackTransportKind.HLS, transportOf("https://example.test/live/user/pass/42.M3U8?x=1"))
        assertEquals(PlaybackTransportKind.PROGRESSIVE, transportOf("https://example.test/movie/user/pass/7.mkv"))
        assertEquals(PlaybackTransportKind.UNKNOWN, transportOf(null))
        assertEquals(PlaybackContentKind.VOD_MOVIE, Rig.film().kind)
    }
}
