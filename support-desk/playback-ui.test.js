"use strict";
const { test } = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
const path = require("node:path");
const { webcrypto } = require("node:crypto");

// This small DOM substitute verifies state/auth behavior and text-only rendering.
// It deliberately does not claim to verify browser layout, focus or accessibility.
class TestNode {
  constructor(tag = "div") {
    this.tag = tag; this.children = []; this.dataset = {}; this.classList = { toggle() {} };
    this.value = ""; this.hidden = false; this.open = false; this.attributes = {};
    this.listeners = {}; this._text = "";
  }
  set textContent(value) { this._text = String(value ?? ""); this.children = []; }
  get textContent() { return this._text + this.children.map(child => child.textContent ?? String(child)).join(""); }
  set innerHTML(_) { throw new Error("Untrusted diagnostics must use textContent, not innerHTML"); }
  insertAdjacentHTML() { throw new Error("Untrusted diagnostics must not be parsed as HTML"); }
  append(...children) { this.children.push(...children); }
  replaceChildren(...children) { this._text = ""; this.children = children; }
  addEventListener(name, fn) { this.listeners[name] = fn; }
  setAttribute(key, value) { this.attributes[key] = value; }
  removeAttribute(key) { delete this.attributes[key]; }
  querySelectorAll() { return []; }
  focus() {}
  showModal() { this.open = true; }
  close() { this.open = false; this.listeners.close?.(); }
}

const source = fs.readFileSync(path.join(__dirname, "public", "desk.js"), "utf8");
function desk() {
  const nodes = new Map(), timers = new Map(); let timerId = 0, fetchCount = 0;
  const sandbox = {
    console, URLSearchParams, AbortController, Date, Intl, Map, Set, crypto: webcrypto,
    document: {
      hidden: false,
      getElementById(id) { if (!nodes.has(id)) nodes.set(id, new TestNode()); return nodes.get(id); },
      createElement: tag => new TestNode(tag), createTextNode: text => ({ textContent: String(text) }),
      querySelectorAll: () => [], addEventListener() {},
    },
    window: { addEventListener() {} }, navigator: {},
    setTimeout(fn, ms) { const id = ++timerId; timers.set(id, { fn, ms }); return id; },
    clearTimeout(id) { timers.delete(id); },
    fetch: () => { fetchCount++; return new Promise(() => {}); },
  };
  vm.createContext(sandbox); vm.runInContext(source, sandbox);
  const run = code => vm.runInContext(code, sandbox);
  return {
    run, nodes, timers, fetchCount: () => fetchCount,
    respond(handler) { sandbox.fetch = (...args) => { fetchCount++; return handler(...args); }; },
    signIn() { run('csrf="test-session";activeView="playback"'); },
  };
}
const response = body => ({ ok: true, json: async () => body });
function device(overrides = {}) {
  const now = new Date().toISOString();
  return {
    installationId: "test-device", deviceCode: "test-device", lastSeenAt: now, sampledAt: now,
    info: { manufacturer: "Amazon", model: "AFTSS", appVersion: "1.5.90" },
    sessions: [], online: true, status: "healthy",
    diagnosis: { headline: "Son ölçümde sorun saptanmadı", evidence: [], recommendations: [] },
    ...overrides,
  };
}
const list = item => ({ items: [item], nextCursor: null, summary: { online: 1, problems: 0, devices: 1 }, serverTime: new Date().toISOString() });

