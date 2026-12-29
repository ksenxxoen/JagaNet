-- Daily snapshots of segments that cannot be rebuilt from history
-- (churn risk, hot leads, abuse). The hourly job upserts the current UTC day.
-- Additive only. Manual rollback (Flyway community has no down migrations):
--   DROP TABLE IF EXISTS analytics_segment_snapshots;
--   DELETE FROM flyway_schema_history WHERE version = '43';

CREATE TABLE IF NOT EXISTS analytics_segment_snapshots (
  day date PRIMARY KEY,
  churn_risk int NOT NULL CHECK (churn_risk >= 0),
  hot_leads int NOT NULL CHECK (hot_leads >= 0),
  abuse int NOT NULL CHECK (abuse >= 0),
  captured_at timestamptz NOT NULL
);
