package tv.kstream.app.kululu

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.kstream.app.kululu.UpdateRolloutGatePolicy.Outcome

/** The updater's rules, with the cases of the old app's tests (com.iptv.player.update) and the releases list on top. */
class UpdatePolicyTest {

    // ---- rollout gate (update-rollout.json) ----

    @Test fun `future policy allows the last known-good release regardless of pause`() {
        assertEquals(Outcome.Allow, decide(candidate = "1.5.83", target = "1.5.84", percent = 0, paused = true))
        assertEquals(Outcome.Allow, decide(candidate = "1.5.82", target = "1.5.84", percent = 0, paused = true))
    }

    @Test fun `future policy holds a release between stable and target`() {
        // 1.5.84 is out but the policy already targets 1.5.85 with a hold: the older build must not slip past it
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.84", target = "1.5.85", percent = 0, paused = true))
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.84", target = "1.5.85", percent = 100))
    }

    @Test fun `future policy without a stable fallback holds every older release`() {
        assertEquals(Outcome.Hold(null), decide(candidate = "1.5.83", target = "1.5.84", percent = 100, stable = null))
    }

    @Test fun `emergency admits only the exact target`() {
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.84", target = "1.5.85", percent = 100, emergency = true))
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.86", target = "1.5.85", percent = 100, emergency = true))
    }

    @Test fun `exact target holds a paused cohort and preserves stable fallback`() {
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.84", target = "1.5.84", percent = 100, paused = true))
    }

    @Test fun `exact target opens a full cohort and closes an empty one`() {
        assertEquals(Outcome.Allow, decide(candidate = "1.5.84", target = "1.5.84", percent = 100))
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.84", target = "1.5.84", percent = 0))
    }

    @Test fun `a partial rollout puts a device on the same side every time`() {
        val devices = (1..400).map { "device-$it" }
        val admitted = devices.filter { decide("2.0.1", "2.0.1", percent = 50, stable = "2.0.0", device = it) == Outcome.Allow }
        assertTrue("about half, got ${admitted.size}", admitted.size in 150..250)
        assertEquals(admitted, devices.filter { decide("2.0.1", "2.0.1", percent = 50, stable = "2.0.0", device = it) == Outcome.Allow })
        // raising the share keeps everyone who was already in
        assertTrue(admitted.all { decide("2.0.1", "2.0.1", percent = 75, stable = "2.0.0", device = it) == Outcome.Allow })
    }

    @Test fun `stale malformed or unavailable policy fails closed`() {
        assertEquals(Outcome.Hold("1.5.83"), decide(candidate = "1.5.85", target = "1.5.84", percent = 100))
        assertEquals(Outcome.Hold(null), UpdateRolloutGatePolicy.decide(404, null, "1.5.84", DEVICE))
        assertEquals(Outcome.Hold(null), UpdateRolloutGatePolicy.decide(200, "not-json", "1.5.84", DEVICE))
        assertEquals(Outcome.Hold(null), UpdateRolloutGatePolicy.decide(200, "", "1.5.84", DEVICE))
        assertEquals(Outcome.Hold(null), UpdateRolloutGatePolicy.decide(200, "[]", "1.5.84", DEVICE))
        assertEquals(Outcome.Hold(null), UpdateRolloutGatePolicy.decide(500, policy(target = "1.5.84"), "1.5.84", DEVICE))
    }