test("health UI distinguishes missing measurements from zero and unknown decoder from preferences", () => {
  const { run } = desk();
  assert.equal(run("millis(undefined)"), "Ölçülmedi");
  assert.equal(run("millis(0)"), "0 sn");
  assert.equal(run("countValue(null)"), "Ölçülmedi");
  assert.equal(run("failureCount(null)"), null);
  assert.equal(run('failureCount({failure_codes:"",discarded_failure_count:0})'), 0);
  assert.equal(run('videoCodecValue({video_codec:"H265"})'), "H.265 / HEVC");
  assert.equal(run('videoDecoderValue({video_decoder:"UNKNOWN"})'), "Bilinmiyor");
  assert.equal(run("videoDecoderValue({})"), "Ölçülmedi");
  assert.equal(run("resolutionValue({video_width:1920,video_height:1080})"), "1920 × 1080");
  assert.equal(run("resolutionValue({video_width:1920})"), "Ölçülmedi");
  assert.equal(run("frameRateValue({frame_rate:29.97})"), "29,97 fps");
  assert.equal(run("frameRateValue({frame_rate:0})"), "Ölçülmedi");
});

test("health UI marks stale evidence unknown and retains failed final session state", () => {
  const { run } = desk();
  assert.equal(run('healthState({lastSeenAt:new Date(Date.now()-180000).toISOString(),online:true,status:"healthy"})'), "unknown");
  assert.equal(run('healthState({lastSeenAt:new Date().toISOString(),online:true,status:"healthy"},true)'), "unknown");
  assert.equal(run('healthState({lastSeenAt:new Date().toISOString(),online:true,status:"healthy"},false)'), "healthy");
  // An idle card carries a six-minute window from the server; without one the two-minute default applies.
  assert.equal(run('healthStateName({lastSeenAt:new Date(Date.now()-300000).toISOString(),online:true,status:"unknown",freshWindowMs:360000},false)'), "Yetersiz ölçüm");
  assert.equal(run('healthStateName({lastSeenAt:new Date(Date.now()-300000).toISOString(),online:true,status:"unknown"},false)'), "Güncel ölçüm yok");
  assert.equal(run('healthState({lastSeenAt:new Date(Date.now()-300000).toISOString(),online:true,status:"healthy",freshWindowMs:360000},false)'), "healthy");
  assert.equal(run('healthState({lastSeenAt:new Date(Date.now()-361000).toISOString(),online:true,status:"healthy",freshWindowMs:360000},false)'), "unknown");
  assert.equal(run("sessionOf({sessions:[{started_at_epoch_ms:1,final:false},{started_at_epoch_ms:2,final:true}]}).started_at_epoch_ms"), 2);
  assert.equal(run('sessionState({final:true,state:"FAILED"})'), "Son oturum · hata ile bitti");
  assert.equal(run('sessionState({state:"PLAYING"},true)'), "Son kayıtta oynatılıyordu");
});

test("health UI polls only with an authenticated visible health view", async () => {
  const env = desk(); const baseline = env.fetchCount();
  for (const state of ['csrf="";activeView="playback";document.hidden=false', 'csrf="test";activeView="all";document.hidden=false', 'csrf="test";activeView="playback";document.hidden=true']) {
    env.run(state); await env.run("refreshHealth()"); env.run("scheduleHealthPolling()");
    assert.equal(env.fetchCount(), baseline); assert.equal(env.timers.size, 0);
  }
  env.run('csrf="test";activeView="playback";document.hidden=false;scheduleHealthPolling()');
  assert.deepEqual([...env.timers.values()].map(timer => timer.ms), [30000]);
  env.run("showLogin()"); assert.equal(env.timers.size, 0);
});

test("health UI discards delayed list response after logout and aborts the request", async () => {
  const env = desk(); env.signIn(); let resolve, signal;
  env.respond((_, options) => { signal = options.signal; return new Promise(done => { resolve = done; }); });
  const pending = env.run("refreshHealth()"); env.run("showLogin()");
  assert.equal(signal.aborted, true);
  resolve(response(list(device()))); await pending;
  assert.equal(env.run("healthRows.length"), 0);
  assert.equal(env.run('$("health-list").children.length'), 0);
  assert.equal(env.run("csrf"), ""); assert.equal(env.timers.size, 0);
});

