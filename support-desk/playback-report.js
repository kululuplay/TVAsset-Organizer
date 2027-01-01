"use strict";
// Plain-language reading of what a device measured. Every sentence is built from a stored measurement;
// a value that was not measured is named as such and never filled in. Causes are offered as possibilities
// together with what would confirm them, never as a verdict.

const num = value => typeof value === "number" && Number.isFinite(value) && value >= 0;
const tr = (value, digits = 1) => value.toLocaleString("tr-TR", { maximumFractionDigits: digits });
const seconds = ms => `${tr(ms / 1000)} sn`;
function span(ms) {
  if (!num(ms)) return "ölçülmedi";
  if (ms < 60000) return seconds(ms);
  const minutes = Math.floor(ms / 60000);
  if (minutes < 60) return `${minutes} dk ${Math.round((ms % 60000) / 1000)} sn`;
  return `${Math.floor(minutes / 60)} sa ${minutes % 60} dk`;
}
const iso = ms => num(ms) && ms > 0 ? new Date(ms).toISOString() : null;

const failureNames = {
  NETWORK_UNAVAILABLE: "cihazda ağ bağlantısı yoktu", DNS_LOOKUP_FAILED: "sunucu adı çözülemedi (DNS)", CONNECTION_FAILED: "yayın sunucusuna bağlanılamadı",
  CONNECTION_RESET: "bağlantı koptu", READ_TIMEOUT: "veri zamanında gelmedi", END_OF_STREAM: "yayın beklenmedik şekilde bitti", TLS_FAILED: "güvenli bağlantı kurulamadı",
  HTTP_UNAUTHORIZED: "sunucu yetki vermedi (401)", HTTP_FORBIDDEN: "sunucu isteği reddetti (403)", HTTP_NOT_FOUND: "sunucu yayını bulamadı (404)",
  HTTP_REQUEST_TIMEOUT: "sunucu zaman aşımı bildirdi (408)", HTTP_RATE_LIMITED: "sunucu istek sınırını bildirdi (429)", HTTP_CLIENT_ERROR: "sunucu isteği kabul etmedi (4xx)",
  HTTP_SERVER_ERROR: "sunucu hata bildirdi (5xx)", SOURCE_MALFORMED: "yayının/dosyanın yapısı okunamadı", SOURCE_UNSUPPORTED: "yayın/dosya biçimi desteklenmiyor",
  CODEC_UNSUPPORTED: "cihazda bu biçimi çözecek çözücü yok", DECODER_INIT_FAILED: "çözücü başlatılamadı", DECODER_RUNTIME_FAILED: "çözücü çalışırken hata verdi",
  DECODER_RESOURCES_RECLAIMED: "sistem çözücüyü geri aldı", AUDIO_SINK_FAILED: "ses çıkışı hata verdi", AUDIO_STALL: "görüntü dondu ve oynatma saati durdu (ses çıkışı ilerlemedi)",
  VIDEO_OUTPUT_FAILED: "video çözücü kare vermedi (ses sürerken görüntü dondu)", DRM_PROVISIONING_FAILED: "DRM hazırlığı başarısız", DRM_LICENSE_FAILED: "DRM lisansı alınamadı",
  DRM_CONTENT_RESTRICTED: "DRM içeriği kısıtladı", STARTUP_TIMEOUT: "açılış zaman aşımına uğradı", PLAYBACK_STALL: "oynatma ilerlemedi", SEEK_TIMEOUT: "ileri/geri sarma zaman aşımına uğradı",
  OUT_OF_MEMORY: "bellek yetmedi", RESOURCE_EXHAUSTED: "cihaz kaynağı tükendi", CANCELLED: "işlem iptal edildi", UNKNOWN: "sınıflandırılamayan hata",
};
const groups = {
  decoder: /^(DECODER_INIT_FAILED|DECODER_RUNTIME_FAILED|CODEC_UNSUPPORTED|VIDEO_OUTPUT_FAILED)$/,
  audio: /^(AUDIO_STALL|AUDIO_SINK_FAILED)$/,
  network: /^(NETWORK_UNAVAILABLE|DNS_LOOKUP_FAILED|CONNECTION_FAILED|CONNECTION_RESET|READ_TIMEOUT|END_OF_STREAM|TLS_FAILED|STARTUP_TIMEOUT|PLAYBACK_STALL)$/,
  http: /^HTTP_/, source: /^SOURCE_/, memory: /^(OUT_OF_MEMORY|RESOURCE_EXHAUSTED|DECODER_RESOURCES_RECLAIMED)$/, drm: /^DRM_/,
};
const kindNames = { LIVE_TV: "Canlı TV", RADIO: "Radyo", VOD_MOVIE: "Film", VOD_EPISODE: "Dizi", CATCH_UP: "Tekrar izle" };
const transportNames = { HLS: "HLS", MPEG_TS: "MPEG-TS", DASH: "DASH", PROGRESSIVE: "doğrudan dosya" };
const endNames = { USER_STOP: "izleyici durdurdu", COMPLETED: "içerik bitti", REPLACED: "başka içeriğe geçildi", BACKGROUND: "uygulama arka plana alındı", FATAL_FAILURE: "hata ile bitti", APP_SHUTDOWN: "uygulama kapandı", ABANDONED: "oturum yarım kaldı" };
const codecNames = { H264: "H.264", H265: "H.265", MPEG2: "MPEG-2", MPEG4: "MPEG-4", VP8: "VP8", VP9: "VP9", AV1: "AV1", OTHER: "diğer biçim" };
const decoderNames = { HARDWARE: "donanım çözücü", SOFTWARE: "yazılım çözücü" };
const list = value => typeof value === "string" ? value.split(",").filter(Boolean) : [];
const counted = values => { const map = new Map(); for (const value of values) map.set(value, (map.get(value) || 0) + 1); return [...map].sort((a, b) => b[1] - a[1]); };

