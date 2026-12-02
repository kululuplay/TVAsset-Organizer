package tv.kstream.app.kululu.playback

/**
 * The privacy boundary of what the playback measurements send: text is reduced here before it is written to disk.
 * Only the part of the old app's SupportPayloadPolicy that the measurements use, with unchanged rules.
 */
internal object SupportPayloadPolicy {
    private val url = Regex("""(?i)https?://[^\s\"']+""")
    private val bearer = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
    private val namedSecret = Regex(
        """(?i)\b(username|user|password|passwd|pass|token|secret|api[_-]?key)\s*[:=]\s*[^\s,;]+""",
    )
    private val jsonSecret = Regex(
        """(?i)("(?:secret|authorization|cookie)"\s*:\s*")[^"]*(")""",
    )

    fun sanitize(value: String, knownSecrets: List<String> = emptyList()): String {
        // Full URLs are not useful to support and can contain credentials in arbitrary paths.
        var text = SensitiveDataRedactor.redact(value)
            .replace(url, "<url removed>")
            .replace(bearer, "Bearer <redacted>")
            .replace(jsonSecret) { "${it.groupValues[1]}<redacted>${it.groupValues[2]}" }
            .replace(namedSecret) { "${it.groupValues[1]}=<redacted>" }
        knownSecrets.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
            .forEach { text = text.replace(it, "<redacted>", ignoreCase = true) }
        return text.replace("\r\n", "\n").replace('\r', '\n').filter {
            (it == '\n' || it == '\t' || !it.isISOControl()) &&
                it != '\u061C' && it != '\u200E' && it != '\u200F' &&
                it !in '\u202A'..'\u202E' && it !in '\u2066'..'\u2069'
        }
    }

    /** A title as the support desk may see it: no address, no e-mail, no account value, one line, 160 characters. */
    fun playbackLabel(value: String, knownSecrets: List<String>): String =
        sanitize(value, knownSecrets)
            .replace(Regex("(?i)\\b[a-z][a-z0-9+.-]*://\\S+|\\bwww\\.\\S+"), "<url removed>")
            .replace(Regex("\\b[^\\s@]+@[^\\s@]+\\.[^\\s@]+\\b"), "<redacted>")
            .replace(Regex("[\\r\\n\\t]+"), " ").trim().take(160)
}
