"use strict";
const { test } = require("node:test");
const assert = require("node:assert/strict");
const { signs, levelOf, sessionTitle, sessionReport, peerReading, incidentStory, deviceFacts, readLog, interventionReading } = require("./playback-report");

const session = (extra = {}) => ({ schema: 1, session_id: "s", content_kind: "LIVE_TV", content_label: "Kanal A", transport: "HLS", started_at_epoch_ms: 1790000000000, session_duration_ms: 600000, state: "PLAYING", final: false, frames_known: true, rendered_frames: 15000, dropped_frames: 0, frame_rate: 25, ...extra });
const level = extra => levelOf(signs(session(extra)));
const point = (offsetMs, fields = {}) => ({ offsetMs, state: "PLAYING", stateDurationMs: 1000, sessionDurationMs: 300000 + offsetMs, rebufferCount: 0, rebufferDurationMs: 0, framesKnown: true, lastFrameAgeMs: 20, ...fields });
const all = report => [...report.measured, ...report.meaning, ...report.comparison, ...report.needs].join("\n");

test("a session is graded from its own counters only", () => {
  assert.equal(level({}), "none");
  assert.equal(level({ rebuffer_count: 1, rebuffer_duration_ms: 1500 }), "minor");
  assert.equal(level({ failure_codes: "READ_TIMEOUT" }), "minor");
  // Three stops in a half-minute visit, or ten stops in an hour and a half, are noticed by the viewer.
  assert.equal(level({ session_duration_ms: 30000, rendered_frames: 700, rebuffer_count: 3, rebuffer_duration_ms: 4000 }), "problem");
  assert.equal(level({ session_duration_ms: 5400000, rendered_frames: 135000, rebuffer_count: 10, rebuffer_duration_ms: 20000 }), "problem");
  assert.equal(level({ failure_codes: "READ_TIMEOUT,CONNECTION_RESET" }), "problem");
  assert.equal(level({ time_to_first_frame_ms: 12000 }), "problem");
  // One stop a minute over a long session, a fatal end, or a picture far below the stream's own rate.
  assert.equal(level({ rebuffer_count: 12, rebuffer_duration_ms: 20000 }), "severe");
  assert.equal(level({ state: "FAILED", failure_codes: "HTTP_NOT_FOUND" }), "severe");
  assert.equal(level({ rendered_frames: 6000 }), "severe");
  assert.equal(level({ rendered_frames: 6000, frame_rate: undefined }), "severe");
  assert.equal(level({ rendered_frames: 12000, frame_rate: undefined }), "none");
  assert.equal(level({ rendered_frames: 9000, dropped_frames: 1500 }), "severe");
  // Radio has no picture, a cancelled request is no failure, and a short visit gives no frame rate.
  assert.equal(level({ content_kind: "RADIO", rendered_frames: 0 }), "none");
  assert.equal(level({ failure_codes: "CANCELLED" }), "none");
  assert.equal(level({ session_duration_ms: 20000, rendered_frames: 10 }), "none");
});

test("a session title names what was measured", () => {
  assert.equal(sessionTitle(session()), "Sorun ölçülmedi");
  assert.equal(sessionTitle(session({ rebuffer_count: 60, rebuffer_duration_ms: 90000 })), "60 kez durup yeniden yüklendi (ortalama 10 sn arayla)");
  assert.equal(sessionTitle(session({ state: "FAILED", failure_codes: "HTTP_NOT_FOUND" })), "Oynatma hata ile bitti: sunucu yayını bulamadı (404)");
  assert.equal(sessionTitle(session({ rebuffer_count: 1, rebuffer_duration_ms: 900 })), "Kısa aksama: 1 kez yeniden yükleme");
  assert.match(sessionTitle(session({ rendered_frames: 6600 })), /^Görüntü sık sık durdu \(ekrana ortalama 11 kare\/sn verildi\)$/);
});

