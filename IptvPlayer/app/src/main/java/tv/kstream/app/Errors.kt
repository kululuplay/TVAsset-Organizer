package tv.kstream.app

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Translation key that tells the viewer, in plain words, why a request failed. */
fun errorKey(e: Throwable?, accountStatus: String = Xtream.status): String = when (e) {
    is UnknownHostException -> "err_no_internet"
    is SocketTimeoutException, is ConnectException, is NoRouteToHostException -> "err_timeout"
    is SSLException -> "err_ssl"
    is HttpError -> serverCodeKey(e.reason, e.code) ?: if (e.code == 401 || e.code == 403) inactiveKey(accountStatus) ?: "err_denied" else "err_server"
    else -> "err_network"
}

fun errorText(e: Throwable?): String = t(errorKey(e)) + if (e is HttpError) codeSuffix(e.code, e.reason) else ""

/**
 * Kululu edition: the code our servers put into an error answer. The catalogue API sends {"type":"urn:iptv:error:<code>"},
 * the stream proxy {"error":{"code":"<code>"}}, the stream engine "authorization_denied: <code>" or the bare code as text.
 * Null for any other body (HTML, a panel's JSON).
 */
fun serverCode(body: String?): String? {
    val text = body?.take(2048)?.trim().orEmpty()
    Regex("urn:iptv:error:([a-z0-9_]+)").find(text)?.let { return it.groupValues[1] }
    Regex("\"error\"\\s*:\\s*\\{[^{}]*\"code\"\\s*:\\s*\"([a-z0-9_]+)\"").find(text)?.let { return it.groupValues[1] }
    Regex("authorization_denied(?::\\s*([a-z0-9_]+))?").matchEntire(text)?.let { return it.groupValues[1].ifEmpty { "authorization_denied" } }
    return text.takeIf { Regex("[a-z][a-z0-9_]{2,63}").matches(it) }
}

/** The text for a server code or HTTP status the viewer can act on; null leaves it to the caller's general text. */
fun serverCodeKey(code: String?, status: Int?): String? = when (code) {
    "source_blocked", "client_blacklisted" -> "err_blocked"
    "country_not_allowed" -> "err_country"
    "connection_limit" -> "err_connections"
    "line_expired", "trial_expired" -> "err_expired"
    "line_inactive", "line_autoblocked", "restream_autoblocked" -> "err_disabled"
    "ip_not_allowed", "line_ip_locked", "device_not_allowed" -> "err_locked"
    "stream_not_entitled", "output_not_allowed", "quality_unavailable" -> "err_package"
    "invalid_credentials" -> "err_auth"
    else -> if (status == 429 || code?.endsWith("rate_limited") == true) "err_rate" else null
}

/**
 * Kululu edition: a refusal without a code of its own (the catalogue's bare 401 for lists, the engine's repeated
 * "authorization_denied") is explained by the account's state in the last sign-in answer: expired or closed.
 */
private fun inactiveKey(accountStatus: String): String? = accountErrorKey(accountStatus).takeIf { it != "err_account" }

/** " (code)" behind an error text: a photo of the screen then tells support what the server or the player answered. */
fun codeSuffix(status: Int?, code: String?): String = (code ?: status?.toString())?.let { " ($it)" }.orEmpty()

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

/**
 * The playback clock stood while the picture did: the player said "playing" for the whole freeze and its position did
 * not move. The picture then waits for a sound output that takes no sound, and the video decoder is not at fault.
 */
fun clockStood(playingThroughout: Boolean, movedMs: Long): Boolean = playingThroughout && movedMs < 1_000

enum class FilmStep { REOPEN, PCM_AUDIO, SOFTWARE_VIDEO, GIVE_UP }

/**
 * What a film or episode does when its picture freezes. Up to 2.0.6 it was reopened once the same way and then ended in
 * the unsupported-format text, so a file the old app's second player showed did not play (Sony BRAVIA 4K GB, 26 Dec
 * 2026: one frame, "playing", 50 s buffered, five times; the same decoder had just shown live TV). Now the second freeze
 * within a minute changes what stood: sound decoded in the app and played as PCM when the clock stood ([clockStood]),
 * else the software video decoder. [fix] is the step this film already plays with; a freeze with it too ends in the text.
 */
fun filmStuckStep(sinceReopenMs: Long?, clockStood: Boolean, fix: FilmStep?): FilmStep = when {
    sinceReopenMs == null || sinceReopenMs > 60_000 -> FilmStep.REOPEN
    fix != null -> FilmStep.GIVE_UP
    clockStood -> FilmStep.PCM_AUDIO
    else -> FilmStep.SOFTWARE_VIDEO
}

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

/** A failed stream as a translation key, from the server's [code] or HTTP status if there was one, else from the player's error class. */
fun playbackErrorKey(httpStatus: Int?, errorCode: Int, cause: Throwable?, code: String? = null, accountStatus: String = Xtream.status): String = when {
    httpStatus != null -> serverCodeKey(code, httpStatus)
        ?: if (httpStatus == 401 || httpStatus == 403) inactiveKey(accountStatus) ?: "err_denied" else "err_stream_missing"
    generateSequence(cause) { it.cause }.any { it is UnknownHostException } -> "err_no_internet"
    else -> playerCodeKey(errorCode)
}

/**
 * Kululu edition: what a player error number means, as a text the viewer can act on. The number itself stands behind
 * the text ([codeSuffix]). Up to 2.0.7 every 3xxx and 4xxx read "format not supported on this device", so a damaged
 * file (3001), a failed decoder (4003) and a video too heavy for the device (4004) all looked the same.
 * androidx.media3 PlaybackException: 1xxx general, 2xxx input/output, 3xxx reading the file or playlist, 4xxx decoding,
 * 5xxx sound output. Codes the app cannot meet (DRM 6xxx, frame processing 7xxx) keep the general text.
 */
fun playerCodeKey(errorCode: Int): String = when (errorCode) {
    1002 -> "err_behind" // fell out of the live window
    2002 -> "err_timeout"
    2003, 2005 -> "err_stream_missing" // the server sent no video: a page of text, or nothing under this address
    in 2000..2999 -> "err_stream_net"
    3001, 3002 -> "err_damaged" // the file or playlist breaks the rules of its format, or uses a part the player cannot read
    3003, 3004 -> "err_container"
    4004 -> "err_too_heavy"
    4005 -> "err_format"
    in 4000..4999 -> "err_decoder" // the decoder did not start (4001, 4002), failed while playing (4003) or was taken away (4006)
    in 5000..5999 -> "err_audio"
    else -> "err_play"
}