test("health UI discards delayed device dialog response after logout", async () => {
  const env = desk(); env.signIn(); let resolve, signal;
  env.respond((_, options) => { signal = options.signal; return new Promise(done => { resolve = done; }); });
  const pending = env.run('openHealthDevice("test-device")'); env.run("showLogin()");
  assert.equal(signal.aborted, true);
  resolve(response({ device: device(), timeline: [], serverTime: new Date().toISOString() })); await pending;
  assert.equal(env.run("healthDetailData"), null);
  assert.equal(env.run('$("health-detail").open'), false);
  assert.equal(env.run('$("health-detail-content").hidden'), true);
});

test("health UI preserves prior evidence but removes live claims after a refresh error", async () => {
  const env = desk(); env.signIn(); env.respond(async () => response(list(device())));
  await env.run("refreshHealth()"); assert.equal(env.run('$("health-online").textContent'), "1");
  env.respond(async () => ({ ok: false, status: 503, json: async () => ({}) }));
  await env.run("refreshHealth()");
  assert.equal(env.run("healthRows.length"), 1);
  assert.equal(env.run("healthState(healthRows[0])"), "unknown");
  assert.equal(env.run('$("health-online").textContent'), "—");
  assert.match(env.run('$("health-message").textContent'), /son alınan ölçümlerdir/);
  env.respond(async () => { throw new TypeError("Failed to fetch"); });
  await env.run("refreshHealth()");
  assert.match(env.run('$("health-message").textContent'), /^Ölçüm sunucusuna ulaşılamadı\./);
  assert.doesNotMatch(env.run('$("health-message").textContent'), /Failed to fetch/);
  await env.run('openHealthDevice("test-device")');
  assert.equal(env.run('$("health-detail-message").textContent'), "Ölçüm sunucusuna ulaşılamadı.");
});

test("health UI treats a timed out fetch as unknown instead of leaving live status indefinitely", async () => {
  const env = desk(); env.signIn(); env.respond(async () => response(list(device())));
  await env.run("refreshHealth()");
  env.respond((_, options) => new Promise((_, reject) => {
    options.signal.addEventListener("abort", () => { const error = new Error("aborted"); error.name = "AbortError"; reject(error); });
  }));
  const pending = env.run("refreshHealth()");
  [...env.timers.values()].find(timer => timer.ms === 15000).fn(); await pending;
  assert.equal(env.run("healthState(healthRows[0])"), "unknown");
  assert.match(env.run('$("health-message").textContent'), /zamanında yanıt vermedi/);
});

test("health UI renders device, channel and diagnostic labels as literal text", async () => {
  const env = desk(); env.signIn();
  const unsafe = '<img src=x onerror="throw 1">';
  const item = device({
    info: { model: unsafe },
    sessions: [{ content_label: unsafe, state: "PLAYING", final: false }],
    diagnosis: { headline: unsafe, evidence: [unsafe], recommendations: [unsafe] },
  });
  env.respond(async () => response(list(item))); await env.run("refreshHealth()");
  assert.ok(env.nodes.get("health-list").textContent.includes(unsafe));
  env.respond(async () => response({ device: item, timeline: [{ sampleId: "sample", ...item, receivedAt: new Date().toISOString() }], serverTime: new Date().toISOString() }));
  await env.run('openHealthDevice("test-device")');
  for (const id of ["health-detail-title", "health-session-metrics", "health-assessment", "health-evidence", "health-recommendations", "health-timeline"]) {
    assert.ok(env.nodes.get(id).textContent.includes(unsafe), `${id} must retain the label as plain text`);
  }
});

test("startup breakdown displays only scoped measurements and never fabricates missing timings", () => {
  const env = desk();
  env.run('renderStartup({source_open_ms:900,time_to_first_byte_ms:1200})');
  assert.equal(env.nodes.get("startup-scope").textContent, "Kapsam ölçülmedi");
  assert.equal((env.nodes.get("health-startup").textContent.match(/Ölçülmedi/g) || []).length, 3);
  env.run('renderStartup({source_timing_scope:"INITIAL_ATTEMPT",source_open_ms:900,time_to_first_byte_ms:1200})');
  assert.equal(env.nodes.get("startup-scope").textContent, "İlk bağlantı denemesi");
  assert.match(env.nodes.get("health-startup").textContent, /0,9 sn/);
  assert.match(env.nodes.get("health-startup").textContent, /1,2 sn/);
  assert.equal((env.nodes.get("health-startup").textContent.match(/Ölçülmedi/g) || []).length, 1);
});

