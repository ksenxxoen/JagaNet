-- Custom https URL buttons for admin broadcasts.
-- Additive only. Existing rows stay unchanged.
-- Manual rollback (Flyway community has no down migrations):
--   ALTER TABLE telegram_broadcasts DROP COLUMN IF EXISTS url_buttons;
--   DELETE FROM flyway_schema_history WHERE version = '41';

ALTER TABLE telegram_broadcasts ADD COLUMN url_buttons text;