test("a decoder problem is reported as measured symptoms, possible causes and what would confirm them", () => {
  const report = sessionReport(session({ session_duration_ms: 4907000, rebuffer_count: 594, rebuffer_duration_ms: 400000, rendered_frames: 50000, frame_rate: 50, failure_codes: "AUDIO_STALL,DECODER_RUNTIME_FAILED,AUDIO_STALL", discarded_failure_count: 464, audio_failure_sink_events: "CLOCK_STALL", audio_failure_codecs: "AAC", audio_failure_decoders: "SOFTWARE", audio_failure_output_modes: "PCM", video_codec: "H264", video_width: 1920, video_height: 1080, video_decoder: "HARDWARE" }),
    { device: { model: "AFTMA08C15", networkType: "WIFI", availableMemoryMb: 400 }, peers: { devices: 0 }, incidents: [{ story: { bufferAtTriggerMs: 12000, starved: false } }, { story: { bufferAtTriggerMs: 200, starved: true } }] });
  assert.equal(report.level, "severe");
  assert.equal(report.title, "594 kez durup yeniden yüklendi (ortalama 8,3 sn arayla)");
  assert.equal(report.ending, "son ölçümde sürüyordu; sonrası ölçülmedi");
  assert.match(report.measured[0], /^Yayın 594 kez durup yeniden yüklendi; yüklemede geçen toplam süre 6 dk 40 sn/);
  assert.match(report.measured[1], /^Oynatıcı 467 hata kaydetti: 2× görüntü dondu ve oynatma saati durdu \(ses çıkışı ilerlemedi\); 1× çözücü çalışırken hata verdi\. Uygulama yalnızca son 3 hatanın türünü gönderir; önceki 464 hatanın türü ölçülmedi\.$/);
  assert.ok(report.measured.some(line => line.includes("oynatma saati durdu")));
  assert.ok(report.measured.some(line => /yayının kendi hızı 50 kare\/sn: görüntü sürenin önemli bölümünde durdu/.test(line)));
  assert.ok(report.measured.includes("Video: H.264 · 1920×1080 · 50 kare/sn · donanım çözücü."));
  assert.ok(report.measured.includes("Oturumun son ölçümünde cihaz: ağ Wi-Fi, 400 MB boş bellek."));
  // The two buffer readings count different moments and never the same one twice.
  assert.ok(report.meaning.some(line => /2 sorun anının 1 tanesinde sorun, tamponda en az 3 sn veri varken oldu/.test(line)));
  assert.ok(report.meaning.some(line => /2 sorun anının 1 tanesinde sorun anında tampon boştu/.test(line)));
  assert.ok(report.meaning.some(line => line.startsWith("Olası neden 1:")));
  assert.equal(report.verdict, "unknown");
  assert.ok(report.needs.some(line => line.startsWith("Aynı içeriği aynı saatlerde izleyen en az iki başka cihazın ölçümü (şu an 0)")));
  // A cause is never stated as certain.
  assert.doesNotMatch(all(report), /kesin neden|nedeni şudur|kesinlikle/i);
});

test("what was not measured is said, never filled in", () => {
  const report = sessionReport({ schema: 1, session_id: "s", content_kind: "VOD_MOVIE", session_duration_ms: 90000, state: "PLAYING", final: true, end_reason: "USER_STOP" });
  assert.equal(report.label, "Film");
  assert.equal(report.level, "none");
  assert.equal(report.transport, "ölçülmedi");
  assert.equal(report.engine, "ölçülmedi");
  assert.equal(report.ending, "izleyici durdurdu");
  assert.deepEqual(report.measured, ["İlk görüntü zamanı ölçülmedi: bu oturumda görüntünün geldiği doğrulanamıyor.", "Video biçimi ve çözücü ölçülmedi."]);
  assert.deepEqual([report.meaning, report.comparison, report.needs], [[], [], []]);
  // A network error asks for the Wi-Fi signal and says that this app version does not send it.
  const network = sessionReport(session({ failure_codes: "READ_TIMEOUT,READ_TIMEOUT" }), { device: {} });
  assert.ok(network.needs.some(line => line.startsWith("Wi-Fi sinyal gücü: bu cihazdaki uygulama sürümü göndermiyor")));
  assert.ok(sessionReport(session({ failure_codes: "READ_TIMEOUT,READ_TIMEOUT" }), { device: { wifiSignalDbm: -71 } }).needs.some(line => line.startsWith("Wi-Fi sinyalinin sorun anındaki seyri")));
});

