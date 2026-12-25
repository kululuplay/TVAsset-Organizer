@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tv.kstream.app.kululu.playback

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import tv.kstream.app.kululu.playback.core.AudioFailureEvidence
import tv.kstream.app.kululu.playback.core.FailureSignal
import tv.kstream.app.kululu.playback.core.PlaybackEndReason
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackFailureClassifier
import tv.kstream.app.kululu.playback.core.PlaybackVideoCodec
import tv.kstream.app.kululu.playback.core.PlaybackVideoDecoder
import tv.kstream.app.kululu.playback.core.PlaybackVideoFormat
import java.util.Locale

/**
 * Listens to one player and reports what it does to a [SessionTracker]. It only listens: it never asks the player to do
 * anything, and an error in here must never reach the player (every callback is fenced).
 */
internal class PlayerProbe(
    private val player: ExoPlayer, runtime: PlaybackQoeRuntime, private val onReleased: () -> Unit,
) : AnalyticsListener, TransferListener {
    private val tracker = SessionTracker(runtime, SystemClock::elapsedRealtime)
    private val handler = Handler(Looper.getMainLooper())

    private var stale: DecoderCounters? = null       // counters of what played before the request, until the player drops them
    private var counters: DecoderCounters? = null
    private var counterRun = 0
    private var videoDecoder: String? = null
    private var videoDecoderKind: Triple<String, String, PlaybackVideoDecoder>? = null
    private var audioCodec = AudioFailureEvidence.Codec.UNKNOWN
    private var audioDecoder = AudioFailureEvidence.Decoder.UNKNOWN
    private var audioOutput = AudioFailureEvidence.OutputMode.PCM

    /** Every two seconds while a session is open, like the old app's sampler: counters and format the player already has. */
    private val tick = object : Runnable {
        override fun run() {
            if (tracker.session == null) return
            quiet(::sample)
            handler.postDelayed(this, 2_000)
        }
    }

    init {
        tracker.onOpen = { handler.removeCallbacks(tick); handler.post(tick) }
    }

    private inline fun quiet(block: () -> Unit) {
        try { block() } catch (_: Exception) { /* Measuring must never affect playback. */ }
    }

    fun begin(content: PlayContent) = quiet {
        stale = player.videoDecoderCounters
        videoDecoder = null
        tracker.begin(content, player.playWhenReady)
    }

    fun end(reason: PlaybackEndReason) = quiet { tracker.end(reason) }

    /**
     * The app's watchdog found the video decoder holding frames it does not give back, and is about to reopen or give up.
     * [clockStood]: the playback clock stood as well, so the frames waited for a sound output that took no sound.
     */
    fun decoderStuck(clockStood: Boolean) = quiet {
        val signal = if (clockStood) {
            FailureSignal.AudioStall(AudioFailureEvidence(audioCodec, audioDecoder, AudioFailureEvidence.SinkEvent.CLOCK_STALL, audioOutput))
        } else FailureSignal.Output(PlaybackFailure.Component.VIDEO)
        tracker.failure(PlaybackFailureClassifier.classify(signal, tracker.phase))
    }

    /**
     * The app counted a burst of audio output errors (four within ten seconds) and reopens the channel, at most once a
     * minute. A stream with holes keeps bursting until then: one failure per ten seconds says the same.
     */
    fun audioBurst() = quiet {
        val evidence = AudioFailureEvidence(audioCodec, audioDecoder, AudioFailureEvidence.SinkEvent.SINK_ERROR, audioOutput)
        tracker.failure(PlaybackFailureClassifier.classify(FailureSignal.AudioStall(evidence), PlaybackFailure.Phase.PLAYBACK), 10_000)
    }

    private fun idle() = player.playbackState == Player.STATE_IDLE

    private fun sample() {
        val now = player.videoDecoderCounters?.takeIf { it !== stale }
        val format = player.videoFormat?.takeIf { now != null }
        if (now !== counters) { counters = now; counterRun++ }
        now?.ensureUpdated()
        tracker.observe(
            source = "exo-$counterRun", rendered = now?.renderedOutputBufferCount?.toLong(), dropped = now?.droppedBufferCount?.toLong(),
            bufferMs = player.totalBufferedDuration,
            // Sound taken away for a moment (a voice assistant) holds the picture too: that is a pause, not a freeze
            paused = !player.playWhenReady || player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
            video = format?.let { PlaybackVideoFormat(PlaybackVideoCodec.from(it.sampleMimeType), decoderKind(it), it.width, it.height, it.frameRate) },
        )
    }

    /** Hardware or software, from the device's own list of decoders for this format. A decoder not in it stays UNKNOWN. */
    private fun decoderKind(format: Format): PlaybackVideoDecoder {
        val name = videoDecoder ?: return PlaybackVideoDecoder.UNKNOWN
        val mime = format.sampleMimeType ?: return PlaybackVideoDecoder.UNKNOWN
        videoDecoderKind?.takeIf { it.first == name && it.second == mime }?.let { return it.third }
        val info = runCatching { MediaCodecUtil.getDecoderInfos(mime, false, false).firstOrNull { it.name == name } }.getOrNull()
        val kind = when {
            info == null -> PlaybackVideoDecoder.UNKNOWN
            info.softwareOnly -> PlaybackVideoDecoder.SOFTWARE
            info.hardwareAccelerated -> PlaybackVideoDecoder.HARDWARE
            else -> PlaybackVideoDecoder.UNKNOWN
        }
        videoDecoderKind = Triple(name, mime, kind)
        return kind
    }

    private fun audioRenderer(error: PlaybackException): Boolean {
        val e = error as? ExoPlaybackException ?: return false
        return e.type == ExoPlaybackException.TYPE_RENDERER && e.rendererIndex >= 0 &&
            runCatching { player.getRendererType(e.rendererIndex) }.getOrNull() == C.TRACK_TYPE_AUDIO
    }

    // ---- Player events ----

    override fun onPlaybackStateChanged(eventTime: AnalyticsListener.EventTime, state: Int) = quiet {
        tracker.state(state, player.playWhenReady, hasVideo = player.currentTracks.groups.any { it.type == C.TRACK_TYPE_VIDEO })
    }

    override fun onPlayWhenReadyChanged(eventTime: AnalyticsListener.EventTime, playWhenReady: Boolean, reason: Int) = quiet {
        tracker.playWhenReady(playWhenReady, idle())
    }

    override fun onIsPlayingChanged(eventTime: AnalyticsListener.EventTime, isPlaying: Boolean) = quiet { if (isPlaying) tracker.playing() }

    override fun onPositionDiscontinuity(
        eventTime: AnalyticsListener.EventTime, oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
    ) = quiet {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) tracker.seek(idle())
    }

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) = quiet {
        tracker.firstFrame(renderTimeMs)
    }

    override fun onPlayerError(eventTime: AnalyticsListener.EventTime, error: PlaybackException) = quiet {
        tracker.error(ExoFailures.classify(error, audioRenderer(error), tracker.phase), player.playWhenReady)
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
    ) { videoDecoder = decoderName }

    override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        decoderReuseEvaluation?.decoderName?.let { videoDecoder = it }
    }

    override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
        audioCodec = audioCodec(format.sampleMimeType)
    }

    override fun onAudioDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
    ) { audioDecoder = audioDecoder(decoderName) }

    override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        audioOutput = if (Util.isEncodingLinearPcm(audioTrackConfig.encoding)) AudioFailureEvidence.OutputMode.PCM else AudioFailureEvidence.OutputMode.PASSTHROUGH
    }

    override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) = quiet {
        tracker.release()
        handler.removeCallbacks(tick)
        onReleased()
    }

    // ---- Requests of the stream, on loader threads: how long the first one took to open and to deliver ----

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = tracker.transferInitializing(source, isNetwork)
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = tracker.transferStart(source, isNetwork)
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) =
        tracker.transferBytes(source, isNetwork, bytesTransferred)
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
}

