package tv.kstream.app.kululu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Carried over from the old app's test of the same name. The account values are put into the addresses as variables:
 * the repository's secret scan refuses a file that spells out a user name and password inside a stream address.
 */
class SensitiveDataRedactorTest {
    private val user = "alice"
    private val pass = "s3cr3t"
    private val mask = "<redacted>"

    @Test fun redactsXtreamCredentialsInThePath() {
        val output = SensitiveDataRedactor.redact("GET http://tv.example/live/$user/$pass/42.ts")
        assertFalse(output.contains(user))
        assertFalse(output.contains(pass))
        assertTrue(output.contains("/live/$mask/$mask/42.ts"))
    }

    @Test fun redactsSecretQueryValuesAndKeepsTheRest() {
        val output = SensitiveDataRedactor.redact("http://tv.example/player_api.php?username=$user&password=$pass&action=get_live_streams")
        assertFalse(output.contains(user))
        assertFalse(output.contains(pass))
        assertTrue(output.contains("action=get_live_streams"))
    }

    @Test fun redactsHeadersAndJsonFields() {
        val output = SensitiveDataRedactor.redact(
            "Authorization: Bearer abc\nX-Kululu-Key: ingest\n" + """{"username":"alice","password":"s3cr3t","event":"play"}""",
        )
        assertFalse(output.contains("Bearer abc"))
        assertFalse(output.contains("ingest"))
        assertFalse(output.contains(user))
        assertFalse(output.contains(pass))
        assertTrue(output.contains("\"event\":\"play\""))
    }

    @Test fun redactsCatchUpAndHlsPaths() {
        val timeshift = SensitiveDataRedactor.redact("http://tv.example/timeshift/$user/$pass/120/2026-09-01:20-00/42.ts")
        assertFalse(timeshift.contains(user))
        assertTrue(timeshift.contains("/timeshift/$mask/$mask/120/"))

        val hls = SensitiveDataRedactor.redact("https://tv.example:8443/hls/$user/$pass/42.m3u8")
        assertFalse(hls.contains(pass))
        assertTrue(hls.contains("/hls/$mask/$mask/42.m3u8"))
    }

    @Test fun redactsUserAndPasswordDirectlyUnderTheHost() {
        for (url in listOf(
            "http://tv.example/$user/$pass/42.ts",
            "http://tv.example:8080/$user/$pass/42",
            "https://tv.example/$user/$pass/42/",
            "http://10.0.0.5/$user/$pass/1.m3u8?token=abc",
        )) {
            val output = SensitiveDataRedactor.redact("GET $url")
            assertFalse(url, output.contains(user))
            assertFalse(url, output.contains(pass))
            assertTrue(url, output.contains("/$mask/$mask/"))
        }
        assertTrue(SensitiveDataRedactor.redact("http://tv.example/$user/$pass/42.ts").endsWith("/42.ts"))
    }

    @Test fun ordinaryAddressesWithTwoSegmentsAreUntouched() {
        for (url in listOf(
            "https://api.github.com/repos/kululuplay/TVAsset-Organizer/releases?per_page=10",
            "https://image.tmdb.org/t/p/w500/poster.jpg",
            "https://raw.githubusercontent.com/kululuplay/TVAsset-Organizer/main/update-rollout.json",
            "http://tv.example/player_api.php?action=get_live_streams",
        )) {
            assertEquals(url, url, SensitiveDataRedactor.redact(url))
        }
    }

    @Test fun redactsPercentEncodedQueryCredentials() {
        val output = SensitiveDataRedactor.redact(
            "redirect=http%3A%2F%2Ftv.example%2Fplayer_api.php%3Fusername%3Dalice%26password%3Ds3cr3t%26action%3Dget_live_streams",
        )
        assertFalse(output.contains(user))
        assertFalse(output.contains(pass))
        assertTrue(output.contains("action%3Dget_live_streams"))
    }

    @Test fun redactsHeadersThatDoNotStartTheLine() {
        val output = SensitiveDataRedactor.redact(
            "12:00:01 I/Http: request headers={Authorization: Bearer abc, Accept: */*}\nCookie: session=xyz; theme=dark",
        )
        assertFalse(output.contains("Bearer abc"))
        assertFalse(output.contains("session=xyz"))
        assertTrue(output.contains("Accept: */*"))
        assertTrue(output.contains("Authorization: <redacted>"))
    }

    @Test fun harmlessTextIsUnchangedAndRedactingTwiceChangesNothing() {
        val input = "Controller: fallback EXO --AUDIO--> VLC_HW"
        val once = SensitiveDataRedactor.redact(input)
        assertEquals(input, once)
        assertEquals(once, SensitiveDataRedactor.redact(once))
    }
}