test("other devices on the same content decide between the stream and this device, and only with enough of them", () => {
  assert.equal(peerReading(null).verdict, null);
  assert.equal(peerReading({ devices: 0 }).verdict, "unknown");
  assert.equal(peerReading({ devices: 1, problemDevices: 0 }).verdict, "mixed");
  assert.equal(peerReading({ devices: 4, problemDevices: 0 }).verdict, "device_side");
  assert.equal(peerReading({ devices: 4, problemDevices: 1, sameModelDevices: 1, sameModelProblemDevices: 1 }, "AFTKM").verdict, "model_side");
  assert.equal(peerReading({ devices: 4, problemDevices: 3 }).verdict, "shared");
  assert.equal(peerReading({ devices: 5, problemDevices: 2 }).verdict, "mixed");
  // One of eight with trouble: the stream is not the common cause, and the line still ends without certainty.
  assert.equal(peerReading({ devices: 8, problemDevices: 1 }).verdict, "device_side");
  assert.match(peerReading({ devices: 8, problemDevices: 1 }).lines.at(-1), /^Yayın diğer cihazların çoğunda sorunsuz ölçüldü.*Kesin değildir\.$/);
  for (const peers of [{ devices: 4, problemDevices: 0 }, { devices: 4, problemDevices: 1, sameModelDevices: 1, sameModelProblemDevices: 1 }, { devices: 4, problemDevices: 3 }]) assert.match(peerReading(peers).lines.at(-1), /Kesin değildir\.$/);
});

test("a problem moment is told in order with the buffer reading that fits it", () => {
  // The owner's example: after the event the buffer was 0 s and the last frame 10.1 s old.
  const frozen = incidentStory({ trigger: "VIDEO_STALL", complete: true, points: [point(-4000, { currentBufferMs: 9000 }), point(0, { currentBufferMs: 0, lastFrameAgeMs: 10100 }), point(2000, { state: "BUFFERING", currentBufferMs: 0, lastFrameAgeMs: 12100, rebufferCount: 1, rebufferDurationMs: 2000 }), point(6000, { currentBufferMs: 8000, rebufferCount: 1, rebufferDurationMs: 4000 })] });
  assert.equal(frozen.title, "Görüntü dondu (oynatıcı oynatıyor görünürken yeni kare gelmedi)");
  assert.equal(frozen.lines[0], "Sorun anında oynatıcı durumu: oynatıyor; tampon 0 sn; son görüntü karesi 10,1 sn önce.");
  assert.equal(frozen.lines[1], "Öncesindeki 4 sn: tampon en az 0 sn, en çok 9 sn; yeniden yükleme 0 kez.");
  assert.ok(frozen.lines.includes("Sorundan 2 sn sonra oynatıcı yeniden yüklemeye geçti."));
  assert.ok(frozen.lines.includes("Pencere içinde en uzun 12,1 sn boyunca yeni görüntü karesi gelmedi."));
  assert.ok(frozen.lines.includes("Sorundan 6 sn sonra oynatma yeniden sürüyordu (tampon 8 sn)."));
  assert.ok(frozen.lines.includes("Sorundan sonra 1 kez yeniden yükleme, toplam 4 sn."));
  assert.match(frozen.lines.at(-1), /^Okuma: sorun anında tampon boştu; veri oynatma hızına yetişmedi\./);
  assert.deepEqual([frozen.starved, frozen.bufferAtTriggerMs, frozen.recoveredAfterMs], [true, 0, 6000]);
  // Data was waiting in the buffer: the network is not the suspect for that moment.
  const full = incidentStory({ trigger: "PLAYBACK_ERROR", complete: true, points: [point(-2000, { currentBufferMs: 14000 }), point(0, { currentBufferMs: 13000 }), point(3000, { state: "FAILED", currentBufferMs: 13000 })] });
  assert.match(full.lines.at(-1), /^Okuma: sorun, tamponda veri varken oldu\. Bu an için ağ ya da yayın kesintisi belirtisi yok/);
  assert.ok(full.lines.includes("Sorundan 3 sn sonra oynatma hata ile durdu."));
  assert.equal(full.starved, false);
  // Without a buffer measurement the story says it cannot tell; it never picks a side.
  const blind = incidentStory({ trigger: "BUFFERING", complete: false, points: [point(0, { state: "BUFFERING", framesKnown: false, lastFrameAgeMs: undefined })] });
  assert.equal(blind.lines[0], "Sorun anında oynatıcı durumu: yüklüyor; tampon ölçülmedi; son görüntü karesi ölçülmedi.");
  assert.ok(blind.lines.includes("Sorundan sonraki ölçümler henüz ulaşmadı."));
  assert.match(blind.lines.at(-1), /^Okuma: tampon ölçülmediği için/);
  assert.deepEqual(incidentStory({ trigger: "BUFFERING", points: [] }).lines, ["Bu sorun anının ölçüm noktaları ulaşmadı."]);
  // A slow start and a customer's own report get no buffer reading at all.
  assert.doesNotMatch(incidentStory({ trigger: "USER_REPORT", complete: true, points: [point(0, { currentBufferMs: 9000 })] }).lines.join("\n"), /Okuma:/);
});

