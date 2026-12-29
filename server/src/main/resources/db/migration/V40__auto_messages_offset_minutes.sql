-- Allow minute offsets on auto-message rules.
-- Additive only. Existing hour and day rules stay unchanged.
-- Manual rollback (Flyway community has no down migrations):
--   ALTER TABLE auto_message_rules DROP CONSTRAINT IF EXISTS auto_message_rules_offset_unit_check;
--   ALTER TABLE auto_message_rules ADD CONSTRAINT auto_message_rules_offset_unit_check
--     CHECK (offset_unit IN ('hours', 'days'));
--   DELETE FROM flyway_schema_history WHERE version = '40';

DO $$
DECLARE r record;
BEGIN
  FOR r IN
    SELECT conname FROM pg_constraint
    WHERE conrelid = 'auto_message_rules'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) ILIKE '%offset_unit%'
  LOOP
    EXECUTE format('ALTER TABLE auto_message_rules DROP CONSTRAINT %I', r.conname);
  END LOOP;
END $$;

ALTER TABLE auto_message_rules ADD CONSTRAINT auto_message_rules_offset_unit_check
  CHECK (offset_unit IN ('minutes', 'hours', 'days'));