    @Test fun `a policy this client does not fully understand fails closed`() {
        fun held(body: String, candidate: String = "1.5.84") = assertEquals(body, Outcome.Hold(null), UpdateRolloutGatePolicy.decide(200, body, candidate, DEVICE))
        val good = policy(target = "1.5.84")
        assertEquals(Outcome.Allow, UpdateRolloutGatePolicy.decide(200, good, "1.5.84", DEVICE))
        held(good.replace("\"schema\":1", "\"schema\":2"))
        held(good.replace("\"schema\":1,", ""))
        held(good.replace("\"salt\"", "\"minAndroid\":23,\"salt\"")) // a key from a newer schema
        held(good.replace("\"rolloutPercent\":100", "\"rolloutPercent\":\"100\""))
        held(good.replace("\"rolloutPercent\":100", "\"rolloutPercent\":100.0"))
        held(good.replace("\"rolloutPercent\":100", "\"rolloutPercent\":101"))
        held(good.replace("\"paused\":false", "\"paused\":\"false\""))
        held(good.replace("\"emergency\":false,", ""))
        held(good.replace("\"salt\":\"release-1.5.84\"", "\"salt\":\"\""))
        held(good.replace("\"stableVersion\":\"1.5.83\"", "\"stableVersion\":\"1.5.84\"")) // not older than the target
        held(good.replace("\"targetVersion\":\"1.5.84\"", "\"targetVersion\":\"1.5.84-beta\""))
        held("$good {\"paused\":false}") // something after the object
        held(good.replace("\"salt\":\"release-1.5.84\"", "\"salt\":\"${"x".repeat(5000)}\"")) // longer than a policy ever is
        held(good, candidate = "1.5.84-rc1")
        assertEquals("no device id", Outcome.Hold(null), UpdateRolloutGatePolicy.decide(200, good, "1.5.84", " "))
    }

    @Test fun `emergency opens its exact target despite manual pause`() {
        assertEquals(Outcome.Allow, decide(candidate = "1.5.84", target = "1.5.84", percent = 0, paused = true, emergency = true))
    }

    @Test fun `the policy file as the release workflow writes it is understood`() {
        val live = """
            {
              "schema": 1,
              "targetVersion": "2.0.0",
              "stableVersion": "1.6.5",
              "rolloutPercent": 100,
              "paused": false,
              "emergency": false,
              "salt": "release-2.0.0"
            }
        """.trimIndent() + "\n"
        assertEquals(Outcome.Allow, UpdateRolloutGatePolicy.decide(200, live, "2.0.0", DEVICE))
        assertEquals(Outcome.Hold("1.6.5"), UpdateRolloutGatePolicy.decide(200, live, "2.0.1", DEVICE))
    }

    // ---- version comparison ----

    @Test fun `versions compare by number not by text`() {
        assertEquals(0, UpdateRolloutGatePolicy.compareVersions("2.0", "2.0.0"))
        assertTrue(UpdateRolloutGatePolicy.compareVersions("1.5.100", "1.5.99") > 0)
        assertTrue(UpdateRolloutGatePolicy.compareVersions("1.6.5", "2.0.0") < 0)
        assertTrue(UpdateRolloutGatePolicy.compareVersions("2.0.0.1", "2.0.0") > 0)
    }

    @Test fun `only a strictly higher version is newer`() {
        assertTrue(UpdateReleases.isNewer("2.0.1", "2.0.0"))
        assertTrue(UpdateReleases.isNewer("2.0.10", "2.0.9"))
        assertTrue(UpdateReleases.isNewer("2.1", "2.0.5"))
        assertTrue(UpdateReleases.isNewer("2.0.0", "1.6.5"))
        assertFalse(UpdateReleases.isNewer("2.0.0", "2.0.0"))
        assertFalse(UpdateReleases.isNewer("2.0", "2.0.0"))
        assertFalse(UpdateReleases.isNewer("1.6.5", "2.0.0"))
        // a debug or preview build name still compares by its numbers
        assertFalse(UpdateReleases.isNewer("2.0.0", "2.0.0-debug"))
        assertTrue(UpdateReleases.isNewer("2.0.1", "2.0.0-debug"))
    }

    // ---- the releases list and what is offered from it ----

