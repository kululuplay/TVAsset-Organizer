package tv.kstream.app.kululu

import org.json.JSONObject
import java.security.MessageDigest
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

// The rules of the support desk connection that need no device: what may leave it, what counts as a receipt, and how
// the desk's answers are read. Carried over from the old Kululu app (util/SensitiveDataRedactor, SupportPayloadPolicy,
// SupportResult, RequestReporter); the server side is support-desk/security.js. Unit-tested (SupportPayloadPolicyTest,
// SensitiveDataRedactorTest, SupportRequestsTest).

/**
 * Removes credentials and bearer material from text before it reaches the log, a file or the desk. Xtream credentials
 * appear both as query parameters and as path segments (/live/user/pass/id.ts), so header redaction is not enough.
 * Pure and idempotent, so every boundary can apply it again.
 */
object SensitiveDataRedactor {
    private const val MASK = "<redacted>"

    /** Xtream /<kind>/user/pass/... paths, including catch-up and HLS variants. */
    private val xtreamPath = Regex("""(?i)(/(?:live|movie|series|timeshift|hls)/)[^/\s?#]+/[^/\s?#]+/""")

    /**
     * The bare form without a kind: http(s)://host[:port]/user/pass/ followed by a numeric stream id or a media file.
     * Two segments under the host followed by anything else (a REST path, an image) are left alone.
     */
    private val hostCredentialPath = Regex(
        """(?i)(https?://[^/\s?#]+/)[^/\s?#]+/[^/\s?#]+/""" +
            """(?=(?:\d+|[^/\s?#]+\.(?:ts|m3u8|m3u|mp4|mkv|avi|mov|flv|m4v|webm|mpd|mpg|mpeg))(?:[/?#\s]|$))""",
    )

    /** Query values, also when the whole query string is percent-encoded. */
    private val querySecret = Regex(
        """(?i)((?:[?&]|%3F|%26)(?:username|user|password|pass|token|access_token|refresh_token|api_key|apikey|key)(?:=|%3D))(?:(?!%26|%23)[^&#\s])+""",
    )
    private val urlUserInfo = Regex("""(?i)(https?://)[^/@\s]+:[^/@\s]+@""")

    /** Header values anywhere in a line (log prefixes, headers={...} dumps). */
    private val sensitiveHeader = Regex(
        """(?i)(?<![\w-])((?:authorization|proxy-authorization|x-kululu-key|cookie|set-cookie)\s*:\s*)[^\r\n"}\],]+""",
    )
    private val jsonSecret = Regex(
        """(?i)("(?:username|user|password|pass|token|access_token|refresh_token|api_key|apikey|key)"\s*:\s*")[^"]*(")""",
    )

    fun redact(value: String): String {
        if (value.isEmpty()) return value
        return value
            .replace(xtreamPath) { "${it.groupValues[1]}$MASK/$MASK/" }
            .replace(hostCredentialPath) { "${it.groupValues[1]}$MASK/$MASK/" }
            .replace(querySecret) { "${it.groupValues[1]}$MASK" }
            .replace(urlUserInfo) { "${it.groupValues[1]}$MASK@" }
            .replace(sensitiveHeader) { "${it.groupValues[1]}$MASK" }
            .replace(jsonSecret) { "${it.groupValues[1]}$MASK${it.groupValues[2]}" }
    }
}

enum class SupportFailureKind { INVALID_INPUT, NETWORK, DNS, TIMEOUT, TLS, HTTP, INVALID_RESPONSE, STORAGE, UNKNOWN }

sealed interface SupportResult {
    /** [code] is the support number the viewer can quote, "K-" and sixteen hex digits. */
    data class Success(val id: Long, val code: String) : SupportResult

    data class Failure(val kind: SupportFailureKind, val httpStatus: Int? = null) : SupportResult {
        /** Key of the sentence for the viewer (SupportText.kt). Never a server answer, a URL or an exception message. */
        val textKey: String
            get() = when (kind) {
                SupportFailureKind.INVALID_INPUT -> "sup_err_input"
                SupportFailureKind.NETWORK, SupportFailureKind.DNS -> "sup_err_network"
                SupportFailureKind.TIMEOUT -> "sup_err_timeout"
                SupportFailureKind.TLS -> "sup_err_tls"
                SupportFailureKind.STORAGE -> "sup_err_storage"
                SupportFailureKind.INVALID_RESPONSE -> "sup_err_response"
                SupportFailureKind.UNKNOWN -> "sup_err_unknown"
                SupportFailureKind.HTTP -> when (httpStatus) {
                    400, 401, 403, 404, 409, 413, 429 -> "sup_http_$httpStatus"
                    in 500..599 -> "sup_http_5xx"
                    else -> "sup_http_other"
                }
            }
    }
}