/** What one session's counters say, without any reading of them. */
function signs(session) {
  const duration = num(session.session_duration_ms) ? session.session_duration_ms : 0;
  const paused = num(session.paused_duration_ms) ? session.paused_duration_ms : 0;
  const rebuffers = num(session.rebuffer_count) ? session.rebuffer_count : 0;
  const rebufferMs = num(session.rebuffer_duration_ms) ? session.rebuffer_duration_ms : 0;
  const codes = list(session.failure_codes).filter(code => code !== "CANCELLED");
  const discarded = num(session.discarded_failure_count) ? session.discarded_failure_count : 0;
  const has = pattern => codes.some(code => pattern.test(code));
  const playedMs = Math.max(0, duration - paused - rebufferMs);
  const framesKnown = session.frames_known === true && num(session.rendered_frames) && session.content_kind !== "RADIO";
  const shown = framesKnown ? session.rendered_frames : null, dropped = framesKnown && num(session.dropped_frames) ? session.dropped_frames : null;
  return {
    duration, rebuffers, rebufferMs, codes, discarded, failures: codes.length + discarded,
    fatal: session.state === "FAILED" || session.end_reason === "FATAL_FAILURE",
    decoder: has(groups.decoder), audio: has(groups.audio), network: has(groups.network), http: has(groups.http), source: has(groups.source), memory: has(groups.memory), drm: has(groups.drm),
    // Three stops in a short visit, one a minute, 2 % of the time spent loading, or ten stops no more than ten minutes apart on average.
    stalls: (rebuffers >= 3 && (duration < 60000 || rebuffers * 60000 >= duration || rebufferMs * 50 >= duration)) || (rebuffers >= 10 && rebuffers * 600000 >= duration),
    heavyStalls: duration >= 120000 && (rebuffers * 60000 >= duration || rebufferMs * 20 >= duration),
    slowStart: num(session.time_to_first_frame_ms) && session.time_to_first_frame_ms >= 10000,
    droppedShare: shown !== null && dropped !== null && shown + dropped >= 100 ? dropped / (shown + dropped) : null,
    // A normal TV picture shows 25 or 50 frames a second; far fewer over a whole session means the picture stood still most of the time.
    framesPerSecond: shown !== null && playedMs >= 60000 ? shown / (playedMs / 1000) : null,
    streamRate: num(session.frame_rate) && session.frame_rate >= 1 ? session.frame_rate : null,
  };
}
// The picture stood still for much of the session: under 60 % of the stream's own rate, or under 15 frames a second when that rate was not measured.
const frozen = sign => sign.framesPerSecond !== null && (sign.streamRate ? sign.framesPerSecond < sign.streamRate * .6 : sign.framesPerSecond < 15);

/** none: nothing measured · minor: a blip · problem: the viewer noticed it · severe: barely watchable or did not play. */
function levelOf(sign) {
  if (sign.fatal || sign.heavyStalls || frozen(sign) || (sign.droppedShare !== null && sign.droppedShare >= .1)) return "severe";
  if (sign.stalls || sign.failures >= 2 || sign.slowStart) return "problem";
  if (sign.failures >= 1 || sign.rebuffers >= 1) return "minor";
  return "none";
}
const sessionProblem = session => ["problem", "severe"].includes(levelOf(signs(session)));

/** Other devices on the same content in the same hours: the only measurement here that separates "the stream" from "this device". */
function peerReading(peers, model) {
  if (!peers) return { lines: [], verdict: null };
  const lines = [], others = peers.devices || 0, bad = peers.problemDevices || 0;
  if (!others) return { lines: ["Aynı saatlerde bu içeriği izleyen başka cihazdan ölçüm yok: sorun yayında mı bu cihazda mı, bu kayıtla ayrılamaz."], verdict: "unknown" };
  lines.push(`Aynı saatlerde bu içeriği ${others} başka cihaz izledi: ${bad} cihazda sorun ölçüldü, ${others - bad} cihazda ölçülmedi.`);
  if (peers.sameModelDevices) lines.push(`Bunlardan ${peers.sameModelDevices} cihaz aynı model${model ? ` (${model})` : ""}: ${peers.sameModelProblemDevices || 0} cihazda sorun ölçüldü.`);
  const otherModels = others - (peers.sameModelDevices || 0), otherModelsBad = bad - (peers.sameModelProblemDevices || 0);
  let verdict = "mixed";
  if (others >= 2 && bad === 0) { verdict = "device_side"; lines.push("Yayın diğer cihazlarda sorunsuz ölçüldü. Neden büyük olasılıkla bu cihazın tarafında (cihaz, uygulama ya da ev ağı); yayın kaynağı bu ölçümle desteklenmiyor. Kesin değildir."); }
  else if (otherModels >= 2 && otherModelsBad === 0 && (peers.sameModelProblemDevices || 0) >= 1) { verdict = "model_side"; lines.push("Sorun yalnızca bu modelde ölçüldü, başka modellerde ölçülmedi. Bu, yayından çok cihaz modeline işaret eder. Kesin değildir."); }
  else if (others >= 4 && bad * 4 <= others) { verdict = "device_side"; lines.push("Yayın diğer cihazların çoğunda sorunsuz ölçüldü: ortak bir yayın arızası bu ölçümle desteklenmiyor. Neden büyük olasılıkla sorun ölçülen cihazların tarafında (cihaz, uygulama ya da ev ağı). Kesin değildir."); }
  else if (others >= 2 && bad * 2 >= others) { verdict = "shared"; lines.push("Sorun aynı saatlerde birden çok cihazda ölçüldü. Ortak yayın kaynağı ya da sunucu yolu olası; tek bir cihazın arızası olası değil. Kesin değildir."); }
  else lines.push("Karşılaştırma tek yöne işaret etmiyor: hem sorunlu hem sorunsuz cihaz var ya da cihaz sayısı az.");
  return { lines, verdict };
}

/** The one-line name of what a session's counters show. */
function sessionTitle(session, sign = signs(session)) {
  if (sign.fatal) return `Oynatma hata ile bitti${sign.codes.length ? `: ${failureNames[sign.codes.at(-1)] || sign.codes.at(-1)}` : ""}`;
  if (sign.stalls || sign.heavyStalls) return `${sign.rebuffers.toLocaleString("tr-TR")} kez durup yeniden yüklendi${sign.duration >= 60000 ? ` (ortalama ${span(sign.duration / sign.rebuffers)} arayla)` : ""}`;
  if (frozen(sign)) return `Görüntü sık sık durdu (ekrana ortalama ${tr(sign.framesPerSecond)} kare/sn verildi)`;
  if (sign.droppedShare !== null && sign.droppedShare >= .1) return `Kareler atlandı (%${tr(sign.droppedShare * 100)})`;
  if (sign.failures >= 2) return `${sign.failures.toLocaleString("tr-TR")} oynatıcı hatası`;
  if (sign.slowStart) return `Geç açıldı (ilk görüntü ${seconds(session.time_to_first_frame_ms)})`;
  if (sign.failures || sign.rebuffers) return `Kısa aksama: ${[sign.rebuffers ? `${sign.rebuffers} kez yeniden yükleme` : null, sign.failures ? `${sign.failures} oynatıcı hatası` : null].filter(Boolean).join(", ")}`;
  return "Sorun ölçülmedi";
}