    @Test fun `only published production releases are read from the list`() {
        val sha = "ab".repeat(32)
        val list = """[
            {"tag_name":"v2.1.0-beta1","draft":false,"prerelease":true,"body":"x","assets":[]},
            {"tag_name":"v2.0.2","draft":true,"prerelease":false,"body":"x","assets":[]},
            {"tag_name":"nightly","draft":false,"prerelease":false,"body":"x","assets":[]},
            {"tag_name":"v2.0.1","draft":false,"prerelease":false,"body":"Min-Android-API: 26\n\nFaster channel switching.",
             "assets":[{"name":"mapping.txt","browser_download_url":"https://github.com/o/r/releases/download/v2.0.1/mapping.txt","size":5},
                       {"name":"KululuIPTV-v2.0.1.apk","browser_download_url":"https://github.com/o/r/releases/download/v2.0.1/KululuIPTV-v2.0.1.apk",
                        "size":31457280,"digest":"sha256:$sha"}]},
            {"tag_name":"","name":"2.0.0","body":null,"assets":[{"name":"old.APK","browser_download_url":"https://example.test/old.apk","digest":null}]}
        ]"""
        val releases = UpdateReleases.published(list)
        assertEquals(listOf("2.0.1", "2.0.0"), releases.map { it.versionName })
        val newest = releases[0]
        assertEquals("https://github.com/o/r/releases/download/v2.0.1/KululuIPTV-v2.0.1.apk", newest.apkUrl)
        assertEquals(31_457_280L, newest.apkSize)
        assertEquals(sha, newest.apkSha256)
        assertEquals("• Faster channel switching", newest.notes)
        assertEquals(26, newest.minAndroidApi)
        val older = releases[1]
        assertEquals("https://example.test/old.apk", older.apkUrl)
        assertEquals(-1L, older.apkSize)
        assertNull(older.apkSha256)
        assertNull("an empty release text gives no notes", older.notes)
        assertEquals(23, older.minAndroidApi)
        assertEquals(emptyList<UpdateInfo>(), UpdateReleases.published("[]"))
    }

    @Test fun `the candidate is the newest installable release and only when it is newer`() {
        val releases = listOf(release("2.1.0", 26), release("2.0.1", 23), release("2.0.0", 23))
        assertEquals("2.1.0", UpdateReleases.candidate(UpdateCandidatePolicy.installable(releases, 30), "2.0.0")?.versionName)
        assertEquals("2.0.1", UpdateReleases.candidate(UpdateCandidatePolicy.installable(releases, 23), "2.0.0")?.versionName)
        assertNull(UpdateReleases.candidate(UpdateCandidatePolicy.installable(releases, 23), "2.0.1"))
        assertNull(UpdateReleases.candidate(UpdateCandidatePolicy.installable(releases, 30), "2.1.0"))
        assertNull(UpdateReleases.candidate(emptyList(), "2.0.0"))
    }

    @Test fun `a held candidate falls back to the policy's stable release or waits`() {
        val releases = listOf(release("2.0.2", 23), release("2.0.1", 23), release("2.0.0", 23))
        val candidate = releases[0]
        assertEquals(UpdateResult.Available(candidate), UpdateReleases.afterGate(releases, candidate, "2.0.0", Outcome.Allow))
        assertEquals(UpdateResult.Available(releases[1]), UpdateReleases.afterGate(releases, candidate, "2.0.0", Outcome.Hold("2.0.1")))
        // already on the stable release, the policy unreadable, or the stable release not among the installable ones
        assertEquals(UpdateResult.Deferred("2.0.2"), UpdateReleases.afterGate(releases, candidate, "2.0.1", Outcome.Hold("2.0.1")))
        assertEquals(UpdateResult.Deferred("2.0.2"), UpdateReleases.afterGate(releases, candidate, "2.0.0", Outcome.Hold(null)))
        assertEquals(UpdateResult.Deferred("2.0.2"), UpdateReleases.afterGate(releases, candidate, "2.0.0", Outcome.Hold("1.9.9")))
    }

    // ---- minimum Android of a release ----

    @Test fun `marker line in the release body is parsed`() {
        assertEquals(26, ReleaseCompatibilityPolicy.parseMinAndroidApi("Min-Android-API: 26\n\nNotes"))
        assertEquals(23, ReleaseCompatibilityPolicy.parseMinAndroidApi("min-android-api:23\r\n- Faster zapping"))
        // a heading a human added above the CI line does not hide it
        assertEquals(26, ReleaseCompatibilityPolicy.parseMinAndroidApi("## Notes\n Min-Android-API: 26 "))
    }

