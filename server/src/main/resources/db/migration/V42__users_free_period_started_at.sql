-- Separate the free-period clock from registration. Access stays the same after this
-- migration because every row starts with free_period_started_at = created_at.
-- Later restores of original created_at values (ops, from a private backup) then
-- change the sign-up date without moving the free-period start.
ALTER TABLE users ADD COLUMN IF NOT EXISTS free_period_started_at timestamptz;
UPDATE users SET free_period_started_at = created_at WHERE free_period_started_at IS NULL;
