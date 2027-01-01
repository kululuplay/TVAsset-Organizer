"use strict";
const crypto = require("node:crypto");
const { equal, redact } = require("./security");
const { RETENTION_MS, HISTORY_MS, FRESH_MS, IDLE_FRESH_MS, freshWindowMs, diagnose, presentDevice } = require("./playback");
const { WINDOW_MS, mergeIncident, compareChannelGroup, measurementPoints, compareIntervention } = require("./playback-analysis");
const { signs, levelOf, sessionReport, incidentStory, deviceFacts, readLog, interventionReading } = require("./playback-report");
const DAY_MS = 86400000;
const PROBLEM = "level IN ('problem','severe')";
// Other devices count as "the same hours" when their session overlaps this one, widened by half an hour on each side.
const PEER_MARGIN_MS = 1800000;
const TICKET = `t.id,t.code,t.type,t.message,t.status,t.metadata,t.created_at,t.updated_at,t.installation_id AS "installationId",t.installation_id AS "deviceCode",
  COALESCE(t.metadata->>'account',i.account) AS account,((t.metadata->>'account') IS NULL AND i.account IS NOT NULL) AS "accountFromDevice"`;
// One fleet-wide prune deletes at most this many rows so a lowered cap cannot hit the statement timeout.
const PRUNE_BATCH = 20000;
// Each device row carries its own freshness window: the client refreshes an idle card only every five minutes.
// account: the line this installation last reported, also when its newest sample carried none.
const DEVICES = `SELECT *,(SELECT i.account FROM support_installations i WHERE i.id=support_playback_devices.installation_id) AS account,CASE WHEN EXISTS (SELECT 1 FROM jsonb_array_elements(sessions) AS s(value) WHERE s.value->>'final'='false') THEN ${FRESH_MS} ELSE ${IDLE_FRESH_MS} END AS fresh_ms FROM support_playback_devices WHERE last_seen_at >= $1`;
const ONLINE = "last_seen_at >= to_timestamp(($2::bigint - fresh_ms)::double precision / 1000)";
const FRESH_ROW = `${ONLINE} AND sampled_at_ms BETWEEN $2::bigint - fresh_ms AND $2::bigint + fresh_ms AND status_sampled_at_ms BETWEEN $2::bigint - fresh_ms AND $2::bigint + fresh_ms`;
// What changed since a session's previous measurement: the only figure that speaks about "right now".
const failureCount = row => (row.failure_codes || "").split(",").filter(Boolean).length + (row.discarded_failure_count || 0);
const since = (old, row) => old && row.session_duration_ms > old.session_duration_ms ? { ...row, recent: { ms: row.session_duration_ms - old.session_duration_ms, rebuffers: Math.max(0, (row.rebuffer_count || 0) - (old.rebuffer_count || 0)), failures: Math.max(0, failureCount(row) - failureCount(old)) } } : row;
class PgStore {
  constructor(pool, caps = {}, { usageIntervalMs = 60000 } = {}) {
    this.pool = pool;
    this.caps = { installations: 100000, tickets: 100000, logs: 10000, playbackDevices: 25000, playbackSamples: 100000, playbackPerDevice: 2000, playbackReceipts: 1000000, playbackReceiptsPerDevice: 500, incidents: 50000, incidentsPerDevice: 200, interventions: 10000, interventionsPerDevice: 100, sessions: 500000, sessionsPerDevice: 3000, ...caps };
    // Fleet-wide playback tables are measured at most once per interval per process, never per upload.
    this.usageIntervalMs = usageIntervalMs; this.usage = null;
  }
  async transaction(action, installationId) {
    const client = await this.pool.connect();
    try {
      await client.query("BEGIN");
      // One local database lock keeps ticket and installation capacity checks atomic, including across workers.
      // Playback uploads only serialise retries of the same installation; fleet-wide caps are pruned outside any lock.
      if (installationId) await client.query("SELECT pg_advisory_xact_lock(584027163, hashtext($1))", [installationId]);
      else await client.query("SELECT pg_advisory_xact_lock(584027163)");
      const result = await action(client);
      await client.query("COMMIT"); return result;
    } catch (error) { await client.query("ROLLBACK"); throw error; }
    finally { client.release(); }
  }
  capacity() { const error = new Error("Support capacity reached"); error.code = "support_capacity"; throw error; }
  async healthy() { await this.pool.query("SELECT 1"); }
  async register(id, secretHash) {
    return this.transaction(async client => {
      const { rows } = await client.query("SELECT secret_hash FROM support_installations WHERE id=$1", [id]);
      if (rows[0]) return equal(rows[0].secret_hash, secretHash);
      const count = await client.query("SELECT count(*)::int AS n FROM support_installations");
      if (count.rows[0].n >= this.caps.installations) this.capacity();
      await client.query("INSERT INTO support_installations(id,secret_hash) VALUES($1,$2)", [id, secretHash]);
      return true;
    });
  }
  async authenticate(id, secretHash) {
    const { rows } = await this.pool.query("SELECT secret_hash FROM support_installations WHERE id=$1", [id]);
    return Boolean(rows[0] && equal(rows[0].secret_hash, secretHash));
  }
  async create(installationId, ticket) {
    return this.transaction(async client => {
      const existing = await client.query("SELECT id,code,status,created_at FROM support_tickets WHERE installation_id=$1 AND request_id=$2", [installationId, ticket.requestId]);
      if (existing.rows[0]) return existing.rows[0];
      const usage = await client.query("SELECT count(*)::int AS tickets, count(*) FILTER (WHERE log<>'')::int AS logs FROM support_tickets");
      if (usage.rows[0].tickets >= this.caps.tickets || (ticket.log && usage.rows[0].logs >= this.caps.logs)) this.capacity();
      const code = "K-" + crypto.randomBytes(8).toString("hex").toUpperCase();
      const { rows } = await client.query(`INSERT INTO support_tickets(code,installation_id,request_id,type,message,log,metadata)
        VALUES($1,$2,$3,$4,$5,$6,$7) RETURNING id,code,status,created_at`, [code, installationId, ticket.requestId, ticket.type, ticket.message, ticket.log, ticket.metadata]);
      // A report names the line it was sent from, so the inbox can show the customer even before any measurement arrives.
      if (ticket.metadata.account) await client.query("UPDATE support_installations SET account=$2,account_seen_at=now() WHERE id=$1", [installationId, ticket.metadata.account]);
      return rows[0];
    });
  }
  async maintain() {
    // Keep customer requests and ticket history; expire only diagnostic attachments.
    await this.pool.query("UPDATE support_tickets SET log='' WHERE log<>'' AND created_at < now()-interval '90 days'");
    await this.pool.query("DELETE FROM support_playback_samples WHERE received_at < now()-interval '7 days'");
    await this.pool.query("DELETE FROM support_playback_receipts WHERE received_at < now()-interval '7 days'");
    await this.pool.query("DELETE FROM support_playback_devices WHERE last_seen_at < now()-interval '30 days'");
    await this.pool.query("DELETE FROM support_playback_sessions WHERE received_at < now()-interval '30 days'");
    await this.pool.query("DELETE FROM support_playback_incidents WHERE received_at < now()-interval '7 days'");
    await this.pool.query("DELETE FROM support_playback_interventions WHERE created_at < now()-interval '30 days'");
    await this.pool.query("DELETE FROM support_installations i WHERE created_at < now()-interval '30 days' AND NOT EXISTS (SELECT 1 FROM support_tickets t WHERE t.installation_id=i.id) AND NOT EXISTS (SELECT 1 FROM support_playback_devices d WHERE d.installation_id=i.id) AND NOT EXISTS (SELECT 1 FROM support_playback_samples s WHERE s.installation_id=i.id) AND NOT EXISTS (SELECT 1 FROM support_playback_receipts r WHERE r.installation_id=i.id) AND NOT EXISTS (SELECT 1 FROM support_playback_incidents n WHERE n.installation_id=i.id) AND NOT EXISTS (SELECT 1 FROM support_playback_interventions m WHERE m.installation_id=i.id) AND NOT EXISTS (SELECT 1 FROM support_playback_sessions h WHERE h.installation_id=i.id)");
  }
  async mine(id) {
    const { rows } = await this.pool.query(`SELECT id,code,type,message,status,created_at AS "createdAt" FROM support_tickets
      WHERE installation_id=$1 AND type<>'diagnostic' ORDER BY id DESC LIMIT 20`, [id]);
    return rows.map(row => ({ ...row, message: redact(row.message) }));
  }
  async ack(id, ids) { await this.pool.query("UPDATE support_tickets SET notified=true WHERE installation_id=$1 AND id=ANY($2::bigint[])", [id, ids]); }
  async list({ status, type, before, query, scope }) {
    const values = []; const where = [];
    const add = (sql, value) => { values.push(value); where.push(sql.replace("?", `$${values.length}`)); };
    if (status) add("t.status=?", status);
    if (type) add("t.type=?", type);
    if (scope === "requests") where.push("t.type<>'diagnostic'");
    if (before) add("t.id<?", before);
    if (query) add("(t.code || ' ' || t.message || ' ' || COALESCE(t.metadata->>'model','') || ' ' || COALESCE(t.metadata->>'appVersion','') || ' ' || COALESCE(t.metadata->>'account',i.account,'')) ILIKE ?", `%${query.replace(/[\\%_]/g, "\\$&")}%`);
    const { rows } = await this.pool.query(`SELECT ${TICKET} FROM support_tickets t JOIN support_installations i ON i.id=t.installation_id
      ${where.length ? "WHERE " + where.join(" AND ") : ""} ORDER BY t.id DESC LIMIT 31`, values);
    const more = rows.length > 30; const items = rows.slice(0, 30).map(row => ({ ...row, message: redact(row.message) }));
    return { items, nextCursor: more ? items.at(-1).id : null };
  }
  async detail(id) {
    const row = (await this.pool.query(`SELECT ${TICKET},t.log FROM support_tickets t JOIN support_installations i ON i.id=t.installation_id WHERE t.id=$1`, [id])).rows[0];
    if (!row) return null;
    const ticket = { ...row, message: redact(row.message), log: redact(row.log) };
    if (row.type !== "diagnostic") return ticket;
    // The garage view of a report: the device as the app read it, and the log told as events. The raw log stays beside it.
    const device = (await this.pool.query("SELECT device,specs,last_seen_at FROM support_playback_devices WHERE installation_id=$1", [row.installationId])).rows[0];
    const created = new Date(row.created_at).getTime();
    const sessions = (await this.pool.query(`SELECT started_at_ms,payload->>'content_label' AS label FROM support_playback_sessions
      WHERE installation_id=$1 AND started_at_ms BETWEEN $2 AND $3 AND COALESCE(payload->>'content_label','')<>'' ORDER BY started_at_ms LIMIT 3000`, [row.installationId, created - 14 * DAY_MS, created + 3600000])).rows.map(value => ({ at: Number(value.started_at_ms), label: value.label }));
    // A log line "tune <panel number>" is named only when this device measured a session that started within three seconds of it.
    const labelAt = ms => { let best = null; for (const value of sessions) if (Math.abs(value.at - ms) <= 3000 && (!best || Math.abs(value.at - ms) < Math.abs(best.at - ms))) best = value; return best?.label || null; };
    return { ...ticket, facts: deviceFacts(device ? device.device : row.metadata, device?.specs || null), factsSeenAt: device ? new Date(device.last_seen_at).toISOString() : null, reading: ticket.log ? readLog(ticket.log, { labelAt }) : null };
  }
  async status(id, status, actor) {
    const { rows } = await this.pool.query(`WITH changed AS (
      UPDATE support_tickets SET status=$2,updated_at=now(),notified=false WHERE id=$1 AND status<>$2 RETURNING id
    ) INSERT INTO support_audit(ticket_id,actor,status) SELECT id,$3,$2 FROM changed RETURNING ticket_id`, [id, status, actor]);
    return rows.length > 0 || Boolean(await this.detail(id));
  }
  async stats() {
    const { rows } = await this.pool.query(`SELECT count(*)::int AS total,
      count(*) FILTER(WHERE status<>'done')::int AS open,
      count(*) FILTER(WHERE type='diagnostic')::int AS reports,
      count(DISTINCT installation_id)::int AS devices FROM support_tickets`);
    return rows[0];
  }
  // Fleet-wide playback tables are counted and ring-pruned at most once per interval per process, outside
  // any lock: the oldest rows leave first, and only a new device beyond the device cap is ever refused.
  async playbackUsage(now) {
    if (this.usage?.pending) return this.usage.pending;
    // A cached figure is reused only while its age is within the interval; a clock that moved backwards
    // (or a test clock) re-measures instead of extending the cache indefinitely.
    if (this.usage && now >= this.usage.at && now - this.usage.at < this.usageIntervalMs) return this.usage.fleet;
    const pending = this.pruneFleet(now).then(fleet => { this.usage = { at: now, fleet }; return fleet; }, error => { this.usage = null; throw error; });
    this.usage = { at: now, pending };
    return pending;
  }
  async pruneFleet(now) {
    for (const table of ["support_playback_samples", "support_playback_receipts", "support_playback_incidents"]) await this.pool.query(`DELETE FROM ${table} WHERE received_at < $1`, [new Date(now - RETENTION_MS)]);
    await this.pool.query("DELETE FROM support_playback_sessions WHERE received_at < $1", [new Date(now - HISTORY_MS)]);
    const fleet = (await this.pool.query(`SELECT (SELECT count(*) FROM support_playback_devices)::int AS devices,(SELECT count(*) FROM support_playback_samples)::int AS samples,
      (SELECT count(*) FROM support_playback_receipts)::int AS receipts,(SELECT count(*) FROM support_playback_incidents)::int AS incidents,(SELECT count(*) FROM support_playback_sessions)::int AS sessions`)).rows[0];
    if (fleet.sessions >= this.caps.sessions) await this.trimOldest(this.pool, "support_playback_sessions", Math.min(fleet.sessions - this.caps.sessions + 1, PRUNE_BATCH));
    if (fleet.samples >= this.caps.playbackSamples) await this.trimOldest(this.pool, "support_playback_samples", Math.min(fleet.samples - this.caps.playbackSamples + 1, PRUNE_BATCH));
    if (fleet.incidents >= this.caps.incidents) await this.trimOldest(this.pool, "support_playback_incidents", Math.min(fleet.incidents - this.caps.incidents + 1, PRUNE_BATCH));
    if (fleet.receipts >= this.caps.playbackReceipts) await this.trimReceipts(this.pool, Math.min(fleet.receipts - this.caps.playbackReceipts + 1, PRUNE_BATCH));
    return fleet;
  }
  // Ring pruning removes the oldest rows of one device or of the whole fleet and discloses trimmed history
  // on the affected devices. Table names come only from fixed internal callers, never request input.
  async trimOldest(client, table, count, installationId) {
    if (!["support_playback_samples", "support_playback_incidents", "support_playback_interventions", "support_playback_sessions"].includes(table)) throw Error("Invalid observation table");
    await client.query(`WITH removed AS (DELETE FROM ${table} WHERE id IN (SELECT id FROM ${table} ${installationId ? "WHERE installation_id=$2" : ""} ORDER BY id ASC LIMIT $1) RETURNING installation_id)
      UPDATE support_playback_devices SET history_limited=true WHERE installation_id IN (SELECT installation_id FROM removed)`, installationId ? [count, installationId] : [count]);
  }
  async trimReceipts(client, count, installationId) {
    await client.query(`DELETE FROM support_playback_receipts WHERE (installation_id,sample_id) IN (SELECT installation_id,sample_id FROM support_playback_receipts ${installationId ? "WHERE installation_id=$2" : ""} ORDER BY received_at ASC LIMIT $1)`, installationId ? [count, installationId] : [count]);
  }
  // One row per playback session, replaced as the session goes on: the lasting record of who watched what on which
  // device and how it went. A finished session is never overwritten and an older measurement never replaces a newer one.
  async recordSessions(client, installationId, sessions, device, sampledAtMs, now) {
    let added = 0;
    for (const row of sessions) {
      const payload = { ...row, sampledAt: new Date(sampledAtMs).toISOString() };
      const { rows } = await client.query(`INSERT INTO support_playback_sessions(installation_id,session_id,started_at_ms,sampled_at_ms,received_at,content_key,model,account,level,payload,device)
        VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11) ON CONFLICT(installation_id,session_id) DO UPDATE SET sampled_at_ms=EXCLUDED.sampled_at_ms,received_at=EXCLUDED.received_at,content_key=EXCLUDED.content_key,
          model=EXCLUDED.model,account=COALESCE(EXCLUDED.account,support_playback_sessions.account),level=EXCLUDED.level,payload=EXCLUDED.payload,device=EXCLUDED.device
        WHERE NOT (support_playback_sessions.payload->>'final')::boolean AND (support_playback_sessions.payload->>'session_duration_ms')::bigint <= (EXCLUDED.payload->>'session_duration_ms')::bigint
        RETURNING (xmax = 0) AS inserted`, [installationId, row.session_id, row.started_at_epoch_ms ?? Math.max(0, sampledAtMs - row.session_duration_ms), sampledAtMs, new Date(now), row.content_key || null, device.model || "", device.account || null, levelOf(signs(row)), payload, device]);
      if (rows[0]?.inserted) added++;
    }
    if (!added) return;
    const count = (await client.query("SELECT count(*)::int AS n FROM support_playback_sessions WHERE installation_id=$1", [installationId])).rows[0].n;
    if (count > this.caps.sessionsPerDevice) await this.trimOldest(client, "support_playback_sessions", count - this.caps.sessionsPerDevice, installationId);
  }
  // Once, after an upgrade: rebuild the session summaries from the 30-second rows still kept, oldest first,
  // through the same rule the live ingest uses. Does nothing when the table already holds rows.
  async backfillSessions() {
    // The table's comment marks a finished rebuild. An interrupted one runs again at the next start: its writes never
    // replace a newer or a finished row, so rows that live uploads wrote meanwhile stay as they are.
    if ((await this.pool.query("SELECT obj_description('support_playback_sessions'::regclass) AS done")).rows[0].done) return 0;
    const seen = new Map(); let last = 0, count = 0;
    for (;;) {
      const { rows } = await this.pool.query("SELECT id,installation_id,sampled_at_ms,received_at,payload FROM support_playback_samples WHERE id > $1 ORDER BY id LIMIT 200", [last]);
      if (!rows.length) { await this.pool.query("COMMENT ON TABLE support_playback_sessions IS 'rebuilt from the kept samples'"); return count; }
      for (const sample of rows) {
        const changed = (sample.payload.sessions || []).filter(row => { const key = sample.installation_id + row.session_id, old = seen.get(key); if (old && (old.final || (!row.final && row.session_duration_ms <= old.duration))) return false; seen.set(key, { final: row.final, duration: row.session_duration_ms }); return true; });
        if (changed.length) await this.recordSessions(this.pool, sample.installation_id, changed, sample.payload.device || {}, Number(sample.sampled_at_ms), new Date(sample.received_at).getTime());
        count += changed.length;
      }
      last = rows.at(-1).id;
    }
  }
  async playback(installationId, sample, now = Date.now()) {
    // A device clock ahead of the server is clamped to receipt time, so one skewed envelope cannot outrank
    // every later measurement; the stored payload keeps the device's own timestamp.
    const sampledAtMs = Math.min(sample.sampledAtMs, now);
    const fleet = await this.playbackUsage(now);
    return this.transaction(async client => {
      // A retry acknowledges the original durable write without changing freshness, whether its receipt
      // or its retained timeline row is the surviving evidence.
      const seen = await client.query(`SELECT 1 FROM support_playback_receipts WHERE installation_id=$1 AND sample_id=$2
        UNION ALL SELECT 1 FROM support_playback_samples WHERE installation_id=$1 AND sample_id=$2 LIMIT 1`, [installationId, sample.sampleId]);
      if (seen.rows.length) return sample.sampleId;
      const prior = (await client.query("SELECT * FROM support_playback_devices WHERE installation_id=$1", [installationId])).rows[0];
      if (!prior && fleet.devices >= this.caps.playbackDevices) this.capacity();
      // Per-device rings are bounded index lookups; they never scan a whole table.
      const mine = (await client.query(`SELECT (SELECT count(*) FROM support_playback_samples WHERE installation_id=$1)::int AS samples,
        (SELECT count(*) FROM support_playback_receipts WHERE installation_id=$1)::int AS receipts`, [installationId])).rows[0];
      if (mine.samples >= this.caps.playbackPerDevice) await this.trimOldest(client, "support_playback_samples", mine.samples - this.caps.playbackPerDevice + 1, installationId);
      if (mine.receipts >= this.caps.playbackReceiptsPerDevice) await this.trimReceipts(client, mine.receipts - this.caps.playbackReceiptsPerDevice + 1, installationId);
      await client.query("INSERT INTO support_playback_receipts(installation_id,sample_id,received_at) VALUES($1,$2,$3)", [installationId, sample.sampleId, new Date(now)]);
      // Device specifications are static: they live once on the device card, not in every 30-second row.
      const { specs, ...measurement } = sample;
      await client.query("INSERT INTO support_playback_samples(installation_id,sample_id,sampled_at_ms,received_at,payload) VALUES($1,$2,$3,$4,$5)", [installationId, sample.sampleId, sampledAtMs, new Date(now), measurement]);
      const known = new Map((prior?.sessions || []).map(row => [row.session_id, row]));
      await this.recordSessions(client, installationId, sample.sessions.filter(row => { const old = known.get(row.session_id); return !old || (!old.final && (row.final || row.session_duration_ms > old.session_duration_ms)); }), sample.device, sampledAtMs, now);
      for (const incident of sample.incidents || []) {
        const previous = (await client.query("SELECT payload,sampled_at_ms FROM support_playback_incidents WHERE installation_id=$1 AND incident_id=$2", [installationId, incident.incidentId])).rows[0];
        const merged = mergeIncident(previous?.payload, incident, Number(previous?.sampled_at_ms || 0), sampledAtMs);
        if (previous && merged === previous.payload) continue;
        if (!previous) {
          const count = (await client.query("SELECT count(*)::int AS n FROM support_playback_incidents WHERE installation_id=$1", [installationId])).rows[0].n;
          if (count >= this.caps.incidentsPerDevice) await this.trimOldest(client, "support_playback_incidents", count - this.caps.incidentsPerDevice + 1, installationId);
        }
        await client.query(`INSERT INTO support_playback_incidents(installation_id,incident_id,sampled_at_ms,received_at,payload) VALUES($1,$2,$3,$4,$5)
          ON CONFLICT(installation_id,incident_id) DO UPDATE SET sampled_at_ms=EXCLUDED.sampled_at_ms,payload=EXCLUDED.payload`, [installationId, incident.incidentId, sampledAtMs, new Date(now), merged]);
      }
      // Offline retries and out-of-order samples cannot rewind a live device or session.
      if (!prior || sampledAtMs > Number(prior.sampled_at_ms)) {
        const previous = new Map((prior?.sessions || []).map(row => [row.session_id, row]));
        const sessions = new Map();
        for (const row of sample.sessions) {
          const old = previous.get(row.session_id);
          if (old && (old.session_duration_ms > row.session_duration_ms || (old.final && !row.final))) { sessions.set(row.session_id, old); continue; }
          sessions.set(row.session_id, { ...since(old, row), sampledAt: new Date(sampledAtMs).toISOString(), receivedAt: new Date(now).toISOString() });
        }
        const latest = [...sessions.values()].sort((a, b) => (b.started_at_epoch_ms || 0) - (a.started_at_epoch_ms || 0)).slice(0, 16);
        const statusSampledAt = sample.device.networkConnected === false ? sampledAtMs : Math.min(sampledAtMs, latest[0] ? Date.parse(latest[0].sampledAt) : sampledAtMs);
        const freshMs = freshWindowMs(latest);
        const status = diagnose(sample.device, latest.filter(row => Math.abs(now - Date.parse(row.sampledAt)) <= freshMs), Math.abs(now - sampledAtMs) <= freshMs).status;
        await client.query(`INSERT INTO support_playback_devices(installation_id,sampled_at_ms,last_seen_at,device,sessions,status,status_sampled_at_ms,specs)
          VALUES($1,$2,$3,$4,$5,$6,$7,$8) ON CONFLICT(installation_id) DO UPDATE SET sampled_at_ms=EXCLUDED.sampled_at_ms,last_seen_at=EXCLUDED.last_seen_at,device=EXCLUDED.device,sessions=EXCLUDED.sessions,status=EXCLUDED.status,status_sampled_at_ms=EXCLUDED.status_sampled_at_ms,
            specs=COALESCE(EXCLUDED.specs,support_playback_devices.specs)`,
          [installationId, sampledAtMs, new Date(now), sample.device, JSON.stringify(latest), status, statusSampledAt, specs || null]);
        // The installation remembers the line it last reported, so its reports in the inbox can be found by customer.
        if (sample.device.account) await client.query("UPDATE support_installations SET account=$2,account_seen_at=$3 WHERE id=$1 AND (account IS DISTINCT FROM $2 OR account_seen_at IS NULL OR account_seen_at < $3::timestamptz - interval '1 hour')", [installationId, sample.device.account, new Date(now)]);
      } else if (specs) await client.query("UPDATE support_playback_devices SET specs=$2 WHERE installation_id=$1 AND specs IS NULL", [installationId, specs]);
      return sample.sampleId;
    }, installationId);
  }
  async playbackList({ status, query, before }, now = Date.now()) {
    const values = [new Date(now - HISTORY_MS)];
    const where = [];
    if (status === "problem") { values.push(now); where.push(`status='problem' AND ${FRESH_ROW}`); }
    // "recent": a problem was measured in a session of the last 24 hours, whether or not the device is playing now.
    if (status === "recent") { values.push(now - DAY_MS); where.push(`EXISTS (SELECT 1 FROM support_playback_sessions h WHERE h.installation_id=d.installation_id AND h.${PROBLEM} AND h.sampled_at_ms >= $${values.length})`); }
    if (before) { values.push(before); where.push(`id < $${values.length}`); }
    if (query) { values.push(`%${query.replace(/[\\%_]/g, "\\$&")}%`); where.push(`(installation_id::text || ' ' || COALESCE(account,'') || ' ' || device::text || ' ' || sessions::text) ILIKE $${values.length}`); }
    const { rows } = await this.pool.query(`SELECT * FROM (${DEVICES}) d ${where.length ? "WHERE " + where.join(" AND ") : ""} ORDER BY id DESC LIMIT 31`, values);
    const summary = (await this.pool.query(`SELECT count(*)::int AS devices,count(*) FILTER(WHERE ${ONLINE})::int AS online,
      count(*) FILTER(WHERE status='problem' AND ${FRESH_ROW})::int AS problems,
      (SELECT count(DISTINCT installation_id) FROM support_playback_sessions WHERE ${PROBLEM} AND sampled_at_ms >= $3)::int AS "recentProblems" FROM (${DEVICES}) d`, [values[0], now, now - DAY_MS])).rows[0];
    const page = rows.slice(0, 30);
    const recent = new Map(page.length ? (await this.pool.query(`SELECT installation_id,count(*)::int AS sessions,count(*) FILTER(WHERE ${PROBLEM})::int AS problems,
      (array_agg(payload ORDER BY started_at_ms DESC) FILTER(WHERE ${PROBLEM}))[1] AS last
      FROM support_playback_sessions WHERE installation_id=ANY($1::uuid[]) AND sampled_at_ms >= $2 GROUP BY installation_id`, [page.map(row => row.installation_id), now - DAY_MS])).rows.map(row => [row.installation_id, row]) : []);
    const items = page.map(row => {
      const day = recent.get(row.installation_id), last = day?.last ? sessionReport(day.last) : null;
      return { ...presentDevice(row, now), account: row.account || null, specsKnown: row.specs != null,
        recent: { sessions: day?.sessions || 0, problems: day?.problems || 0, last: last ? { label: last.label, startedAt: last.startedAt, title: last.title, transport: last.transport } : null } };
    });
    return { items, nextCursor: rows.length > 30 ? String(page.at(-1).id) : null, summary, serverTime: new Date(now).toISOString() };
  }
  async playbackDetail(installationId, now = Date.now()) {
    const row = (await this.pool.query("SELECT * FROM support_playback_devices WHERE installation_id=$1 AND last_seen_at >= $2", [installationId, new Date(now - HISTORY_MS)])).rows[0];
    if (!row) return null;
    const { rows } = await this.pool.query("SELECT sample_id,sampled_at_ms,received_at,payload FROM support_playback_samples WHERE installation_id=$1 AND received_at >= $2 ORDER BY id DESC LIMIT 101", [installationId, new Date(now - RETENTION_MS)]);
    const timeline = rows.slice(0, 100).map((sample, index) => {
      const older = new Map((rows[index + 1]?.payload.sessions || []).map(value => [value.session_id, value])), sessions = sample.payload.sessions.map(value => since(older.get(value.session_id), value));
      return { sampleId: sample.sample_id, sampledAt: new Date(Number(sample.sampled_at_ms)).toISOString(), receivedAt: new Date(sample.received_at).toISOString(), device: sample.payload.device, sessions, diagnosis: diagnose(sample.payload.device, sessions, true) };
    });
    const incidentRows = (await this.pool.query("SELECT payload,received_at FROM support_playback_incidents WHERE installation_id=$1 AND received_at >= $2 ORDER BY id DESC LIMIT 31", [installationId, new Date(now - RETENTION_MS)])).rows;
    const interventionRows = (await this.pool.query("SELECT * FROM support_playback_interventions WHERE installation_id=$1 AND created_at >= $2 ORDER BY id DESC LIMIT 11", [installationId, new Date(now - HISTORY_MS)])).rows;
    const interventions = [];
    for (const intervention of interventionRows.slice(0, 10)) interventions.push(await this.presentIntervention(intervention, now));
    const owner = (await this.pool.query("SELECT account,account_seen_at FROM support_installations WHERE id=$1", [installationId])).rows[0];
    const sessionRows = (await this.pool.query("SELECT payload,device,level,account FROM support_playback_sessions WHERE installation_id=$1 AND received_at >= $2 ORDER BY started_at_ms DESC LIMIT 121", [installationId, new Date(now - HISTORY_MS)])).rows;
    const sessions = sessionRows.slice(0, 120), labels = new Map(sessions.map(value => [value.payload.session_id, value.payload]));
    const incidents = incidentRows.slice(0, 30).map(value => { const session = labels.get(value.payload.sessionId); return { ...value.payload, receivedAt: new Date(value.received_at).toISOString(), story: incidentStory(value.payload), label: session?.content_label || null, transport: session?.transport || null }; });
    // A problem session is compared with the other devices that played the same content in the same hours.
    const compared = sessions.filter(value => ["problem", "severe"].includes(value.level) && value.payload.content_key).slice(0, 25);
    const peers = new Map(compared.length ? (await this.pool.query(`SELECT q.session_id,count(DISTINCT h.installation_id)::int AS devices,count(DISTINCT h.installation_id) FILTER(WHERE h.${PROBLEM})::int AS "problemDevices",
      count(DISTINCT h.installation_id) FILTER(WHERE h.model=$2)::int AS "sameModelDevices",count(DISTINCT h.installation_id) FILTER(WHERE h.model=$2 AND h.${PROBLEM})::int AS "sameModelProblemDevices"
      FROM unnest($3::uuid[],$4::text[],$5::bigint[],$6::bigint[]) AS q(session_id,content_key,from_ms,to_ms)
      LEFT JOIN support_playback_sessions h ON h.content_key=q.content_key AND h.installation_id<>$1 AND h.started_at_ms<=q.to_ms AND h.sampled_at_ms>=q.from_ms AND (h.payload->>'session_duration_ms')::bigint>=60000
      GROUP BY q.session_id`, [installationId, row.device.model || "", compared.map(value => value.payload.session_id), compared.map(value => value.payload.content_key),
      compared.map(value => (value.payload.started_at_epoch_ms ?? Date.parse(value.payload.sampledAt)) - PEER_MARGIN_MS), compared.map(value => Date.parse(value.payload.sampledAt) + PEER_MARGIN_MS)])).rows.map(value => [value.session_id, value]) : []);
    const history = sessions.map((value, index) => {
      const report = sessionReport(value.payload, { device: value.device, incidents: incidents.filter(incident => incident.sessionId === value.payload.session_id), peers: peers.get(value.payload.session_id) });
      // Calm sessions keep one line; the full reading is sent for problem sessions and for the newest one.
      return { ...report, account: value.account || null, ...(index === 0 || ["problem", "severe"].includes(value.level) ? {} : { measured: [], meaning: [], comparison: [], needs: [] }) };
    });
    const channels = (await this.pool.query(`SELECT COALESCE(NULLIF(payload->>'content_label',''),'İçerik adı gönderilmedi') AS label,COALESCE(payload->>'transport','UNKNOWN') AS transport,count(*)::int AS sessions,
      COALESCE(sum((payload->>'session_duration_ms')::bigint),0)::bigint AS "durationMs",COALESCE(sum((payload->>'rebuffer_count')::bigint),0)::bigint AS rebuffers,
      count(*) FILTER(WHERE ${PROBLEM})::int AS problems,max(started_at_ms)::bigint AS "lastStartedAtMs"
      FROM support_playback_sessions WHERE installation_id=$1 AND received_at >= $2 GROUP BY 1,2 ORDER BY problems DESC,rebuffers DESC,sessions DESC LIMIT 25`, [installationId, new Date(now - HISTORY_MS)])).rows
      .map(value => ({ ...value, durationMs: Number(value.durationMs), rebuffers: Number(value.rebuffers), lastStartedAt: new Date(Number(value.lastStartedAtMs)).toISOString(), lastStartedAtMs: undefined }));
    const tickets = (await this.pool.query("SELECT id,code,type,message,status,created_at FROM support_tickets WHERE installation_id=$1 ORDER BY id DESC LIMIT 10", [installationId])).rows.map(value => ({ ...value, id: String(value.id), message: redact(value.message) }));
    return { device: presentDevice(row, now), timeline, timelineTruncated: rows.length > 100, historyLimited: row.history_limited, historyRetentionDays: 7, sessionRetentionDays: 30,
      account: owner?.account ? { name: owner.account, seenAt: owner.account_seen_at ? new Date(owner.account_seen_at).toISOString() : null } : null,
      facts: deviceFacts(row.device, row.specs), history, historyTruncated: sessionRows.length > 120, channels, tickets,
      incidents, incidentsTruncated: incidentRows.length > 30,
      interventions, interventionsTruncated: interventionRows.length > 10, serverTime: new Date(now).toISOString() };
  }
  // Every device model side by side over the last seven days: what the fleet measured, per model. Sessions under a minute are left out.
  async playbackModels(now = Date.now()) {
    const { rows } = await this.pool.query(`SELECT model,min(device->>'manufacturer') AS manufacturer,count(DISTINCT installation_id)::int AS devices,count(*)::int AS sessions,
      sum((payload->>'session_duration_ms')::bigint)::bigint AS "durationMs",COALESCE(sum((payload->>'rebuffer_count')::bigint),0)::bigint AS rebuffers,
      count(*) FILTER(WHERE ${PROBLEM})::int AS "problemSessions",count(DISTINCT installation_id) FILTER(WHERE ${PROBLEM})::int AS "problemDevices",
      count(*) FILTER(WHERE payload->>'failure_codes' ~ 'DECODER|CODEC_UNSUPPORTED|VIDEO_OUTPUT|AUDIO_STALL|AUDIO_SINK')::int AS "decoderSessions"
      FROM support_playback_sessions WHERE received_at >= $1 AND (payload->>'session_duration_ms')::bigint >= 60000 GROUP BY model ORDER BY count(DISTINCT installation_id) DESC,model LIMIT 300`, [new Date(now - RETENTION_MS)]);
    const specs = new Map((await this.pool.query(`SELECT device->>'model' AS model,min(NULLIF(concat_ws(' ',specs->>'socManufacturer',specs->>'socModel'),'')) AS soc,min(specs->>'hardware') AS hardware,count(specs)::int AS known
      FROM support_playback_devices WHERE last_seen_at >= $1 GROUP BY 1`, [new Date(now - HISTORY_MS)])).rows.map(value => [value.model || "", value]));
    return { items: rows.map(value => ({ ...value, durationMs: Number(value.durationMs), rebuffers: Number(value.rebuffers), soc: specs.get(value.model)?.soc || null, hardware: specs.get(value.model)?.hardware || null, specsKnown: specs.get(value.model)?.known || 0 })),
      windowDays: 7, serverTime: new Date(now).toISOString() };
  }