    @Test fun `prose and malformed markers are ignored`() {
        assertNull(ReleaseCompatibilityPolicy.parseMinAndroidApi(null))
        assertNull(ReleaseCompatibilityPolicy.parseMinAndroidApi(""))
        assertNull(ReleaseCompatibilityPolicy.parseMinAndroidApi("Min-Android-API: 26 will be required next year"))
        assertNull(ReleaseCompatibilityPolicy.parseMinAndroidApi("Min-Android-API: abc"))
        assertNull(ReleaseCompatibilityPolicy.parseMinAndroidApi("Min-Android-API: 0"))
    }

    @Test fun `releases without a marker default by version`() {
        assertEquals(21, ReleaseCompatibilityPolicy.minAndroidApi("1.5.95", "Bug fixes."))
        assertEquals(23, ReleaseCompatibilityPolicy.minAndroidApi("1.5.96", null))
        assertEquals(23, ReleaseCompatibilityPolicy.minAndroidApi("1.5.97", ""))
        assertEquals(23, ReleaseCompatibilityPolicy.minAndroidApi("1.6.0", "Notes"))
        assertEquals(23, ReleaseCompatibilityPolicy.minAndroidApi("2.0.0", "Notes"))
        assertEquals(26, ReleaseCompatibilityPolicy.minAndroidApi("1.5.95", "Min-Android-API: 26"))
    }

    @Test fun `android version names follow the API level`() {
        val expected = mapOf(21 to 5, 23 to 6, 24 to 7, 26 to 8, 28 to 9, 29 to 10, 31 to 12, 32 to 12, 33 to 13, 34 to 14, 36 to 16)
        expected.forEach { (api, version) -> assertEquals("API $api", version, ReleaseCompatibilityPolicy.androidVersion(api)) }
    }

    @Test fun `incompatible releases are skipped in favour of the next older one`() {
        val releases = listOf(release("1.6.0", 26), release("1.5.97", 23), release("1.5.96", 23), release("1.5.95", 21))
        assertEquals(listOf("1.5.97", "1.5.96", "1.5.95"), UpdateCandidatePolicy.installable(releases, deviceSdkInt = 23).map { it.versionName })
        assertEquals(listOf("1.5.97", "1.5.96", "1.5.95"), UpdateCandidatePolicy.installable(releases, deviceSdkInt = 25).map { it.versionName })
        assertEquals(listOf("1.5.95"), UpdateCandidatePolicy.installable(releases, deviceSdkInt = 22).map { it.versionName })
        assertEquals(releases, UpdateCandidatePolicy.installable(releases, deviceSdkInt = 26))
        assertEquals(emptyList<UpdateInfo>(), UpdateCandidatePolicy.installable(releases, deviceSdkInt = 19))
    }

    // ---- release notes for the viewer ----

    @Test fun `the CI line of a release body is hidden`() {
        assertNull(ReleaseNotesPolicy.customerFacing("Automated signed build from commit 0123456789abcdef."))
        assertNull(ReleaseNotesPolicy.customerFacing(null))
    }

    @Test fun `human notes become compact bullets`() {
        val result = ReleaseNotesPolicy.customerFacing(
            """
            ## What's changed
            - Faster channel switching
            - Improved HEVC compatibility
            """.trimIndent(),
        )
        assertEquals("• Faster channel switching\n• Improved HEVC compatibility", result)
    }

    @Test fun `technical references are removed without leaking links or hashes`() {
        val result = ReleaseNotesPolicy.customerFacing(
            """
            - More reliable sign-in (#42)
            - Full Changelog: https://github.com/example/compare/v1...v2
            - commit abcdef1234567890
            """.trimIndent(),
        ).orEmpty()
        assertEquals("• More reliable sign-in", result)
        assertFalse(result.contains("http"))
        assertFalse(result.contains("abcdef"))
    }

