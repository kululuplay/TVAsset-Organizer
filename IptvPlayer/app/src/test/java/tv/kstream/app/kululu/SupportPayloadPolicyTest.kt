package tv.kstream.app.kululu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What may go to the support desk and what counts as its receipt. Carried over from the old app's test of the same name. */
class SupportPayloadPolicyTest {
    @Test fun onlySupportedTypesAndBoundedMessagesAreAccepted() {
        assertNull(SupportPayloadPolicy.prepare("admin", "hello", null, emptyMap()))
        assertNull(SupportPayloadPolicy.prepare("movie", " ", null, emptyMap()))
        assertNull(SupportPayloadPolicy.prepare("movie", "x".repeat(501), null, emptyMap()))
        assertNull(SupportPayloadPolicy.prepare("movie", "hello", "unexpected log", emptyMap()))
        assertNotNull(SupportPayloadPolicy.prepare("MOVIE", "x".repeat(500), null, emptyMap()))
        assertNotNull(SupportPayloadPolicy.prepare("diagnostic", "x".repeat(5000), "log", emptyMap()))
        assertNull(SupportPayloadPolicy.prepare("diagnostic", "x".repeat(5001), "log", emptyMap()))
    }

    @Test fun urlsBearerMaterialJsonSecretsAndTheAccountAreRemoved() {
        val original = "https://tv.example/custom-path/alice/s3cr3t/123\n" +
            "username=alice password=s3cr3t secret=top-secret\n" +
            "Bearer abc.def_0123\n{\"secret\":\"private-value\"}\n" +
            "last account alice streaming"
        val safe = SupportPayloadPolicy.sanitize(original, listOf("alice", "s3cr3t"))
        listOf("tv.example", "alice", "s3cr3t", "top-secret", "abc.def_0123", "private-value")
            .forEach { assertFalse("Leaked $it", safe.contains(it)) }
        assertTrue(safe.contains("last account"))
    }

    @Test fun metadataIsAnAllowlistWithStrictNumbers() {
        val payload = SupportPayloadPolicy.prepare("complaint", "help", null, mapOf(
            "username" to "alice", "serverUrl" to "https://secret.example", "deviceId" to "android-id",
            "secret" to "shh", "manufacturer" to "M".repeat(80), "model" to "TV",
            "apiLevel" to 25, "versionCode" to 127L, "decoder" to "hardware",
        ))!!
        assertEquals(setOf("manufacturer", "model", "apiLevel", "versionCode", "decoder"), payload.metadata.keys)
        assertEquals(64, (payload.metadata["manufacturer"] as String).length)
        assertEquals(127, payload.metadata["versionCode"])
        val invalid = SupportPayloadPolicy.prepare("complaint", "help", null, mapOf("apiLevel" to 25.5, "versionCode" to Long.MAX_VALUE))!!
        assertTrue(invalid.metadata.isEmpty())
    }

    @Test fun controlAndDirectionCharactersCannotFakeALine() {
        assertEquals("one\ntwothree", SupportPayloadPolicy.sanitize("one\r\ntwo\u202E\u0000three"))
    }

    @Test fun playbackLinksAreStrictIdsAndOnlyOnReports() {
        val session = "ea4c4ee1-873d-4c43-8934-d55d96e466a4"
        val incident = "b1d3d692-987f-4af5-8cd5-c0744bc77b10"
        val metadata = mapOf("playback_session_id" to session, "playback_incident_id" to incident, "content_key" to "a".repeat(64))
        val report = SupportPayloadPolicy.prepare("diagnostic", "Playback problem", null, metadata)!!
        assertEquals(metadata, report.metadata)
        assertTrue(SupportPayloadPolicy.prepare("complaint", "Help", null, metadata)!!.metadata.isEmpty())
        assertTrue(SupportPayloadPolicy.prepare("diagnostic", "Help", null, mapOf(
            "playback_session_id" to "https://example.test/private-session",
            "playback_incident_id" to "not-a-uuid",
            "content_key" to "a".repeat(63),
        ))!!.metadata.isEmpty())
        val otherIncident = report.copy(metadata = report.metadata + ("playback_incident_id" to session))
        assertNotEquals(report.fingerprint(), otherIncident.fingerprint())
    }