test("channel comparisons become uncertain after a failed refresh and discard logout races", async () => {
  const env = desk(); env.signIn(); env.run('healthMode="channels"');
  const group = { contentKey: "a".repeat(64), label: "Test kanal", devices: 3, problemDevices: 1, measuredDevices: 1, unknownDevices: 1, status: "mixed", evidence: ["Ölçümler farklı"], installations: [] };
  env.respond(async () => response({ items: [group], nextCursor: null, serverTime: new Date().toISOString() }));
  await env.run("refreshHealth()");
  assert.equal(env.run("channelRows.length"), 1);
  assert.match(env.nodes.get("channel-list").textContent, /Cihazlar arasında farklı sonuç/);
  env.respond(async () => { throw new TypeError("Failed to fetch"); });
  await env.run("refreshChannels()");
  assert.equal(env.run("channelState(channelRows[0])"), "insufficient");
  assert.match(env.nodes.get("channel-message").textContent, /güncelliği doğrulanamıyor/);
  let resolve, signal;
  env.respond((_, options) => { signal = options.signal; return new Promise(done => { resolve = done; }); });
  const pending = env.run("refreshChannels()"); env.run("showLogin()"); assert.equal(signal.aborted, true);
  resolve(response({ items: [group], nextCursor: null, serverTime: new Date().toISOString() })); await pending;
  assert.equal(env.run("channelRows.length"), 0); assert.equal(env.nodes.get("channel-list").children.length, 0);
});

test("incident windows preserve negative and positive offsets and do not fabricate absent buffer or frames", () => {
  const env = desk(); const incident = { incidentId: "linked-incident", sessionId: "s", trigger: "BUFFERING", triggeredAtMs: Date.now(), complete: false, truncated: true, points: [{ offsetMs: -2000, state: "PLAYING", framesKnown: false }, { offsetMs: 1000, state: "BUFFERING", currentBufferMs: 0, framesKnown: true, lastFrameAgeMs: 1100, rebufferCount: 2, rebufferDurationMs: 700 }] };
  env.run('linkedIncidentId="linked-incident"'); env.run(`renderIncidents(${JSON.stringify([incident])})`);
  const output = env.nodes.get("health-incidents").textContent;
  assert.match(output, /-2 sn/); assert.match(output, /\+1 sn/); assert.match(output, /Ölçülmedi/);
  assert.match(output, /Sonraki ölçümler bekleniyor/); assert.match(output, /eksik/);
  assert.equal(env.nodes.get("health-incidents").children[0].open, true);
});

test("before and after comparison marks insufficient evidence and missing ratios honestly", () => {
  const env = desk(); const action = { id: 1, requestId: "r", note: "Ethernet bağlandı", createdAt: new Date().toISOString(), comparison: { status: "insufficient", evidence: ["Kesintisiz ölçüm yok"], before: { observedMs: 60000, bufferingPercent: 0 }, after: {} } };
  env.run(`renderInterventions(${JSON.stringify([action])},[])`);
  const output = env.nodes.get("health-interventions").textContent;
  assert.match(output, /Yeterli karşılaştırma yok/); assert.match(output, /0%/); assert.match(output, /Ölçülmedi/);
  assert.equal(env.nodes.get("save-intervention").disabled, true);
});