    @Test fun `the minimum Android line is not shown to the viewer`() {
        assertEquals("• Faster channel switching", ReleaseNotesPolicy.customerFacing("Min-Android-API: 23\n\n- Faster channel switching"))
        assertNull(ReleaseNotesPolicy.customerFacing("Min-Android-API: 23"))
    }

    @Test fun `long notes are capped so the buttons stay on the screen`() {
        val result = ReleaseNotesPolicy.customerFacing((1..9).joinToString("\n") { "- Point $it " + "x".repeat(300) }).orEmpty()
        assertEquals(5, result.lines().size)
        assertTrue(result.lines().all { it.length <= 162 }) // bullet, space and 160 characters
    }

    // ---- the question on the home screen ----

    private val now = 1_790_000_000_000L
    private val day = UpdatePromptPolicy.REPROMPT_INTERVAL_MS

    @Test fun `an update nobody dismissed is announced`() {
        assertTrue(shouldPrompt(dismissal = null))
    }

    @Test fun `a release the device cannot run is never announced`() {
        assertFalse(shouldPrompt(deviceSdkInt = 22, dismissal = null))
        assertFalse(shouldPrompt(deviceSdkInt = 22, dismissal = dismissed("1.5.90", now - 10 * day)))
        assertTrue(shouldPrompt(deviceSdkInt = 23, dismissal = null))
    }

    @Test fun `later keeps the same version quiet for a day`() {
        assertFalse(shouldPrompt(dismissal = dismissed("1.5.97", now)))
        assertFalse(shouldPrompt(dismissal = dismissed("1.5.97", now - day + 1)))
        assertTrue(shouldPrompt(dismissal = dismissed("1.5.97", now - day)))
        assertTrue(shouldPrompt(dismissal = dismissed("1.5.97", now - 30 * day)))
    }

    @Test fun `dismissing an older version does not silence a newer one`() {
        assertTrue(shouldPrompt(dismissal = dismissed("1.5.96", now)))
    }

    @Test fun `a marker stamped by a wrong clock is ignored beyond a day`() {
        // slightly ahead (clock corrected backwards by minutes): still quiet
        assertFalse(shouldPrompt(dismissal = dismissed("1.5.97", now + day - 1)))
        // implausibly far ahead: honouring it could silence the question for years
        assertTrue(shouldPrompt(dismissal = dismissed("1.5.97", now + day)))
    }

    // ---- the downloaded file ----

    private val signer = setOf("stable-signing-cert")

    @Test fun `valid newer matching APK passes`() {
        assertNull(evaluate())
    }

    @Test fun `empty or truncated download is rejected`() {
        assertEquals(ApkValidationFailure.MISSING, evaluate(fileSize = 0))
        assertEquals(ApkValidationFailure.INCOMPLETE, evaluate(fileSize = 90, expectedSize = 100))
    }

    @Test fun `installer staging space is required after download`() {
        assertEquals(ApkValidationFailure.INSUFFICIENT_STORAGE, evaluate(fileSize = 100, expectedSize = 100, availableBytes = 199))
        assertNull(evaluate(fileSize = 100, expectedSize = 100, availableBytes = 200))
        assertNull("free space unknown", evaluate(availableBytes = -1))
    }

    @Test fun `another app's package is rejected`() {
        assertEquals(ApkValidationFailure.WRONG_PACKAGE, evaluate(packageMatches = false))
        assertEquals(ApkValidationFailure.WRONG_PACKAGE, evaluate(packageMatches = false, artifactDigestVerified = true))
    }

    @Test fun `same or older version is rejected`() {
        assertEquals(ApkValidationFailure.NOT_NEWER, evaluate(archiveVersion = 117, installedVersion = 117))
        assertEquals(ApkValidationFailure.NOT_NEWER, evaluate(archiveVersion = 116, installedVersion = 117, artifactDigestVerified = true))
    }

    @Test fun `different signing certificate is rejected`() {
        assertEquals(ApkValidationFailure.SIGNATURE_MISMATCH, evaluate(archiveSigners = setOf("different-cert")))
    }

