package tv.kstream.app.kululu

import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/*
 * The rules of the in-app updater: which release may be offered, and which downloaded file may go to the installer.
 * Carried over from the old Kululu IPTV app (com.iptv.player.update), so the release process described in
 * UPDATE_ROLLOUT.md of kululuplay/TVAsset-Organizer steers both generations of the app the same way. Nothing in this
 * file touches the device or the network (that is Update.kt), so every rule here is unit-tested.
 */

object UpdateConfig {
    const val OWNER = "kululuplay"
    const val REPO = "TVAsset-Organizer"

    /** The list, newest first, and not /releases/latest: that one hides the order and answers 404 while there is no full release. */
    const val RELEASES_API = "https://api.github.com/repos/$OWNER/$REPO/releases?per_page=10"

    /** Who may have which version. A file on the main branch; no server of our own is involved. */
    const val ROLLOUT_POLICY_URL = "https://raw.githubusercontent.com/$OWNER/$REPO/main/update-rollout.json"
}

data class UpdateInfo(
    val versionName: String,
    /** Address of the .apk attached to the release; null when it has none. */
    val apkUrl: String?,
    /** Size GitHub reports for that file, or -1. */
    val apkSize: Long,
    /** Lower-case SHA-256 GitHub reports for that file, or null. */
    val apkSha256: String?,
    /** The lines of the release text a viewer should see ([ReleaseNotesPolicy]), or null. */
    val notes: String?,
    /** Lowest Android API level the release runs on ([ReleaseCompatibilityPolicy]). */
    val minAndroidApi: Int,
)

sealed interface UpdateResult {
    data class Available(val info: UpdateInfo) : UpdateResult

    /** There is a newer release, but the rollout policy does not open it to this device yet. */
    data class Deferred(val targetVersion: String) : UpdateResult
    data object UpToDate : UpdateResult
    data object Failed : UpdateResult
}

internal object UpdateReleases {
    /**
     * The production releases in the answer of [UpdateConfig.RELEASES_API], newest first. Drafts, pre-releases and tags
     * that are not a plain version are left out, so a preview or a stray tag cannot hide the newest release behind it.
     */
    fun published(json: String): List<UpdateInfo> {
        val releases = JSONArray(json)
        return (0 until releases.length()).map { releases.getJSONObject(it) }
            .filterNot { it.optBoolean("draft", false) || it.optBoolean("prerelease", false) }
            .mapNotNull { release ->
                val version = release.text("tag_name").ifBlank { release.text("name") }.removePrefix("v").removePrefix("V")
                if (!UpdateRolloutGatePolicy.VERSION.matches(version)) return@mapNotNull null
                val apk = release.optJSONArray("assets")?.let { assets ->
                    (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.text("name").endsWith(".apk", ignoreCase = true) }
                }
                val body = release.text("body")
                UpdateInfo(
                    versionName = version,
                    apkUrl = apk?.text("browser_download_url")?.takeIf { it.isNotBlank() },
                    apkSize = apk?.optLong("size", -1L)?.takeIf { it > 0L } ?: -1L,
                    apkSha256 = ApkIntegrityPolicy.normalizeSha256(apk?.text("digest")),
                    notes = ReleaseNotesPolicy.customerFacing(body),
                    minAndroidApi = ReleaseCompatibilityPolicy.minAndroidApi(version, body),
                )
            }
    }

    /** Android's org.json turns a JSON null into the text "null"; GitHub sends null for an empty release text. */
    private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

    /** The newest release the device can install, when it is newer than what runs. null: nothing to update to. */
    fun candidate(installable: List<UpdateInfo>, current: String): UpdateInfo? =
        installable.firstOrNull()?.takeIf { isNewer(it.versionName, current) }