function prepareIntervention(env) {
  env.signIn(); env.run('healthSelection="test-device";$("health-detail").open=true;$("intervention-note").value="Ethernet bağlandı"');
  env.run('$("intervention-content").value="a".repeat(64)');
}
test("manual intervention retries use the same UUID and CSRF token until acknowledgement", async () => {
  const env = desk(); prepareIntervention(env); const bodies = [], headers = [];
  env.respond(async (_, options) => { bodies.push(JSON.parse(options.body)); headers.push(options.headers); throw new TypeError("Failed to fetch"); });
  await env.run("saveIntervention()");
  env.respond(async (_, options) => { const body = JSON.parse(options.body); bodies.push(body); return response({ ok: true, intervention: { id: 1, requestId: body.requestId, note: body.note } }); });
  await env.run("saveIntervention()");
  assert.equal(bodies.length, 2); assert.match(bodies[0].requestId, /^[a-f0-9-]{36}$/); assert.equal(bodies[0].requestId, bodies[1].requestId);
  assert.equal(headers[0]["X-CSRF-Token"], "test-session");
  assert.equal(env.nodes.get("intervention-note").value, ""); assert.match(env.nodes.get("intervention-message").textContent, /kaydedildi/);
  assert.equal(env.run("pendingInterventions.size"), 0);
});

test("manual intervention rejects wrong acknowledgement and cannot resurrect UI after logout", async () => {
  const env = desk(); prepareIntervention(env);
  env.respond(async () => response({ ok: true, intervention: { requestId: "wrong" } }));
  await env.run("saveIntervention()"); assert.match(env.nodes.get("intervention-message").textContent, /doğrulanamadı/);
  assert.equal(env.run("pendingInterventions.size"), 1);
  let resolve, body;
  env.respond((_, options) => { body = JSON.parse(options.body); return new Promise(done => { resolve = done; }); });
  const pending = env.run("saveIntervention()"); env.run("showLogin()");
  resolve(response({ ok: true, intervention: { requestId: body.requestId } })); await pending;
  assert.equal(env.run("pendingInterventions.size"), 0); assert.equal(env.nodes.get("intervention-message").textContent, "");
});

test("ticket-linked evidence renders as text and opens the matching device incident", async () => {
  const env = desk(); env.signIn(); const ticket = { installationId: "test-device", metadata: { playback_session_id: "session", playback_incident_id: "incident", content_key: "a".repeat(64) } };
  env.run(`renderTicketPlaybackEvidence(${JSON.stringify(ticket)})`);
  const block = env.nodes.get("detail-meta").children[0]; assert.match(block.textContent, /Bu sorun anını incele/);
  env.respond(async () => response({ device: device(), timeline: [], incidents: [], serverTime: new Date().toISOString() }));
  await block.children.at(-1).listeners.click();
  assert.equal(env.run("healthSelection"), "test-device"); assert.equal(env.run("linkedIncidentId"), "incident");
  assert.equal(env.run("healthDetailSection"), "incidents");
});

