-- Telegram auto-messages: owner-configured rules and a delivery log.
-- Additive only. Seeded rules stay disabled so a deploy never sends messages on its own.
-- Manual rollback (Flyway community has no down migrations):
--   DROP TABLE IF EXISTS auto_message_deliveries;
--   DROP TABLE IF EXISTS auto_message_rules;
--   DELETE FROM flyway_schema_history WHERE version = '36';

CREATE TABLE auto_message_rules (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  name text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 80),
  enabled boolean NOT NULL DEFAULT false,
  trigger_type text NOT NULL CHECK (trigger_type IN (
    'expiring_soon', 'expired_ago', 'trial_expiring_soon', 'trial_expired_ago',
    'start_no_purchase', 'first_payment', 'renewal_payment', 'pending_payment',
    'paid_not_connected', 'inactive_days', 'referral_registered', 'referral_paid'
  )),
  offset_value int NOT NULL CHECK (offset_value >= 0),
  offset_unit text NOT NULL CHECK (offset_unit IN ('hours', 'days')),
  audience_filter text NOT NULL CHECK (audience_filter IN (
    'all_tg', 'active_sub', 'trial_only', 'no_sub', 'past_buyers'
  )),
  frequency text NOT NULL CHECK (frequency IN (
    'once_ever', 'once_per_period', 'once_per_7d', 'once_per_30d'
  )),
  quiet_hours_enabled boolean NOT NULL DEFAULT true,
  quiet_hours_start int NOT NULL DEFAULT 10 CHECK (quiet_hours_start BETWEEN 0 AND 23),
  quiet_hours_end int NOT NULL DEFAULT 21 CHECK (quiet_hours_end BETWEEN 0 AND 23),
  message_text text NOT NULL CHECK (char_length(message_text) BETWEEN 1 AND 3500),
  button_action text NOT NULL CHECK (button_action IN ('renew', 'guide', 'support', 'none')),
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  sort_order int NOT NULL DEFAULT 0
);

CREATE TABLE auto_message_deliveries (
  id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
  rule_id uuid NOT NULL REFERENCES auto_message_rules(id) ON DELETE CASCADE,
  user_id uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  period_key text NOT NULL,
  status text NOT NULL CHECK (status IN ('sent', 'blocked', 'failed')),
  error_detail text,
  sent_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX auto_message_deliveries_dedup
  ON auto_message_deliveries (rule_id, user_id, period_key, status);
CREATE INDEX auto_message_deliveries_stats
  ON auto_message_deliveries (rule_id, status);
CREATE INDEX auto_message_deliveries_user
  ON auto_message_deliveries (user_id, sent_at DESC);

INSERT INTO auto_message_rules (
  name, enabled, trigger_type, offset_value, offset_unit, audience_filter, frequency,
  quiet_hours_enabled, quiet_hours_start, quiet_hours_end, message_text, button_action, sort_order
) VALUES
(
  'Напоминание до конца подписки', false, 'expiring_soon', 3, 'days', 'active_sub', 'once_per_period',
  true, 10, 21,
  'Здравствуйте! Подписка BoopVPN закончится через {days_left} дн., {expires_at}. Продлите её заранее, чтобы доступ не прервался.',
  'renew', 1
),
(
  'Помощь после оплаты без подключения', false, 'paid_not_connected', 6, 'hours', 'active_sub', 'once_per_period',
  true, 10, 21,
  'Здравствуйте! Оплата прошла, но подключение ещё не видно. Откройте инструкцию и подключитесь: доступ уже активен.',
  'guide', 2
),
(
  'Продвижение подписки', false, 'start_no_purchase', 24, 'hours', 'no_sub', 'once_ever',
  true, 10, 21,
  'Здравствуйте! Подписка BoopVPN открывает доступ ко всем серверам. Оформите её, когда будете готовы.',
  'renew', 3
),
(
  'Возврат после окончания подписки', false, 'expired_ago', 3, 'days', 'past_buyers', 'once_per_30d',
  true, 10, 21,
  'Здравствуйте! Подписка BoopVPN закончилась. Продлите её, чтобы снова пользоваться сервисом.',
  'renew', 4
);