    /**
     * What to offer once the rollout gate has spoken about [candidate]. Held: the policy's own last known-good release
     * is offered instead when the device can install it and it is newer than what runs. The gate admits every release
     * up to that one, so offering it needs no second look at the policy.
     */
    fun afterGate(installable: List<UpdateInfo>, candidate: UpdateInfo, current: String, gate: UpdateRolloutGatePolicy.Outcome): UpdateResult =
        when (gate) {
            UpdateRolloutGatePolicy.Outcome.Allow -> UpdateResult.Available(candidate)
            is UpdateRolloutGatePolicy.Outcome.Hold -> {
                val stable = gate.stableVersion?.let { version -> installable.firstOrNull { it.versionName == version } }
                if (stable != null && isNewer(stable.versionName, current)) UpdateResult.Available(stable)
                else UpdateResult.Deferred(candidate.versionName)
            }
        }

    /** True when [remote] is a strictly higher version than [current]. */
    fun isNewer(remote: String, current: String): Boolean {
        val r = parts(remote)
        val c = parts(current)
        for (i in 0 until maxOf(r.size, c.size)) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun parts(version: String): List<Int> =
        version.split('.', '-', '_', ' ').mapNotNull { chunk -> chunk.filter(Char::isDigit).toIntOrNull() }
}

/**
 * Reads update-rollout.json and decides whether this device may have [candidateVersion][decide]. Fails closed: a policy
 * that is missing, too long, malformed, of another schema or with a key this client does not know holds the update.
 */
internal object UpdateRolloutGatePolicy {
    sealed interface Outcome {
        data object Allow : Outcome
        data class Hold(val stableVersion: String?) : Outcome
    }

    fun decide(httpCode: Int, body: String?, candidateVersion: String, deviceId: String): Outcome {
        if (httpCode !in 200..299 || body.isNullOrBlank() || body.length > MAX_POLICY_BYTES) return Outcome.Hold(null)
        return runCatching {
            val reader = JSONTokener(body)
            val root = reader.nextValue() as JSONObject
            require(reader.nextClean() == '\u0000') // nothing after the object
            require(root.keys().asSequence().all(ALLOWED_KEYS::contains))
            require(root.opt("schema")?.takeIf { it is Number || it is String }?.toString()?.toIntOrNull() == POLICY_SCHEMA)
            val targetVersion = requiredString(root, "targetVersion", 32)
            require(VERSION.matches(targetVersion))
            require(VERSION.matches(candidateVersion))
            val stableVersion = optionalString(root, "stableVersion", 32)
            require(stableVersion == null || VERSION.matches(stableVersion))
            require(stableVersion == null || compareVersions(stableVersion, targetVersion) < 0)
            val rolloutPercent = (root.opt("rolloutPercent") as? Number)?.toString()?.toIntOrNull() // 50, not 50.0 or "50"
            require(rolloutPercent != null && rolloutPercent in 0..100)
            val paused = root.opt("paused") as Boolean
            val emergency = root.opt("emergency") as Boolean
            val salt = requiredString(root, "salt", 64)
            require(deviceId.isNotBlank())

            val order = compareVersions(candidateVersion, targetVersion)
            when {
                // The policy already names a release that is not out yet: only the last known-good release (and
                // anything older) is open. A paused or partial target must not let an ungated older build through,
                // and an emergency admits nothing but the exact target.
                order < 0 -> if (stableVersion != null && compareVersions(candidateVersion, stableVersion) <= 0) Outcome.Allow else Outcome.Hold(stableVersion)
                // A release newer than the policy knows is held.
                order > 0 -> Outcome.Hold(stableVersion)
                emergency || (!paused && rolloutBucket(deviceId, salt) < rolloutPercent * 100) -> Outcome.Allow
                else -> Outcome.Hold(stableVersion)
            }
        }.getOrDefault(Outcome.Hold(null))
    }

    private fun requiredString(root: JSONObject, key: String, maxLength: Int): String =
        (root.opt(key) as String).trim().also { require(it.isNotEmpty() && it.length <= maxLength) }

    private fun optionalString(root: JSONObject, key: String, maxLength: Int): String? {
        if (root.isNull(key)) return null
        return (root.opt(key) as String).trim().takeIf { it.isNotEmpty() }?.also { require(it.length <= maxLength) }
    }