test("device facts show what the device reported and list what it did not", () => {
  const old = deviceFacts({ manufacturer: "Amazon", model: "AFTSSS", androidVersion: "9", appVersion: "2.0.7", totalMemoryMb: 964, availableMemoryMb: 211, lowMemory: true, networkType: "WIFI", networkConnected: true });
  const value = (facts, label) => facts.sections.flatMap(section => section.rows).find(row => row.label === label).value;
  assert.equal(value(old, "Üretici / model"), "Amazon · AFTSSS");
  assert.equal(value(old, "RAM"), "964 MB toplam, son ölçümde 211 MB boş");
  assert.equal(value(old, "Bellek baskısı (son ölçüm)"), "Düşük bellek uyarısı var");
  assert.equal(value(old, "İşlemci (SoC)"), null);
  assert.equal(value(old, "Wi-Fi sinyali"), null);
  assert.deepEqual([old.videoDecoders, old.audioDecoders], [null, null]);
  for (const label of ["İşlemci (SoC)", "Geçerli ekran modu", "Wi-Fi sinyali", "Isınma", "Video çözücü listesi", "Ses çözücü listesi"]) assert.ok(old.missing.includes(label), label);
  assert.match(old.note, /Model adından tahmin yapılmaz\.$/);
  const current = deviceFacts({ manufacturer: "Amazon", model: "AFTMA08C15", androidVersion: "11", apiLevel: 30, appVersion: "2.0.8", versionCode: 208, totalMemoryMb: 1669, networkType: "WIFI", wifiSignalDbm: -78, wifiLinkMbps: 86, wifiFrequencyMhz: 2437, thermalStatus: 2, uptimeMinutes: 90 },
    { brand: "Amazon", hardware: "mt8696", cpuCores: 4, abis: "armeabi-v7a", display: "1920x1080@50", hdr: "NONE", audioPassthrough: "AC3,E_AC3", lowRamDevice: false, television: true,
      videoDecoders: [{ codec: "H264", name: "OMX.MTK.VIDEO.DECODER.AVC", hardware: true, maxWidth: 4096, maxHeight: 2176, maxFps1080: 60 }], audioDecoders: [{ codec: "E_AC3", name: "OMX.MTK.AUDIO.DECODER.DSPEAC3", hardware: true }] });
  assert.equal(value(current, "Wi-Fi sinyali"), "-78 dBm (zayıf)");
  assert.equal(value(current, "Wi-Fi bağlantı hızı / bant"), "86 Mbit/sn · 2,4 GHz");
  assert.equal(value(current, "Isınma"), "orta ısınma");
  assert.equal(value(deviceFacts({ thermalStatus: 0 }, {}), "Isınma"), "ısınma bildirilmedi (düzey 0: ısınma yok ya da cihaz ölçmüyor)");
  assert.equal(value(current, "HDR"), "Ekran HDR bildirmiyor");
  assert.equal(value(current, "Cihazın açık kalma süresi"), "1 sa 30 dk");
  // The device did not name its processor: the row stays empty with the reason beside it.
  const soc = current.sections[0].rows.find(row => row.label === "İşlemci (SoC)");
  assert.deepEqual([soc.value, soc.note], [null, "Android 12 öncesi cihazlar işlemci adını bildirmez."]);
  // The reason is given only where it is known: an Android 12 device that names no processor is not called old.
  const silent = deviceFacts({ apiLevel: 34 }, { cpuCores: 4 });
  const noted = label => silent.sections.flatMap(section => section.rows).find(row => row.label === label).note;
  assert.deepEqual([noted("İşlemci (SoC)"), noted("Isınma")], ["Cihaz işlemci adını bildirmedi.", "Cihaz ısınma düzeyini bildirmedi."]);
  assert.equal(current.sections.flatMap(section => section.rows).find(row => row.label === "Isınma").note, undefined);
  // A list the app left out is not measured; it is never shown as "the device has none".
  for (const label of ["Video çözücü listesi", "Ses çözücü listesi"]) assert.ok(silent.missing.includes(label), label);
  assert.ok(silent.sections.some(section => section.rows.some(row => row.label === "Depolama (uygulamanın bulunduğu veri bölümü)")));
  assert.deepEqual(current.videoDecoders, [{ codec: "H.264", name: "OMX.MTK.VIDEO.DECODER.AVC", kind: "donanım", limit: "4096×2176, 1080 satırda en çok 60 kare/sn" }]);
  assert.deepEqual(current.audioDecoders, [{ codec: "Dolby Digital Plus (E-AC-3)", name: "OMX.MTK.AUDIO.DECODER.DSPEAC3", kind: "donanım" }]);
  assert.ok(!current.missing.includes("Video çözücü listesi"));
});

