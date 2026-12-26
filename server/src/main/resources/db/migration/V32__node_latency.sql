-- Node latency samples and automatic root-cause incidents for the status page.
-- Additive only: new tables the running panel never reads, so this is safe to apply before the new panel starts.
-- Samples and resolved incidents are kept 30 days, the same schedule as node_metrics.
-- Manual rollback (Flyway community has no down migrations):
--   DROP TABLE IF EXISTS latency_incidents;
--   DROP TABLE IF EXISTS node_latency_samples;
--   DELETE FROM flyway_schema_history WHERE version = '32';

CREATE TABLE IF NOT EXISTS node_latency_samples (
  node_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
  ts timestamptz NOT NULL,
  leg text NOT NULL,
  target text NOT NULL DEFAULT '',
  p50_ms double precision,
  p90_ms double precision,
  p99_ms double precision,
  max_ms double precision,
  sample_count integer NOT NULL DEFAULT 0,
  high_rtt_count integer NOT NULL DEFAULT 0,
  probe_rtt_ms double precision,
  probe_fail_count integer NOT NULL DEFAULT 0,
  retrans_pct double precision,
  bps_rx bigint,
  bps_tx bigint,
  cpu_steal_pct double precision,
  cpu_softirq_pct double precision,
  qdisc_drops bigint,
  qdisc_backlog bigint,
  load_per_core double precision,
  meta_json jsonb NOT NULL DEFAULT '{}',
  PRIMARY KEY (node_id, ts, leg, target)
);
CREATE INDEX IF NOT EXISTS node_latency_samples_ts ON node_latency_samples(ts);
CREATE INDEX IF NOT EXISTS node_latency_samples_node_leg ON node_latency_samples(node_id, leg, target, ts);

CREATE TABLE IF NOT EXISTS latency_incidents (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  node_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
  leg text NOT NULL,
  target text NOT NULL DEFAULT '',
  status text NOT NULL CHECK (status IN ('open', 'resolved')),
  started_at timestamptz NOT NULL,
  resolved_at timestamptz,
  peak_p99_ms double precision,
  peak_p90_ms double precision,
  baseline_p50_ms double precision,
  cause_code text,
  cause_confidence text,
  cause_summary text,
  evidence_json jsonb NOT NULL DEFAULT '{}'
);
CREATE UNIQUE INDEX IF NOT EXISTS latency_incidents_open
  ON latency_incidents(node_id, leg, target) WHERE status = 'open';
CREATE INDEX IF NOT EXISTS latency_incidents_time ON latency_incidents(started_at);
CREATE INDEX IF NOT EXISTS latency_incidents_node ON latency_incidents(node_id, started_at DESC);