    /** 0..9999, the same for a device as long as the salt stays: a device admitted at 25 % is still in at 50 %. */
    private fun rolloutBucket(deviceId: String, salt: String): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest("$salt:$deviceId".toByteArray(Charsets.UTF_8))
        var value = 0L
        repeat(4) { value = (value shl 8) or (digest[it].toInt() and 0xff).toLong() }
        return (value % 10_000L).toInt()
    }

    fun compareVersions(left: String, right: String): Int {
        val l = versionParts(left)
        val r = versionParts(right)
        repeat(maxOf(l.size, r.size)) { i ->
            val delta = l.getOrElse(i) { 0 }.compareTo(r.getOrElse(i) { 0 })
            if (delta != 0) return delta
        }
        return 0
    }

    private fun versionParts(version: String): List<Int> = version.split('.').map { it.toIntOrNull() ?: -1 }

    private const val POLICY_SCHEMA = 1
    private const val MAX_POLICY_BYTES = 4_096

    /** Production version tags only; a pre-release suffix never passes the gate. */
    val VERSION = Regex("^\\d+(?:\\.\\d+){1,3}$")
    private val ALLOWED_KEYS = setOf("schema", "targetVersion", "stableVersion", "rolloutPercent", "paused", "emergency", "salt")
}

/**
 * Which releases this device can run. A release's lowest Android API level travels in its text ("Min-Android-API: 23",
 * written by CI as the first line) and not in update-rollout.json: every client checks that file against a fixed list
 * of keys, so a new key there would make the whole fleet hold all updates.
 */
internal object ReleaseCompatibilityPolicy {
    /** First release built with minSdk 23; everything before it ran on API 21. */
    const val FIRST_API_23_RELEASE = "1.5.96"
    const val DEFAULT_RELEASE_MIN_API = 23
    const val LEGACY_RELEASE_MIN_API = 21

    /** A whole line, so prose such as "Min-Android-API 26 will be required next year" is not misread. */
    private val MIN_API_LINE = Regex("^Min-Android-API\\s*:\\s*(\\d{1,3})$", RegexOption.IGNORE_CASE)

    /** The declared level, or null when the text carries no such line. */
    fun parseMinAndroidApi(body: String?): Int? =
        body?.lineSequence()?.mapNotNull { MIN_API_LINE.matchEntire(it.trim())?.groupValues?.get(1)?.toIntOrNull() }?.firstOrNull { it > 0 }

    /** Releases from before the line existed are sorted by their version. */
    fun defaultMinAndroidApi(versionName: String): Int =
        if (UpdateRolloutGatePolicy.compareVersions(versionName, FIRST_API_23_RELEASE) >= 0) DEFAULT_RELEASE_MIN_API else LEGACY_RELEASE_MIN_API

    fun minAndroidApi(versionName: String, body: String?): Int = parseMinAndroidApi(body) ?: defaultMinAndroidApi(versionName)

    /** The Android version a viewer knows, for "needs Android N or newer": 23 is 6, 26 is 8, 28 is 9, 34 is 14. */
    fun androidVersion(api: Int): Int = when {
        api <= 20 -> 4
        api <= 22 -> 5
        api == 23 -> 6
        api <= 25 -> 7
        api <= 27 -> 8
        api == 28 -> 9
        api <= 31 -> api - 19
        api == 32 -> 12
        else -> api - 20
    }
}

internal object UpdateCandidatePolicy {
    /**
     * The releases the device can install, still newest first. One that needs a newer Android is dropped, so the next
     * older release is looked at instead of leaving the device with nothing; the rollout gate still has its say on it.
     */
    fun installable(releases: List<UpdateInfo>, deviceSdkInt: Int): List<UpdateInfo> = releases.filter { it.minAndroidApi <= deviceSdkInt }
}

/**
 * Turns the text of a GitHub release into a few lines for the viewer. CI lines, commit ids, pull-request numbers and
 * links belong on GitHub; on a TV they look broken. Count and length are capped, so the buttons under them stay on screen.
 */
object ReleaseNotesPolicy {
    private const val MAX_ITEMS = 5
    private const val MAX_ITEM_CHARS = 160