test("the app log is read as events and as one line per content that had trouble", () => {
  const log = ["2027-01-01 12:26:10.100+0100 App: start 2.0.7 (207) on Amazon AFTMA08C15, Android 11",
    "2027-01-01 12:26:32.000+0100 Player: tune 1035", "2027-01-01 12:26:33.000+0100 Player: video decoder OMX.MTK.VIDEO.DECODER.AVC", "2027-01-01 12:26:33.100+0100 Player: audio decoder c2.android.aac.decoder",
    "2027-01-01 12:27:00.000+0100 Player: error ERROR_CODE_DECODING_FAILED java.lang.IllegalStateException",
    "2027-01-01 12:27:00.050+0100 Player: picture trouble: decoder error 4003 OMX.MTK.VIDEO.DECODER.AVC null IllegalStateException at 1080 lines -> SOFTWARE",
    "2027-01-01 12:27:20.000+0100 Player: picture trouble: no frame for 8 s at 1080 lines -> REOPEN",
    "2027-01-01 12:27:40.000+0100 Player: error ERROR_CODE_IO_BAD_HTTP_STATUS", "2027-01-01 12:28:00.000+0100 Player: tune 2008",
    "2027-01-01 12:28:30.000+0100 Player: software decoder too slow at 720 lines -> hardware", "something the reader does not know", ""].join("\n");
  const reading = readLog(log, { labelAt: ms => ms === Date.parse("2027-01-01T12:26:32+01:00") ? "TR: TRT COCUK HD" : null });
  assert.deepEqual([reading.lines, reading.unread, reading.firstAt, reading.lastAt], [11, 1, "2027-01-01 12:26:10", "2027-01-01 12:28:30"]);
  assert.equal(reading.firstAtMs, Date.parse("2027-01-01T11:26:10.100Z"));
  // One decoder failure is written as two lines by the app and is counted once.
  assert.deepEqual(reading.totals, ["1 kez video çözücü hata verdi", "1 kez görüntü gelmedi", "1 kez yazılım çözücü yetişemedi", "1 kez oynatıcı hatası (sunucu hata yanıtı verdi)"]);
  assert.deepEqual(reading.decoders, ["Video çözücü: OMX.MTK.VIDEO.DECODER.AVC (donanım)", "Ses çözücü: c2.android.aac.decoder (yazılım)"]);
  assert.equal(reading.episodes.length, 2);
  assert.equal(reading.episodes[0].text, "Panel no 2008: 1 kez yazılım çözücü yetişemedi (720 satır).");
  assert.equal(reading.episodes[1].text, "Panel no 1035 (TR: TRT COCUK HD): 1 kez video çözücü hata verdi, 1 kez görüntü gelmedi, 1 kez oynatıcı hatası (sunucu hata yanıtı verdi) (1080 satır); çözücü OMX.MTK.VIDEO.DECODER.AVC; 1 kez uygulama yazılım çözücüye geçti, 1 kez uygulama yayını yeniden açtı; 40 sn içinde, ortalama 20 sn arayla.");
  // Newest first; the channel is named only where a measured session matched, and unknown lines stay as written.
  assert.equal(reading.events[0].text, "something the reader does not know");
  assert.equal(reading.events.find(event => event.channel === "2008").text, "İçerik açıldı (panel no 2008)");
  assert.equal(reading.events.find(event => event.channel === "1035").text, "İçerik açıldı (panel no 1035) — ölçüm kaydına göre: TR: TRT COCUK HD");
  assert.equal(reading.events.at(-1).text, "Uygulama başladı: sürüm 2.0.7 (207), Amazon AFTMA08C15, Android 11");
  const short = readLog(log, { limit: 3 });
  assert.deepEqual([short.events.length, short.eventsTruncated], [3, true]);
  assert.deepEqual(readLog("").totals, []);
});

