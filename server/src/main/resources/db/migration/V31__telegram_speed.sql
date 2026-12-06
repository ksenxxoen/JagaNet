-- Telegram bot speed-up and new menu (issue #160).
-- Additive only: new nullable columns and a new table the running panel (V30) never reads.
-- Safe to apply before the new panel starts.
-- Manual rollback (Flyway community has no down migrations):
--   ALTER TABLE users DROP COLUMN IF EXISTS tg_keyboard_at, DROP COLUMN IF EXISTS tg_welcomed_at;
--   DROP TABLE IF EXISTS telegram_media;
--   DELETE FROM flyway_schema_history WHERE version = '31';

-- When the persistent «Меню» reply keyboard was installed in the user's chat (once per chat, not per restart).
ALTER TABLE users ADD COLUMN IF NOT EXISTS tg_keyboard_at timestamptz;
-- When the welcome animation was shown (only on the first /start).
ALTER TABLE users ADD COLUMN IF NOT EXISTS tg_welcomed_at timestamptz;

-- Banners and the welcome animation uploaded to Telegram once: later sent by file_id.
-- The key is the asset's name and a hash of its bytes, so a new picture is uploaded again.
CREATE TABLE IF NOT EXISTS telegram_media (
    asset      text        NOT NULL,
    hash       text        NOT NULL,
    file_id    text        NOT NULL,
    updated_at timestamptz NOT NULL,
    PRIMARY KEY (asset, hash)
);

-- People who already use the bot are not new: no welcome for them (it is for the first /start only).
UPDATE users SET tg_welcomed_at = now() WHERE telegram_id IS NOT NULL AND tg_welcomed_at IS NULL;
