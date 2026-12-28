-- Sticky assignments are keyed by the entry node's outbound tag, not only by a servers row.
-- An exit that appears in the entry balancer may have no matching cascade_role = exit row.
-- Additive / relaxing only. Manual rollback:
--   ALTER TABLE balancer_events DROP COLUMN IF EXISTS exit_outbound_tag;
--   ALTER TABLE exit_balancer_state DROP CONSTRAINT IF EXISTS exit_balancer_state_pkey;
--   ALTER TABLE exit_balancer_state DROP COLUMN IF EXISTS exit_outbound_tag;
--   ALTER TABLE user_exit_assignments ALTER COLUMN exit_server_id SET NOT NULL;
--   DELETE FROM flyway_schema_history WHERE version = '34';

ALTER TABLE user_exit_assignments ALTER COLUMN exit_server_id DROP NOT NULL;

ALTER TABLE exit_balancer_state ADD COLUMN IF NOT EXISTS exit_outbound_tag text;
UPDATE exit_balancer_state
   SET exit_outbound_tag = 'boop-exit-' || exit_server_id
 WHERE exit_outbound_tag IS NULL;
ALTER TABLE exit_balancer_state ALTER COLUMN exit_outbound_tag SET NOT NULL;
ALTER TABLE exit_balancer_state DROP CONSTRAINT IF EXISTS exit_balancer_state_pkey;
ALTER TABLE exit_balancer_state DROP CONSTRAINT IF EXISTS exit_balancer_state_exit_server_id_fkey;
ALTER TABLE exit_balancer_state ALTER COLUMN exit_server_id DROP NOT NULL;
ALTER TABLE exit_balancer_state ADD PRIMARY KEY (entry_server_id, exit_outbound_tag);

ALTER TABLE balancer_events ADD COLUMN IF NOT EXISTS exit_outbound_tag text;
