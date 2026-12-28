-- Lightweight tracking for the users analytics: last bot activity and the last
-- subscription client fetch. Additive only. The running panel never reads these,
-- so this is safe to apply before the new panel starts.
-- Manual rollback (Flyway community has no down migrations):
--   DROP TABLE IF EXISTS subscription_client_fetches;
--   ALTER TABLE users DROP COLUMN IF EXISTS last_bot_active_at;
--   DELETE FROM flyway_schema_history WHERE version = '37';

ALTER TABLE users ADD COLUMN IF NOT EXISTS last_bot_active_at timestamptz;

CREATE TABLE IF NOT EXISTS subscription_client_fetches (
  user_id uuid PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  user_agent text,
  client text,
  os text,
  last_fetched_at timestamptz NOT NULL,
  fetch_count int NOT NULL DEFAULT 1 CHECK (fetch_count >= 0)
);