test("garage view shows the customer, keeps now apart from the past and renders every reading as literal text", async () => {
  const env = desk(); env.signIn();
  const unsafe = '<img src=x onerror="throw 1">', at = new Date().toISOString();
  const known = device({ account: "mikail.g", recent: { sessions: 3, problems: 1, last: { label: "ZDF NEO HD", startedAt: at, title: "50 kez durup yeniden yüklendi", transport: "HLS" } }, diagnosis: { headline: "Şu an oynatma sorunu ölçülmüyor", evidence: ["Oynatıcı çalışıyor"], recommendations: [], warnings: ["Cihaz düşük bellek uyarısı veriyor: 211 MB boş"] } });
  env.respond(async () => response({ ...list(known), summary: { online: 1, problems: 0, devices: 1, recentProblems: 1 } })); await env.run("refreshHealth()");
  const card = env.nodes.get("health-list").textContent;
  for (const text of ["Müşteri hesabı: mikail.g", "Şu an: Şu an oynatma sorunu ölçülmüyor", "Son 24 saat: 3 oturumun 1 tanesinde sorun ölçüldü. Son sorun: ZDF NEO HD", "50 kez durup yeniden yüklendi", "Son 24 saatte sorun"]) assert.ok(card.includes(text), text);
  assert.equal(env.nodes.get("health-recent").textContent, "1");
  // A device whose app does not send the account is said to be unnamed; nothing is guessed from the model.
  env.respond(async () => response(list(device({ recent: { sessions: 0, problems: 0, last: null } })))); await env.run("refreshHealth()");
  assert.ok(env.nodes.get("health-list").textContent.includes("Müşteri hesabı: gönderilmedi (bu uygulama sürümü göndermiyor)"));
  assert.ok(env.nodes.get("health-list").textContent.includes("Son 24 saat: oturum ölçümü yok."));
  const report = { sessionId: "s1", label: unsafe, kind: "Canlı TV", startedAt: at, lastMeasuredAt: at, durationMs: 400000, ending: "başka içeriğe geçildi", transport: "HLS", level: "severe", title: unsafe, account: "mikail.g",
    measured: ["Yayın 50 kez durup yeniden yüklendi", unsafe], meaning: ["Olası neden 1: çözücü"], comparison: ["Aynı saatlerde bu içeriği 3 başka cihaz izledi"], needs: ["Aynı modeldeki diğer cihazların ölçümü"], rebuffers: 50, failures: 2 };
  const calm = { ...report, sessionId: "s0", label: "DAS ERSTE HD", title: "Sorun ölçülmedi", level: "none", measured: [], meaning: [], comparison: [], needs: [], rebuffers: 0, failures: 0 };
  const facts = { note: "Bu değerleri uygulama cihazın kendisinden okudu.", sections: [{ title: "Cihaz", rows: [{ label: "Üretici / model", value: unsafe }, { label: "İşlemci (SoC)", value: null, note: "Android 12 öncesi cihazlar işlemci adını bildirmez." }] }],
    videoDecoders: [{ codec: "H.264", name: unsafe, kind: "donanım", limit: "4096×2176" }], audioDecoders: null, missing: ["İşlemci (SoC)", "Ses çözücü listesi"] };
  env.respond(async () => response({ device: known, timeline: [], account: { name: "mikail.g", seenAt: at }, facts, history: [report, calm], historyTruncated: false,
    channels: [{ label: unsafe, transport: "HLS", sessions: 1, durationMs: 400000, rebuffers: 50, problems: 1, lastStartedAt: at }], tickets: [{ id: "7", code: "K-TEST", type: "diagnostic", status: "new", message: unsafe, created_at: at }],
    incidents: [{ incidentId: "i1", sessionId: "s1", trigger: "VIDEO_STALL", triggeredAtMs: Date.now(), complete: true, label: "ZDF NEO HD", transport: "HLS", log: unsafe, story: { title: "Görüntü dondu", lines: ["Sorun anında oynatıcı durumu: oynatıyor; tampon 0 sn; son görüntü karesi 10,1 sn önce.", unsafe] }, points: [] }],
    interventions: [{ id: "1", note: "Kanal HLS yapıldı.", actor: "operator", label: "ZDF NEO HD", createdAt: at, comparison: { status: "waiting", evidence: [] }, reading: ["İlk iki dakika: değişiklikten sonraki ölçümler bekleniyor.", unsafe] }], serverTime: at }));
  await env.run('openHealthDevice("test-device")');
  const text = id => env.nodes.get(id).textContent;
  assert.match(text("health-assessment"), /^ŞU AN · SON ÖLÇÜM/);
  assert.ok(text("health-assessment").includes("Cihaz düşük bellek uyarısı veriyor: 211 MB boş"));
  assert.ok(text("health-assessment").includes("Geçmişte ölçülen sorunlar aşağıda ayrı yazılıdır."));
  assert.ok(text("health-past").includes("2 oturumun 1 tanesinde sorun ölçüldü"));
  assert.ok(text("health-device-meta").includes("Müşteri hesabımikail.g"));
  for (const part of ["Ölçülen", "Olası nedenler (kesin değil)", "Aynı içerik, aynı saatler, diğer cihazlar", "Nedeni kesinleştirmek için gereken", "Ciddi sorun", "Sorun ölçülmedi", "Ayrıntılı okuma yalnızca sorunlu oturumlar ve en yeni oturum için hazırlanır."]) assert.ok(text("health-history").includes(part), part);
  assert.ok(text("health-facts").includes("İşlemci (SoC)ÖlçülmediAndroid 12 öncesi cihazlar işlemci adını bildirmez."));
  assert.ok(text("health-facts").includes("Ölçülmedi: bu cihazdaki uygulama sürümü çözücü listesini göndermiyor."));
  assert.ok(text("health-facts").includes("İşlemci (SoC) · Ses çözücü listesi"));
  assert.ok(text("health-incidents").includes("ZDF NEO HD — Görüntü dondu"));
  assert.ok(text("health-incidents").includes("tampon 0 sn; son görüntü karesi 10,1 sn önce"));
  assert.ok(text("health-interventions").includes("kaydeden: operator · içerik: ZDF NEO HD"));
  // Labels, log lines and readings come from devices: they are shown as written and never parsed.
  for (const id of ["health-history", "health-channels-summary", "health-facts", "health-reports", "health-incidents", "health-interventions", "health-past"]) assert.ok(text(id).includes(unsafe), `${id} must retain the text as plain text`);
  // A device that stopped reporting: what its newest measurement showed is said as the past, not as "now".
  const old = new Date(Date.now() - 3600000).toISOString();
  const silent = device({ online: false, status: "unknown", lastSeenAt: old, sampledAt: old, diagnosis: { headline: "Güncel ölçüm yok", evidence: ["Şu anki oynatma durumu bilinmiyor."], recommendations: [], warnings: [], last: { headline: "Oynatma sorunu ölçülmedi; cihaz uyarısı var", evidence: ["Oynatıcı çalışıyor; son ölçümde sorun eşiği aşılmadı."], warnings: ["Cihaz düşük bellek uyarısı veriyor (211 MB boş)."] } } });
  env.respond(async () => response({ device: silent, timeline: [], history: [], channels: [], tickets: [], incidents: [], interventions: [], serverTime: new Date().toISOString() }));
  await env.run('openHealthDevice("test-device")');
  for (const part of ["Güncel ölçüm yok", "· ŞU ANI GÖSTERMEZ", "Oynatma sorunu ölçülmedi; cihaz uyarısı var", "Cihaz düşük bellek uyarısı veriyor (211 MB boş)."]) assert.ok(text("health-assessment").includes(part), part);
  // Signing out leaves none of it on the screen.
  env.run("resetHealthExtensions()");
  for (const id of ["health-history", "health-facts", "health-reports", "health-past", "health-channels-summary"]) assert.equal(text(id), "");
});