test("an intervention is read as what followed it, never as its proven effect", () => {
  const compared = interventionReading({ status: "comparable", before: { rebuffersPerMinute: 4, bufferingPercent: 12 }, after: { rebuffersPerMinute: .5, bufferingPercent: 1 } },
    { before: { sessions: 3, durationMs: 7200000, rebuffers: 240, problems: 2 }, after: { sessions: 2, durationMs: 5400000, rebuffers: 3, problems: 0 } });
  assert.equal(compared[0], "İlk iki dakika: yeniden yükleme dakikada 4 iken 0,5 oldu (azaldı); yüklemede geçen süre payı %12 iken %1 oldu.");
  assert.equal(compared[1], "Değişiklikten önceki 24 saatte bu içerikte 3 oturum, 2 sa 0 dk izleme, saatte 120 yeniden yükleme, 2 sorunlu oturum.");
  assert.equal(compared[2], "Değişiklikten sonraki 24 saatte bu içerikte 2 oturum, 1 sa 30 dk izleme, saatte 2 yeniden yükleme, 0 sorunlu oturum.");
  assert.match(compared.at(-1), /^Ölçülen fark, değişikliğin tek neden olduğunu kanıtlamaz/);
  const waiting = interventionReading({ status: "waiting" }, { before: { sessions: 1, durationMs: 600000, rebuffers: 9, problems: 1 }, after: { sessions: 0, durationMs: 0, rebuffers: 0, problems: 0 } });
  assert.equal(waiting[0], "İlk iki dakika: değişiklikten sonraki ölçümler bekleniyor.");
  assert.ok(waiting.includes("Sonuç henüz ölçülemiyor: değişiklikten sonra bu içerik bu cihazda izlenmedi."));
  assert.match(interventionReading({ status: "not_comparable" })[0], /^İlk iki dakika: karşılaştırma yapılamadı/);
});
