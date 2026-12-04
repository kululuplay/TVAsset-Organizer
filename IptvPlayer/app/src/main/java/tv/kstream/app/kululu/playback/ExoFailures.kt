package tv.kstream.app.kululu.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import tv.kstream.app.kululu.playback.core.FailureSignal
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackFailureClassifier

/**
 * A player error as a typed failure, by the rules of the old app's ExoPlayer path (Media3VodEngine.classifyError).
 * Nothing of the exception's text is kept: messages carry the stream address.
 */
internal object ExoFailures {
    fun classify(error: PlaybackException, audioRenderer: Boolean, phase: PlaybackFailure.Phase): PlaybackFailure =
        classify(error.errorCode, httpStatus(error), error, audioRenderer, phase)

    fun httpStatus(error: Throwable): Int? = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH)
        .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode

    /** [code] is a PlaybackException error code; [audioRenderer] says which decoder a 4xxx error belongs to. */
    fun classify(code: Int, httpStatus: Int?, error: Throwable, audioRenderer: Boolean, phase: PlaybackFailure.Phase): PlaybackFailure {
        fun typed(signal: FailureSignal) = PlaybackFailureClassifier.classify(signal, phase)
        httpStatus?.takeIf { it in 400..599 }?.let { return typed(FailureSignal.Http(it)) }
        return when (code) {
            // Raised only by the player's own watchdogs: a stall on the same route, never decoder or transport evidence
            PlaybackException.ERROR_CODE_TIMEOUT -> typed(FailureSignal.Timeout(FailureSignal.TimeoutKind.STALL))
            in 6_000..6_999 -> typed(FailureSignal.Drm(when (code) {
                PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED -> FailureSignal.DrmKind.PROVISIONING
                PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED -> FailureSignal.DrmKind.LICENSE
                else -> FailureSignal.DrmKind.CONTENT_RESTRICTED
            }))
            in 7_000..7_999 -> typed(FailureSignal.Output(PlaybackFailure.Component.VIDEO))
            in 5_000..5_999 -> typed(FailureSignal.Output(PlaybackFailure.Component.AUDIO))
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                typed(FailureSignal.Source(FailureSignal.SourceKind.UNSUPPORTED_CODEC))
            in 4_000..4_999 -> typed(FailureSignal.Decoder(
                when (code) {
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> FailureSignal.DecoderKind.INIT
                    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> FailureSignal.DecoderKind.RESOURCES_RECLAIMED
                    else -> FailureSignal.DecoderKind.RUNTIME
                },
                if (audioRenderer) PlaybackFailure.Component.AUDIO else PlaybackFailure.Component.VIDEO,
            ))
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
                typed(FailureSignal.Source(FailureSignal.SourceKind.UNSUPPORTED_CONTAINER))
            in 3_000..3_999 -> typed(FailureSignal.Source(FailureSignal.SourceKind.MALFORMED))
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> typed(FailureSignal.Network(FailureSignal.NetworkKind.READ_TIMEOUT))
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackFailure(
                PlaybackFailure.Category.SOURCE, PlaybackFailure.Code.SOURCE_UNSUPPORTED, phase,
                PlaybackFailure.Component.TRANSPORT, PlaybackFailure.RetryAdvice.DO_NOT_RETRY,
            )
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> PlaybackFailure(
                PlaybackFailure.Category.NETWORK, PlaybackFailure.Code.TLS_FAILED, phase,
                PlaybackFailure.Component.TRANSPORT, PlaybackFailure.RetryAdvice.DO_NOT_RETRY,
            )
            // The cause says which: refused, reset, timed out, name not found, TLS. An input error without one is a failed connection.
            in 2_000..2_999 -> PlaybackFailureClassifier.classifyThrowable(error, phase)
                .takeIf { it.category != PlaybackFailure.Category.UNKNOWN } ?: typed(FailureSignal.Network(FailureSignal.NetworkKind.CONNECT))
            else -> PlaybackFailureClassifier.classifyThrowable(error, phase)
        }
    }

    private const val MAX_CAUSE_DEPTH = 8
}