/** The old app's closed classes for audio evidence (LiveAudioStallPolicy): a format and a decoder name never leave as text. */
internal fun audioCodec(sampleMimeType: String?): AudioFailureEvidence.Codec = when (sampleMimeType?.lowercase(Locale.ROOT)) {
    "audio/ac3" -> AudioFailureEvidence.Codec.AC3
    "audio/eac3", "audio/eac3-joc" -> AudioFailureEvidence.Codec.E_AC3
    "audio/mp4a-latm", "audio/aac" -> AudioFailureEvidence.Codec.AAC
    "audio/mpeg", "audio/mpeg-l1", "audio/mpeg-l2" -> AudioFailureEvidence.Codec.MPEG_AUDIO
    null -> AudioFailureEvidence.Codec.UNKNOWN
    else -> AudioFailureEvidence.Codec.OTHER
}

internal fun audioDecoder(decoderName: String?): AudioFailureEvidence.Decoder {
    val name = decoderName?.trim()?.lowercase(Locale.ROOT).orEmpty()
    return when {
        name.isEmpty() -> AudioFailureEvidence.Decoder.UNKNOWN
        name.startsWith("omx.google.") || name.startsWith("c2.android.") || name.contains("ffmpeg") ||
            name.contains("software") || name.endsWith(".sw") -> AudioFailureEvidence.Decoder.SOFTWARE
        else -> AudioFailureEvidence.Decoder.HARDWARE
    }
}