/** One session in plain words: what was measured, what it can mean, what would settle it. */
function sessionReport(session, context = {}) {
  const sign = signs(session), level = levelOf(sign), device = context.device || {}, measuredLines = [], meaning = [], needs = [];
  const label = session.content_label || kindNames[session.content_kind] || "İçerik adı gönderilmedi";
  const need = text => { if (!needs.includes(text)) needs.push(text); };
  if (sign.rebuffers) measuredLines.push(`Yayın ${sign.rebuffers.toLocaleString("tr-TR")} kez durup yeniden yüklendi; yüklemede geçen toplam süre ${span(sign.rebufferMs)}${sign.duration ? ` (oturumun %${tr(sign.rebufferMs * 100 / sign.duration)} kadarı)` : ""}${sign.duration >= 60000 && sign.rebuffers >= 2 ? `; ortalama ${span(sign.duration / sign.rebuffers)} arayla` : ""}.`);
  if (sign.failures) {
    const named = counted(sign.codes).map(([code, count]) => `${count}× ${failureNames[code] || code}`);
    measuredLines.push(`Oynatıcı ${sign.failures.toLocaleString("tr-TR")} hata kaydetti${named.length ? `: ${named.join("; ")}` : ""}.${sign.discarded ? ` Uygulama yalnızca son ${sign.codes.length} hatanın türünü gönderir; önceki ${sign.discarded.toLocaleString("tr-TR")} hatanın türü ölçülmedi.` : ""}`);
    const http = [...new Set(list(session.failure_http_statuses))];
    if (http.length) measuredLines.push(`Sunucunun verdiği HTTP yanıtları: ${http.join(", ")}.`);
  }
  const events = [...new Set(list(session.audio_failure_sink_events))];
  if (events.length) measuredLines.push(`Ses tarafı kanıtı: ${[...new Set(list(session.audio_failure_codecs))].join("/") || "biçim ölçülmedi"}, ${[...new Set(list(session.audio_failure_decoders))].map(value => decoderNames[value] || "çözücü türü ölçülmedi").join("/") || "çözücü ölçülmedi"}, çıkış ${[...new Set(list(session.audio_failure_output_modes))].join("/") || "ölçülmedi"}; olay: ${events.map(value => ({ CLOCK_STALL: "oynatma saati durdu", UNDERRUN: "ses verisi yetişmedi", SINK_ERROR: "ses çıkışı art arda hata verdi", CODEC_ERROR: "ses çözücü hata verdi" })[value] || value).join(", ")}.`);
  if (sign.framesPerSecond !== null) measuredLines.push(`Oynatma süresinde ekrana ortalama ${tr(sign.framesPerSecond)} kare/sn verildi${sign.streamRate ? `; yayının kendi hızı ${tr(sign.streamRate, 2)} kare/sn` : "; yayının kendi kare hızı ölçülmedi (normal bir yayın 25 ya da 50 kare/sn'dir)"}${frozen(sign) ? ": görüntü sürenin önemli bölümünde durdu" : ""}.`);
  if (sign.droppedShare !== null && sign.droppedShare >= .02) measuredLines.push(`Karelerin %${tr(sign.droppedShare * 100)} kadarı atlandı (${session.dropped_frames.toLocaleString("tr-TR")} / ${(session.rendered_frames + session.dropped_frames).toLocaleString("tr-TR")}).`);
  if (num(session.time_to_first_frame_ms)) measuredLines.push(`İlk görüntü ${seconds(session.time_to_first_frame_ms)} içinde geldi${sign.slowStart ? " (geç açılış)" : ""}.`);
  else if (session.content_kind !== "RADIO" && sign.duration >= 15000) measuredLines.push("İlk görüntü zamanı ölçülmedi: bu oturumda görüntünün geldiği doğrulanamıyor.");
  const video = [codecNames[session.video_codec], num(session.video_width) && num(session.video_height) ? `${session.video_width}×${session.video_height}` : null, num(session.frame_rate) ? `${tr(session.frame_rate, 2)} kare/sn` : null, decoderNames[session.video_decoder]].filter(Boolean);
  measuredLines.push(video.length ? `Video: ${video.join(" · ")}.` : "Video biçimi ve çözücü ölçülmedi.");
  const state = [device.networkType ? `ağ ${device.networkType === "WIFI" ? "Wi-Fi" : device.networkType === "ETHERNET" ? "kablolu" : device.networkType}` : null,
    typeof device.wifiSignalDbm === "number" ? `Wi-Fi sinyali ${device.wifiSignalDbm} dBm` : null, num(device.availableMemoryMb) ? `${device.availableMemoryMb} MB boş bellek` : null,
    device.lowMemory === true ? "düşük bellek uyarısı var" : null, num(device.thermalStatus) && device.thermalStatus > 0 ? `ısınma düzeyi ${device.thermalStatus}/6` : null].filter(Boolean);
  if (state.length) measuredLines.push(`Oturumun son ölçümünde cihaz: ${state.join(", ")}.`);
  const title = sessionTitle(session, sign);

  if (sign.decoder || sign.audio) {
    meaning.push("Belirti cihazın görüntü/ses çözme tarafında ölçüldü: çözücü hata verdi ya da kare vermedi. Bu belirti yayın verisi cihaza ulaşırken de oluşur; tek başına ağ ya da yayın kesintisi anlamına gelmez.");
    meaning.push("Olası neden 1: bu cihaz modelinin çözücüsü bu yayının biçimini kararlı çözemiyor (cihaz/uygulama tarafı). Olası neden 2: yayının kendisi bozuk geliyor ve çözücüyü düşürüyor; o durumda aynı anda başka cihazlarda da görülür.");
    need("Aynı modeldeki diğer cihazların ölçümü (Modeller görünümü).");
    need("Sorun anındaki uygulama kaydı: bu cihazın otomatik raporu ya da müşterinin gönderdiği rapor (Gelen kutusu).");
  }
  if (sign.network) {
    meaning.push("Cihaz ile yayın sunucusu arasındaki bağlantıda hata ölçüldü. Olası nedenler: ev ağı/Wi-Fi, internet sağlayıcısı ya da yayın sunucusu; bu kayıt hangisi olduğunu göstermez.");
    need(typeof device.wifiSignalDbm === "number" ? "Wi-Fi sinyalinin sorun anındaki seyri (ölçüm zaman çizelgesi)." : "Wi-Fi sinyal gücü: bu cihazdaki uygulama sürümü göndermiyor; gönderen sürüme güncellenince ölçülür.");
    need("Sunucu tarafında aynı andaki bağlantı kaydı (panel).");
  }
  if (sign.http) { meaning.push("Yayın sunucusu hata yanıtı verdi. Olası nedenler: hattın yetkisi ya da süresi, eşzamanlı bağlantı sınırı, kanalın kaynağının o anda kapalı olması."); need("Panelde bu hattın durumu ve o andaki bağlantı kaydı."); need("Kanalın o andaki kaynak durumu (panel)."); }
  if (sign.source) { meaning.push("Yayının ya da dosyanın yapısı oynatıcı tarafından okunamadı. Olası nedenler: dosya/yayın bu oynatıcının okuyamadığı bir yapıda ya da veri bozuk geldi."); }
  if (sign.memory) { meaning.push("Cihaz kaynağı yetmedi (bellek ya da çözücü geri alındı). Olası neden: arka planda çalışan uygulamalar ya da cihazın sınırlı belleği."); need("Cihazın boş bellek seyri (ölçüm zaman çizelgesi)."); }
  if ((sign.stalls || sign.heavyStalls) && !sign.failures) {
    meaning.push("Yeniden yükleme ölçüldü ama oynatıcı hata kaydetmedi: veri oynatma hızına yetişmedi. Olası nedenler: ev ağı/Wi-Fi ya da yayın kaynağının yavaşlaması; bu kayıt hangisi olduğunu göstermez.");
    need("Sorun anındaki tampon seviyesi (Sorun anları bölümü).");
  }
  if (frozen(sign) && !sign.decoder && !sign.audio) { meaning.push("Görüntü uzun süre durdu ama çözücü hatası kaydedilmedi. Nedeni bu kayıtla belirlenemiyor."); need("Sorun anındaki tampon ve son kare ölçümleri (Sorun anları bölümü)."); }
  if (sign.droppedShare !== null && sign.droppedShare >= .1) { meaning.push("Cihaz kareleri zamanında gösteremedi. Olası neden: çözücü ya da cihaz gücü bu çözünürlük/kare hızına yetmiyor."); need("Aynı içeriğin daha düşük çözünürlüklü bir yayında aynı cihazdaki ölçümü."); }
  if (sign.slowStart && !sign.failures) { meaning.push("İçerik geç açıldı. Olası nedenler: kaynağın geç yanıt vermesi ya da yavaş bağlantı."); need("İçerik açılışının adımları (kaynağı açma, ilk veri, ilk görüntü süreleri)."); }
  const incidents = (context.incidents || []).map(value => value.story).filter(Boolean);
  const withData = incidents.filter(story => story.bufferAtTriggerMs >= 3000).length, starved = incidents.filter(story => story.starved).length;
  if (withData) meaning.push(`Bu oturumun kayıtlı ${incidents.length} sorun anının ${withData} tanesinde sorun, tamponda en az 3 sn veri varken oldu: o anlarda ağ ya da yayın kesintisi belirtisi yok.`);
  if (starved) meaning.push(`Bu oturumun kayıtlı ${incidents.length} sorun anının ${starved} tanesinde sorun anında tampon boştu (1 sn'den az): o anlarda veri oynatma hızına yetişmedi.`);
  const peers = level === "none" || level === "minor" ? { lines: [], verdict: null } : peerReading(context.peers, device.model);
  if ((level === "problem" || level === "severe") && (context.peers?.devices || 0) < 2) need(`Aynı içeriği aynı saatlerde izleyen en az iki başka cihazın ölçümü (şu an ${context.peers?.devices || 0}): sorunun yayında mı bu cihazda mı olduğunu bu ayırır.`);
  if (!measuredLines.length) measuredLines.push("Bu oturum için sayaç ölçümü yok.");
  const startedAt = iso(session.started_at_epoch_ms);
  return {
    sessionId: session.session_id, contentKey: session.content_key || null, label, kind: kindNames[session.content_kind] || "Bilinmiyor", startedAt,
    lastMeasuredAt: session.sampledAt || null, durationMs: sign.duration, ended: session.final === true,
    ending: session.final === true ? (endNames[session.end_reason] || "bitiş nedeni ölçülmedi") : "son ölçümde sürüyordu; sonrası ölçülmedi",
    transport: transportNames[session.transport] || "ölçülmedi", engine: session.final_engine === "EXO_PLAYER" ? "ExoPlayer" : session.final_engine === "VLC" ? "VLC" : "ölçülmedi",
    level, title, measured: measuredLines, meaning, comparison: peers.lines, verdict: peers.verdict, needs,
    rebuffers: sign.rebuffers, rebufferMs: sign.rebufferMs, failures: sign.failures,
  };
}

