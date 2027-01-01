package tv.kstream.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class LogicTest {
    @Test fun hostIsNormalized() {
        assertEquals("http://example.com:8080", normalizeHost("  example.com:8080/ "))
        assertEquals("https://example.com", normalizeHost("https://example.com/get.php?username=user&password=pass"))
        assertEquals("", normalizeHost("   "))
    }

    @Test fun countryMapsToLanguage() {
        mapOf("TR" to "tr", "fr" to "fr", "AT" to "de", "IT" to "it", "BR" to "pt", "BE" to "nl",
            "EG" to "ar", "MX" to "es", "CY" to "el", "KZ" to "ru", "US" to "en", "JP" to "en")
            .forEach { (country, lang) -> assertEquals(country, lang, langForCountry(country)) }
    }

    @Test fun traceCountryIsParsed() {
        assertEquals("TR", parseTraceLoc("fl=1f1\nip=1.2.3.4\nloc=TR\ntls=TLSv1.3"))
        assertNull(parseTraceLoc("<html>blocked</html>"))
    }

    @Test fun everyLanguageHasEveryString() {
        assertEquals(11, TRANSLATIONS.size)
        val keys = TRANSLATIONS.getValue("en").keys
        TRANSLATIONS.forEach { (lang, table) ->
            assertEquals("keys of $lang", keys, table.keys)
            table.forEach { (k, v) -> assert(v.isNotBlank()) { "$lang.$k is empty" } }
        }
    }

    @Test fun searchIgnoresCaseAndAccents() {
        assertEquals("teskilat", fold("Teşkilat"))
        assertEquals("istanbul isiklari", fold("İSTANBUL IŞIKLARI"))
        assertEquals("cocuk muzik", fold("Çocuk Müzik"))
    }

    @Test fun adultCategoriesAreRecognised() {
        listOf("Adults", "XXX | ADULT", "Erotik", "18+ Movies", "+18", "Porno HD", "porn", "For Adults Only")
            .forEach { assertTrue(it, isAdultCategory(it)) }
        listOf("TURK ULUSAL", "Kids", "Documentary", "Sports 1080", "Action 2018").forEach { assertFalse(it, isAdultCategory(it)) }
    }

    @Test fun errorsMapToPlainMessages() {
        assertEquals("err_no_internet", errorKey(UnknownHostException("x")))
        assertEquals("err_timeout", errorKey(SocketTimeoutException()))
        assertEquals("err_ssl", errorKey(SSLHandshakeException("x")))
        assertEquals("err_denied", errorKey(HttpError(403)))
        assertEquals("err_server", errorKey(HttpError(502)))
        assertEquals("err_network", errorKey(java.io.IOException("x")))
        assertEquals("err_expired", accountErrorKey("Expired"))
        assertEquals("err_disabled", accountErrorKey("Banned"))
        assertEquals("err_denied", playbackErrorKey(403, 2004, null))
        assertEquals("err_stream_missing", playbackErrorKey(404, 2004, null))
        assertEquals("err_stream_net", playbackErrorKey(null, 2001, null))
        assertEquals("err_decoder", playbackErrorKey(null, 4003, null))
    }

    @Test fun everyPlayerErrorNumberSaysWhatItMeans() { // up to 2.0.7 all of 3xxx and 4xxx read "format not supported"
        mapOf(
            1000 to "err_play", 1002 to "err_behind", 1003 to "err_play",
            2000 to "err_stream_net", 2001 to "err_stream_net", 2002 to "err_timeout", 2003 to "err_stream_missing",
            2005 to "err_stream_missing", 2008 to "err_stream_net",
            3001 to "err_damaged", 3002 to "err_damaged", 3003 to "err_container", 3004 to "err_container",
            4001 to "err_decoder", 4002 to "err_decoder", 4003 to "err_decoder", 4004 to "err_too_heavy",
            4005 to "err_format", 4006 to "err_decoder",
            5001 to "err_audio", 5002 to "err_audio", 5004 to "err_audio", 6000 to "err_play", 7001 to "err_play",
        ).forEach { (number, key) ->
            assertEquals("$number", key, playbackErrorKey(null, number, null))
            TRANSLATIONS.forEach { (lang, table) -> assertTrue("$lang $key", table.getValue(key).length > 10) }
        }
        assertEquals("err_no_internet", playbackErrorKey(null, 2001, java.io.IOException(UnknownHostException("x"))))
    }

    @Test fun theServersOwnCodeIsReadFromEveryAnswerShape() {
        assertEquals("source_blocked", serverCode("""{"type":"urn:iptv:error:source_blocked","title":"Source Blocked","status":403}"""))
        assertEquals("connection_limit", serverCode("authorization_denied: connection_limit\n"))
        assertEquals("authorization_denied", serverCode("authorization_denied\n"))
        assertEquals("connection_limit", serverCode("""{"error":{"request_id":"a1","code":"connection_limit"}}"""))
        assertNull(serverCode("""{"error":{"message":"x"},"code":"other"}"""))
        assertEquals("engine_capacity", serverCode("engine_capacity\n"))
        assertNull(serverCode("""{"user_info":{"auth":0}}"""))
        assertNull(serverCode("<html><body>502 Bad Gateway</body></html>"))
        assertNull(serverCode("method not allowed"))
        assertNull(serverCode(""))
        assertNull(serverCode(null))
    }

    @Test fun serverCodesGetTheirOwnText() {
        assertEquals("err_blocked", errorKey(HttpError(403, "source_blocked")))
        assertEquals("err_country", errorKey(HttpError(403, "country_not_allowed")))
        assertEquals("err_rate", errorKey(HttpError(429, "rate_limited")))
        assertEquals("err_rate", errorKey(HttpError(429)))
        assertEquals("err_denied", errorKey(HttpError(403, "lease_revoked")))
        assertEquals("err_server", errorKey(HttpError(503, "authentication_capacity")))
        assertEquals("err_connections", playbackErrorKey(403, 2004, null, "connection_limit"))
        assertEquals("err_expired", playbackErrorKey(403, 2004, null, "line_expired"))
        assertEquals("err_expired", playbackErrorKey(403, 2004, null, "trial_expired"))
        assertEquals("err_disabled", playbackErrorKey(403, 2004, null, "line_autoblocked"))
        assertEquals("err_locked", playbackErrorKey(403, 2004, null, "line_ip_locked"))
        assertEquals("err_package", playbackErrorKey(403, 2004, null, "stream_not_entitled"))
        assertEquals("err_auth", playbackErrorKey(403, 2004, null, "invalid_credentials"))
        assertEquals("err_country", playbackErrorKey(403, 2004, null, "country_not_allowed"))
        assertEquals("err_rate", playbackErrorKey(429, 2004, null, "line_rate_limited"))
        assertEquals("err_stream_missing", playbackErrorKey(503, 2004, null, "stream_starting"))
        assertEquals("err_denied", playbackErrorKey(403, 2004, null, "authorization_denied"))
    }

    @Test fun aRefusedSignInIsNotAWrongPassword() {
        var answer = 403 to """{"type":"urn:iptv:error:source_blocked","title":"Source Blocked","status":403,"detail":"Access from this network is blocked"}"""
        // a bare socket: the JDK's HTTP server is not on the Android unit test classpath
        val server = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val serving = Thread {
            runCatching {
                while (true) server.accept().use { client ->
                    val request = client.getInputStream().bufferedReader()
                    while (request.readLine().orEmpty().isNotEmpty()) Unit
                    val body = answer.second.toByteArray()
                    client.getOutputStream().apply {
                        write("HTTP/1.1 ${answer.first} X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val account = Account("http://127.0.0.1:${server.localPort}", "user", "pass")
            fun login() = kotlinx.coroutines.runBlocking { runCatching { Xtream.login(account) } }
            val blocked = login().exceptionOrNull() as HttpError
            assertEquals("source_blocked", blocked.reason)
            assertEquals("err_blocked", errorKey(blocked))
            answer = 401 to """{"user_info":{"auth":0}}"""
            assertFalse(login().getOrThrow().auth)
            answer = 403 to "<html><body>403 Forbidden</body></html>" // another panel's bare 403 stays a wrong password
            assertFalse(login().getOrThrow().auth)
            answer = 429 to """{"type":"urn:iptv:error:rate_limited","status":429}"""
            assertEquals("err_rate", errorKey(login().exceptionOrNull()))
        } finally {
            server.close()
            serving.join(2000)
        }
    }

    @Test fun theAccountsStateExplainsARefusalWithoutACode() {
        assertEquals("err_expired", errorKey(HttpError(401), "Expired"))
        assertEquals("err_disabled", errorKey(HttpError(403), "Banned"))
        assertEquals("err_denied", errorKey(HttpError(403), "Active"))
        assertEquals("err_blocked", errorKey(HttpError(403, "source_blocked"), "Expired"))
        assertEquals("err_server", errorKey(HttpError(502), "Expired"))
        assertEquals("err_expired", playbackErrorKey(403, 2004, null, "authorization_denied", "Expired"))
        assertEquals("err_disabled", playbackErrorKey(403, 2004, null, null, "Disabled"))
        assertEquals("err_connections", playbackErrorKey(403, 2004, null, "connection_limit", "Expired"))
        assertEquals("err_stream_missing", playbackErrorKey(404, 2004, null, null, "Expired"))
        assertEquals("err_decoder", playbackErrorKey(null, 4003, null, null, "Expired"))
    }

    @Test fun theCodeStandsBehindTheText() {
        assertEquals(" (source_blocked)", codeSuffix(403, "source_blocked"))
        assertEquals(" (502)", codeSuffix(502, null))
        assertEquals("", codeSuffix(null, null))
        assertEquals("HTTP 403 source_blocked", HttpError(403, "source_blocked").message)
        assertEquals("HTTP 502", HttpError(502).message)
    }

    @Test fun categoriesFollowTheViewersOrderAndHiddenOnesAreLeftOut() {
        val cats = listOf(Category("1", "News"), Category("2", "Sport"), Category("3", "Kids"), Category("4", "Music"))
        fun ids(order: List<String>, hidden: Set<String> = emptySet()) = arrangeCategories(cats, order, hidden).map { it.id }
        assertEquals(listOf("1", "2", "3", "4"), ids(emptyList()))
        assertEquals(listOf("3", "1", "2", "4"), ids(listOf("3", "1")))          // unplaced ones keep the panel's order, after
        assertEquals(listOf("3", "2", "4"), ids(listOf("3", "1"), setOf("1")))
        assertEquals(listOf("2", "1", "3", "4"), ids(listOf("9", "2")))          // an id the panel no longer sends is ignored
    }

    @Test fun tmdbImagesAreAskedForAtTheWidthNeeded() {
        assertEquals("https://image.tmdb.org/t/p/w342/abc.jpg", sized("https://image.tmdb.org/t/p/original/abc.jpg", 342))
        assertEquals("https://image.tmdb.org/t/p/w342/abc.jpg", sized("https://image.tmdb.org/t/p/w400/abc.jpg", 342))
        assertEquals("http://example.com/t/p/w400/abc.jpg", sized("http://example.com/t/p/w400/abc.jpg", 342)) // other hosts untouched
        assertEquals("", sized("", 342))
    }

    @Test fun burstFiresOnlyWhenEventsComeCloseTogether() {
        val close = Burst(4, 10_000)
        assertEquals(listOf(false, false, false, true, false), listOf(0L, 1_000, 2_000, 3_000, 4_000).map { close.hit(it) })
        val sparse = Burst(4, 10_000)
        assertFalse(listOf(0L, 11_000, 22_000, 33_000, 44_000).any { sparse.hit(it) })
    }

    @Test fun archiveStartIsWrittenTheWayATimeshiftAddressTakesIt() {
        assertEquals("2026-12-01:20-00", archiveStart("2026-12-01 20:00:00"))
        assertEquals("2026-12-01:09-05", archiveStart("2026-12-01 09:05"))
        assertEquals("", archiveStart("")) // no start from the server: no address can be built
    }

    // Sony BRAVIA 4K GB, 26 Dec 2026: five films ended in the unsupported-format text after one frame, "playing", 50 s buffered
    @Test fun aFrozenFilmGetsAnotherDecoderBeforeTheViewerIsToldTheFormatIsUnsupported() {
        assertEquals(FilmStep.REOPEN, filmStuckStep(sinceReopenMs = null, clockStood = true, fix = null))
        assertEquals(FilmStep.PCM_AUDIO, filmStuckStep(sinceReopenMs = 9_000, clockStood = true, fix = null))       // no sound clock: the picture waits for it
        assertEquals(FilmStep.SOFTWARE_VIDEO, filmStuckStep(sinceReopenMs = 9_000, clockStood = false, fix = null)) // sound runs on: the video decoder
        assertEquals(FilmStep.REOPEN, filmStuckStep(sinceReopenMs = 61_000, clockStood = true, fix = null))         // a freeze now and then
        assertEquals(FilmStep.REOPEN, filmStuckStep(sinceReopenMs = null, clockStood = true, fix = FilmStep.PCM_AUDIO))
        assertEquals(FilmStep.GIVE_UP, filmStuckStep(sinceReopenMs = 9_000, clockStood = true, fix = FilmStep.PCM_AUDIO)) // nothing left to try
        assertEquals(FilmStep.GIVE_UP, filmStuckStep(sinceReopenMs = 9_000, clockStood = false, fix = FilmStep.SOFTWARE_VIDEO))
        // the clock stood only if the player said "playing" all the time: while buffering it stands by design
        assertTrue(clockStood(playingThroughout = true, movedMs = 40))
        assertFalse(clockStood(playingThroughout = true, movedMs = 7_000))
        assertFalse(clockStood(playingThroughout = false, movedMs = 0))
    }

    @Test fun decoderIsStuckOnlyWhenItHoldsFramesAndThereIsDataToPlay() {
        assertTrue(decoderStuck(playing = false, bufferingWithData = true, queued = 600, answered = 0)) // 4K film: spinner forever
        assertTrue(decoderStuck(playing = true, bufferingWithData = false, queued = 615, answered = 5)) // sound on, picture frozen
        assertFalse(decoderStuck(playing = false, bufferingWithData = false, queued = 600, answered = 0)) // waiting for the network
        assertFalse(decoderStuck(playing = true, bufferingWithData = false, queued = 40, answered = 40)) // still picture, nothing held
        // a deinterlacing decoder: two frames out per sample in, frozen with a quarter second of video inside
        assertTrue(decoderStuck(playing = true, bufferingWithData = false, queued = 1660, answered = 3319, heldUs = 240_000))
        assertFalse(decoderStuck(playing = true, bufferingWithData = false, queued = 1660, answered = 3319, heldUs = 0))
        // software decoder on a Fire TV Stick 4K Max, ten seconds of a 1080-line channel at 30 frames a second
        assertTrue(decoderSlow(shown = 96, dropped = 187))
        assertFalse(decoderSlow(shown = 250, dropped = 0))  // 720 lines on the same stick
        assertFalse(decoderSlow(shown = 4, dropped = 12))   // late frames at a start
        assertFalse(decoderSlow(shown = -900, dropped = -40)) // the decoder was replaced inside the window
    }

    /** The lock must hide adult items from every mixed list, not just from their own category. */
    @Test fun lockHidesAdultItemsEverywhere() {
        val cats = listOf(Category(ALL, ""), Category("1", "News"), Category("7", "Adults 18+"))
        val items = listOf(Stream(1, "World News", categoryId = "1"), Stream(2, "Late Night One", categoryId = "7"), Stream(3, "Night Report", categoryId = "1"))
        val sec = Repo.Section(cats, items, items.groupBy { it.categoryId } + (ALL to items))
        assertEquals(setOf("7"), sec.adult)

        fun ids(cat: String, locked: Boolean, query: String = "") = sec.list(cat, locked, query, setOf(1, 2), listOf(2, 3)).map { it.id }
        assertEquals(listOf(1, 3), ids(ALL, true))
        assertEquals(emptyList<Int>(), ids("7", true))
        assertEquals(listOf(3), ids(SEARCH, true, "NIGHT"))
        assertEquals(listOf(1), ids(FAVORITES, true))
        assertEquals(listOf(3), ids(RECENT, true))

        assertEquals(listOf(1, 2, 3), ids(ALL, false))
        assertEquals(listOf(2), ids("7", false))
        assertEquals(listOf(2, 3), ids(SEARCH, false, "night"))
        assertEquals(listOf(2, 3), ids(RECENT, false))
        assertEquals(emptyList<Int>(), ids(SEARCH, false, "  "))
    }
}