test("a diagnostic report is read beside its device; other requests and empty logs show no reading", () => {
  const env = desk(); env.signIn(); const unsafe = '<script>alert(1)</script>';
  const reading = { lines: 4, firstAt: "2027-01-01 12:26:10", firstAtMs: 1798802770000, lastAt: "2027-01-01 12:28:30", lastAtMs: 1798802910000, totals: ["1 kez görüntü gelmedi"], decoders: ["Video çözücü: OMX.MTK.VIDEO.DECODER.AVC (donanım)"],
    episodes: [{ lastAt: "2027-01-01 12:27:20", lastAtMs: 1798802840000, text: "Panel no 1035 (TR: TRT COCUK HD): 1 kez görüntü gelmedi (1080 satır)." }], episodesTruncated: false,
    events: [{ at: "2027-01-01 12:28:30", atMs: 1798802910000, kind: "other", text: unsafe }, { at: null, kind: "trouble", text: "Görüntü 8 sn boyunca gelmedi (1080 satır); uygulama yayını yeniden açtı" }], eventsTruncated: true, unread: 0 };
  const facts = { note: "Bu cihazdaki uygulama sürümü yalnızca üretici, model, Android sürümü, bellek ve bağlantı türünü gönderiyor.", sections: [{ title: "Cihaz", rows: [{ label: "Üretici / model", value: "Amazon · AFTMA08C15" }] }], videoDecoders: null, audioDecoders: null, missing: ["Wi-Fi sinyali"] };
  env.run(`renderTicketGarage(${JSON.stringify({ type: "diagnostic", facts, factsSeenAt: new Date().toISOString(), reading })})`);
  const text = id => env.nodes.get(id).textContent;
  assert.equal(env.nodes.get("ticket-garage").hidden, false);
  for (const part of ["4 satır", "Kayıttaki sorun olayları (toplam)", "1 kez görüntü gelmedi", "Panel no 1035 (TR: TRT COCUK HD)", "Olay olay oku (2 satır, yeniden eskiye; daha eskisi ham kayıtta)", "Saat yok", "Bu kayıttan okunamayanlar", unsafe]) assert.ok(text("ticket-reading").includes(part), part);
  assert.ok(text("ticket-facts").includes("Amazon · AFTMA08C15"));
  assert.ok(text("ticket-facts").includes("rapor anına ait değildir"));
  env.run(`renderTicketGarage(${JSON.stringify({ type: "diagnostic", facts, factsSeenAt: null, reading: null })})`);
  assert.ok(text("ticket-reading").includes("Bu kayıtta okunacak uygulama kaydı yok"));
  assert.ok(text("ticket-facts").includes("Bu cihazın saklı oynatma ölçümü yok"));
  env.run(`renderTicketGarage(${JSON.stringify({ type: "complaint" })})`);
  assert.equal(env.nodes.get("ticket-garage").hidden, true);
  assert.deepEqual([text("ticket-reading"), text("ticket-facts")], ["", ""]);
});