  async trimInterventions(client, installationId, now) {
    // Operator markers are rare, so exact counts under the global lock remain affordable here.
    await client.query("DELETE FROM support_playback_interventions WHERE created_at < $1", [new Date(now - HISTORY_MS)]);
    const { rows } = await client.query("SELECT count(*)::int AS total,count(*) FILTER(WHERE installation_id=$1)::int AS device FROM support_playback_interventions", [installationId]);
    if (rows[0].device >= this.caps.interventionsPerDevice) await this.trimOldest(client, "support_playback_interventions", rows[0].device - this.caps.interventionsPerDevice + 1, installationId);
    else if (rows[0].total >= this.caps.interventions) await this.trimOldest(client, "support_playback_interventions", rows[0].total - this.caps.interventions + 1);
  }

  async playbackChannels({ query, before }, now = Date.now()) {
    const values = [new Date(now - FRESH_MS), now - FRESH_MS, now + FRESH_MS];
    const filters = ["content_key ~ '^[a-f0-9]{64}$'"];
    let groupFilter = "";
    if (before) { values.push(before); filters.push(`content_key > $${values.length}`); }
    if (query) { values.push(`%${query.replace(/[\\%_]/g, "\\$&")}%`); groupFilter = `HAVING bool_or((content_key || ' ' || label) ILIKE $${values.length})`; }
    const { rows } = await this.pool.query(`WITH current AS (
      SELECT d.installation_id,d.device,d.last_seen_at,s.value,
        CASE WHEN d.status_sampled_at_ms BETWEEN $2 AND $3 THEN d.status ELSE 'unknown' END AS status
      FROM support_playback_devices d CROSS JOIN LATERAL (
        SELECT value FROM jsonb_array_elements(d.sessions) ORDER BY (value->>'started_at_epoch_ms')::bigint DESC NULLS LAST LIMIT 1
      ) s WHERE d.last_seen_at >= $1 AND d.sampled_at_ms BETWEEN $2 AND $3
        AND (s.value->>'sampledAt')::timestamptz >= $1
        AND s.value->>'content_kind' IN ('LIVE_TV','RADIO') AND s.value->>'state' IN ('PLAYING','BUFFERING','STARTING','FAILED')
    ), selected AS (
      SELECT *,value->>'content_key' AS content_key,COALESCE(NULLIF(value->>'content_label',''),'İsimsiz kanal') AS label FROM current
    ), ranked AS (
      SELECT *,row_number() OVER(PARTITION BY content_key ORDER BY last_seen_at DESC,installation_id) AS rank FROM selected WHERE ${filters.join(" AND ")}
    ) SELECT content_key AS "contentKey",min(label) AS label,count(*)::int AS devices,
      count(*) FILTER(WHERE status='problem')::int AS "problemDevices",count(*) FILTER(WHERE status='healthy')::int AS "measuredDevices",
      count(*) FILTER(WHERE status='unknown')::int AS "unknownDevices",
      jsonb_agg(jsonb_build_object('installationId',installation_id,'deviceCode',installation_id,'status',status,'model',device->>'model','lastSeenAt',last_seen_at) ORDER BY rank) FILTER(WHERE rank <= 20) AS installations,
      count(*) > 20 AS "installationsTruncated"
      FROM ranked GROUP BY content_key ${groupFilter} ORDER BY content_key ASC LIMIT 31`, values);
    const page = rows.slice(0, 30).map(compareChannelGroup);
    return { items: page, nextCursor: rows.length > 30 ? page.at(-1).contentKey : null, serverTime: new Date(now).toISOString() };
  }