    private val sha = Regex("(?i)\\b[0-9a-f]{7,40}\\b")
    private val markdownLink = Regex("\\[([^]]+)]\\([^)]*\\)")
    private val url = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val pullRequest = Regex("\\s*\\(#\\d+\\)")
    private val formatting = Regex("[`*_~]")
    private val spaces = Regex("\\s{2,}")

    fun customerFacing(raw: String?): String? =
        raw?.replace('\r', '\n')?.lineSequence()?.mapNotNull(::cleanLine)?.distinct()?.take(MAX_ITEMS)?.toList()
            ?.takeIf { it.isNotEmpty() }?.joinToString("\n") { "• $it" }

    private fun cleanLine(rawLine: String): String? {
        var line = rawLine.trim().trimStart('#', '-', '*', '+', ' ', '\t').trim()
        if (line.isBlank() || isTechnical(line)) return null
        line = markdownLink.replace(line, "$1")
        line = url.replace(line, "")
        line = pullRequest.replace(line, "")
        line = formatting.replace(line, "")
        line = spaces.replace(line, " ").trim().trimEnd('.', ';')
        if (line.isBlank() || isTechnical(line)) return null
        return line.take(MAX_ITEM_CHARS).trimEnd()
    }

    private fun isTechnical(line: String): Boolean {
        val normalized = line.lowercase()
        return normalized in GENERIC_HEADINGS ||
            normalized.startsWith("min-android-api") || // for the updater, not for the viewer
            normalized.contains("commit") ||
            normalized.contains("merge pull request") ||
            normalized.contains("full changelog") ||
            normalized.contains("github actions") ||
            normalized.startsWith("compare ") ||
            normalized.startsWith("build:") ||
            normalized.startsWith("ci:") ||
            normalized.startsWith("chore:") ||
            (normalized.contains("automated") && (normalized.contains("build") || normalized.contains("release"))) ||
            sha.containsMatchIn(line)
    }

    private val GENERIC_HEADINGS = setOf("what's changed", "what’s changed", "what's new", "what’s new", "release notes", "changes")
}

/** When the home screen may ask. The question is a courtesy: Settings can always look for an update, so these rules lean towards silence. */
internal object UpdatePromptPolicy {
    /** A version answered with "Later" is offered again after a day at the earliest. */
    const val REPROMPT_INTERVAL_MS = 24L * 60L * 60L * 1_000L

    /** The last "Later" (or Back): which version, and when. */
    data class Dismissal(val versionName: String, val dismissedAtMs: Long)

    /**
     * A release the device cannot run is never announced, and the version dismissed last stays quiet for a day. A mark
     * stamped more than a day in the future came from a wrong clock and is ignored, or it would silence the question
     * until the clock catches up.
     */
    fun shouldPrompt(info: UpdateInfo, deviceSdkInt: Int, dismissal: Dismissal?, nowMs: Long): Boolean {
        if (info.minAndroidApi > deviceSdkInt) return false
        if (dismissal == null || dismissal.versionName != info.versionName) return true
        val elapsed = nowMs - dismissal.dismissedAtMs
        return elapsed >= REPROMPT_INTERVAL_MS || elapsed <= -REPROMPT_INTERVAL_MS
    }
}

enum class ApkValidationFailure(
    /** Translation key (UpdateText.kt) of what the viewer is told. */
    val text: String,
) {
    MISSING("upd_err_missing"),
    INCOMPLETE("upd_err_incomplete"),
    CHECKSUM_MISMATCH("upd_err_checksum"),
    INSUFFICIENT_STORAGE("upd_err_storage"),
    INVALID_APK("upd_err_invalid"),
    WRONG_PACKAGE("upd_err_package"),
    NOT_NEWER("upd_err_not_newer"),
    SIGNATURE_MISMATCH("upd_err_signature"),

    /** The package asks for a newer Android than this device has. */
    INCOMPATIBLE_ANDROID("upd_err_android"),
}

