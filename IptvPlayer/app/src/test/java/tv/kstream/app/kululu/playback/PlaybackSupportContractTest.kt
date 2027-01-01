package tv.kstream.app.kululu.playback

import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.kstream.app.kululu.playback.core.FailureSignal
import tv.kstream.app.kululu.playback.core.PlaybackEndReason
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackFailureClassifier
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Writes real envelopes of this app (tracker, recorder, runtime and the reporter's own envelope builder) to
 * build/reports, where scripts/verify_support_contract.js feeds them to the support server's validator and diagnosis.
 * The scenario names are the ones the old app's tests wrote.
 */
class PlaybackSupportContractTest {
    private val epoch = System.currentTimeMillis()
    private val device = JSONObject().put("manufacturer", "Contract").put("model", "Contract test").put("androidVersion", "9")
        .put("appVersion", "2.0.0").put("apiLevel", 28).put("versionCode", 200).put("networkType", "WIFI")
        .put("networkConnected", true).put("metered", false).put("availableMemoryMb", 512).put("totalMemoryMb", 1024)
        .put("lowMemory", false).put("powerSave", false)
    // What the account of the device would be; neither may appear in a title (the user name goes in device.account only)
    private val secrets = listOf("contract-line", "contract-code")

    private fun payload(rows: List<Map<String, Any>>, incident: Map<String, Any>? = null, at: Long = epoch) =
        JSONObject(envelope(UUID.randomUUID().toString(), at, device, rows, incident, secrets))

    @Test fun `export measured playback envelopes for server contract verification`() {
        val rig = Rig(epoch)
        val samples = JSONArray()
        fun capture(name: String, expected: String, row: Map<String, Any> = rig.row()) {
            samples.put(JSONObject().put("name", name).put("expected", expected).put("payload", payload(listOf(row))))
        }
        val request = Any()
        rig.open(Rig.channel(42, title = "Contract channel contract-line"))
        rig.at(50).tracker.transferInitializing(request, network = true)
        rig.at(150).tracker.transferStart(request, network = true)
        rig.at(200).tracker.transferBytes(request, network = true, bytes = 188)
        rig.at(20_000)
        assertEquals("STARTING", rig.row()["state"])
        capture("first frame never arrived", "problem")
        rig.tracker.firstFrame(20_000)
        rig.ready()
        capture("playing without available frame counters", "unknown")
        rig.frames(200)
        capture("recent rendered frames", "healthy")
        // The sampler keeps delivering an unchanged counter: a measured freeze, not a silent player
        repeat(3) {
            rig.elapsed += 3_000
            rig.frames(200)
        }
        capture("renderer stopped advancing", "problem")
        rig.tracker.playWhenReady(false, idle = false)
        capture("intentional pause", "unknown")
        rig.tracker.playWhenReady(true, idle = false)
        rig.buffering()
        rig.elapsed += 10_000
        capture("rebuffer while playing", "problem")
        rig.tracker.error(PlaybackFailureClassifier.classify(FailureSignal.Http(403), PlaybackFailure.Phase.PLAYBACK), playWhenReady = true)
        rig.idle()
        rig.tracker.end(PlaybackEndReason.FATAL_FAILURE)
        capture("terminal source denial", "problem", rig.ended())
        capture("orphaned session without surviving measurements", "unknown", orphan())

        val text = samples.toString()
        assertFalse(text.contains("contract-line"))
        assertFalse(text.contains("://"))
        assertTrue(text.contains("Contract channel"))
        File("build/reports/support-playback-contract.json").apply { parentFile.mkdirs(); writeText(text, Charsets.UTF_8) }
    }

    /** A session the previous process left open eight hours ago, as the next start of the app reports it. */
    private fun orphan(): Map<String, Any> {
        val dir = Files.createTempDirectory("qoe").toFile()
        File(dir, "qoe-open.jsonl").writeText(
            JSONObject().put("session_id", UUID.randomUUID().toString()).put("content_kind", "LIVE_TV")
                .put("started_at_epoch_ms", epoch - 8 * 3_600_000L).put("initial_engine", "EXO_PLAYER").put("transport", "MPEG_TS").toString() + "\n",
        )
        val reported = CountDownLatch(1)
        var row: Map<String, Any>? = null
        val runtime = PlaybackQoeRuntime(epoch = { epoch }, elapsed = { 0L }) { rows, _ -> row = rows.single(); reported.countDown() }
        runtime.init(dir)
        assertTrue("the ledger of the previous process was not reported", reported.await(10, TimeUnit.SECONDS))
        dir.deleteRecursively()
        assertEquals("ABANDONED", row!!["end_reason"])
        return row!!
    }

    @Test fun `export initial and completed client incident envelopes`() {
        val rig = Rig(epoch)
        rig.open(Rig.channel(42, title = "Contract channel"))
        for (time in 0L..26_000L step 2_000L) {
            rig.elapsed = time
            rig.runtime.sampleIncidents() // what the reporter does every two seconds
        }
        // The channel never showed a picture: one window, sent when it opens and again when it is complete
        val windows = rig.captures.filter { it.incident != null }
        val samples = JSONArray()
        windows.forEach { window ->
            samples.put(JSONObject().put("name", if (window.incident!!["complete"] == true) "completed" else "initial")
                .put("payload", payload(window.rows, window.incident, window.atEpochMs)))
        }
        assertEquals(2, samples.length())
        assertEquals("STARTUP_SLOW", windows.first().incident!!["trigger"])
        assertTrue((0 until samples.length()).all { samples.getJSONObject(it).getJSONObject("payload").toString().toByteArray().size < 32 * 1024 })
        File("build/reports/support-incident-contract.json").apply { parentFile.mkdirs(); writeText(samples.toString(), Charsets.UTF_8) }
    }

    @Test fun `a snapshot carries titles only and never more than 32 KiB`() {
        val rig = Rig(epoch)
        rig.open(Rig.channel(42, title = "Film https://example.test/movie/user/pass/7.mkv of contract-line (contract-code)\nwww.example.test viewer@example.test"))
        val body = envelope(UUID.randomUUID().toString(), epoch, device, listOf(rig.row()), null, secrets)
        listOf("://", "https", "example.test", "contract-line", "contract-code", "viewer@", "/movie/", "\\n").forEach { assertFalse("Leaked $it", body.contains(it)) }
        assertTrue(JSONObject(body).getJSONArray("sessions").getJSONObject(0).getString("content_label").startsWith("Film <url removed>"))

        // Sixteen sessions that cannot fit: the last ones are left out, the envelope stays valid JSON below the cap
        val fat = (1..16).map { rig.row() + ("session_id" to UUID.randomUUID().toString()) + ("failure_codes" to "CONNECTION_FAILED,".repeat(200).trimEnd(',')) }
        val capped = envelope(UUID.randomUUID().toString(), epoch, device, fat, null, secrets)
        assertTrue(capped.toByteArray(Charsets.UTF_8).size <= 32 * 1024)
        val kept = JSONObject(capped).getJSONArray("sessions").length()
        assertTrue(kept in 1..15)
    }
}