const triggerNames = { STARTUP_SLOW: "İçerik geç açıldı", BUFFERING: "Yayın durdu ve yükledi", VIDEO_STALL: "Görüntü dondu (oynatıcı oynatıyor görünürken yeni kare gelmedi)", PLAYBACK_ERROR: "Oynatıcı hata verdi", USER_REPORT: "Müşteri \"iyi oynamıyor\" bildirdi" };
const stateNames = { STARTING: "açılıyor", PLAYING: "oynatıyor", BUFFERING: "yüklüyor", PAUSED: "duraklatıldı", ENDED: "bitti", FAILED: "hata ile durdu" };

/** The minute around one problem, told in order. Offsets are relative to the moment the app raised it. */
function incidentStory(incident) {
  const points = [...(incident.points || [])].sort((a, b) => a.offsetMs - b.offsetMs), lines = [];
  if (!points.length) return { title: triggerNames[incident.trigger] || "Oynatma sorunu", lines: ["Bu sorun anının ölçüm noktaları ulaşmadı."], bufferAtTriggerMs: null, starved: false, recoveredAfterMs: null };
  const before = points.filter(point => point.offsetMs <= 0), after = points.filter(point => point.offsetMs > 0), at = before.at(-1) || points[0], first = points[0], last = points.at(-1);
  const buffers = before.map(point => point.currentBufferMs).filter(num);
  lines.push(`Sorun anında oynatıcı durumu: ${stateNames[at.state] || "ölçülmedi"}; tampon ${num(at.currentBufferMs) ? seconds(at.currentBufferMs) : "ölçülmedi"}; son görüntü karesi ${at.framesKnown === true && num(at.lastFrameAgeMs) ? `${seconds(at.lastFrameAgeMs)} önce` : "ölçülmedi"}.`);
  if (before.length > 1) lines.push(`Öncesindeki ${seconds(-first.offsetMs)}: tampon ${buffers.length ? `en az ${seconds(Math.min(...buffers))}, en çok ${seconds(Math.max(...buffers))}` : "ölçülmedi"}; yeniden yükleme ${at.rebufferCount - first.rebufferCount} kez.`);
  else lines.push("Sorundan önceki ölçüm noktası yok.");
  const frozen = points.filter(point => point.framesKnown === true && num(point.lastFrameAgeMs)).map(point => point.lastFrameAgeMs), emptied = after.find(point => num(point.currentBufferMs) && point.currentBufferMs < 500);
  let recoveredAfterMs = null;
  if (after.length) {
    const loading = at.state === "PLAYING" ? after.find(point => point.state === "BUFFERING" || point.state === "STARTING") : null, failed = after.find(point => point.state === "FAILED"), ended = after.find(point => point.state === "ENDED");
    const disturbed = loading || emptied || at.state !== "PLAYING" || (at.framesKnown === true && at.lastFrameAgeMs >= 2000);
    const playing = disturbed ? after.find(point => point.offsetMs >= (loading || emptied || at).offsetMs && point.state === "PLAYING" && (point.framesKnown !== true || !num(point.lastFrameAgeMs) || point.lastFrameAgeMs < 2000) && (!num(point.currentBufferMs) || point.currentBufferMs >= 500)) : null;
    if (loading) lines.push(`Sorundan ${seconds(loading.offsetMs)} sonra oynatıcı yeniden yüklemeye geçti.`);
    if (emptied) lines.push(`Sorundan ${seconds(emptied.offsetMs)} sonra tampon ${seconds(emptied.currentBufferMs)} düzeyine indi.`);
    if (frozen.length && Math.max(...frozen) >= 2000) lines.push(`Pencere içinde en uzun ${seconds(Math.max(...frozen))} boyunca yeni görüntü karesi gelmedi.`);
    if (failed) lines.push(`Sorundan ${seconds(failed.offsetMs)} sonra oynatma hata ile durdu.`);
    else if (playing) { recoveredAfterMs = playing.offsetMs; lines.push(`Sorundan ${seconds(playing.offsetMs)} sonra oynatma yeniden sürüyordu (tampon ${num(playing.currentBufferMs) ? seconds(playing.currentBufferMs) : "ölçülmedi"}).`); }
    else if (ended) lines.push(`Sorundan ${seconds(ended.offsetMs)} sonra oturum bitti (izleyici çıktı ya da başka içeriğe geçti); düzelip düzelmediği ölçülmedi.`);
    else if (disturbed) lines.push(`Pencerenin sonuna kadar (${seconds(last.offsetMs)}) oynatmanın düzeldiği ölçülmedi.`);
    else lines.push(`Sonraki ${seconds(last.offsetMs)} içinde oynatıcı durumu değişmedi.`);
    if (last.rebufferCount > at.rebufferCount) lines.push(`Sorundan sonra ${last.rebufferCount - at.rebufferCount} kez yeniden yükleme, toplam ${seconds(last.rebufferDurationMs - at.rebufferDurationMs)}.`);
  } else lines.push(incident.complete ? "Sorundan sonraki ölçüm noktası yok." : "Sorundan sonraki ölçümler henüz ulaşmadı.");
  const bufferAtTriggerMs = num(at.currentBufferMs) ? at.currentBufferMs : null, starved = bufferAtTriggerMs !== null && bufferAtTriggerMs < 1000;
  if (incident.trigger !== "USER_REPORT" && incident.trigger !== "STARTUP_SLOW") {
    if (bufferAtTriggerMs !== null && bufferAtTriggerMs >= 3000) lines.push("Okuma: sorun, tamponda veri varken oldu. Bu an için ağ ya da yayın kesintisi belirtisi yok; cihazdaki çözme/çıkış tarafı olası.");
    else if (starved) lines.push("Okuma: sorun anında tampon boştu; veri oynatma hızına yetişmedi. Ev ağı ya da yayın kaynağı olası; hangisi olduğu bu kayıtla ayrılamaz.");
    else if (bufferAtTriggerMs !== null) lines.push("Okuma: sorun anında tampon azdı (1–3 sn). Veri eksikliği de çözücü sorunu da olabilir; bu kayıt ayırmıyor.");
    else if (bufferAtTriggerMs === null) lines.push("Okuma: tampon ölçülmediği için bu an veri eksikliği mi çözücü sorunu mu, ayrılamıyor.");
  }
  if (incident.truncated) lines.push("Bu pencerenin bazı ölçüm noktaları eksik.");
  return { title: triggerNames[incident.trigger] || "Oynatma sorunu", lines, bufferAtTriggerMs, starved, recoveredAfterMs };
}

