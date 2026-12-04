package tv.kstream.app.kululu.playback

import android.os.SystemClock
import org.json.JSONObject
import tv.kstream.app.kululu.playback.core.PlaybackContentKind
import tv.kstream.app.kululu.playback.core.PlaybackEndReason
import tv.kstream.app.kululu.playback.core.PlaybackEngineKind
import tv.kstream.app.kululu.playback.core.PlaybackFailure
import tv.kstream.app.kululu.playback.core.PlaybackIncidentRecorder
import tv.kstream.app.kululu.playback.core.PlaybackIncidentTrigger
import tv.kstream.app.kululu.playback.core.PlaybackObservation
import tv.kstream.app.kululu.playback.core.PlaybackQoeRecord
import tv.kstream.app.kululu.playback.core.PlaybackQoeRecorder
import tv.kstream.app.kululu.playback.core.PlaybackSession
import tv.kstream.app.kululu.playback.core.PlaybackSessionId
import tv.kstream.app.kululu.playback.core.PlaybackSupportFields
import tv.kstream.app.kululu.playback.core.PlaybackTransportKind
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bridge between what a player reports and the envelopes the support desk receives: the old app's PlaybackQoeRuntime
 * without its second spool for the retired heartbeat. [capture] gets every boundary (start, failure, end) and every
 * incident window as rows in the wire format, at the moment it happens.
 *
 * Safety nets, because a missed end must not lose or pin a session:
 *  - starting a session of a kind that already has one open closes the older one as REPLACED;
 *  - a session open for more than PlaybackQoeRecorder.ABANDON_AFTER_MS is swept as ABANDONED on the next start;
 *  - open sessions are mirrored to a small ledger file; on the next process start, entries older than that same limit
 *    are reported as ABANDONED (the stick lost power, or the system killed the app).
 */
