package tv.kstream.app.kululu.playback

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import tv.kstream.app.BuildConfig
import tv.kstream.app.Xtream
import java.io.File
import java.util.UUID
import tv.kstream.app.kululu.SupportPayloadPolicy

/**
 * What one upload attempt came to. [acknowledgedId] is the sample id the server confirmed; the snapshot leaves the
 * queue only when it equals the id that was sent. Null means "not delivered, keep it". [rejected]: the server will
 * never take this body (HTTP 400, 413, 422), so it is dropped instead of retried.
 */
data class UploadResult(val acknowledgedId: String? = null, val rejected: Boolean = false)

/** The network call of the support desk (POST /api/v1/playback). Lives outside this package; see [PlaybackSupportReporter.uploader]. */
fun interface PlaybackUploader {
    suspend fun upload(context: Context, sampleId: String, body: String): UploadResult
}

/** Builds the snapshots, keeps them in a bounded queue on disk and hands them to [uploader] while the app is on screen. */
object PlaybackSupportReporter {
    /** Until the support client is connected nothing leaves the device: every attempt reports "not delivered, keep it". */
    @Volatile var uploader: PlaybackUploader = PlaybackUploader { _, _, _ -> UploadResult() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var store: AtomicFile? = null
    private val queue = PlaybackUploadQueue()
    @Volatile private var app: Application? = null
    @Volatile private var runtime: PlaybackQoeRuntime? = null
    @Volatile private var foreground = false
    private var loop: Job? = null
    private var loaded = false
    private data class Capture(val rows: List<Map<String, Any>>, val boundary: Boolean, val sampledAt: Long,
        val incident: Map<String, Any>? = null)
    private val captures = Channel<Capture>(64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private var collector: Job? = null
    private var incidentSampler: Job? = null
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var lastCycleAt = -10_000L
    private val cadence = PlaybackSupportCadence()
    private var persisted: String? = null

    /** No account, no measurements: not a snapshot, not a queue file, not an upload. */
    private fun signedIn() = Xtream.account != null
    private fun secrets(): List<String> = Xtream.account?.let { listOf(it.user, it.pass) }.orEmpty()

    @Synchronized internal fun init(context: Application, source: PlaybackQoeRuntime) {
        app = context
        runtime = source
        if (collector == null) collector = scope.launch {
            // What has piled up goes to disk in one write: holding the channel key starts and ends a session per repeat
            for (item in captures) persistCaptures(generateSequence(item) { captures.tryReceive().getOrNull() }.toList())
        }
    }

    /** Captured at the event, never looked up after a channel change. */
    internal fun capture(rows: List<Map<String, Any>>, boundary: Boolean = true, incident: Map<String, Any>? = null) {
        if (rows.isEmpty() && boundary && incident == null) return
        if (app == null || !signedIn()) return
        captures.trySend(Capture(rows.take(16), boundary, System.currentTimeMillis(), incident))
    }

    private suspend fun persistCaptures(items: List<Capture>) {
        val context = app ?: return
        if (!signedIn()) return
        try {
            val secrets = secrets()
            val device = device(context, secrets)
            val entries = items.map { item ->
                val id = UUID.randomUUID().toString()
                val body = envelope(id, item.sampledAt, device, item.rows, item.incident, secrets)
                PlaybackUploadQueue.Entry(id, body, item.sampledAt, item.boundary, item.incident != null)
            }
            mutex.withLock {
                load(context)
                queue.expire(System.currentTimeMillis())
                entries.forEach(queue::enqueue)
                persist()
            }
            if (foreground && items.any { it.incident != null }) wake.trySend(Unit)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Diagnostics must never affect playback. */ }
    }

    @Synchronized internal fun start() {
        val source = runtime ?: return
        val context = app ?: return
        foreground = true
        if (loop?.isActive == true) return
        incidentSampler = scope.launch {
            while (foreground) {
                runCatching { source.sampleIncidents() }
                delay(2_000L)
            }
        }
        cadence.reset()
        loop = scope.launch {
            while (foreground) {
                // Even incident bursts stay below the service limit: two attempts per >=10s.
                delay((10_000L - (SystemClock.elapsedRealtime() - lastCycleAt)).coerceAtLeast(0L))
                val cycleStartedAt = SystemClock.elapsedRealtime()
                lastCycleAt = cycleStartedAt
                if (signedIn()) try {
                    val rows = source.supportSnapshot()
                    val backlog = mutex.withLock { load(context); queue.expire(System.currentTimeMillis()); queue.entries().isNotEmpty() }
                    // An idle Home neither rewrites the queue file nor uploads an unchanged empty state every 30 s;
                    // active playback keeps the 30-second cadence and an acknowledged backlog stays quiet.
                    val captured = cadence.shouldCapture(active = rows.isNotEmpty(), now = cycleStartedAt)
                    if (captured) persistCaptures(listOf(Capture(rows, false, System.currentTimeMillis())))
                    // Incidents wake this loop; ordinary health stays at a 30-second cadence.
                    if (captured || backlog) for (attempt in 0..1) {
                        val entry = mutex.withLock { load(context); queue.next(System.currentTimeMillis()) } ?: break
                        if (!foreground) break
                        val delivery = uploader.upload(context, entry.id, entry.body)
                        mutex.withLock {
                            if (delivery.acknowledgedId != null) queue.acknowledge(entry.id, delivery.acknowledgedId)
                            else {
                                if (delivery.rejected) queue.reject(entry.id)
                                queue.failed(System.currentTimeMillis())
                            }
                            persist()
                        }
                        if (delivery.acknowledgedId == null) break
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    mutex.withLock { queue.failed(System.currentTimeMillis()); runCatching { persist() } }
                }
                withTimeoutOrNull((30_000L - (SystemClock.elapsedRealtime() - cycleStartedAt)).coerceAtLeast(1_000L)) { wake.receive() }
            }
        }
    }

    @Synchronized internal fun stop() {
        foreground = false
        loop?.cancel()
        loop = null
        incidentSampler?.cancel()
        incidentSampler = null
        // Persist background state, but never start a background network upload.
        val source = runtime ?: return
        source.pauseForBackground()
        capture(source.supportSnapshot())
    }

    private fun load(context: Context) {
        if (loaded) return
        store = AtomicFile(File(context.filesDir, "support-playback-v1.json"))
        val file = store!!.baseFile
        if (file.length() <= 512 * 1024) runCatching {
            val json = store!!.openRead().bufferedReader().use { JSONObject(it.readText()) }
            val rows = json.optJSONArray("queue") ?: JSONArray()
            val entries = (0 until minOf(rows.length(), 32)).map { index ->
                val row = rows.getJSONObject(index)
                PlaybackUploadQueue.Entry(row.getString("id"), row.getString("body"), row.getLong("at"), row.getBoolean("boundary"), row.optBoolean("urgent"))
            }
            queue.restore(entries, json.optInt("failures"), json.optLong("next"), System.currentTimeMillis())
        }
        loaded = true
    }

    private fun persist() {
        val json = JSONObject().put("failures", queue.failureCount).put("next", queue.nextAttemptMs)
            .put("queue", JSONArray(queue.entries().map { entry -> JSONObject().put("id", entry.id)
                .put("body", entry.body).put("at", entry.sampledAtMs).put("boundary", entry.boundary).put("urgent", entry.urgent) }))
            .toString()
        // Flash wear and IO on low-end sticks: rewrite the file only when the queue or its backoff changed.
        if (json == persisted) return
        val file = store ?: return
        val output = file.startWrite()
        try { output.write(json.toByteArray(Charsets.UTF_8)); file.finishWrite(output) }
        catch (error: Exception) { file.failWrite(output); throw error }
        persisted = json
    }

    @Suppress("DEPRECATION")
    private fun device(context: Context, secrets: List<String>): JSONObject {
        val result = JSONObject()
        listOf(Triple("manufacturer", Build.MANUFACTURER, 64), Triple("model", Build.MODEL, 96),
            Triple("androidVersion", Build.VERSION.RELEASE, 32), Triple("appVersion", BuildConfig.VERSION_NAME, 32))
            .forEach { (key, value, limit) -> result.put(key, SupportPayloadPolicy.sanitize(value.orEmpty(), secrets).take(limit)) }
        result.put("apiLevel", Build.VERSION.SDK_INT).put("versionCode", BuildConfig.VERSION_CODE)
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetworkInfo
            result.put("networkConnected", network?.isConnected == true)
            result.put("metered", cm.isActiveNetworkMetered)
            result.put("networkType", when {
                network == null || !network.isConnected -> "NONE"
                network.type == ConnectivityManager.TYPE_WIFI -> "WIFI"
                network.type == ConnectivityManager.TYPE_ETHERNET -> "ETHERNET"
                network.type == ConnectivityManager.TYPE_MOBILE -> "CELLULAR"
                else -> "OTHER"
            })
        }.onFailure { result.put("networkType", "UNKNOWN") }
        runCatching {
            val memory = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
            result.put("availableMemoryMb", memory.availMem / 1_048_576L)
                .put("totalMemoryMb", memory.totalMem / 1_048_576L).put("lowMemory", memory.lowMemory)
            result.put("powerSave", (context.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode)
        }
        return result
    }
}

/**
 * One snapshot in the wire format of the support desk (schema 1), at most 32 KiB: when the sessions do not fit, the
 * last ones are left out. Labels are reduced to titles here, so nothing else ever reaches the disk queue.
 */
internal fun envelope(
    sampleId: String, sampledAtMs: Long, device: JSONObject, rows: List<Map<String, Any>>,
    incident: Map<String, Any>?, secrets: List<String>,
): String {
    val safe = rows.map { fields ->
        fields.toMutableMap().apply {
            (get("content_label") as? String)?.let { put("content_label", SupportPayloadPolicy.playbackLabel(it, secrets)) }
        }
    }
    val payload = JSONObject().put("schema", 1).put("sampleId", sampleId).put("sampledAtMs", sampledAtMs).put("device", device)
    incident?.let { payload.put("incidents", JSONArray().put(JSONObject(it))) }
    var included = safe
    var body = payload.put("sessions", JSONArray(included.map(::JSONObject))).toString()
    while (body.toByteArray(Charsets.UTF_8).size > 32 * 1024 && included.isNotEmpty()) {
        included = included.dropLast(1)
        body = payload.put("sessions", JSONArray(included.map(::JSONObject))).toString()
    }
    return body
}

/**
 * Pure reporting cadence. Active playback is captured every cycle; an idle device only refreshes its support
 * card once per [aliveIntervalMs], so a fleet of idle Home screens neither rewrites its queue file nor uploads
 * an unchanged empty state every 30 seconds.
 */
internal class PlaybackSupportCadence(private val aliveIntervalMs: Long = 5 * 60_000L) {
    private var lastCaptureAt: Long? = null
    fun shouldCapture(active: Boolean, now: Long): Boolean {
        val last = lastCaptureAt
        if (!active && last != null && now - last < aliveIntervalMs) return false
        lastCaptureAt = now
        return true
    }
    /** A fresh foreground start refreshes the card immediately. */
    fun reset() { lastCaptureAt = null }
}