    @Test fun `verified official digest tolerates missing OEM signer metadata`() {
        assertNull(evaluate(archiveSigners = emptySet(), installedSigners = emptySet(), artifactDigestVerified = true))
    }

    @Test fun `verified official digest tolerates unavailable OEM package metadata`() {
        assertNull(
            evaluate(
                packageMatches = null, archiveVersion = null, installedVersion = null, archiveSigners = null, installedSigners = null,
                artifactDigestVerified = true,
            ),
        )
    }

    @Test fun `unavailable package metadata without verified digest is rejected`() {
        assertEquals(ApkValidationFailure.INVALID_APK, evaluate(packageMatches = null))
    }

    @Test fun `missing signer metadata without a verified digest is rejected`() {
        assertEquals(ApkValidationFailure.INVALID_APK, evaluate(archiveSigners = emptySet()))
    }

    @Test fun `verified digest never overrides a real signer mismatch`() {
        assertEquals(ApkValidationFailure.SIGNATURE_MISMATCH, evaluate(archiveSigners = setOf("different-cert"), artifactDigestVerified = true))
    }

    @Test fun `archive that needs a newer Android is rejected despite a verified digest`() {
        assertEquals(ApkValidationFailure.INCOMPATIBLE_ANDROID, evaluate(archiveMinSdk = 26, deviceSdkInt = 25, artifactDigestVerified = true))
        assertEquals(ApkValidationFailure.INCOMPATIBLE_ANDROID, evaluate(archiveMinSdk = 26, deviceSdkInt = 25))
        assertNull(evaluate(archiveMinSdk = 26, deviceSdkInt = 26))
    }

    @Test fun `unreadable archive below the release minimum is incompatible not invalid`() {
        // An older Android cannot read a package that needs a newer one at all
        for (digestVerified in listOf(true, false)) {
            assertEquals(
                ApkValidationFailure.INCOMPATIBLE_ANDROID,
                evaluate(
                    packageMatches = null, archiveVersion = null, archiveSigners = null, artifactDigestVerified = digestVerified,
                    releaseMinSdk = 26, deviceSdkInt = 25,
                ),
            )
        }
    }

    @Test fun `unreadable archive on a supported Android keeps the existing verdicts`() {
        assertEquals(ApkValidationFailure.INVALID_APK, evaluate(packageMatches = null, releaseMinSdk = 23, deviceSdkInt = 23))
        assertNull(
            evaluate(
                packageMatches = null, archiveVersion = null, installedVersion = null, archiveSigners = null, installedSigners = null,
                artifactDigestVerified = true, releaseMinSdk = 23, deviceSdkInt = 23,
            ),
        )
    }

    @Test fun `compatibility is decided after download integrity and before everything else`() {
        assertEquals(ApkValidationFailure.INCOMPLETE, evaluate(fileSize = 90, expectedSize = 100, archiveMinSdk = 26, deviceSdkInt = 23))
        assertEquals(
            ApkValidationFailure.INCOMPATIBLE_ANDROID,
            evaluate(
                availableBytes = 0, packageMatches = false, archiveVersion = 100, archiveSigners = setOf("different-cert"),
                archiveMinSdk = 26, deviceSdkInt = 23,
            ),
        )
    }

    @Test fun `GitHub sha256 digest is normalized safely`() {
        val hex = "ab".repeat(32)
        assertEquals(hex, ApkIntegrityPolicy.normalizeSha256("sha256:$hex"))
        assertEquals(hex, ApkIntegrityPolicy.normalizeSha256(hex.uppercase()))
        assertNull(ApkIntegrityPolicy.normalizeSha256("sha256:not-a-digest"))
        assertNull(ApkIntegrityPolicy.normalizeSha256(null))
    }