/** Whether a downloaded file may go to the installer, from facts the device side has collected. null: yes. */
internal object ApkInstallPolicy {
    fun evaluate(
        fileSize: Long,
        expectedSize: Long,
        availableBytes: Long,
        packageMatches: Boolean?,
        archiveVersionCode: Long?,
        installedVersionCode: Long?,
        archiveSigners: Set<String>?,
        installedSigners: Set<String>?,
        artifactDigestVerified: Boolean = false,
        /** minSdkVersion read from the file itself (Android 7 and later), when readable. */
        archiveMinSdk: Int? = null,
        /** Lowest API level the GitHub release declares ([UpdateInfo.minAndroidApi]). */
        releaseMinSdk: Int? = null,
        deviceSdkInt: Int,
    ): ApkValidationFailure? = when {
        fileSize <= 0L -> ApkValidationFailure.MISSING
        expectedSize > 0L && fileSize != expectedSize -> ApkValidationFailure.INCOMPLETE
        // Settled before every other verdict: a package the system cannot install must not show up as a storage or
        // package problem, nor pass through the verified-digest shortcut below.
        archiveMinSdk != null && archiveMinSdk > deviceSdkInt -> ApkValidationFailure.INCOMPATIBLE_ANDROID
        // An older Android reads nothing at all from a package that needs a newer one; the release's own line explains it.
        packageMatches == null && releaseMinSdk != null && releaseMinSdk > deviceSdkInt -> ApkValidationFailure.INCOMPATIBLE_ANDROID
        // the installer makes its own copy of the file
        availableBytes >= 0L && availableBytes < fileSize * 2L -> ApkValidationFailure.INSUFFICIENT_STORAGE
        packageMatches == false -> ApkValidationFailure.WRONG_PACKAGE
        archiveVersionCode != null && installedVersionCode != null && archiveVersionCode <= installedVersionCode -> ApkValidationFailure.NOT_NEWER
        !archiveSigners.isNullOrEmpty() && !installedSigners.isNullOrEmpty() && archiveSigners != installedSigners ->
            ApkValidationFailure.SIGNATURE_MISMATCH
        // Some TV firmware returns no package or signer data for a file. Then only the digest GitHub published for the
        // release's own file vouches for it; without that the file is refused.
        !artifactDigestVerified && (
            packageMatches == null || archiveVersionCode == null || installedVersionCode == null ||
                archiveSigners.isNullOrEmpty() || installedSigners.isNullOrEmpty()
            ) -> ApkValidationFailure.INVALID_APK
        else -> null
    }
}

/** Android 9 and 10 only read a file's certificates when the old GET_SIGNATURES bit is set too, so both are asked for from API 28. */
internal object ApkPackageInfoQueryPolicy {
    // The newer flag is a number compiled into the app; it is only passed on from API 28, which lint cannot see through [sdkInt].
    @SuppressLint("InlinedApi")
    @Suppress("DEPRECATION")
    fun signingFlags(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        else PackageManager.GET_SIGNATURES
}

/** The digest as the GitHub Releases API writes it ("sha256:<hex>"), as 64 lower-case hex digits, or null. */
internal object ApkIntegrityPolicy {
    private val sha256 = Regex("^[0-9a-f]{64}$")

    fun normalizeSha256(raw: String?): String? {
        val value = raw?.trim()?.lowercase().orEmpty()
        return (if (value.startsWith("sha256:")) value.substringAfter(':') else value).takeIf { sha256.matches(it) }
    }
}

internal object ApkInstallerUriPolicy {
    /**
     * Android 6's installer takes file:// only and answers a content:// address with "There was a problem parsing the
     * package". From Android 7 on it is the other way round: content:// works and file:// is forbidden.
     */
    fun useFileUri(sdkInt: Int): Boolean = sdkInt < Build.VERSION_CODES.N

    /** Installers that are granted read access by name: some TV firmware does not honour the grant flag of the intent alone. */
    val KNOWN_INSTALLER_PACKAGES: Set<String> = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.amazon.packageinstaller",
        "com.miui.packageinstaller",
    )
}
