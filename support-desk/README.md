# Kululu Support Desk — self-hosted

Dedicated customer reports, requests and automatic playback health observations, independent of the old Replit telemetry receiver. The dashboard can correlate a support ticket with its installation's recent playback measurements. It does not control a device remotely.

## Deployment

- Public origin: **https://212.95.41.130:8443** (a valid IP SAN certificate, not a self-signed certificate).
- Service: `kululu-support`, loopback `127.0.0.1:5086`, source `/opt/kululu-support`.
- PostgreSQL database/role: `kululu_support`. Existing application databases are not used.
- Admin and DB configuration: `/etc/kululu-support/service.env` (root-only, not in Git).
- Separate randomly generated admin password: `/etc/kululu-support/admin-access.txt` (root-only).
- Existing `kstream-tv` / `kululu-play` services and hostname certificate files are preserved.

Copy only `support-desk`, `package.json` and `package-lock.json` into the isolated deployment directory. As root, run `bash support-desk/deploy/prepare-tls.sh`, then `bash support-desk/deploy/install.sh`. Check availability before opening the service externally. TLS setup installs an isolated Certbot 5.4 environment, not a replacement for the host's existing Certbot installation.

IP certificates are short-lived. `kululu-support-renew.timer` checks twice daily and reloads Nginx after a successful renewal. Port 80 must remain reachable for the HTTP-01 challenge; clients use HTTPS on 8443. Check timer failures and certificate expiry operationally. Do not disable TLS validation or substitute HTTP to work around renewal errors.

Useful checks:

```sh
systemctl status kululu-support kululu-support-renew.timer
journalctl -u kululu-support --since '1 hour ago'
curl --fail https://212.95.41.130:8443/healthz
node support-desk/deploy/verify-live.js
```

The last command runs PostgreSQL tests in randomly named test schemas and an HTTPS smoke test with synthetic records. It removes only the exact test installation and its records afterwards. Do not run against another database. The schema additions for playback are idempotent and run at service startup; take a database backup before deployment.

## Data and access

- Device identity is a random per-installation UUID plus 256-bit secret; only the secret hash is stored on the server. No API secret is shared across all APKs. Authorization checks apply to history and acknowledgement endpoints.
- Free-text requests and diagnostic log attachments are manual; logs require confirmation. Playback observations upload automatically while the app is in the foreground, through the separate bounded/cancellable HTTPS client. Redirects are disabled. The bundled public ISRG Root X1 supplements old system trust stores only for this client; hostname and chain verification stay enabled.
- Diagnostic uploads contain a bounded redacted log, device/Android/app versions and configured player settings. IPTV passwords and full stream URLs are not deliberately included. From the app version that carries the garage view (see below) a report and every playback sample name the signed-in line's **user name**, on the owner's request, so that a device can be found by customer; earlier app versions send no account name. Avoid entering personal or secret information into free-text requests; automated masking cannot recognize every possible secret format.
- Log attachments are scrubbed after 90 days, hourly. Request text, ticket codes and moderation history remain until operator deletion. Unused installations with no tickets or active playback records expire after 30 days.
- Capacity is bounded transactionally: 100,000 installations, 100,000 tickets, 10,000 retained log attachments at <=128 KiB each. Daily global quotas and per-IP/per-device limits supplement those caps. A full ticket store returns a 503 error, never a false success. Operators should export/archive old tickets before caps are reached. Playback history caps are rings that drop the oldest rows instead (see below); the only playback refusal is a new device beyond the 25,000-device cap.
- Rate-limit tables are bounded (10,000 keys, plus a separate 1,000-key table for operator sign-in). A full table evicts expired keys, then the earliest-expiring one, so a new device or a new operator address is never refused merely because the table is full; existing keys keep their counts.
- Admin: scrypt password hashes, expiring in-memory sessions, HttpOnly/Secure/SameSite cookies, Origin+CSRF checks for mutations, CSP, plain-text rendering of untrusted reports, and status-change audit rows. Service restarts invalidate admin sessions.
- Public registration is intentionally open to support customers; rate limits/caps are abuse controls, not proof that an uploader is an authenticated IPTV subscriber.

Back up this dedicated database regularly with `pg_dump` as an authorized administrator, encrypt backups and store them separately from this VPS. Backups need their own retention policy; log scrubbing does not erase historical backups. No off-host backup destination has been configured by this task.

## Playback health

The **Oynatma sağlığı** view lists devices by customer account (where the app sends it), random installation code, model, app/Android version and recent content label. Settings on the device displays the same support code and explains that technical playback measurements are sent. Ticket details link to the associated device.

