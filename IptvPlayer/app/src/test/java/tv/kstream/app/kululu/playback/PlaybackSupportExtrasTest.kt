package tv.kstream.app.kululu.playback

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * The keys a newer support desk reads (the account, device readings and facts, an incident's log): their place in the
 * envelope, what gives way when the envelope is too large, and the return to the old format for a desk that refuses
 * them. The envelopes are also written to build/reports for the support server's validator, like the contract test's.
 */
class PlaybackSupportExtrasTest {
    private val epoch = System.currentTimeMillis()
    // What the account of the device would be: the user name goes in device.account only, the other one nowhere
    private val secrets = listOf("contract-line", "contract-code")
    private val oldKeys = setOf("manufacturer", "model", "androidVersion", "appVersion", "apiLevel", "versionCode", "networkType",
        "networkConnected", "metered", "availableMemoryMb", "totalMemoryMb", "lowMemory", "powerSave")

    private fun device(extras: Boolean = true): JSONObject {
        val device = JSONObject().put("manufacturer", "Contract").put("model", "Contract test").put("androidVersion", "9")
            .put("appVersion", "2.0.7").put("apiLevel", 28).put("versionCode", 207).put("networkType", "WIFI")
            .put("networkConnected", true).put("metered", false).put("availableMemoryMb", 512).put("totalMemoryMb", 1024)
            .put("lowMemory", false).put("powerSave", false)
        if (extras) PlaybackDeviceFacts.device("contract-line", -58, 433, 5180, 0, 1_234).forEach { (key, value) -> device.put(key, value) }
        return device
    }

    private val specs = PlaybackDeviceFacts.specs(mapOf(
        "brand" to "Contract", "device" to "contract", "product" to "contract", "board" to "contract", "hardware" to "contract",
        "socManufacturer" to "Contract Silicon", "socModel" to "C1", "osBuild" to "CONTRACT.1", "abis" to listOf("armeabi-v7a", "armeabi"),
        "display" to DisplayModeFact(1920, 1080, 60f),
        "displayModes" to listOf(DisplayModeFact(3840, 2160, 60f), DisplayModeFact(1920, 1080, 60f), DisplayModeFact(1920, 1080, 50f)),
        "hdr" to listOf("HDR10", "HLG"), "audioPassthrough" to emptyList<String>(),
        "cpuCores" to 4, "memoryClassMb" to 192, "storageTotalMb" to 5_400L, "storageFreeMb" to 1_250L, "densityDpi" to 320,
        "audioMaxChannels" to 2, "lowRamDevice" to false, "television" to true,
        "videoDecoders" to listOf(
            DecoderFact("video/avc", "OMX.contract.avc.decoder", true, 4096, 2176, 60),
            DecoderFact("video/hevc", "OMX.contract.hevc.decoder", true, 4096, 2176, 60),
            DecoderFact("video/avc", "OMX.google.h264.decoder", false, 4080, 4080, null),
        ),
        "audioDecoders" to listOf(DecoderFact("audio/mp4a-latm", "OMX.google.aac.decoder", false), DecoderFact("audio/ac3", "OMX.contract.ac3.decoder", true)),
    ))

    // user and pass are the placeholders of the secret scan; no real line is involved
    private val log = "2027-01-01 20:32:01.000+0100 Play: channel 42 for contract-line\n" +
        "2027-01-01 20:32:05.000+0100 Fail: load https://example.test/live/user/pass/42.ts: SocketTimeoutException\n" +
        "2027-01-01 20:32:09.000+0100 Play: waiting for data\n"

    /** The two envelopes of one incident window (opened, complete), as the runtime asks for them. */
    private fun windows(): List<Rig.Capture> {
        val rig = Rig(epoch)
        rig.open(Rig.channel(42, title = "Contract channel contract-line"))
        for (time in 0L..26_000L step 2_000L) {
            rig.elapsed = time
            rig.runtime.sampleIncidents()
        }
        return rig.captures.filter { it.incident != null }.also { assertEquals(2, it.size) }
    }

    private fun send(
        window: Rig.Capture, device: JSONObject = device(), specs: JSONObject? = this.specs, log: String? = this.log,
        rows: List<Map<String, Any>> = window.rows,
    ) = envelope(UUID.randomUUID().toString(), window.atEpochMs, device, rows, window.incident, secrets, specs, log)

    private fun size(body: String) = body.toByteArray(Charsets.UTF_8).size

    @Test fun `a sample carries the account, the device readings and facts and the incident's log`() {
        val samples = JSONArray()
        windows().forEach { window ->
            val body = send(window)
            val payload = JSONObject(body)
            assertEquals(1, payload.getInt("schema"))
            val device = payload.getJSONObject("device")
            assertEquals("contract-line", device.getString("account"))
            assertEquals(oldKeys + setOf("account", "wifiSignalDbm", "wifiLinkMbps", "wifiFrequencyMhz", "thermalStatus", "uptimeMinutes"),
                device.keys().asSequence().toSet())
            assertEquals(23, payload.getJSONObject("specs").length())
            assertEquals("NONE", payload.getJSONObject("specs").getString("audioPassthrough"))
            val incident = payload.getJSONArray("incidents").getJSONObject(0)
            assertEquals(
                "2027-01-01 20:32:01.000+0100 Play: channel 42 for <redacted>\n" +
                    "2027-01-01 20:32:05.000+0100 Fail: load <url removed> SocketTimeoutException\n" +
                    "2027-01-01 20:32:09.000+0100 Play: waiting for data\n",
                incident.getString("log"),
            )
            // Outside device.account the user name is still removed, and the password is nowhere
            device.remove("account")
            listOf("contract-line", "contract-code", "://", "example.test").forEach { assertFalse("Leaked $it", payload.toString().contains(it)) }
            assertTrue(payload.getJSONArray("sessions").getJSONObject(0).getString("content_label").startsWith("Contract channel"))
            samples.put(JSONObject().put("name", if (incident.getBoolean("complete")) "completed" else "initial").put("payload", JSONObject(body)))
        }
        File("build/reports/support-extras-contract.json").apply { parentFile?.mkdirs(); writeText(samples.toString(), Charsets.UTF_8) }
    }

    @Test fun `without the new values the envelope is the old format`() {
        val window = windows().first()
        val payload = JSONObject(send(window, device(extras = false), specs = null, log = null))
        assertEquals(setOf("schema", "sampleId", "sampledAtMs", "device", "incidents", "sessions"), payload.keys().asSequence().toSet())
        assertEquals(oldKeys, payload.getJSONObject("device").keys().asSequence().toSet())
        assertFalse(payload.getJSONArray("incidents").getJSONObject(0).has("log"))
        // A log belongs to an incident: a plain sample never carries one, and an empty log is no key
        val plain = JSONObject(envelope(UUID.randomUUID().toString(), epoch, device(), window.rows, null, secrets, specs, log))
        assertFalse(plain.has("incidents"))
        assertFalse(plain.toString().contains("waiting for data"))
        assertFalse(JSONObject(send(window, log = " \n")).getJSONArray("incidents").getJSONObject(0).has("log"))
    }

    @Test fun `the incident log is its newest whole lines within 6000 characters`() {
        val window = windows().first()
        // Removing the account makes each line longer than it was in the app's log
        val lines = (1..400).map { "line $it of contract-line " + "x".repeat(20) }
        val sent = JSONObject(send(window, log = lines.joinToString("\n", postfix = "\n"))).getJSONArray("incidents").getJSONObject(0).getString("log")
        assertTrue(sent.length <= INCIDENT_LOG_CHARS)
        assertTrue(sent.length > INCIDENT_LOG_CHARS - 100)
        val kept = sent.trimEnd('\n').split("\n")
        assertEquals("line 400 of <redacted> " + "x".repeat(20), kept.last())
        kept.forEachIndexed { index, line -> assertEquals("line ${400 - kept.size + 1 + index} of <redacted> " + "x".repeat(20), line) }
        // One line longer than the limit has no whole line to send
        assertFalse(JSONObject(send(window, log = "y".repeat(7_000))).getJSONArray("incidents").getJSONObject(0).has("log"))
    }

    @Test fun `a sample that is too large drops the log first, then the device facts, then sessions`() {
        val window = windows().last()
        val fullLog = (1..200).joinToString("\n", postfix = "\n") { "line $it " + "x".repeat(40) }
        fun rows(filler: Int, count: Int = 1) = (1..count).map {
            window.rows.first() + ("session_id" to UUID.randomUUID().toString()) + ("failure_codes" to "C".repeat(filler))
        }
        val bare = size(send(window, specs = null, log = null, rows = rows(0)))
        val withSpecs = size(send(window, log = null, rows = rows(0)))
        val limit = 32 * 1024
        assertTrue(size(send(window, log = fullLog, rows = rows(0))) - withSpecs > 5_000)

        // Everything fits
        JSONObject(send(window, log = fullLog, rows = rows(1_000))).let { payload ->
            assertTrue(payload.has("specs"))
            assertTrue(payload.getJSONArray("incidents").getJSONObject(0).has("log"))
        }
        // Only the log is too much
        val first = send(window, log = fullLog, rows = rows(limit - withSpecs - 10))
        assertTrue(size(first) <= limit)
        JSONObject(first).let { payload ->
            assertFalse(payload.getJSONArray("incidents").getJSONObject(0).has("log"))
            assertTrue(payload.has("specs"))
            assertEquals(1, payload.getJSONArray("sessions").length())
        }
        // The device facts are too much as well
        val second = send(window, log = fullLog, rows = rows(limit - bare - 10))
        assertTrue(size(second) <= limit)
        JSONObject(second).let { payload ->
            assertFalse(payload.getJSONArray("incidents").getJSONObject(0).has("log"))
            assertFalse(payload.has("specs"))
            assertEquals(1, payload.getJSONArray("sessions").length())
            assertEquals("contract-line", payload.getJSONObject("device").getString("account"))
        }
        // Sessions that cannot fit: the last ones are left out as before
        val third = send(window, log = fullLog, rows = rows(3_000, count = 16))
        assertTrue(size(third) <= limit)
        JSONObject(third).let { payload ->
            assertFalse(payload.getJSONArray("incidents").getJSONObject(0).has("log"))
            assertFalse(payload.has("specs"))
            assertTrue(payload.getJSONArray("sessions").length() in 1..15)
        }
    }

    @Test fun `one refused sample with a new key returns this process to the old format`() {
        val window = windows().first()
        val old = send(window, device(extras = false), specs = null, log = null)
        val extras = PlaybackSupportExtras()
        assertTrue(extras.enabled)
        assertTrue(extras.specsWanted)
        // A refusal the new keys had no part in changes nothing
        extras.rejected(old)
        extras.rejected("not json")
        assertTrue(extras.enabled)
        extras.rejected(send(window))
        assertFalse(extras.enabled)
        assertFalse(extras.specsWanted)
        // and nothing brings them back in this process
        extras.acknowledged(send(window))
        assertFalse(extras.enabled)

        // Each new key alone is enough
        val newKeys = listOf("account", "wifiSignalDbm", "wifiLinkMbps", "wifiFrequencyMhz", "thermalStatus", "uptimeMinutes").map { key ->
            JSONObject(old).apply { getJSONObject("device").put(key, device().get(key)) }.toString()
        } + send(window, device(extras = false), log = null) + send(window, device(extras = false), specs = null)
        newKeys.forEach { body -> assertFalse(body, PlaybackSupportExtras().apply { rejected(body) }.enabled) }
    }

    @Test fun `the device facts travel until the desk confirmed a sample that carried them`() {
        val window = windows().first()
        val extras = PlaybackSupportExtras()
        extras.acknowledged(send(window, specs = null))
        extras.acknowledged("not json")
        assertTrue(extras.specsWanted)
        extras.acknowledged(send(window))
        assertFalse(extras.specsWanted)
        // The account, the readings and the incident log go on
        assertTrue(extras.enabled)
    }
}