// Level 0 is what Android answers both for a cool device and for one that has no heat sensor to ask.
const thermalNames = ["ısınma bildirilmedi (düzey 0: ısınma yok ya da cihaz ölçmüyor)", "hafif ısınma", "orta ısınma", "ciddi ısınma", "kritik ısınma", "acil düzeyde ısınma", "kapanma düzeyinde ısınma"];
const wifiBand = mhz => mhz >= 5925 ? "6 GHz" : mhz >= 4900 ? "5 GHz" : mhz >= 2400 && mhz <= 2500 ? "2,4 GHz" : `${mhz} MHz`;
const wifiQuality = dbm => dbm >= -60 ? "güçlü" : dbm >= -70 ? "orta" : dbm >= -80 ? "zayıf" : "çok zayıf";

/**
 * The device as the app itself read it. A row whose value is null was not sent by this app version:
 * the screen says "ölçülmedi" and never substitutes a catalogue value for the model.
 */
function deviceFacts(info = {}, specs = null) {
  const text = value => typeof value === "string" && value.trim() ? value.trim() : null, join = (...values) => values.filter(Boolean).join(" · ") || null;
  const s = specs || {}, row = (label, value, note) => ({ label, value: value ?? null, ...(note ? { note } : {}) });
  const sections = [
    { title: "Cihaz", rows: [
      row("Üretici / model", join(text(info.manufacturer), text(info.model))), row("Marka / ürün kodu", join(text(s.brand), text(s.product), text(s.device))),
      row("İşlemci (SoC)", join(text(s.socManufacturer), text(s.socModel)), !specs || text(s.socModel) ? null : num(info.apiLevel) && info.apiLevel < 31 ? "Android 12 öncesi cihazlar işlemci adını bildirmez." : "Cihaz işlemci adını bildirmedi."),
      row("Donanım / kart", join(text(s.hardware), text(s.board))), row("İşlemci çekirdeği", num(s.cpuCores) ? `${s.cpuCores}` : null), row("İşlemci mimarisi", text(s.abis)),
      row("Android / API", join(text(info.androidVersion) ? `Android ${info.androidVersion}` : null, num(info.apiLevel) ? `API ${info.apiLevel}` : null)), row("Sistem yapısı", text(s.osBuild)),
      row("Uygulama", join(text(info.appVersion), num(info.versionCode) ? `(${info.versionCode})` : null)), row("TV cihazı", typeof s.television === "boolean" ? (s.television ? "Evet" : "Hayır") : null),
    ] },
    { title: "Bellek ve depolama", rows: [
      row("RAM", num(info.totalMemoryMb) ? `${info.totalMemoryMb.toLocaleString("tr-TR")} MB toplam${num(info.availableMemoryMb) ? `, son ölçümde ${info.availableMemoryMb.toLocaleString("tr-TR")} MB boş` : ""}` : null),
      row("Bellek baskısı (son ölçüm)", typeof info.lowMemory === "boolean" ? (info.lowMemory ? "Düşük bellek uyarısı var" : "Uyarı yok") : null),
      row("Düşük bellekli cihaz sınıfı", typeof s.lowRamDevice === "boolean" ? (s.lowRamDevice ? "Evet" : "Hayır") : null), row("Uygulama başına bellek sınırı", num(s.memoryClassMb) ? `${s.memoryClassMb} MB` : null),
      row("Depolama (uygulamanın bulunduğu veri bölümü)", num(s.storageTotalMb) ? `${s.storageTotalMb.toLocaleString("tr-TR")} MB toplam${num(s.storageFreeMb) ? `, ${s.storageFreeMb.toLocaleString("tr-TR")} MB boş` : ""}` : null),
    ] },
    { title: "Ekran ve ses çıkışı", rows: [
      row("Geçerli ekran modu", text(s.display)), row("Desteklenen ekran modları", text(s.displayModes)?.split(",").join(", ") || null),
      row("HDR", text(s.hdr) ? (s.hdr === "NONE" ? "Ekran HDR bildirmiyor" : s.hdr.split(",").join(", ")) : null),
      row("Ses geçişi (çözülmeden)", text(s.audioPassthrough) ? (s.audioPassthrough === "NONE" ? "Ses çıkışı sıkıştırılmış ses kabul etmiyor" : s.audioPassthrough.split(",").join(", ")) : null),
      row("En çok ses kanalı", num(s.audioMaxChannels) ? `${s.audioMaxChannels}` : null),
    ] },
    { title: "Ağ ve durum (son ölçüm)", rows: [
      row("Bağlantı", info.networkConnected === false ? "Bağlantı yok" : text(info.networkType) ? ({ WIFI: "Wi-Fi", ETHERNET: "Kablolu (Ethernet)", CELLULAR: "Mobil", NONE: "Bağlantı yok", OTHER: "Diğer", UNKNOWN: null })[info.networkType] ?? null : null),
      row("Wi-Fi sinyali", typeof info.wifiSignalDbm === "number" ? `${info.wifiSignalDbm} dBm (${wifiQuality(info.wifiSignalDbm)})` : null, info.networkType === "ETHERNET" ? "Kablolu bağlantıda Wi-Fi ölçümü olmaz." : null),
      row("Wi-Fi bağlantı hızı / bant", join(num(info.wifiLinkMbps) ? `${info.wifiLinkMbps} Mbit/sn` : null, num(info.wifiFrequencyMhz) && info.wifiFrequencyMhz ? wifiBand(info.wifiFrequencyMhz) : null)),
      row("Isınma", num(info.thermalStatus) ? thermalNames[info.thermalStatus] || `düzey ${info.thermalStatus}` : null, !specs || num(info.thermalStatus) ? null : num(info.apiLevel) && info.apiLevel < 29 ? "Android 10 öncesi cihazlar ısınma düzeyini bildirmez." : "Cihaz ısınma düzeyini bildirmedi."),
      row("Cihazın açık kalma süresi", num(info.uptimeMinutes) ? span(info.uptimeMinutes * 60000) : null), row("Güç tasarrufu", typeof info.powerSave === "boolean" ? (info.powerSave ? "Açık" : "Kapalı") : null),
    ] },
  ];
  const decoders = kind => (Array.isArray(s[kind]) ? s[kind] : []);
  const video = decoders("videoDecoders").map(value => ({ codec: codecNames[value.codec] || value.codec, name: value.name, kind: value.hardware ? "donanım" : "yazılım", limit: `${value.maxWidth}×${value.maxHeight}${num(value.maxFps1080) ? `, 1080 satırda en çok ${value.maxFps1080} kare/sn` : ""}` }));
  const audio = decoders("audioDecoders").map(value => ({ codec: ({ AC3: "Dolby Digital (AC-3)", E_AC3: "Dolby Digital Plus (E-AC-3)", AAC: "AAC", MPEG_AUDIO: "MPEG ses", DTS: "DTS", OTHER: "diğer" })[value.codec] || value.codec, name: value.name, kind: value.hardware ? "donanım" : "yazılım" }));
  const missing = sections.flatMap(section => section.rows.filter(item => item.value === null).map(item => item.label));
  // The app leaves a list out when it could not read it or found nothing it knows: both are "not measured", not "none".
  if (!video.length) missing.push("Video çözücü listesi");
  if (!audio.length) missing.push("Ses çözücü listesi");
  return { sections, videoDecoders: specs ? video : null, audioDecoders: specs ? audio : null, missing,
    note: specs ? "Bu değerleri uygulama cihazın kendisinden okudu." : "Bu cihazdaki uygulama sürümü yalnızca üretici, model, Android sürümü, bellek ve bağlantı türünü gönderiyor. İşlemci, ekran, çözücü ve Wi-Fi ölçümleri, bunları gönderen uygulama sürümüne güncellenince görünür. Model adından tahmin yapılmaz." };
}

