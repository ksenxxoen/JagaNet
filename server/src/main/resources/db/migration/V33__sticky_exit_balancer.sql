-- Sticky per-user exit assignments for cascade entry nodes.
-- Additive only: new tables the running panel never reads, so this is safe to apply before the new panel starts.
-- Assignments stay until the user is no longer entitled on that entry. Events are kept 30 days.
-- Manual rollback (Flyway community has no down migrations):
--   DROP TABLE IF EXISTS balancer_events;
--   DROP TABLE IF EXISTS exit_balancer_state;
--   DROP TABLE IF EXISTS sticky_routing_revisions;
--   DROP TABLE IF EXISTS user_exit_assignments;
--   DELETE FROM flyway_schema_history WHERE version = '33';

CREATE TABLE IF NOT EXISTS user_exit_assignments (
  entry_server_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
  user_uuid text NOT NULL,
  exit_server_id text NOT NULL REFERENCES servers(id),
  exit_outbound_tag text NOT NULL,
  assigned_at timestamptz NOT NULL,
  last_moved_at timestamptz NOT NULL,
  move_reason text NOT NULL,
  PRIMARY KEY (entry_server_id, user_uuid)
);
CREATE INDEX IF NOT EXISTS user_exit_assignments_entry_exit
  ON user_exit_assignments(entry_server_id, exit_server_id);
CREATE INDEX IF NOT EXISTS user_exit_assignments_moved
  ON user_exit_assignments(last_moved_at);

CREATE TABLE IF NOT EXISTS exit_balancer_state (
  entry_server_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
  exit_server_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
  health text NOT NULL CHECK (health IN ('healthy', 'degraded', 'dead')),
  degrade_ticks integer NOT NULL DEFAULT 0,
  recover_ticks integer NOT NULL DEFAULT 0,
  last_drain_at timestamptz,
  last_score double precision,
  updated_at timestamptz NOT NULL,
  PRIMARY KEY (entry_server_id, exit_server_id)
);

CREATE TABLE IF NOT EXISTS sticky_routing_revisions (
  entry_server_id text PRIMARY KEY REFERENCES servers(id) ON DELETE CASCADE,
  revision bigint NOT NULL DEFAULT 0,
  updated_at timestamptz NOT NULL
);

CREATE TABLE IF NOT EXISTS balancer_events (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  ts timestamptz NOT NULL,
  entry_server_id text NOT NULL REFERENCES servers(id) ON DELETE CASCADE,
  exit_server_id text REFERENCES servers(id) ON DELETE SET NULL,
  kind text NOT NULL,
  user_count integer NOT NULL DEFAULT 0,
  detail text
);
CREATE INDEX IF NOT EXISTS balancer_events_ts ON balancer_events(ts);
CREATE INDEX IF NOT EXISTS balancer_events_entry_ts ON balancer_events(entry_server_id, ts DESC);