    @Suppress("DEPRECATION")
    @Test fun `signing query asks for both flags from API 28 and the legacy one before`() {
        val flags = ApkPackageInfoQueryPolicy.signingFlags(28)
        assertTrue(flags and PackageManager.GET_SIGNATURES != 0)
        assertTrue(flags and PackageManager.GET_SIGNING_CERTIFICATES != 0)
        assertEquals(PackageManager.GET_SIGNATURES, ApkPackageInfoQueryPolicy.signingFlags(27))
    }

    @Test fun `Android 6 gets a file address and later versions a content address`() {
        assertTrue(ApkInstallerUriPolicy.useFileUri(23))
        assertFalse(ApkInstallerUriPolicy.useFileUri(24))
        assertFalse(ApkInstallerUriPolicy.useFileUri(34))
        assertTrue(
            ApkInstallerUriPolicy.KNOWN_INSTALLER_PACKAGES.containsAll(
                listOf("com.android.packageinstaller", "com.google.android.packageinstaller", "com.amazon.packageinstaller"),
            ),
        )
    }

    @Test fun `every verdict on a file has its own text for the viewer`() {
        val english = UPDATE_TEXT.getValue("en")
        ApkValidationFailure.entries.forEach { assertTrue("${it.name} has no text", it.text in english) }
        assertEquals(ApkValidationFailure.entries.size, ApkValidationFailure.entries.map { it.text }.toSet().size)
        // the lines that carry a version must keep their placeholder in every language
        UPDATE_TEXT.forEach { (lang, lines) ->
            listOf("upd_available", "upd_staged", "upd_err_android").forEach { assertTrue("$lang.$it", "%s" in lines.getValue(it)) }
        }
    }

    // ---- helpers ----

    private fun policy(target: String, percent: Int = 100, paused: Boolean = false, emergency: Boolean = false, stable: String? = "1.5.83") =
        """{"schema":1,"targetVersion":"$target","stableVersion":${stable?.let { "\"$it\"" }},"rolloutPercent":$percent,""" +
            """"paused":$paused,"emergency":$emergency,"salt":"release-$target"}"""

    private fun decide(
        candidate: String, target: String, percent: Int, paused: Boolean = false, emergency: Boolean = false,
        stable: String? = "1.5.83", device: String = DEVICE,
    ): Outcome = UpdateRolloutGatePolicy.decide(200, policy(target, percent, paused, emergency, stable), candidate, device)

    private fun release(version: String, minAndroidApi: Int) = UpdateInfo(
        versionName = version, apkUrl = "https://example.test/KululuIPTV-v$version.apk", apkSize = 1L, apkSha256 = null,
        notes = null, minAndroidApi = minAndroidApi,
    )

    private fun dismissed(version: String, atMs: Long) = UpdatePromptPolicy.Dismissal(version, atMs)

    private fun shouldPrompt(deviceSdkInt: Int = 30, dismissal: UpdatePromptPolicy.Dismissal?) =
        UpdatePromptPolicy.shouldPrompt(release("1.5.97", 23), deviceSdkInt, dismissal, now)

    private fun evaluate(
        fileSize: Long = 100,
        expectedSize: Long = 100,
        availableBytes: Long = 1_000,
        packageMatches: Boolean? = true,
        archiveVersion: Long? = 118,
        installedVersion: Long? = 117,
        archiveSigners: Set<String>? = signer,
        installedSigners: Set<String>? = signer,
        artifactDigestVerified: Boolean = false,
        archiveMinSdk: Int? = null,
        releaseMinSdk: Int? = null,
        deviceSdkInt: Int = 30,
    ) = ApkInstallPolicy.evaluate(
        fileSize = fileSize,
        expectedSize = expectedSize,
        availableBytes = availableBytes,
        packageMatches = packageMatches,
        archiveVersionCode = archiveVersion,
        installedVersionCode = installedVersion,
        archiveSigners = archiveSigners,
        installedSigners = installedSigners,
        artifactDigestVerified = artifactDigestVerified,
        archiveMinSdk = archiveMinSdk,
        releaseMinSdk = releaseMinSdk,
        deviceSdkInt = deviceSdkInt,
    )

    private companion object {
        const val DEVICE = "device-42"
    }
}