/** What the desk accepts in a ticket, applied before anything is sent. Same limits as ticketPayload on the server. */
internal object SupportPayloadPolicy {
    const val MAX_LOG_BYTES = 128 * 1024
    private val types = setOf("diagnostic", "channel", "movie", "series", "complaint")
    private val textFields = mapOf(
        "manufacturer" to 64, "model" to 96, "androidVersion" to 32, "appVersion" to 32,
        "engine" to 32, "transport" to 32, "decoder" to 32, "buffer" to 32,
    )
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
    private val url = Regex("""(?i)https?://[^\s\"']+""")
    private val bearer = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
    private val namedSecret = Regex("""(?i)\b(username|user|password|passwd|pass|token|secret|api[_-]?key)\s*[:=]\s*[^\s,;]+""")
    private val jsonSecret = Regex("""(?i)("(?:secret|authorization|cookie)"\s*:\s*")[^"]*(")""")

    data class Payload(val type: String, val message: String, val log: String?, val metadata: Map<String, Any>) {
        /** Identity of a send: the same payload sent again keeps its request id. Metadata order never changes it. */
        fun fingerprint(): String = sha256(buildString {
            fun field(value: String) { append(value.length).append(':').append(value) }
            field(type); field(message); field(log.orEmpty())
            metadata.toSortedMap().forEach { (key, value) -> field(key); field(value.toString()) }
        })
    }

    /** null: the desk would refuse it (unknown type, empty or too long text, a log on a request). */
    fun prepare(type: String, message: String, log: String?, metadata: Map<String, Any?>, knownSecrets: List<String> = emptyList()): Payload? {
        val safeType = type.lowercase(Locale.ROOT)
        if (safeType !in types || (log != null && safeType != "diagnostic")) return null
        val maxMessage = if (safeType == "diagnostic") 5000 else 500
        if (message.length > maxMessage) return null
        val safeMessage = sanitize(message, knownSecrets).trim()
        if (safeMessage.isEmpty() || safeMessage.length > maxMessage) return null
        val safeMetadata = linkedMapOf<String, Any>()
        textFields.forEach { (key, max) -> (metadata[key] as? String)?.let { safeMetadata[key] = sanitize(it, knownSecrets).take(max) } }
        account(metadata["account"] as? String)?.let { safeMetadata["account"] = it }
        listOf("apiLevel", "versionCode").forEach { key ->
            val integral = when (val value = metadata[key]) { is Int -> value.toLong(); is Long -> value; else -> null }
            if (integral != null && integral in 1..Int.MAX_VALUE.toLong()) safeMetadata[key] = integral.toInt()
        }
        if (safeType == "diagnostic") {
            listOf("playback_session_id", "playback_incident_id").forEach { key ->
                (metadata[key] as? String)?.takeIf { uuid.matches(it) }?.let { safeMetadata[key] = it }
            }
            (metadata["content_key"] as? String)?.takeIf { Regex("[a-f0-9]{64}").matches(it) }?.let { safeMetadata["content_key"] = it }
        }
        return Payload(safeType, safeMessage, log?.let { utf8Tail(sanitize(it, knownSecrets), MAX_LOG_BYTES) }, safeMetadata)
    }

    /** Whole URLs go: they are of no use to support and can carry credentials in any part of the path. */
    fun sanitize(value: String, knownSecrets: List<String> = emptyList()): String {
        var text = SensitiveDataRedactor.redact(value)
            .replace(url, "<url removed>")
            .replace(bearer, "Bearer <redacted>")
            .replace(jsonSecret) { "${it.groupValues[1]}<redacted>${it.groupValues[2]}" }
            .replace(namedSecret) { "${it.groupValues[1]}=<redacted>" }
        knownSecrets.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
            .forEach { text = text.replace(it, "<redacted>", ignoreCase = true) }
        return clean(text)
    }

    /**
     * The line's user name as the desk shows it next to a device, or null when there is none. It is the one value that
     * must not pass through [sanitize], which removes it; the password is never sent. At most 64 characters, one line.
     * A line whose user name is also its [password] gets no name at all: sending it would send the password. The two are
     * compared as they would be sent, so a name that differs only by what is removed or cut here is left out as well.
     */
    fun account(user: String?, password: String? = null): String? {
        fun shown(value: String) = clean(value).filter { char -> char != '\n' && char != '\t' }.trim().take(64).trim()
        val name = user?.let(::shown)?.takeIf { it.isNotEmpty() } ?: return null
        return name.takeIf { password == null || (user != password && name != password && name != shown(password)) }
    }

    /** One kind of line break, and no control or text-direction characters: they could fake what a line says. */
    fun clean(value: String): String {
        return value.replace("\r\n", "\n").replace('\r', '\n').filter {
            (it == '\n' || it == '\t' || !it.isISOControl()) && it != '\u061C' && it != '\u200E' && it != '\u200F' &&
                it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069'
        }
    }

    /** The title of what was playing, as one line that names no address and no account. */
    fun playbackLabel(value: String, knownSecrets: List<String>): String =
        sanitize(value, knownSecrets)
            .replace(Regex("(?i)\\b[a-z][a-z0-9+.-]*://\\S+|\\bwww\\.\\S+"), "<url removed>")
            .replace(Regex("\\b[^\\s@]+@[^\\s@]+\\.[^\\s@]+\\b"), "<redacted>")
            .replace(Regex("[\\r\\n\\t]+"), " ").trim().take(160)

