"use strict";
const { test } = require("node:test");
const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const fs = require("node:fs");
const path = require("node:path");
const { Pool } = require("pg");
const { PgStore } = require("./store");
const { playbackPayload } = require("./playback");
const { ticketPayload } = require("./security");

test("PostgreSQL customer account, device facts, session history, peers, ticket reading, models and backfill", { skip: !process.env.SUPPORT_TEST_DATABASE_URL }, async () => {
  const url = new URL(process.env.SUPPORT_TEST_DATABASE_URL);
  assert.ok(["127.0.0.1", "localhost"].includes(url.hostname));
  assert.equal(url.pathname, "/kululu_support");
  const admin = new Pool({ connectionString: url.toString() });
  const schema = "history_test_" + crypto.randomBytes(8).toString("hex");
  assert.match(schema, /^history_test_[a-f0-9]{16}$/);
  await admin.query(`CREATE SCHEMA ${schema}`);
  const pool = new Pool({ connectionString: url.toString(), options: `-c search_path=${schema}` });
  try {
    // Every unqualified statement below must land in the throwaway schema, never in live tables.
    assert.equal((await pool.query("SELECT current_schema() AS schema")).rows[0].schema, schema);
    await pool.query(fs.readFileSync(path.join(__dirname, "schema.sql"), "utf8"));
    await pool.query(fs.readFileSync(path.join(__dirname, "schema.sql"), "utf8"));
    const store = new PgStore(pool, {}, { usageIntervalMs: 0 });
    const uuid = () => crypto.randomUUID(), now = Date.now(), zdf = "a".repeat(64), erste = "b".repeat(64);
    const [a, b, c, d, e] = [uuid(), uuid(), uuid(), uuid(), uuid()];
    for (const id of [a, b, c, d, e]) await store.register(id, "hash");
    const stick = { manufacturer: "Amazon", model: "AFTMA08C15", androidVersion: "11", appVersion: "2.0.8", totalMemoryMb: 1669, availableMemoryMb: 400, networkType: "WIFI", networkConnected: true };
    const other = { manufacturer: "Xiaomi", model: "MIBOX4", appVersion: "2.0.7", networkType: "ETHERNET", networkConnected: true };
    const specs = { socManufacturer: "Mediatek", socModel: "MT8696", hardware: "mt8696", cpuCores: 4, display: "1920x1080@50", videoDecoders: [{ codec: "H264", name: "OMX.MTK.VIDEO.DECODER.AVC", hardware: true, maxWidth: 4096, maxHeight: 2176 }], audioDecoders: [] };
    const session = (id, fields = {}) => ({ schema: 1, session_id: id, content_kind: "LIVE_TV", content_key: zdf, content_label: "ZDF NEO HD", transport: "HLS", started_at_epoch_ms: now - 600000, session_duration_ms: 300000, state: "PLAYING", state_duration_ms: 5000, final: false, frames_known: true, rendered_frames: 7500, dropped_frames: 0, last_frame_age_ms: 10, frame_rate: 25, ...fields });
    const stalling = (count, fields = {}) => ({ rebuffer_count: count, rebuffer_duration_ms: count * 1500, rendered_frames: 3000, failure_codes: "DECODER_RUNTIME_FAILED,AUDIO_STALL", ...fields });
    const send = async (installation, at, device, sessions, extra = {}) => {
      const body = playbackPayload({ schema: 1, sampleId: uuid(), sampledAtMs: at, device, sessions, ...extra }, at);
      assert.ok(body, "fixture must pass the wire validator");
      return store.playback(installation, body, at);
    };
    const sessionRow = async id => (await pool.query("SELECT level,account,payload FROM support_playback_sessions WHERE session_id=$1", [id])).rows[0];

    // 1. A sample with the account and the device's own specifications.
    const s0 = uuid(), s1 = uuid(), s2 = uuid(), incidentId = uuid();
    const point = (offsetMs, fields = {}) => ({ offsetMs, state: "PLAYING", stateDurationMs: 1000, sessionDurationMs: 290000 + offsetMs, rebufferCount: 38, rebufferDurationMs: 57000, framesKnown: true, lastFrameAgeMs: 20, currentBufferMs: 12000, ...fields });
    await send(a, now - 900000, { ...stick, account: "mikail.g" }, [session(s0, { content_key: erste, content_label: "DAS ERSTE HD", transport: "MPEG_TS", started_at_epoch_ms: now - 1500000, session_duration_ms: 500000, rendered_frames: 12500, final: true, end_reason: "REPLACED", state: "ENDED" })], { specs });
    await send(a, now - 300000, { ...stick, account: "mikail.g" }, [session(s1, stalling(40))], { incidents: [{ incidentId, sessionId: s1, contentKey: zdf, trigger: "VIDEO_STALL", triggeredAtMs: now - 310000, complete: true,
      points: [point(-3000), point(0, { lastFrameAgeMs: 10100 }), point(4000, { rebufferCount: 39, rebufferDurationMs: 58500 })], log: "2027-01-01 12:27:00.050+0100 Player: picture trouble: no frame for 10 s at 1080 lines -> REOPEN" }] });
    assert.deepEqual([(await sessionRow(s1)).level, (await sessionRow(s1)).account, (await sessionRow(s0)).level], ["severe", "mikail.g", "none"]);

    // 2. A later sample without specs and without an account keeps both; the session row follows the newest measurement.
    await send(a, now - 240000, stick, [session(s1, stalling(48, { session_duration_ms: 360000 }))]);
    assert.equal((await pool.query("SELECT specs->>'socModel' AS soc FROM support_playback_devices WHERE installation_id=$1", [a])).rows[0].soc, "MT8696");
    assert.equal((await pool.query("SELECT account FROM support_installations WHERE id=$1", [a])).rows[0].account, "mikail.g");
    assert.deepEqual([(await sessionRow(s1)).payload.rebuffer_count, (await sessionRow(s1)).account], [48, "mikail.g"]);
    // An older measurement that arrives late never replaces a newer one, and a finished session is never reopened.
    await send(a, now - 270000, stick, [session(s1, stalling(44, { session_duration_ms: 330000 }))]);
    assert.equal((await sessionRow(s1)).payload.rebuffer_count, 48);
    await send(a, now - 200000, stick, [session(s1, stalling(50, { session_duration_ms: 400000, final: true, end_reason: "REPLACED", state: "ENDED" })), session(s2, { content_key: erste, content_label: "DAS ERSTE HD", transport: "MPEG_TS", started_at_epoch_ms: now - 201000, session_duration_ms: 1000, rendered_frames: 20 })]);
    await send(a, now - 190000, stick, [session(s1, stalling(60, { session_duration_ms: 410000 })), session(s2, { content_key: erste, content_label: "DAS ERSTE HD", transport: "MPEG_TS", started_at_epoch_ms: now - 201000, session_duration_ms: 11000, rendered_frames: 270 })]);
    assert.deepEqual([(await sessionRow(s1)).payload.rebuffer_count, (await sessionRow(s1)).payload.final], [50, true]);
    assert.equal((await pool.query("SELECT count(*)::int n FROM support_playback_sessions WHERE installation_id=$1", [a])).rows[0].n, 3);

    // 3. Other devices on the same channel in the same hours: two of another model are clean, one of the same model is not.
    const sd = uuid();
    await send(b, now - 250000, other, [session(uuid(), { session_duration_ms: 350000, rendered_frames: 8750 })]);
    await send(c, now - 250000, other, [session(uuid(), { session_duration_ms: 350000, rendered_frames: 8750 })]);
    await send(d, now - 250000, stick, [session(sd, stalling(45, { session_duration_ms: 350000 }))]);
    // A visit of under a minute is no evidence about the channel and is left out of the comparison.
    await send(e, now - 250000, other, [session(uuid(), { session_duration_ms: 20000, rendered_frames: 500 })]);

    // 4. The list: customer, search by customer, the last day's problems and the "recent" filter.
    const list = await store.playbackList({ status: "all" }, now - 180000), mine = list.items.find(item => item.deviceCode === a);
    assert.deepEqual([list.summary.devices, list.summary.recentProblems], [5, 2]);
    assert.deepEqual([mine.account, mine.specsKnown, mine.recent.sessions, mine.recent.problems], ["mikail.g", true, 3, 1]);
    assert.deepEqual([mine.recent.last.label, mine.recent.last.transport, mine.recent.last.title], ["ZDF NEO HD", "HLS", "50 kez durup yeniden yüklendi (ortalama 8 sn arayla)"]);
    assert.deepEqual([list.items.find(item => item.deviceCode === b).account, list.items.find(item => item.deviceCode === b).specsKnown, list.items.find(item => item.deviceCode === b).recent.problems], [null, false, 0]);
    assert.deepEqual((await store.playbackList({ status: "recent" }, now - 180000)).items.map(item => item.deviceCode).sort(), [a, d].sort());
    assert.deepEqual((await store.playbackList({ status: "all", query: "mikail" }, now - 180000)).items.map(item => item.deviceCode), [a]);
    // The problem is a day old: the device stays listed, the filter no longer names it.
    assert.equal((await store.playbackList({ status: "recent" }, now + 2 * 86400000)).items.length, 0);

    // 5. The device page: now and the past apart, the facts, each session in words, the channel table, the problem moment.
    const detail = await store.playbackDetail(a, now - 180000);
    assert.deepEqual([detail.account.name, detail.sessionRetentionDays, detail.historyRetentionDays, detail.historyTruncated], ["mikail.g", 30, 7, false]);
    assert.equal(detail.device.diagnosis.status, "healthy");
    assert.equal(detail.facts.sections[0].rows.find(row => row.label === "İşlemci (SoC)").value, "Mediatek · MT8696");
    assert.equal(detail.facts.videoDecoders[0].name, "OMX.MTK.VIDEO.DECODER.AVC");
    assert.deepEqual(detail.history.map(item => [item.label, item.level]), [["DAS ERSTE HD", "none"], ["ZDF NEO HD", "severe"], ["DAS ERSTE HD", "none"]]);
    const [newest, problem, calm] = detail.history;
    assert.ok(newest.measured.length > 0, "the newest session is always read in full");
    assert.deepEqual([calm.measured, calm.meaning, calm.needs, calm.ending], [[], [], [], "başka içeriğe geçildi"]);
    assert.equal(problem.title, "50 kez durup yeniden yüklendi (ortalama 8 sn arayla)");
    assert.equal(problem.account, "mikail.g");
    assert.deepEqual(problem.comparison.slice(0, 2), ["Aynı saatlerde bu içeriği 3 başka cihaz izledi: 1 cihazda sorun ölçüldü, 2 cihazda ölçülmedi.", "Bunlardan 1 cihaz aynı model (AFTMA08C15): 1 cihazda sorun ölçüldü."]);
    assert.equal(problem.verdict, "model_side");
    assert.ok(problem.meaning.some(line => /1 sorun anının 1 tanesinde sorun, tamponda en az 3 sn veri varken oldu/.test(line)));
    assert.deepEqual(detail.channels.map(item => [item.label, item.transport, item.sessions, item.rebuffers, item.problems]), [["ZDF NEO HD", "HLS", 1, 50, 1], ["DAS ERSTE HD", "MPEG_TS", 2, 0, 0]]);
    assert.equal(detail.incidents.length, 1);
    assert.deepEqual([detail.incidents[0].label, detail.incidents[0].transport, detail.incidents[0].log], ["ZDF NEO HD", "HLS", "2027-01-01 12:27:00.050+0100 Player: picture trouble: no frame for 10 s at 1080 lines -> REOPEN"]);
    assert.equal(detail.incidents[0].story.lines[0], "Sorun anında oynatıcı durumu: oynatıyor; tampon 12 sn; son görüntü karesi 10,1 sn önce.");
    // "Now" follows the change since the previous measurement: a running session that stalls again is a problem now.
    const s3 = uuid(), running = fields => session(s3, { started_at_epoch_ms: now - 170000, ...fields });
    await send(a, now - 140000, stick, [running({ session_duration_ms: 30000, rendered_frames: 700 })]);
    await send(a, now - 110000, stick, [running({ session_duration_ms: 60000, rendered_frames: 1200, rebuffer_count: 4, rebuffer_duration_ms: 6000 })]);
    const stalled = (await store.playbackDetail(a, now - 109000)).device.diagnosis;
    assert.deepEqual([stalled.status, stalled.headline], ["problem", "Son 30 saniyede 4 kez durup yeniden yüklendi"]);
    // It calms down: the earlier trouble of the same session is told as history and no longer as "now".
    await send(a, now - 80000, stick, [running({ session_duration_ms: 90000, rendered_frames: 1950, rebuffer_count: 4, rebuffer_duration_ms: 6000 })]);
    const calmed = (await store.playbackDetail(a, now - 79000)).device.diagnosis;
    assert.deepEqual([calmed.status, calmed.headline], ["healthy", "Şu an oynatma sorunu ölçülmüyor; bu oturumda daha önce sorun ölçüldü"]);
    assert.ok(calmed.evidence.some(line => line.startsWith("Süren oturumun tamamında: 4 kez durup yeniden yüklendi")));

    // 6. Reports: the customer on the inbox row, the device beside the log, the log read against this device's own sessions.
    const tuned = new Date(now - 600000 + 1200), stamp = value => value.toISOString().replace("T", " ").replace("Z", "+0000");
    const report = await store.create(a, ticketPayload({ requestId: uuid(), type: "diagnostic", message: "Otomatik rapor: görüntü dondu", metadata: { manufacturer: "Amazon", model: "AFTMA08C15", account: "mikail.g" },
      log: [`${stamp(tuned)} Player: tune 1199`, `${stamp(new Date(now - 500000))} Player: picture trouble: no frame for 8 s at 1080 lines -> REOPEN`, `${stamp(new Date(now - 400000))} Player: tune 77`].join("\n") }));
    const read = await store.detail(report.id);
    assert.deepEqual([read.account, read.accountFromDevice], ["mikail.g", false]);
    assert.equal(read.facts.sections[0].rows.find(row => row.label === "İşlemci (SoC)").value, "Mediatek · MT8696");
    assert.ok(read.factsSeenAt);
    assert.deepEqual(read.reading.totals, ["1 kez görüntü gelmedi"]);
    assert.equal(read.reading.episodes[0].text, "Panel no 1199 (ZDF NEO HD): 1 kez görüntü gelmedi (1080 satır); 1 kez uygulama yayını yeniden açtı.");
    // No measured session began at that second: the panel number stays a number.
    assert.equal(read.reading.events[0].text, "İçerik açıldı (panel no 77)");
    // A report without the account is shown with the line this installation last reported, and says so.
    const silent = await store.create(a, ticketPayload({ requestId: uuid(), type: "complaint", message: "Donuyor", metadata: {} }));
    const rows = (await store.list({})).items;
    assert.deepEqual(rows.filter(row => row.installationId === a).map(row => [String(row.id), row.account, row.accountFromDevice]).sort(), [[String(report.id), "mikail.g", false], [String(silent.id), "mikail.g", true]].sort());
    assert.deepEqual((await store.list({ query: "mikail" })).items.length, 2);
    // A device that never reported an account has none, and a report from a device without measurements shows only what the report carried.
    const bare = await store.create(e, ticketPayload({ requestId: uuid(), type: "diagnostic", message: "Rapor", log: "", metadata: { manufacturer: "Xiaomi", model: "MIBOX4" } }));
    await pool.query(`DELETE FROM ${schema}.support_playback_devices WHERE installation_id=$1`, [e]);
    const unknown = await store.detail(bare.id);
    assert.deepEqual([unknown.account, unknown.factsSeenAt, unknown.reading, unknown.facts.videoDecoders], [null, null, null, null]);
    assert.equal(unknown.facts.sections[0].rows[0].value, "Xiaomi · MIBOX4");
    assert.deepEqual((await store.playbackDetail(a, now - 79000)).tickets.map(ticket => ticket.code).sort(), [report.code, silent.code].sort());

    // 7. Models side by side: sessions of a minute or more (the 11-second visit is left out); three of the stick's four had a problem.
    const models = (await store.playbackModels(now - 79000)).items;
    const fire = models.find(item => item.model === "AFTMA08C15"), box = models.find(item => item.model === "MIBOX4");
    assert.deepEqual([fire.devices, fire.sessions, fire.problemSessions, fire.problemDevices, fire.decoderSessions, fire.soc, fire.specsKnown], [2, 4, 3, 2, 2, "Mediatek MT8696", 1]);
    assert.deepEqual([box.devices, box.sessions, box.problemSessions, box.decoderSessions, box.soc, box.specsKnown], [2, 2, 0, 0, null, 0]);

    // 8. A recorded change is followed over the day on the same content.
    const marker = await store.createIntervention(a, { requestId: uuid(), contentKey: zdf, note: "Kanal HLS yapıldı." }, "operator", now - 75000);
    assert.deepEqual([marker.label, marker.actor, marker.day.before.sessions, marker.day.before.rebuffers, marker.day.before.problems, marker.day.after.sessions, marker.day.complete], ["ZDF NEO HD", "operator", 2, 54, 2, 0, false]);
    assert.ok(marker.reading.includes("Sonuç henüz ölçülemiyor: değişiklikten sonra bu içerik bu cihazda izlenmedi."));
    await send(a, now - 10000, stick, [session(uuid(), { started_at_epoch_ms: now - 70000, session_duration_ms: 60000, rendered_frames: 1500 })]);
    const followed = (await store.playbackDetail(a, now)).interventions[0];
    assert.deepEqual([followed.day.after.sessions, followed.day.after.rebuffers, followed.day.after.problems], [1, 0, 0]);
    assert.ok(followed.reading.includes("Sonrası için izleme süresi 10 dakikadan az: sonuç için daha uzun izleme gerekir."));
    assert.match(followed.reading.at(-1), /^Ölçülen fark, değişikliğin tek neden olduğunu kanıtlamaz/);

    // 9. After an upgrade the summaries are rebuilt once from the 30-second rows that are still kept.
    const before = (await pool.query("SELECT session_id,level,payload->>'rebuffer_count' AS rebuffers,payload->>'final' AS final FROM support_playback_sessions ORDER BY session_id")).rows;
    const summaries = async () => (await pool.query("SELECT session_id,level,payload->>'rebuffer_count' AS rebuffers,payload->>'final' AS final FROM support_playback_sessions ORDER BY session_id")).rows;
    await pool.query(`DELETE FROM ${schema}.support_playback_sessions`);
    assert.ok(await store.backfillSessions() >= before.length);
    assert.deepEqual(await summaries(), before);
    // Finished once, it does not run again, whatever the table holds.
    await pool.query(`DELETE FROM ${schema}.support_playback_sessions WHERE session_id=$1`, [before[0].session_id]);
    assert.equal(await store.backfillSessions(), 0);
    // An interrupted rebuild (no mark, some rows already written, also by live uploads) is completed at the next start.
    await pool.query(`COMMENT ON TABLE ${schema}.support_playback_sessions IS NULL`);
    assert.ok(await store.backfillSessions() >= before.length);
    assert.deepEqual(await summaries(), before);
    assert.equal(await store.backfillSessions(), 0);

    // 10. The per-device ring drops the oldest summaries first.
    const ringed = new PgStore(pool, { sessionsPerDevice: 2 }, { usageIntervalMs: 0 }), f = uuid(), kept = [uuid(), uuid(), uuid()];
    await ringed.register(f, "hash");
    for (const [index, id] of kept.entries()) {
      const body = playbackPayload({ schema: 1, sampleId: uuid(), sampledAtMs: now - 5000 + index, device: other, sessions: [session(id, { started_at_epoch_ms: now - 400000 + index * 100000, session_duration_ms: 90000, rendered_frames: 2250, final: true, end_reason: "USER_STOP", state: "ENDED" })] }, now);
      await ringed.playback(f, body, now - 5000 + index);
    }
    assert.deepEqual((await pool.query("SELECT session_id FROM support_playback_sessions WHERE installation_id=$1 ORDER BY started_at_ms", [f])).rows.map(row => row.session_id), kept.slice(1));
  } finally {
    await pool.end(); await admin.query(`DROP SCHEMA ${schema} CASCADE`); await admin.end();
  }
});