const stepNames = { REOPEN: "uygulama yayını yeniden açtı", SOFTWARE: "uygulama yazılım çözücüye geçti", GIVE_UP: "uygulama denemeyi bıraktı ve hata metni gösterdi" };
const decoderKind = name => /^(c2\.android\.|OMX\.google\.)/i.test(name) || /ffmpeg|\.sw$/i.test(name) ? "yazılım" : "donanım";
const LOG_LINE = /^(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2})(\.\d+)?([+-]\d{4})? ([A-Za-z]+): (.*)$/;
const playerErrors = {
  ERROR_CODE_DECODING_FAILED: "görüntü/ses çözülürken hata", ERROR_CODE_DECODER_INIT_FAILED: "çözücü başlatılamadı", ERROR_CODE_DECODER_QUERY_FAILED: "çözücü sorgulanamadı",
  ERROR_CODE_DECODING_FORMAT_UNSUPPORTED: "cihaz bu biçimi çözemiyor", ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES: "biçim cihazın çözücü sınırını aşıyor",
  ERROR_CODE_IO_BAD_HTTP_STATUS: "sunucu hata yanıtı verdi", ERROR_CODE_IO_NETWORK_CONNECTION_FAILED: "sunucuya bağlanılamadı", ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT: "bağlantı zaman aşımına uğradı",
  ERROR_CODE_IO_UNSPECIFIED: "veri okuma hatası", ERROR_CODE_IO_FILE_NOT_FOUND: "kaynak bulunamadı", ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE: "sunucu beklenmeyen içerik türü verdi",
  ERROR_CODE_BEHIND_LIVE_WINDOW: "oynatma canlı yayının gerisinde kaldı", ERROR_CODE_TIMEOUT: "oynatıcı zaman aşımına uğradı",
  ERROR_CODE_PARSING_CONTAINER_MALFORMED: "yayının/dosyanın yapısı okunamadı", ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED: "yayın/dosya biçimi desteklenmiyor",
  ERROR_CODE_PARSING_MANIFEST_MALFORMED: "yayın listesi okunamadı", ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED: "yayın listesi desteklenmiyor",
  ERROR_CODE_AUDIO_TRACK_INIT_FAILED: "ses çıkışı başlatılamadı", ERROR_CODE_AUDIO_TRACK_WRITE_FAILED: "ses çıkışına yazılamadı",
};