    /** Keeps the newest log data and never cuts a UTF-8 character in two at the byte limit. */
    fun utf8Tail(value: String, maxBytes: Int): String {
        require(maxBytes >= 0)
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return value
        var start = bytes.size - maxBytes
        while (start < bytes.size && (bytes[start].toInt() and 0xc0) == 0x80) start++
        return String(bytes, start, bytes.size - start, Charsets.UTF_8)
    }

    /** Only a strict receipt means "sent": ok is the boolean true, a positive id, a code of the desk's own form. */
    fun receipt(ok: Any?, id: Any?, code: Any?): SupportResult.Success? {
        if (ok != true || code !is String || !Regex("K-[A-F0-9]{16}").matches(code)) return null
        val numericId = when (id) {
            is Long -> id
            is Int -> id.toLong()
            is String -> id.takeIf { Regex("[1-9][0-9]{0,15}").matches(it) }?.toLongOrNull()
            else -> null
        } ?: return null
        if (numericId !in 1..9_007_199_254_740_991L) return null
        return SupportResult.Success(numericId, code)
    }

    const val RECEIPT_TTL_MS = 10 * 60 * 1000L

    data class CachedReceipt(val recordedAt: Long, val receipt: SupportResult.Success) {
        fun encode(): String = "$recordedAt|${receipt.id}|${receipt.code}"
    }

    fun cachedReceipt(raw: String?, now: Long): CachedReceipt? {
        val parts = raw?.split('|') ?: return null
        if (parts.size != 3) return null
        val timestamp = parts[0].toLongOrNull() ?: return null
        // A corrected device clock cannot make a receipt live for ever.
        if (timestamp < 0 || now < timestamp || now - timestamp >= RECEIPT_TTL_MS) return null
        return receipt(true, parts[1], parts[2])?.let { CachedReceipt(timestamp, it) }
    }

    fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}

/** One request of this installation as the desk reports it. [status]: new, reviewing or done. */
data class SupportRequest(val id: Long, val type: String, val message: String, val status: String, val createdAt: String, val code: String)

/** Requests and complaints: what the viewer may send and how the desk's list of them is read. */
object SupportRequests {
    /** The kinds a viewer can choose, as the desk names them. */
    val KINDS = listOf("channel", "movie", "series", "complaint")
    const val MAX_MESSAGE = 500

    /** How often the home screen asks the desk whether an open request was dealt with. */
    const val CHECK_EVERY_MS = 30 * 60_000L

    /** The text as it is sent, or null when it is empty or too long: a request is never cut short without the viewer knowing. */
    fun normalize(message: String): String? =
        SupportPayloadPolicy.clean(message).trim().takeIf { it.isNotEmpty() && it.length <= MAX_MESSAGE }

    /** The desk's answer to "my requests", newest first. null when the answer has no list at all. */
    fun parse(response: JSONObject): List<SupportRequest>? {
        val list = response.optJSONArray("requests") ?: return null
        return buildList {
            for (i in 0 until minOf(list.length(), 20)) {
                val o = list.optJSONObject(i) ?: continue
                val id = o.optLong("id")
                val message = SupportPayloadPolicy.sanitize(o.optString("message")).trim().take(MAX_MESSAGE)
                if (id <= 0L || message.isEmpty()) continue
                add(
                    SupportRequest(
                        id = id,
                        type = o.optString("type").lowercase(Locale.ROOT).takeIf { it in KINDS }.orEmpty(),
                        message = message,
                        status = o.optString("status").lowercase(Locale.ROOT).takeIf { it == "done" || it == "reviewing" } ?: "new",
                        createdAt = o.optString("createdAt").trim().take(64),
                        code = o.optString("code").takeIf { Regex("K-[A-F0-9]{16}").matches(it) }.orEmpty(),
                    ),
                )
            }
        }
    }

    /** Requests the desk has marked done and the viewer has not been told about yet, newest first. */
    fun newlyDone(items: List<SupportRequest>, told: Set<Long>): List<SupportRequest> =
        items.filter { it.status == "done" && it.id !in told }.sortedByDescending { it.id }

    /**
     * Whether the home screen should ask the desk now. Only an installation the desk knows can have requests; it is
     * asked once after the update (requests made with the old app), then only while a request is still open.
     */
    fun checkDue(registered: Boolean, asked: Boolean, open: Boolean, lastCheck: Long, now: Long): Boolean =
        registered && (open || !asked) && (now < lastCheck || now - lastCheck >= CHECK_EVERY_MS)

    /** The desk's UTC time stamp in the device's own date format; null when it cannot be read. */
    fun date(createdAt: String): String? {
        if (createdAt.length < 19) return null
        return runCatching {
            val parser = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { isLenient = false; timeZone = TimeZone.getTimeZone("UTC") }
            parser.parse(createdAt.take(19))?.let { DateFormat.getDateInstance(DateFormat.SHORT).format(it) }
        }.getOrNull()
    }
}