- Measurements include startup/first-frame delay, buffering count and duration, observed playback state, known rendered/dropped frames, last frame age, available buffer, player/transport, classified failures/HTTP status, network type/connectivity, and available RAM. Safe video format and actual decoder type are included where the engine exposes them; a hardware preference is not reported as proof of hardware decoding.
- The client reuses existing playback measurements. Ordinary foreground reporting runs every 30 seconds while a session is active; an idle device refreshes its card at most every five minutes. Incidents can wake the uploader, with at most two attempts per 10 seconds; offline backoff still applies. A lightweight in-memory snapshot every two seconds builds incident windows without querying native players, running speed tests or adding background uploads.
- Offline storage is bounded to 32 envelopes / 256 KiB. Retries keep immutable sample IDs and use exponential backoff up to 15 minutes. Only a matching acknowledgement removes a successfully delivered sample. Unsuitable/expired samples cannot block the queue indefinitely.
- The authenticated ingestion endpoint is `POST /api/v1/playback` (32 KiB, 16 sessions, closed schema, per-installation and global limits). Administrative list/detail endpoints are `GET /api/admin/playback` and `GET /api/admin/playback/:installationId` under existing admin session authorization.
- A fresh report is at most two minutes old while the last snapshot carries an unfinished session, considering both source and receipt time; a snapshot with no unfinished session (idle Home screen or a delivered final boundary) stays fresh for six minutes, slightly above the idle refresh interval. The server sizes the window per device (`freshWindowMs`, also applied to the online/problem counts) and the dashboard follows it. Missing frame counters, paused/ended sessions, stale reports and clock skew never imply healthy video. Diagnoses describe measured evidence and suggested checks; they cannot establish that a panel or Wi-Fi caused a failure on their own.
- Timeline retention is **up to** seven days, 2,000 samples per device and 100,000 globally; capacity can shorten history. The device card itself and its per-session summaries stay for 30 days (see the garage view below). Detail shows the latest 100 entries and discloses limits. Retry receipts are rings too: 500 newest per device and 1,000,000 fleet-wide. A retry is acknowledged while either its receipt or its timeline row survives; an old replay that outlives both is stored as ordinary late history. Late replay cannot replace a newer current state or reopen a finalized session.
- Fleet-wide playback caps (devices, samples, receipts, incidents) are counted and pruned at most once a minute per process, outside the upload path; uploads take only a per-installation lock and bounded per-device index lookups, so ticket writes and other devices are never serialised behind them. A device clock ahead of the server is clamped to receipt time on ingest (the envelope keeps its own timestamp in the stored payload), so one skewed envelope cannot hide later measurements.
- No screen/audio capture, GPS, Wi-Fi network name (SSID/BSSID), Wi-Fi password, IP or MAC address, device serial number, raw media URL or IPTV password is sent; the validator refuses a sample that carries any key outside its closed list. Content labels and device strings are length-limited and scrubbed; measurement history is still customer activity metadata and must remain restricted to authorized support staff.

The dashboard refreshes every 30 seconds only while its authenticated health view is visible. This is periodic diagnostics, not a live screen feed. A power loss, crash or connection outage can prevent the final event arriving; absence of data remains unknown. Measurements cannot prove lip-sync, subjective picture quality or every sub-second freeze.

### Channel and incident investigation

- **Kanal karşılaştırması** groups fresh live/radio observations by a provider/content fingerprint that excludes account paths, passwords and query parameters. No title-only grouping is performed. `GET /api/admin/playback/channels` is admin-only and paginated.
- **Sorun anları** shows bounded windows (normally 20 seconds before and 10 seconds after) for slow startup, buffering, non-advancing video, playback error or an explicit report. The envelope may contain one incident with at most 31 points. Initial and completed windows share an incident ID; completed evidence cannot be rewound by an older packet. Incomplete/truncated windows are identified.
- **İçerik açılışının adımları** shows initial Media3 transfer opening, first bytes and first rendered frame when actually measured. Network/TLS/server waiting and buffer/demux/decode work are not mislabelled as pure panel or decoder time. Retries before first frame invalidate the split; unavailable VLC timings remain unknown.
- The player's MENU contains **Bu kanal takılıyor** (live) or **Oynatma sorunu bildir** (VOD). Selecting it sends a linked, redacted, no-log diagnostic ticket and displays its receipt or retry action. The session/content/incident identifiers lead from the ticket to the relevant device window.
- **Müdahale takibi** records an operator note and compares two-minute windows for the same installation/content. `POST /api/admin/playback/:installationId/interventions` requires admin authentication, Origin+CSRF and an idempotency UUID. It never sends a remote device command. Counter differences exclude pauses, counter resets, missing pause evidence, session transitions, delayed packets and large gaps; insufficient coverage remains unknown.
- Incidents have seven-day retention, intervention notes 30 days, both with ring caps: 50,000 incidents fleet-wide (pruned by the minute check) / 200 per device (pruned on upload); 10,000 interventions / 100 per device (checked transactionally when a marker is created). A comparison with no measurement in either window says so instead of reporting a content mismatch. Detail displays the latest 30 incidents and 10 interventions, with truncation disclosed. Before/after results retain bounded baseline evidence and freeze only after the measurement window closes.

### Garage view: customer, device facts, what happened, what was done

Everything on these screens is a stored measurement put into words by `playback-report.js`. A value the device did not send is shown as "Ölçülmedi" with the reason; nothing is derived from a model name. A cause is written as a possibility together with what would confirm it, never as a verdict.