test("models are listed with thin evidence marked and sorted last", async () => {
  const env = desk(); env.signIn(); env.run('healthMode="models"');
  env.respond(async () => response({ items: [
    { model: "MIBOX4", manufacturer: "Xiaomi", devices: 1, sessions: 2, durationMs: 40 * 3600000, rebuffers: 4000, problemSessions: 2, problemDevices: 1, decoderSessions: 0, soc: null, hardware: null },
    { model: "AFTSS", manufacturer: "Amazon", devices: 12, sessions: 90, durationMs: 200 * 3600000, rebuffers: 100, problemSessions: 1, problemDevices: 1, decoderSessions: 0, soc: null, hardware: "mt8695" },
    { model: "AFTMA08C15", manufacturer: "Amazon", devices: 9, sessions: 60, durationMs: 100 * 3600000, rebuffers: 9000, problemSessions: 31, problemDevices: 7, decoderSessions: 28, soc: "Mediatek MT8696", hardware: "mt8696" }], serverTime: new Date().toISOString() }));
  await env.run("refreshModels()");
  const rows = env.nodes.get("model-list").children.map(row => row.children.map(cell => cell.textContent));
  assert.deepEqual(rows.map(row => row[0]), ["Amazon AFTMA08C15", "Amazon AFTSS", "Xiaomi MIBOX4"]);
  assert.deepEqual(rows[0].slice(1), ["9", "60", "100 sa 0 dk", "90", "31 / 60", "7 / 9", "28", "Mediatek MT8696"]);
  assert.deepEqual([rows[1][4], rows[1][8], rows[2][4], rows[2][8]], ["0,5", "mt8695", "100 (az veri)", "Gönderilmedi"]);
  assert.equal(env.nodes.get("model-empty").hidden, true);
  // A failed refresh keeps the rows and says they are old.
  env.respond(async () => { throw new Error("offline"); }); await env.run("refreshModels()");
  assert.match(env.nodes.get("model-message").textContent, /Görünen sayılar önceki karşılaştırmaya aittir\.$/);
  assert.equal(env.nodes.get("model-list").children.length, 3);
});