/** One line of the app's log in plain Turkish. Unknown lines are returned as they were written. */
function readLogLine(tag, message) {
  let match;
  if (tag === "Player") {
    if ((match = /^tune (\S+)$/.exec(message))) return { kind: "tune", channel: match[1], text: `İçerik açıldı (panel no ${match[1]})` };
    if ((match = /^video decoder (\S+)$/.exec(message))) return { kind: "decoder", text: `Video çözücü açıldı: ${match[1]} (${decoderKind(match[1])})`, decoder: match[1] };
    if ((match = /^audio decoder (\S+)$/.exec(message))) return { kind: "decoder", text: `Ses çözücü açıldı: ${match[1]} (${decoderKind(match[1])})` };
    if ((match = /^picture trouble: no frame for (\d+) s at (\d+) lines -> (\w+)$/.exec(message))) return { kind: "trouble", what: "no_frame", lines: Number(match[2]), step: match[3], text: `Görüntü ${match[1]} sn boyunca gelmedi (${match[2] === "0" ? "çözünürlük ölçülmedi" : `${match[2]} satır`}); ${stepNames[match[3]] || match[3]}` };
    if ((match = /^picture trouble: decoder error (\d+) (\S+) (\S+) (\S+) at (\d+) lines -> (\w+)$/.exec(message))) return { kind: "trouble", what: "decoder_error", lines: Number(match[5]), step: match[6], decoder: match[2], text: `Video çözücü hata verdi (kod ${match[1]}, ${match[2]}, ${match[4]}; ${match[5] === "0" ? "çözünürlük ölçülmedi" : `${match[5]} satır`}); ${stepNames[match[6]] || match[6]}` };
    if ((match = /^picture trouble: player thread hung at (.*)$/.exec(message))) return { kind: "trouble", what: "hung", text: `Oynatıcı yanıt vermedi (takıldığı yer: ${match[1]})` };
    if ((match = /^picture trouble: (.*) at (\d+) lines -> (\w+)$/.exec(message))) return { kind: "trouble", what: "other", lines: Number(match[2]), step: match[3], text: `Görüntü sorunu: ${match[1]} (${match[2]} satır); ${stepNames[match[3]] || match[3]}` };
    if (/^player thread answers again$/.test(message)) return { kind: "note", text: "Oynatıcı yeniden yanıt veriyor" };
    if ((match = /^software decoder too slow at (\d+) lines -> hardware$/.exec(message))) return { kind: "trouble", what: "software_slow", lines: Number(match[1]), text: `Yazılım çözücü ${match[1]} satırda yetişemedi; uygulama donanım çözücüye döndü` };
    if ((match = /^live format -> HLS for good: (.*)$/.exec(message))) return { kind: "note", text: `Uygulama canlı yayın biçimini kalıcı olarak HLS yaptı (neden: ${match[1]})` };
    if ((match = /^film: no frame for (\d+) s, clock (.*)$/.exec(message))) return { kind: "trouble", what: "film_no_frame", text: `Filmde görüntü ${match[1]} sn boyunca gelmedi (oynatma saati: ${match[2]})` };
    if ((match = /^film: player thread hung at (.*)$/.exec(message))) return { kind: "trouble", what: "hung", text: `Filmde oynatıcı yanıt vermedi (takıldığı yer: ${match[1]})` };
    if ((match = /^error (ERROR_CODE_\w+)\s*(.*)$/.exec(message))) return { kind: "error", code: match[1], text: `Oynatıcı hatası: ${playerErrors[match[1]] ? `${playerErrors[match[1]]} · ` : ""}${match[1]}${match[2] ? ` (${match[2]})` : ""}` };
  }
  if (tag === "App" && (match = /^start (\S+) \((\d+)\) on (.*), Android (\S+)$/.exec(message))) return { kind: "start", text: `Uygulama başladı: sürüm ${match[1]} (${match[2]}), ${match[3]}, Android ${match[4]}` };
  if (tag === "Support") return { kind: "note", text: `Destek gönderimi: ${message}` };
  return { kind: "other", text: `${tag}: ${message}` };
}

/**
 * The app's log as a list of what happened, and as one line per content visit that had trouble.
 * Times are the device's own clock, as written in the log. [labelAt] may name the content opened at a moment
 * (from this device's own measured sessions); without a match the panel number alone is shown.
 */