    @Test fun playbackLabelsNameNoAddressAndNoAccount() {
        val label = SupportPayloadPolicy.playbackLabel(
            "Channel\nrtsp://private.example/path www.example.test/movie user@example.test secret-account \u202E" + "x".repeat(200),
            listOf("secret-account"),
        )
        listOf("rtsp://", "private.example", "www.example", "user@example", "secret-account").forEach { assertFalse("Leaked $it", label.contains(it)) }
        assertFalse(label.contains('\n'))
        assertFalse(label.contains('\u202E'))
        assertTrue(label.length <= 160)
        assertTrue(label.startsWith("Channel "))
    }

    @Test fun logLimitIsInBytesAndKeepsTheNewestWholeCharacters() {
        val payload = SupportPayloadPolicy.prepare("diagnostic", "report", "🎬ö".repeat(30_000) + "END", emptyMap())!!
        val log = payload.log!!
        assertTrue(log.toByteArray(Charsets.UTF_8).size <= SupportPayloadPolicy.MAX_LOG_BYTES)
        assertTrue(log.endsWith("END"))
        assertFalse(log.contains('\uFFFD'))
        assertEquals("", SupportPayloadPolicy.utf8Tail("🎬", 3))
        assertEquals("🎬", SupportPayloadPolicy.utf8Tail("🎬", 4))
        assertEquals("", SupportPayloadPolicy.utf8Tail("abc", 0))
    }

    @Test fun aRetryKeepsItsIdentityWhateverTheOrderOfMetadata() {
        val first = SupportPayloadPolicy.prepare("movie", "Film bitte", null, linkedMapOf("model" to "TV", "apiLevel" to 25))!!
        val retry = SupportPayloadPolicy.prepare("movie", "Film bitte", null, linkedMapOf("apiLevel" to 25, "model" to "TV"))!!
        assertEquals(first.fingerprint(), retry.fingerprint())
        assertNotEquals(first.fingerprint(), first.copy(message = "Andere Bitte").fingerprint())
        assertNotEquals(first.fingerprint(), first.copy(type = "series").fingerprint())
    }

    @Test fun metadataTheDeskDoesNotTakeCannotChangeTheIdentity() {
        val first = SupportPayloadPolicy.prepare("movie", "please", null, emptyMap())!!
        val second = SupportPayloadPolicy.prepare("movie", "please", null, mapOf("username" to "alice", "url" to "https://secret.example"))!!
        assertEquals(first.fingerprint(), second.fingerprint())
    }

    @Test fun aStrictReceiptTakesTextOrNumberIds() {
        val code = "K-0123456789ABCDEF"
        assertEquals(SupportResult.Success(7L, code), SupportPayloadPolicy.receipt(true, "7", code))
        assertNotNull(SupportPayloadPolicy.receipt(true, 7L, code))
        assertNotNull(SupportPayloadPolicy.receipt(true, 7, code))
    }

    @Test fun looseTruthAndMalformedReceiptsNeverMeanSent() {
        val code = "K-0123456789ABCDEF"
        assertNull(SupportPayloadPolicy.receipt("true", 7, code))
        assertNull(SupportPayloadPolicy.receipt(1, 7, code))
        assertNull(SupportPayloadPolicy.receipt(true, 0, code))
        assertNull(SupportPayloadPolicy.receipt(true, 7.5, code))
        assertNull(SupportPayloadPolicy.receipt(true, "007", code))
        assertNull(SupportPayloadPolicy.receipt(true, "9007199254740992", code))
        assertNull(SupportPayloadPolicy.receipt(true, "7", "<html>OK</html>"))
        assertNull(SupportPayloadPolicy.receipt(true, "7", "K-abc"))
        assertNull(SupportPayloadPolicy.receipt(null, null, null))
    }

