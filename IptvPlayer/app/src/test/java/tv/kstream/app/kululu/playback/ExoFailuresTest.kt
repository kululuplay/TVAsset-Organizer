package tv.kstream.app.kululu.playback

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.kstream.app.kululu.playback.core.AudioFailureEvidence
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackFailure.Code
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** Player error codes become the failure codes the old app's ExoPlayer path reported. */
class ExoFailuresTest {
    private fun typed(code: Int, status: Int? = null, cause: Throwable = RuntimeException("x"), audio: Boolean = false) =
        ExoFailures.classify(code, status, cause, audio, PlaybackFailure.Phase.STARTUP)

    @Test fun `an HTTP status wins over everything else and keeps its number`() {
        val denied = typed(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403)
        assertEquals(Code.HTTP_FORBIDDEN, denied.code)
        assertEquals(403, denied.httpStatus)
        assertEquals(PlaybackFailure.Category.AUTHORIZATION, denied.category)
        assertEquals(PlaybackFailure.Phase.STARTUP, denied.phase)
        assertEquals(Code.HTTP_NOT_FOUND, typed(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404).code)
        assertEquals(Code.HTTP_RATE_LIMITED, typed(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 429).code)
        assertEquals(Code.HTTP_SERVER_ERROR, typed(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 502).code)
        assertEquals(Code.HTTP_CLIENT_ERROR, typed(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 451).code)
        // a status outside 400..599 is no HTTP failure
        assertNull(typed(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 302).httpStatus)
    }

    @Test fun `input errors are told apart by their cause`() {
        fun io(cause: Throwable) = typed(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, cause = IOException("wrapped", cause)).code
        assertEquals(Code.CONNECTION_FAILED, io(ConnectException()))
        assertEquals(Code.DNS_LOOKUP_FAILED, io(UnknownHostException()))
        assertEquals(Code.READ_TIMEOUT, io(SocketTimeoutException()))
        assertEquals(Code.CONNECTION_RESET, io(SocketException()))
        assertEquals(Code.END_OF_STREAM, io(EOFException()))
        assertEquals(Code.TLS_FAILED, io(SSLHandshakeException("x")))
        assertEquals(Code.READ_TIMEOUT, typed(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT).code)
        assertEquals(Code.CONNECTION_FAILED, typed(PlaybackException.ERROR_CODE_IO_UNSPECIFIED).code) // no cause to go by
        assertEquals(Code.SOURCE_UNSUPPORTED, typed(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND).code)
        assertEquals(Code.TLS_FAILED, typed(PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED).code)
    }

    @Test fun `decoder, container and output errors keep their component`() {
        assertEquals(Code.DECODER_INIT_FAILED, typed(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED).code)
        assertEquals(PlaybackFailure.Component.VIDEO, typed(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED).component)
        assertEquals(PlaybackFailure.Component.AUDIO, typed(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, audio = true).component)
        assertEquals(Code.DECODER_RUNTIME_FAILED, typed(PlaybackException.ERROR_CODE_DECODING_FAILED).code)
        assertEquals(Code.DECODER_RESOURCES_RECLAIMED, typed(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED).code)
        assertEquals(Code.CODEC_UNSUPPORTED, typed(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED).code)
        assertEquals(Code.CODEC_UNSUPPORTED, typed(PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES).code)
        assertEquals(Code.SOURCE_MALFORMED, typed(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED).code)
        assertEquals(Code.SOURCE_UNSUPPORTED, typed(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED).code)
        assertEquals(Code.AUDIO_SINK_FAILED, typed(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED).code)
        assertEquals(Code.VIDEO_OUTPUT_FAILED, typed(PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED).code)
        // the player's own "stuck" watchdog is a stall, not a decoder verdict
        assertEquals(Code.PLAYBACK_STALL, typed(PlaybackException.ERROR_CODE_TIMEOUT).code)
        assertEquals(Code.UNKNOWN, typed(PlaybackException.ERROR_CODE_UNSPECIFIED).code)
    }

    @Test fun `audio evidence is reduced to closed classes`() {
        assertEquals(AudioFailureEvidence.Codec.AC3, audioCodec("audio/ac3"))
        assertEquals(AudioFailureEvidence.Codec.E_AC3, audioCodec("audio/eac3-joc"))
        assertEquals(AudioFailureEvidence.Codec.MPEG_AUDIO, audioCodec("audio/mpeg-L2"))
        assertEquals(AudioFailureEvidence.Codec.OTHER, audioCodec("audio/vnd.dts"))
        assertEquals(AudioFailureEvidence.Codec.UNKNOWN, audioCodec(null))
        assertEquals(AudioFailureEvidence.Decoder.SOFTWARE, audioDecoder("OMX.google.aac.decoder"))
        assertEquals(AudioFailureEvidence.Decoder.SOFTWARE, audioDecoder("ffmpeg-ac3"))
        assertEquals(AudioFailureEvidence.Decoder.HARDWARE, audioDecoder("OMX.MTK.AUDIO.DECODER.DSPAC3"))
        assertEquals(AudioFailureEvidence.Decoder.UNKNOWN, audioDecoder(" "))
    }
}