  async interventionPoints(client, installationId, contentKey, start, end) {
    const { rows } = await client.query("SELECT sampled_at_ms,received_at,payload FROM support_playback_samples WHERE installation_id=$1 AND sampled_at_ms BETWEEN $2 AND $3 ORDER BY sampled_at_ms ASC,id ASC LIMIT 100", [installationId, start, end]);
    return measurementPoints(rows, contentKey);
  }
  async createIntervention(installationId, marker, actor, now = Date.now()) {
    const row = await this.transaction(async client => {
      const existing = (await client.query("SELECT * FROM support_playback_interventions WHERE installation_id=$1 AND request_id=$2", [installationId, marker.requestId])).rows[0];
      if (existing) return existing;
      const device = (await client.query("SELECT sessions FROM support_playback_devices WHERE installation_id=$1 AND last_seen_at >= $2", [installationId, new Date(now - HISTORY_MS)])).rows[0];
      if (!device) return null;
      const baseline = await this.interventionPoints(client, installationId, marker.contentKey, now - WINDOW_MS, now);
      if (!baseline.length && !device.sessions.some(session => session.content_key === marker.contentKey)) return null;
      await this.trimInterventions(client, installationId, now);
      return (await client.query(`INSERT INTO support_playback_interventions(installation_id,request_id,content_key,note,actor,created_at,baseline) VALUES($1,$2,$3,$4,$5,$6,$7) RETURNING *`, [installationId, marker.requestId, marker.contentKey, marker.note, actor, new Date(now), JSON.stringify(baseline)])).rows[0];
    });
    return row ? this.presentIntervention(row, now) : null;
  }
  async presentIntervention(row, now) {
    const created = new Date(row.created_at).getTime();
    let comparison = row.result;
    if (!comparison) {
      const after = await this.interventionPoints(this.pool, row.installation_id, row.content_key, created, created + WINDOW_MS);
      comparison = compareIntervention(row.baseline, after, created, now);
      // Keep final evidence even if ordinary heartbeat history is later trimmed.
      if (now >= created + WINDOW_MS + 30000) await this.pool.query("UPDATE support_playback_interventions SET result=$2 WHERE id=$1 AND result IS NULL", [row.id, comparison]);
    }
    // The longer view: the same content on the same device in the day before and the day after the change.
    const sides = (await this.pool.query(`SELECT started_at_ms >= $3 AS after,count(*)::int AS sessions,COALESCE(sum((payload->>'session_duration_ms')::bigint),0)::bigint AS "durationMs",
      COALESCE(sum((payload->>'rebuffer_count')::bigint),0)::bigint AS rebuffers,count(*) FILTER(WHERE ${PROBLEM})::int AS problems,min(payload->>'content_label') AS label
      FROM support_playback_sessions WHERE installation_id=$1 AND content_key=$2 AND started_at_ms BETWEEN $3::bigint - ${DAY_MS} AND $3::bigint + ${DAY_MS} GROUP BY 1`, [row.installation_id, row.content_key, created])).rows;
    const side = after => { const value = sides.find(item => item.after === after); return { sessions: value?.sessions || 0, durationMs: Number(value?.durationMs || 0), rebuffers: Number(value?.rebuffers || 0), problems: value?.problems || 0 }; };
    const day = { before: side(false), after: side(true), complete: now >= created + DAY_MS };
    return { id: String(row.id), requestId: row.request_id, contentKey: row.content_key, label: sides.find(item => item.label)?.label || null, note: redact(row.note), actor: row.actor, createdAt: new Date(created).toISOString(), comparison, day, reading: interventionReading(comparison, day) };
  }
}
module.exports = { PgStore };