- **Customer.** `device.account` (sample) and `metadata.account` (ticket) carry the line's user name, at most 64 characters. The app leaves it out when the user name equals the password. The installation remembers the last account it reported (`support_installations.account`); a ticket without an account is shown with that one and says so. The desk has no access to the panel: it shows the user name, not the person's name, and shows nothing for a device whose app version does not send it.
- **Device facts.** The optional `specs` object of a sample holds what the device reported about itself: brand/product/board/hardware, SoC (Android 12+), ABIs, cores, memory class, storage, current and supported display modes, HDR types, audio passthrough, and the video/audio decoder list with the decoders' own reported limits. It is stored once on the device card (`support_playback_devices.specs`), kept when a later sample omits it and never copied into the 30-second rows. `device` may also carry `wifiSignalDbm`, `wifiLinkMbps`, `wifiFrequencyMhz`, `thermalStatus` and `uptimeMinutes`. Thermal level 0 means "no heat reported": a device without a sensor answers the same.
- **Now and the past apart.** The current reading speaks only about the newest measurement; within a running session it uses what changed since the previous sample (two or more reloads or one player error in that interval is a problem now), and earlier trouble of the same session is told as history. Low memory, heat (level 3+) and a weak Wi-Fi signal (below -75 dBm) are device warnings beside the reading and never a playback problem by themselves.
- **Session history.** `support_playback_sessions` keeps one row per playback session with its last counters and a level (`none`, `minor`, `problem`, `severe`) for 30 days, at most 3,000 per device and 500,000 fleet-wide (oldest dropped first). A finished session is never reopened and an older measurement never replaces a newer one. The device page shows the latest 120 sessions, a per-content table and, for each problem session, what was measured, possible causes, the comparison with other devices that played the same content within 30 minutes of it (sessions of a minute or more), and what is still needed to confirm a cause. `GET /api/admin/playback?status=recent` lists devices with a problem session in the last 24 hours, playing now or not.
- **Problem moments.** Each incident is told in order (state, buffer and last frame at the trigger, before, after, recovery) with a reading of the buffer: data waiting in the buffer points away from the network for that moment, an empty buffer points to missing data, an unmeasured buffer says it cannot tell. An incident may carry the newest lines of the app's own log (`log`, at most 6,000 characters, account and addresses removed by the app and redacted again here).
- **Reports.** A diagnostic ticket shows the device facts and the app log read as events: totals, decoders opened, one line per content that had trouble, then the events newest first; the raw log stays below. A panel channel number in the log is named only when this device measured a session that started within three seconds of that line.
- **Models.** `GET /api/admin/playback/models` compares every device model over the last seven days (sessions of a minute or more): devices, watch time, reloads per hour, problem sessions, devices with a problem, sessions with decoder errors. Models with one device or under an hour of viewing are marked as thin evidence.
- **Interventions** name who recorded them and on which content, keep the two-minute comparison and add the same content on the same device in the 24 hours before and after the change. A measured difference is never called the effect of the change.
- **Upgrade.** `schema.sql` adds the columns and the table in place. At the first start the server rebuilds the session summaries once from the 30-second rows still kept (about a day of history at the fleet cap); a finished rebuild is marked on the table and never runs again, an interrupted one is completed at the next start. History before that cannot be recovered.
- **Limits.** Account, specs, Wi-Fi, heat and the incident log exist only for devices on an app version that sends them. The comparison with other devices needs other viewers of the same content in the same hours. The automatic samples carry the user name without an on-screen notice; only the report dialog says so.

## Android rollout boundary

Only an APK containing `PlaybackSupportReporter` sends automatic playback measurements. Existing APKs cannot supply this history retrospectively. Deploy the server/schema before distributing that APK. The same order holds for the garage view: an older desk refuses a sample that carries the new keys, and the app then sends the old format for the rest of that process (that one sample is lost). Manual support uploads from earlier `SupportClient` APKs remain compatible. A local preview build is not a production release and must not activate production rollout.

New request history reads this service. Legacy heartbeat notifications/acknowledgements remain attached to the old receiver so old numeric IDs cannot modify new support tickets. Old records are not silently migrated, and new support tickets do not trigger legacy heartbeat popups.

## Checks

```sh
npm ci --ignore-scripts
npm run test:server
```

By default PostgreSQL tests are skipped locally; set `SUPPORT_TEST_DATABASE_URL` to an isolated test database to include them. On the VPS the verification script supplies the dedicated database URL without printing credentials and tests only temporary schemas: it first proves the server honours the `search_path` connection option with a throwaway probe schema and refuses to run otherwise, and every database test asserts `current_schema()` is its own random schema and qualifies its bulk fixture mutations with that schema and its fixture installation ids. After Android unit tests, run `node scripts/verify_support_contract.js` from the repository root to validate real Kotlin-produced envelopes against the server. Real Android/Fire TV end-to-end and long-duration playback validation require actual devices; server and unit tests do not establish device playback stability.

Optional WebMCP tools mirror visible ticket opening and status changes. They are feature-detected; authentication and CSRF remain server-side. Browser QA of the playback view uses a local synthetic fixture and does not establish production data ingestion or device connectivity.
