package tv.kstream.app.kululu

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager
import kotlin.io.path.createTempDirectory

/** The rules that are new in this app: reading the desk's list of requests, the "done" notice, the log line, the trust fallback. */
class SupportRequestsTest {
    private fun request(id: Long, status: String, type: String = "movie") = SupportRequest(id, type, "text", status, "", "")

    @Test fun aRequestIsSentWholeOrNotAtAll() {
        assertEquals("Bitte ARD HD", SupportRequests.normalize("  Bitte ARD HD\r\n "))
        assertEquals("ab", SupportRequests.normalize("a\u202Eb\u0000"))
        assertNull(SupportRequests.normalize(" \n "))
        assertNotNull(SupportRequests.normalize("x".repeat(SupportRequests.MAX_MESSAGE)))
        assertNull(SupportRequests.normalize("x".repeat(SupportRequests.MAX_MESSAGE + 1)))
    }

    @Test fun theDesksListIsReadStrictly() {
        // the desk sends ids as text (64-bit numbers in PostgreSQL) and its three states
        val answer = JSONObject(
            """{"ok":true,"requests":[
            {"id":"12","code":"K-0123456789ABCDEF","type":"movie","message":"Film X","status":"done","createdAt":"2026-11-30T18:05:09.000Z"},
            {"id":11,"code":"<b>","type":"SERIES","message":" Serie Y\u202E ","status":"reviewing","createdAt":""},
            {"id":10,"type":"admin","message":"see http://files.example/a/b/1.ts","status":"whatever"},
            {"id":0,"type":"movie","message":"no id","status":"new"},
            {"id":9,"type":"movie","message":"  ","status":"new"},
            "not an object"]}""",
        )
        val list = SupportRequests.parse(answer)!!
        assertEquals(listOf(12L, 11L, 10L), list.map { it.id })
        assertEquals(SupportRequest(12, "movie", "Film X", "done", "2026-11-30T18:05:09.000Z", "K-0123456789ABCDEF"), list[0])
        assertEquals(SupportRequest(11, "series", "Serie Y", "reviewing", "", ""), list[1])
        assertEquals("", list[2].type)                 // a kind this app does not know gets no label
        assertEquals("new", list[2].status)            // an unknown state is not "done"
        assertFalse(list[2].message.contains("files.example"))
        assertNull(SupportRequests.parse(JSONObject("""{"ok":true}""")))
        assertTrue(SupportRequests.parse(JSONObject("""{"ok":true,"requests":[]}"""))!!.isEmpty())
        assertNotNull(SupportRequests.date("2026-11-30T18:05:09.000Z"))
        assertNull(SupportRequests.date("yesterday"))
        assertNull(SupportRequests.date("2026-13-45T99:99:99.000Z"))
    }

    @Test fun aFinishedRequestIsAnnouncedOnce() {
        val items = listOf(request(5, "done"), request(4, "new"), request(3, "done"), request(2, "reviewing"), request(7, "done"))
        assertEquals(listOf(7L, 5L, 3L), SupportRequests.newlyDone(items, emptySet()).map { it.id })
        assertEquals(listOf(7L), SupportRequests.newlyDone(items, setOf(3L, 5L)).map { it.id })
        assertTrue(SupportRequests.newlyDone(items, setOf(3L, 5L, 7L)).isEmpty())
    }

    @Test fun theDeskIsAskedOnlyWhenThereIsSomethingToWaitFor() {
        val every = SupportRequests.CHECK_EVERY_MS
        val now = 100 * every
        // never registered: no requests can exist
        assertFalse(SupportRequests.checkDue(registered = false, asked = false, open = true, lastCheck = 0, now = now))
        // after the update: one look for requests made with the old app
        assertTrue(SupportRequests.checkDue(registered = true, asked = false, open = false, lastCheck = 0, now = now))
        // nothing open: no more asking
        assertFalse(SupportRequests.checkDue(registered = true, asked = true, open = false, lastCheck = 0, now = now))
        // something open: at most once per interval
        assertFalse(SupportRequests.checkDue(registered = true, asked = true, open = true, lastCheck = now - every + 1, now = now))
        assertTrue(SupportRequests.checkDue(registered = true, asked = true, open = true, lastCheck = now - every, now = now))
        // a clock that was set back must not silence it for ever
        assertTrue(SupportRequests.checkDue(registered = true, asked = true, open = true, lastCheck = now + 5 * every, now = now))
    }

    @Test fun aLogLineHoldsNoAddressAndNoAccount() {
        val user = "alice"
        val pass = "s3cr3t"
        val line = AppLog.safe("load live: HttpError: http://portal.example/live/$user/$pass/42.ts failed for $user\r\nnext", listOf(user, pass))
        listOf(user, pass, "portal.example", "\r").forEach { assertFalse("Leaked $it", line.contains(it)) }
        assertTrue(line.startsWith("load live: HttpError: "))
        assertTrue(AppLog.safe("x".repeat(50_000), emptyList()).length <= 4_000)
    }

    @Test fun theLogKeepsTheNewestLinesAndStaysSmall() {
        val dir = createTempDirectory("applog").toFile()
        try {
            AppLog.open(dir)
            repeat(300) { AppLog.line("Test", "entry $it " + "x".repeat(1_000)) } // about 300 KiB through a log of at most 2 x 96 KiB
            val all = AppLog.recentText()
            assertTrue(all.trimEnd().lines().last().contains("entry 299 "))
            assertFalse("the oldest lines are gone", all.contains("entry 0 "))
            assertTrue(dir.listFiles().orEmpty().sumOf { it.length() } < 2 * 100 * 1024)
            val tail = AppLog.recentText(5_000)
            assertTrue(tail.length <= 5_000)
            assertTrue("starts with a whole line", Regex("""\d{4}-\d\d-\d\d \S+ Test: entry \d+ x+""").matches(tail.lines().first()))
        } finally {
            dir.deleteRecursively()
        }
    }

    private class Trust(private val accepts: Boolean) : X509TrustManager {
        var asked = 0
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            asked++
            if (!accepts) throw CertificateException("refused")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Test fun theBundledRootIsOnlyAFallback() {
        val chain = emptyArray<X509Certificate>()
        // the device trusts the chain: the bundled root is not even asked
        Trust(false).let { bundled -> FallbackTrustManager(Trust(true), bundled).checkServerTrusted(chain, "RSA"); assertEquals(0, bundled.asked) }
        // the device does not know the root, the bundled one anchors the chain
        Trust(true).let { bundled -> FallbackTrustManager(Trust(false), bundled).checkServerTrusted(chain, "RSA"); assertEquals(1, bundled.asked) }
        // nobody trusts it: refused, with the device's own reason
        val system = CertificateException("system says no")
        val refusing = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = throw system
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        try {
            FallbackTrustManager(refusing, Trust(false)).checkServerTrusted(chain, "RSA")
            fail("a chain nobody trusts was accepted")
        } catch (e: CertificateException) {
            assertSame(system, e)
            assertEquals(1, e.suppressed.size)
        }
    }
}
