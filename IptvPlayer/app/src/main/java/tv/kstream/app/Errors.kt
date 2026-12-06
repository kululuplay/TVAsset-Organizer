package tv.kstream.app

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Translation key that tells the viewer, in plain words, why a request failed. */
fun errorKey(e: Throwable?): String = when (e) {
    is UnknownHostException -> "err_no_internet"
    is SocketTimeoutException, is ConnectException, is NoRouteToHostException -> "err_timeout"
    is SSLException -> "err_ssl"
    is HttpError -> if (e.code == 401 || e.code == 403) "err_denied" else "err_server"
    else -> "err_network"
}

fun errorText(e: Throwable?): String = t(errorKey(e)) + if (e is HttpError && errorKey(e) == "err_server") " (${e.code})" else ""

/** Same idea for the account state a panel reports at sign-in: Active, Expired, Banned, Disabled. */
fun accountErrorKey(status: String): String = when (status.lowercase()) {
    "expired" -> "err_expired"
    "banned", "disabled" -> "err_disabled"
    else -> "err_account"
}

/**
 * True when the video decoder was handed frames, has not given them back, and playback has data to go on: a format the
 * decoder accepts but cannot decode. Seen with 4K 10-bit HEVC on a software decoder, which sat on a spinner forever, and
 * with a channel whose picture froze while its sound played on. A still picture with nothing queued is not stuck.
 * A decoder that returns two frames per sample (deinterlacing, the MediaTek Fire TV sticks) answers more than was queued,
 * so the counts alone never showed its stalls: [heldUs], the video it took in and has not given back in media time, does.
 */
/** Ten seconds of a decoder that cannot keep up: it dropped more frames than it showed. A few late frames at a start do not count. */
fun decoderSlow(shown: Int, dropped: Int): Boolean = dropped > 25 && dropped > shown

fun decoderStuck(playing: Boolean, bufferingWithData: Boolean, queued: Int, answered: Int, heldUs: Long = 0): Boolean =
    (playing || bufferingWithData) && (queued > answered || heldUs > 100_000)

/** Counts events and answers true when [n] of them fall within [windowMs]; the count then starts again. */
class Burst(private val n: Int, private val windowMs: Long) {
    private var start = 0L
    private var count = 0
    fun hit(now: Long): Boolean {
        if (count == 0 || now - start > windowMs) { start = now; count = 0 }
        if (++count < n) return false
        count = 0
        return true
    }
}

/** A failed stream as a translation key, from the HTTP status if there was one, else from the player's error class. */
fun playbackErrorKey(httpStatus: Int?, errorCode: Int, cause: Throwable?): String = when {
    httpStatus == 401 || httpStatus == 403 -> "err_denied"
    httpStatus != null -> "err_stream_missing"
    // androidx.media3 PlaybackException codes: 2xxx input/output, 3xxx container parsing, 4xxx decoding
    errorCode in 2000..2999 -> if (generateSequence(cause) { it.cause }.any { it is UnknownHostException }) "err_no_internet" else "err_stream_net"
    errorCode in 3000..4999 -> "err_format"
    else -> "err_play"
}