    @Test fun aReceiptOutlivesAClosedScreenForTenMinutesOnly() {
        val receipt = SupportResult.Success(7, "K-0123456789ABCDEF")
        val start = 1_000_000L
        val saved = SupportPayloadPolicy.CachedReceipt(start, receipt).encode()
        assertEquals(receipt, SupportPayloadPolicy.cachedReceipt(saved, start)?.receipt)
        assertNotNull(SupportPayloadPolicy.cachedReceipt(saved, start + SupportPayloadPolicy.RECEIPT_TTL_MS - 1))
        assertNull(SupportPayloadPolicy.cachedReceipt(saved, start + SupportPayloadPolicy.RECEIPT_TTL_MS))
        assertNull(SupportPayloadPolicy.cachedReceipt(saved, start - 1))
        assertNull(SupportPayloadPolicy.cachedReceipt("$start|7|<html>OK</html>", start))
        assertNull(SupportPayloadPolicy.cachedReceipt("$start|0|K-0123456789ABCDEF", start))
        assertNull(SupportPayloadPolicy.cachedReceipt("corrupt", start))
    }

    @Test fun theAccountNameIsSentAsItIsAndStaysRemovedEverywhereElse() {
        assertEquals("alice", SupportPayloadPolicy.account("  alice\u0000\r\n\t "))
        assertEquals("ali ce", SupportPayloadPolicy.account("ali\u202E ce"))
        assertEquals("a".repeat(64), SupportPayloadPolicy.account("a".repeat(80)))
        assertEquals("a".repeat(63), SupportPayloadPolicy.account("a".repeat(63) + "  b"))
        listOf(null, "", " \t\n ", "\u0000").forEach { assertNull(SupportPayloadPolicy.account(it)) }
        // A user name that is also the password is never sent
        assertNull(SupportPayloadPolicy.account("same", "same"))
        // The same after cleaning, trimming or cutting: the name that would be sent is the password
        listOf(" same " to "same", "same\u0000" to "same", "same" to " same\t", "a".repeat(64) + "xyz" to "a".repeat(64), "a".repeat(64) to "a".repeat(70))
            .forEach { (user, password) -> assertNull("$user / $password", SupportPayloadPolicy.account(user, password)) }
        assertEquals("alice", SupportPayloadPolicy.account("alice", "s3cr3t"))

        val secrets = listOf("alice", "s3cr3t")
        val payload = SupportPayloadPolicy.prepare(
            "diagnostic", "alice cannot play", "log of alice with s3cr3t", mapOf("account" to " alice ", "model" to "box of alice"), secrets,
        )!!
        assertEquals("alice", payload.metadata["account"])
        listOf(payload.message, payload.log!!, payload.metadata.getValue("model").toString()).forEach {
            assertFalse("Leaked in $it", it.contains("alice") || it.contains("s3cr3t"))
        }
        // No account, no key: the desk never gets an empty or a non-text value
        listOf(emptyMap<String, Any?>(), mapOf("account" to " "), mapOf("account" to null), mapOf("account" to 7)).forEach { metadata ->
            assertFalse(SupportPayloadPolicy.prepare("movie", "hello", null, metadata, secrets)!!.metadata.containsKey("account"))
        }
    }

    /** The old result carried German sentences; here it names a line of the text table, which must exist. */
    @Test fun everyFailureHasASentenceAndHttpKeepsItsStatus() {
        val english = SUPPORT_TEXT.getValue("en")
        SupportFailureKind.entries.filter { it != SupportFailureKind.HTTP }.forEach { kind ->
            assertTrue("no text for $kind", SupportResult.Failure(kind).textKey in english)
        }
        listOf(400, 401, 403, 404, 409, 413, 429, 500, 503, 599, 418, null).forEach { status ->
            assertTrue("no text for HTTP $status", SupportResult.Failure(SupportFailureKind.HTTP, status).textKey in english)
        }
        assertEquals("sup_http_403", SupportResult.Failure(SupportFailureKind.HTTP, 403).textKey)
        assertEquals("sup_http_5xx", SupportResult.Failure(SupportFailureKind.HTTP, 502).textKey)
        assertEquals("sup_http_other", SupportResult.Failure(SupportFailureKind.HTTP, 418).textKey)
        assertEquals("sup_err_network", SupportResult.Failure(SupportFailureKind.DNS).textKey)
        SUPPORT_TEXT.forEach { (lang, table) -> assertTrue("$lang: the support number has no place", "%s" in table.getValue("sup_sent")) }
    }
}