internal class PlaybackQoeRuntime(
    private val recorder: PlaybackQoeRecorder = PlaybackQoeRecorder(),
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val epoch: () -> Long = System::currentTimeMillis,
    private val capture: (rows: List<Map<String, Any>>, incident: Map<String, Any>?) -> Unit,
) {
    private val labels = ConcurrentHashMap<PlaybackSessionId, String>()
    private val keys = ConcurrentHashMap<PlaybackSessionId, String>()
    private val incidents = PlaybackIncidentRecorder()
    private val recent = ConcurrentHashMap<PlaybackSessionId, PlaybackQoeRecord>()
    private val recentOrder = java.util.ArrayDeque<PlaybackSessionId>()

    private fun fields(record: PlaybackQoeRecord): Map<String, Any> = PlaybackSupportFields.from(record).toMutableMap().apply {
        labels[record.session.id]?.let { put("content_label", it) }
        this@PlaybackQoeRuntime.keys[record.session.id]?.let { put("content_key", it) }
    }

    fun supportSnapshot(): List<Map<String, Any>> = recorder.activeSnapshot().map(::fields)

    fun pauseForBackground() {
        recorder.pauseAll()
        sampleIncidents()
        recorder.activeSnapshot().forEach { incidents.flush(it.session.id) }
        publishIncidents()
    }

    fun resetOutputEvidence(id: PlaybackSessionId?) { id?.let(recorder::resetOutputEvidence) }
    fun setPaused(id: PlaybackSessionId?, paused: Boolean) { id?.let { recorder.setPaused(it, paused) } }
    fun observe(id: PlaybackSessionId?, sample: PlaybackObservation) { id?.let { recorder.observe(it, sample) } }

    /** Samples only the in-memory recorder: never asks a player, decoder or socket. */
    fun sampleIncidents() {
        val now = elapsed()
        val at = epoch()
        recorder.activeSnapshot().forEach { incidents.observe(it, keys[it.session.id], now, at) }
        publishIncidents()
    }

    /** Sessions whose current row travelled inside an incident envelope; callers skip a duplicate boundary for them. */
    private fun publishIncidents(): Set<PlaybackSessionId> {
        val carried = HashSet<PlaybackSessionId>()
        incidents.drain().forEach { incident ->
            val id = PlaybackSessionId.from(incident.sessionId)
            val active = recorder.activeSnapshot()
            val record = active.firstOrNull { it.session.id == id } ?: recent[id]
            // An incident about a channel that has just ended must not hide the session playing now.
            val rows = active + listOfNotNull(record?.takeIf { ended -> active.none { it.session.id == ended.session.id } })
            capture(rows.map(::fields), incident.toSafeFields())
            rows.forEach { carried += it.session.id }
        }
        return carried
    }

    fun start(
        kind: PlaybackContentKind,
        engine: PlaybackEngineKind,
        transport: PlaybackTransportKind,
        contentLabel: String? = null,
        contentKey: String? = null,
    ): PlaybackSessionId {
        val now = epoch()
        sweepStale(now)
        // One picture at a time: an older open session of the same kind was never finished by its owner.
        recorder.activeSessionIds(kind).forEach { stale -> finish(stale, PlaybackEndReason.REPLACED) }
        val id = PlaybackSessionId.random()
        val session = PlaybackSession(id = id, kind = kind, startedAtEpochMs = now, initialEngine = engine, transport = transport)
        if (recorder.start(session)) {
            ledgerOpen(session)
            contentLabel?.take(512)?.let { labels[id] = it }
            contentKey?.takeIf { CONTENT_KEY.matches(it) }?.let { keys[id] = it }
            recorder.snapshotActive(id)?.let { capture(listOf(fields(it)), null) }
        }
        return id
    }

    fun markReady(id: PlaybackSessionId?) { id?.let(recorder::markReady) }
    fun markFirstFrame(id: PlaybackSessionId?) { id?.let(recorder::markFirstFrame) }
    fun setRebuffering(id: PlaybackSessionId?, buffering: Boolean) { id?.let { recorder.setRebuffering(it, buffering) } }

    @Volatile private var failureCapturedAt = Long.MIN_VALUE

    fun recordFailure(id: PlaybackSessionId?, failure: PlaybackFailure) {
        id?.let { recorder.recordFailure(it, failure) }
        id?.let(recorder::snapshotActive)?.let {
            val now = elapsed()
            incidents.trigger(it, keys[it.session.id], PlaybackIncidentTrigger.PLAYBACK_ERROR, now, epoch())
            // An envelope per failure, and an incident capture already carries this session's failed row. A source that
            // fails on every attempt must not become a file write per attempt: every failure is in the recorder, and the
            // next snapshot or the closing row carries the whole list.
            if (it.session.id in publishIncidents()) return
            if (failureCapturedAt != Long.MIN_VALUE && now - failureCapturedAt < FAILURE_CAPTURE_GAP_MS) return
            failureCapturedAt = now
            capture(listOf(fields(it)), null)
        }
    }

    fun finish(id: PlaybackSessionId?, reason: PlaybackEndReason) {
        val sessionId = id ?: return
        val record = recorder.finish(sessionId, reason, epoch())
        // Also when the recorder never tracked this session or closed it already: the entry must not come back as ABANDONED.
        ledgerClose(sessionId)
        if (record != null) report(record)
    }

    private fun sweepStale(nowEpochMs: Long) {
        runCatching {
            recorder.finishStale(PlaybackQoeRecorder.ABANDON_AFTER_MS, nowEpochMs).forEach { record ->
                ledgerClose(record.session.id)
                report(record)
            }
        }
    }

    private fun report(record: PlaybackQoeRecord) {
        recent[record.session.id] = record
        synchronized(recentOrder) {
            recentOrder.addLast(record.session.id)
            while (recentOrder.size > 16) {
                val removed = recentOrder.removeFirst()
                recent.remove(removed); labels.remove(removed); keys.remove(removed)
            }
        }
        incidents.observe(record, keys[record.session.id], elapsed(), epoch())
        incidents.flush(record.session.id)
        // The final row travels inside a closing incident window when there is one; otherwise it is its own boundary.
        if (record.session.id !in publishIncidents()) capture(listOf(fields(record)), null)
    }

    // ---- Open-session ledger (sessions a dead process left open) ----

    private val ledgerIo by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "qoe-ledger").apply { isDaemon = true } }
    }
    private val ledgerDirty = AtomicBoolean()
    @Volatile private var ledgerFile: File? = null
    private val ledgerLock = Any()
    private val openLedger = LinkedHashMap<String, JSONObject>()

    /** Turns the ledger on and reports what the previous process left open. Without this call nothing touches the disk. */
    fun init(filesDir: File) {
        if (ledgerFile != null) return
        ledgerFile = File(filesDir, OPEN_LEDGER_FILE)
        runCatching { ledgerIo.execute { runCatching { flushOrphanedSessions(epoch()) } } }
    }

    private fun ledgerOpen(session: PlaybackSession) {
        runCatching {
            val entry = JSONObject().apply {
                put("session_id", session.id.value)
                put("content_kind", session.kind.name)
                put("started_at_epoch_ms", session.startedAtEpochMs)
                put("initial_engine", session.initialEngine.name)
                put("transport", session.transport.name)
            }
            synchronized(ledgerLock) { openLedger[session.id.value] = entry }
            persistLedgerAsync()
        }
    }

    private fun ledgerClose(id: PlaybackSessionId) {
        val removed = synchronized(ledgerLock) { openLedger.remove(id.value) != null }
        if (removed) persistLedgerAsync()
    }

    /** At most one write a second: zapping opens and closes a session per channel. A session younger than that is not worth an entry. */
    private fun persistLedgerAsync() {
        val f = ledgerFile ?: return
        if (!ledgerDirty.compareAndSet(false, true)) return
        runCatching {
            ledgerIo.schedule({
                ledgerDirty.set(false)
                runCatching {
                    val snapshot = synchronized(ledgerLock) { openLedger.values.toList() }
                    if (snapshot.isEmpty()) {
                        if (f.exists()) f.delete()
                    } else {
                        val text = snapshot.joinToString("\n", postfix = "\n") { it.toString() }
                        // Temp + rename: a half-written ledger would lose the sessions the next start should report.
                        val tmp = File(f.path + ".tmp")
                        tmp.writeText(text)
                        if (!tmp.renameTo(f)) {
                            f.writeText(text)
                            tmp.delete()
                        }
                    }
                }
            }, 1, TimeUnit.SECONDS)
        }.onFailure { ledgerDirty.set(false) }
    }

    /**
     * Sessions a previous process left open. Those older than the abandon limit are reported as ABANDONED and dropped
     * from the ledger; younger ones stay listed until they age past it (a later start reports them).
     */
    internal fun flushOrphanedSessions(nowEpochMs: Long) {
        val f = ledgerFile ?: return
        if (!f.exists()) return
        val kept = ArrayList<JSONObject>()
        f.readLines().forEach { line ->
            if (line.isBlank()) return@forEach
            val obj = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
            val session = runCatching { sessionFromLedger(obj) }.getOrNull() ?: return@forEach
            if (nowEpochMs - session.startedAtEpochMs >= PlaybackQoeRecorder.ABANDON_AFTER_MS) {
                report(PlaybackQoeRecorder.abandoned(session, nowEpochMs))
            } else {
                kept.add(obj)
            }
        }
        synchronized(ledgerLock) {
            // Sessions this process has started since init() take precedence.
            kept.forEach { obj ->
                val id = obj.optString("session_id")
                if (id.isNotBlank() && !openLedger.containsKey(id)) openLedger[id] = obj
            }
        }
        persistLedgerAsync()
    }

    private fun sessionFromLedger(obj: JSONObject): PlaybackSession = PlaybackSession(
        id = PlaybackSessionId.from(obj.getString("session_id")),
        kind = PlaybackContentKind.valueOf(obj.getString("content_kind")),
        startedAtEpochMs = obj.getLong("started_at_epoch_ms"),
        initialEngine = PlaybackEngineKind.valueOf(obj.getString("initial_engine")),
        transport = PlaybackTransportKind.valueOf(obj.getString("transport")),
    )

    private companion object {
        const val OPEN_LEDGER_FILE = "qoe-open.jsonl"
        const val FAILURE_CAPTURE_GAP_MS = 10_000L
        val CONTENT_KEY = Regex("[a-f0-9]{64}")
    }
}
