-- Allow the registered_not_connected auto-message trigger.
-- Additive only. Existing rules stay unchanged.
-- Manual rollback (Flyway community has no down migrations):
--   ALTER TABLE auto_message_rules DROP CONSTRAINT IF EXISTS auto_message_rules_trigger_type_check;
--   ALTER TABLE auto_message_rules ADD CONSTRAINT auto_message_rules_trigger_type_check CHECK (trigger_type IN (
--     'expiring_soon', 'expired_ago', 'trial_expiring_soon', 'trial_expired_ago',
--     'start_no_purchase', 'first_payment', 'renewal_payment', 'pending_payment',
--     'paid_not_connected', 'inactive_days', 'referral_registered', 'referral_paid'
--   ));
--   DELETE FROM flyway_schema_history WHERE version = '38';

DO $$
DECLARE r record;
BEGIN
  FOR r IN
    SELECT conname FROM pg_constraint
    WHERE conrelid = 'auto_message_rules'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) ILIKE '%trigger_type%'
  LOOP
    EXECUTE format('ALTER TABLE auto_message_rules DROP CONSTRAINT %I', r.conname);
  END LOOP;
END $$;

ALTER TABLE auto_message_rules ADD CONSTRAINT auto_message_rules_trigger_type_check CHECK (trigger_type IN (
  'expiring_soon', 'expired_ago', 'trial_expiring_soon', 'trial_expired_ago',
  'start_no_purchase', 'registered_not_connected', 'first_payment', 'renewal_payment', 'pending_payment',
  'paid_not_connected', 'inactive_days', 'referral_registered', 'referral_paid'
));
