-- Owner Telegram broadcasts: drafts, sending state, and per-recipient results.
-- Shared by the bot /broadcast flow and the admin panel.
-- Additive only. Existing tables stay unchanged.
-- Manual rollback (Flyway community has no down migrations):
--   DROP TABLE IF EXISTS telegram_broadcast_recipients;
--   DROP TABLE IF EXISTS telegram_broadcasts;
--   DELETE FROM flyway_schema_history WHERE version = '39';

CREATE TABLE telegram_broadcasts (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  author uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  source text NOT NULL DEFAULT 'bot' CHECK (source IN ('bot', 'site')),
  audience text CHECK (audience IS NULL OR audience IN (
    'all', 'paid', 'unpaid', 'all_tg', 'active_sub', 'trial_only', 'no_sub', 'past_buyers', 'selected'
  )),
  button text CHECK (button IS NULL OR button IN (
    'none', 'pay', 'connect', 'invite', 'support', 'menu', 'renew', 'guide'
  )),
  status text NOT NULL CHECK (status IN ('draft', 'sending', 'done', 'failed')),
  step text CHECK (step IS NULL OR step IN ('audience', 'message', 'buttons', 'confirm')),
  from_chat_id bigint,
  source_message_id bigint,
  preview_chat_id bigint,
  preview_message_id bigint,
  message_html text,
  photo_bytes bytea,
  photo_mime text,
  selected_user_ids text,
  created_at timestamptz NOT NULL DEFAULT now(),
  started_at timestamptz,
  finished_at timestamptz,
  total int NOT NULL DEFAULT 0,
  delivered int NOT NULL DEFAULT 0,
  blocked int NOT NULL DEFAULT 0,
  other_errors int NOT NULL DEFAULT 0
);

CREATE UNIQUE INDEX telegram_broadcasts_one_draft
  ON telegram_broadcasts (author) WHERE status = 'draft';
CREATE INDEX telegram_broadcasts_status ON telegram_broadcasts (status);
CREATE INDEX telegram_broadcasts_created ON telegram_broadcasts (created_at DESC);

CREATE TABLE telegram_broadcast_recipients (
  broadcast_id uuid NOT NULL REFERENCES telegram_broadcasts(id) ON DELETE CASCADE,
  user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  status text NOT NULL CHECK (status IN ('pending', 'delivered', 'blocked', 'error')),
  telegram_error_code int,
  sent_at timestamptz,
  PRIMARY KEY (broadcast_id, user_id)
);

CREATE INDEX telegram_broadcast_recipients_pending
  ON telegram_broadcast_recipients (broadcast_id) WHERE status = 'pending';
