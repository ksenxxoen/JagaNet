-- Consecutive full probe-failure ticks before an exit is marked dead.
-- Additive only. Manual rollback:
--   ALTER TABLE exit_balancer_state DROP COLUMN IF EXISTS dead_ticks;
--   DELETE FROM flyway_schema_history WHERE version = '35';

ALTER TABLE exit_balancer_state ADD COLUMN IF NOT EXISTS dead_ticks integer NOT NULL DEFAULT 0;
