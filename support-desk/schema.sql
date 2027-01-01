-- A dedicated database/role is used; no existing IPTV tables are touched.
CREATE TABLE IF NOT EXISTS support_installations (
  id UUID PRIMARY KEY,
  secret_hash TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS support_tickets (
  id BIGSERIAL PRIMARY KEY,
  code TEXT NOT NULL UNIQUE,
  installation_id UUID NOT NULL REFERENCES support_installations(id),
  request_id UUID NOT NULL,
  type TEXT NOT NULL CHECK (type IN ('diagnostic','channel','movie','series','complaint')),
  message TEXT NOT NULL,
  log TEXT NOT NULL DEFAULT '',
  metadata JSONB NOT NULL DEFAULT '{}',
  status TEXT NOT NULL DEFAULT 'new' CHECK (status IN ('new','reviewing','done')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  notified BOOLEAN NOT NULL DEFAULT false,
  UNIQUE (installation_id, request_id)
);
CREATE INDEX IF NOT EXISTS support_tickets_inbox ON support_tickets(status, id DESC);
CREATE INDEX IF NOT EXISTS support_tickets_device ON support_tickets(installation_id, id DESC);
CREATE INDEX IF NOT EXISTS support_tickets_retention ON support_tickets(created_at) WHERE log<>'';
CREATE TABLE IF NOT EXISTS support_audit (
  id BIGSERIAL PRIMARY KEY,
  ticket_id BIGINT NOT NULL REFERENCES support_tickets(id),
  actor TEXT NOT NULL,
  status TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Structured, credential-free measurements; independent from user-authored tickets.
CREATE TABLE IF NOT EXISTS support_playback_devices (
  id BIGSERIAL PRIMARY KEY,
  installation_id UUID NOT NULL UNIQUE REFERENCES support_installations(id),
  sampled_at_ms BIGINT NOT NULL,
  status_sampled_at_ms BIGINT NOT NULL DEFAULT 0,
  last_seen_at TIMESTAMPTZ NOT NULL,
  device JSONB NOT NULL,
  sessions JSONB NOT NULL,
  status TEXT NOT NULL CHECK (status IN ('problem','healthy','unknown')),
  history_limited BOOLEAN NOT NULL DEFAULT false
);
ALTER TABLE support_playback_devices ADD COLUMN IF NOT EXISTS history_limited BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE support_playback_devices ADD COLUMN IF NOT EXISTS status_sampled_at_ms BIGINT NOT NULL DEFAULT 0;
-- Ingest clamps a device clock ahead of the server to receipt time (store.js playback()). Rows stored before that
-- clamp may still carry a future stamp that no later, clamped sample could outrank; align them once with their receipt time.
UPDATE support_playback_devices SET sampled_at_ms = LEAST(sampled_at_ms, (extract(epoch FROM last_seen_at) * 1000)::bigint),
  status_sampled_at_ms = LEAST(status_sampled_at_ms, (extract(epoch FROM last_seen_at) * 1000)::bigint)
  WHERE sampled_at_ms > (extract(epoch FROM last_seen_at) * 1000)::bigint OR status_sampled_at_ms > (extract(epoch FROM last_seen_at) * 1000)::bigint;
-- Small receipts preserve retry idempotency even after bounded history is pruned.
CREATE TABLE IF NOT EXISTS support_playback_receipts (
  installation_id UUID NOT NULL REFERENCES support_installations(id),
  sample_id UUID NOT NULL,
  received_at TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (installation_id, sample_id)
);
CREATE INDEX IF NOT EXISTS support_playback_receipts_retention ON support_playback_receipts(received_at);
CREATE TABLE IF NOT EXISTS support_playback_samples (
  id BIGSERIAL PRIMARY KEY,
  installation_id UUID NOT NULL REFERENCES support_installations(id),
  sample_id UUID NOT NULL,
  sampled_at_ms BIGINT NOT NULL,
  received_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  payload JSONB NOT NULL,
  UNIQUE (installation_id, sample_id)
);
CREATE INDEX IF NOT EXISTS support_playback_samples_device ON support_playback_samples(installation_id, id DESC);
CREATE INDEX IF NOT EXISTS support_playback_samples_retention ON support_playback_samples(received_at);
CREATE INDEX IF NOT EXISTS support_playback_devices_problem ON support_playback_devices(status, last_seen_at DESC);

-- Additional diagnostic records never prevent an older application's installation cleanup.
CREATE TABLE IF NOT EXISTS support_playback_incidents (
  id BIGSERIAL PRIMARY KEY,
  installation_id UUID NOT NULL REFERENCES support_installations(id) ON DELETE CASCADE,
  incident_id UUID NOT NULL,
  sampled_at_ms BIGINT NOT NULL,
  received_at TIMESTAMPTZ NOT NULL,
  payload JSONB NOT NULL,
  UNIQUE (installation_id, incident_id)
);
CREATE INDEX IF NOT EXISTS support_playback_incidents_device ON support_playback_incidents(installation_id, id DESC);
CREATE INDEX IF NOT EXISTS support_playback_incidents_retention ON support_playback_incidents(received_at);
CREATE TABLE IF NOT EXISTS support_playback_interventions (
  id BIGSERIAL PRIMARY KEY,
  installation_id UUID NOT NULL REFERENCES support_installations(id) ON DELETE CASCADE,
  request_id UUID NOT NULL,
  content_key TEXT NOT NULL,
  note TEXT NOT NULL,
  actor TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL,
  baseline JSONB NOT NULL,
  result JSONB,
  UNIQUE (installation_id, request_id)
);
CREATE INDEX IF NOT EXISTS support_playback_interventions_device ON support_playback_interventions(installation_id, id DESC);
CREATE INDEX IF NOT EXISTS support_playback_interventions_retention ON support_playback_interventions(created_at);

-- The line (account user name) an installation last reported, so a device and its reports can be found by customer.
-- The password is never sent or stored.
ALTER TABLE support_installations ADD COLUMN IF NOT EXISTS account TEXT;
ALTER TABLE support_installations ADD COLUMN IF NOT EXISTS account_seen_at TIMESTAMPTZ;
-- Static device facts the app read from the device itself (chipset, decoders, display, storage).
ALTER TABLE support_playback_devices ADD COLUMN IF NOT EXISTS specs JSONB;
-- One row per playback session, kept thirty days: who watched what on which device and how it went.
CREATE TABLE IF NOT EXISTS support_playback_sessions (
  id BIGSERIAL PRIMARY KEY,
  installation_id UUID NOT NULL REFERENCES support_installations(id) ON DELETE CASCADE,
  session_id UUID NOT NULL,
  started_at_ms BIGINT NOT NULL,
  sampled_at_ms BIGINT NOT NULL,
  received_at TIMESTAMPTZ NOT NULL,
  content_key TEXT,
  model TEXT NOT NULL DEFAULT '',
  account TEXT,
  level TEXT NOT NULL CHECK (level IN ('none','minor','problem','severe')),
  payload JSONB NOT NULL,
  device JSONB NOT NULL,
  UNIQUE (installation_id, session_id)
);
CREATE INDEX IF NOT EXISTS support_playback_sessions_device ON support_playback_sessions(installation_id, started_at_ms DESC);
CREATE INDEX IF NOT EXISTS support_playback_sessions_content ON support_playback_sessions(content_key, started_at_ms) WHERE content_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS support_playback_sessions_retention ON support_playback_sessions(received_at);
CREATE INDEX IF NOT EXISTS support_playback_sessions_problem ON support_playback_sessions(sampled_at_ms) WHERE level IN ('problem','severe');