function readLog(log, { limit = 300, labelAt = null } = {}) {
  const events = [], episodes = [];
  let episode = null, tuned = null, lines = 0, unread = 0;
  for (const raw of String(log || "").split(/\r?\n/)) {
    if (!raw.trim()) continue;
    lines++;
    const match = LOG_LINE.exec(raw);
    if (!match) { unread++; events.push({ at: null, kind: "other", text: raw.slice(0, 400) }); continue; }
    const at = `${match[1]} ${match[2]}`, atMs = match[4] ? Date.parse(`${match[1]}T${match[2]}${match[3] || ""}${match[4].slice(0, 3)}:${match[4].slice(3)}`) : null;
    const event = { at, ...(Number.isFinite(atMs) ? { atMs } : {}), ...readLogLine(match[5], match[6].slice(0, 600)) };
    if (event.kind === "tune") {
      const label = labelAt && Number.isFinite(atMs) ? labelAt(atMs) : null;
      if (label) event.text += ` — ölçüm kaydına göre: ${label}`;
      tuned = { channel: event.channel, label }; episode = null;
    }
    if (event.kind === "start") { tuned = null; episode = null; }
    events.push(event);
    if (event.kind === "trouble" || event.kind === "error") {
      if (!episode) { episode = { channel: tuned?.channel || null, label: tuned?.label || null, firstAt: at, lastAt: at, lastAtMs: event.atMs ?? null, troubles: 0, errors: {}, what: {}, steps: {}, decoders: new Set(), lines: new Set() }; episodes.push(episode); }
      episode.lastAt = at; episode.lastAtMs = event.atMs ?? null;
      if (event.kind === "error") episode.errors[event.code] = (episode.errors[event.code] || 0) + 1;
      else { episode.troubles++; episode.what[event.what] = (episode.what[event.what] || 0) + 1; if (event.step) episode.steps[event.step] = (episode.steps[event.step] || 0) + 1; if (event.decoder) episode.decoders.add(event.decoder); if (event.lines) episode.lines.add(event.lines); }
    }
  }
  const whatNames = { no_frame: "görüntü gelmedi", decoder_error: "video çözücü hata verdi", hung: "oynatıcı yanıt vermedi", software_slow: "yazılım çözücü yetişemedi", film_no_frame: "filmde görüntü gelmedi", other: "görüntü sorunu" };
  const stamp = value => Date.parse(value.replace(" ", "T") + "Z");
  // The app writes one decoder failure as two lines (the player's error and its own "picture trouble"): count it once.
  for (const item of episodes) { const left = (item.errors.ERROR_CODE_DECODING_FAILED || 0) - (item.what.decoder_error || 0); if (left > 0) item.errors.ERROR_CODE_DECODING_FAILED = left; else delete item.errors.ERROR_CODE_DECODING_FAILED; }
  const summary = episodes.map(item => {
    const parts = [...Object.entries(item.what).map(([what, count]) => `${count} kez ${whatNames[what] || what}`), ...Object.entries(item.errors).map(([code, count]) => `${count} kez oynatıcı hatası (${playerErrors[code] || code})`)];
    const steps = Object.entries(item.steps).map(([step, count]) => `${count} kez ${stepNames[step] || step}`), elapsed = stamp(item.lastAt) - stamp(item.firstAt);
    const happened = item.troubles + Object.values(item.errors).reduce((sum, count) => sum + count, 0);
    return { channel: item.channel, label: item.label, firstAt: item.firstAt, lastAt: item.lastAt, lastAtMs: item.lastAtMs, troubles: item.troubles,
      text: `${item.channel ? `Panel no ${item.channel}${item.label ? ` (${item.label})` : ""}` : "İçerik bilinmiyor (kayıt, içerik açılışından sonra başlıyor)"}: ${parts.join(", ")}${item.lines.size ? ` (${[...item.lines].join("/")} satır)` : ""}${item.decoders.size ? `; çözücü ${[...item.decoders].join(", ")}` : ""}${steps.length ? `; ${steps.join(", ")}` : ""}${happened > 1 && elapsed > 0 ? `; ${span(elapsed)} içinde, ortalama ${span(elapsed / (happened - 1))} arayla` : ""}.` };
  }).reverse();
  const errorTotals = new Map(); for (const item of episodes) for (const [code, count] of Object.entries(item.errors)) errorTotals.set(code, (errorTotals.get(code) || 0) + count);
  const totals = [...counted(events.filter(event => event.kind === "trouble").map(event => whatNames[event.what] || event.what)), ...[...errorTotals].map(([code, count]) => [`oynatıcı hatası (${playerErrors[code] || code})`, count])].map(([what, count]) => `${count} kez ${what}`);
  const decoders = [...new Set(events.filter(event => event.kind === "decoder").map(event => event.text.replace(" açıldı", "")))];
  const first = events.find(event => event.at), last = [...events].reverse().find(event => event.at);
  return { lines, firstAt: first?.at || null, firstAtMs: first?.atMs ?? null, lastAt: last?.at || null, lastAtMs: last?.atMs ?? null, totals, decoders, episodes: summary.slice(0, 60), episodesTruncated: summary.length > 60,
    events: events.slice(-limit).reverse(), eventsTruncated: events.length > limit, unread };
}

const perHour = (count, ms) => ms >= 60000 ? count * 3600000 / ms : null;
/** What a recorded change was followed by, in plain words. A measured difference is never called the effect of the change. */
function interventionReading(comparison = {}, day = null) {
  const lines = [];
  if (comparison.status === "comparable") {
    const before = comparison.before.rebuffersPerMinute, after = comparison.after.rebuffersPerMinute;
    lines.push(`İlk iki dakika: yeniden yükleme dakikada ${tr(before, 2)} iken ${tr(after, 2)} oldu (${after < before ? "azaldı" : after > before ? "arttı" : "değişmedi"}); yüklemede geçen süre payı %${tr(comparison.before.bufferingPercent)} iken %${tr(comparison.after.bufferingPercent)} oldu.`);
  } else if (comparison.status === "waiting") lines.push("İlk iki dakika: değişiklikten sonraki ölçümler bekleniyor.");
  else lines.push("İlk iki dakika: karşılaştırma yapılamadı. Değişiklik anında bu içerik oynatılmıyordu ya da iki tarafta yeterli ölçüm yok.");
  if (day) {
    const side = (name, data) => data.sessions ? `${name} 24 saatte bu içerikte ${data.sessions} oturum, ${span(data.durationMs)} izleme, ${perHour(data.rebuffers, data.durationMs) === null ? `${data.rebuffers} yeniden yükleme` : `saatte ${tr(perHour(data.rebuffers, data.durationMs))} yeniden yükleme`}, ${data.problems} sorunlu oturum.` : `${name} 24 saatte bu içerik bu cihazda izlenmedi.`;
    lines.push(side("Değişiklikten önceki", day.before), side("Değişiklikten sonraki", day.after));
    if (!day.after.sessions) lines.push("Sonuç henüz ölçülemiyor: değişiklikten sonra bu içerik bu cihazda izlenmedi.");
    else if (!day.before.sessions) lines.push("Öncesi ölçülmediği için bir fark söylenemez.");
    else if (day.after.durationMs < 600000) lines.push("Sonrası için izleme süresi 10 dakikadan az: sonuç için daha uzun izleme gerekir.");
    lines.push("Değişiklik anında süren oturum \"önceki\" tarafta sayılır.");
  }
  lines.push("Ölçülen fark, değişikliğin tek neden olduğunu kanıtlamaz: aynı saatlerde yayın ya da ağ da değişmiş olabilir.");
  return lines;
}

module.exports = { interventionReading, sessionTitle, signs, levelOf, sessionProblem, sessionReport, peerReading, incidentStory, deviceFacts, readLog, readLogLine, failureNames, span };
