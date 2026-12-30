package dev.jaganet.server.services

import dev.jaganet.api.AutoMessageAudience
import dev.jaganet.api.AutoMessageButton
import dev.jaganet.api.AutoMessageEstimateReq
import dev.jaganet.api.AutoMessageEstimateRes
import dev.jaganet.api.AutoMessageFrequency
import dev.jaganet.api.AutoMessageOffsetUnit
import dev.jaganet.api.AutoMessageRule
import dev.jaganet.api.AutoMessageRuleReq
import dev.jaganet.api.AutoMessageSettingsReq
import dev.jaganet.api.AutoMessageTestReq
import dev.jaganet.api.AutoMessageTrigger
import dev.jaganet.api.AutoMessagesRes
import dev.jaganet.api.Protocols
import dev.jaganet.api.i18n.I18n
import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.Ctx
import dev.jaganet.server.badRequest
import dev.jaganet.server.db.Jsonb
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import dev.jaganet.server.notFound
import dev.jaganet.server.telegram.TelegramApi
import dev.jaganet.server.telegram.TelegramBroadcast
import dev.jaganet.server.telegram.TelegramException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Owner-configured Telegram auto-messages. Rules stay off until the owner turns them on.
 * Matching uses the live schema: paid subscriptions (`source` not referral/test), the free
 * trial window (`users.created_at` + FREE_DAYS), orders, VPN `last_seen_at` on tunnels and
 * VLESS replicas, and `users.referred_by`.
 */
class AutoMessages(
    private val ctx: Ctx,
    private val referrals: Referrals,
    private val zone: ZoneId = ctx.cfg.autoMessagesZone,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val paceMs: Long = TelegramBroadcast.PACE_MS,
) {
    suspend fun list(): AutoMessagesRes = ctx.db.run { sql ->
        val stats = sql.query(
            """SELECT rule_id,
                      COUNT(*) FILTER (WHERE status='sent') AS sent,
                      COUNT(*) FILTER (WHERE status='blocked') AS blocked,
                      COUNT(*) FILTER (WHERE status='failed') AS failed
               FROM auto_message_deliveries GROUP BY rule_id""",
        ).associate { it.str("rule_id") to it }
        AutoMessagesRes(
            sql.query("SELECT * FROM auto_message_rules ORDER BY sort_order, created_at, name").map { row ->
                val s = stats[row.str("id")]
                row.toRule(
                    sent = s?.long("sent")?.toInt() ?: 0,
                    blocked = s?.long("blocked")?.toInt() ?: 0,
                    failed = s?.long("failed")?.toInt() ?: 0,
                    matching = matching(sql, row.toDraft(), row.str("id")).size,
                )
            },
            userCooldownMinutes = readCooldown(sql),
        )
    }

    suspend fun saveSettings(req: AutoMessageSettingsReq): AutoMessagesRes {
        if (req.userCooldownMinutes !in 0..MAX_USER_COOLDOWN_MINUTES) {
            throw badRequest("Interval must be 0 to 1440 minutes")
        }
        ctx.db.run { sql ->
            sql.exec(
                """INSERT INTO settings (key, value, updated_at) VALUES (?,?,?)
                   ON CONFLICT (key) DO UPDATE SET value=EXCLUDED.value, updated_at=EXCLUDED.updated_at""",
                SETTINGS_KEY, Jsonb(Protocols.encode(req).toString()), ctx.now(),
            )
        }
        return list()
    }

    suspend fun create(req: AutoMessageRuleReq): AutoMessageRule {
        val clean = validate(req)
        val id = UUID.randomUUID().toString()
        val now = ctx.now()
        ctx.db.run { sql ->
            sql.exec(
                """INSERT INTO auto_message_rules (
                     id, name, enabled, trigger_type, offset_value, offset_unit, audience_filter, frequency,
                     quiet_hours_enabled, quiet_hours_start, quiet_hours_end, message_text, button_action, created_at, updated_at, sort_order
                   ) VALUES (?::uuid,?,?,?,?,?,?,?,?,?,?,?,?,?,?, COALESCE((SELECT MAX(sort_order)+1 FROM auto_message_rules), 1))""",
                id, clean.name, clean.enabled, clean.triggerType.wire(), clean.offsetValue, clean.offsetUnit.wire(),
                clean.audienceFilter.wire(), clean.frequency.wire(), clean.quietHoursEnabled, clean.quietHoursStart,
                clean.quietHoursEnd, clean.messageText, clean.buttonAction.wire(), now, now,
            )
        }
        return get(id)
    }

    suspend fun update(id: String, req: AutoMessageRuleReq): AutoMessageRule {
        val clean = validate(req)
        val now = ctx.now()
        val n = ctx.db.run { sql ->
            sql.exec(
                """UPDATE auto_message_rules SET
                     name=?, enabled=?, trigger_type=?, offset_value=?, offset_unit=?, audience_filter=?, frequency=?,
                     quiet_hours_enabled=?, quiet_hours_start=?, quiet_hours_end=?, message_text=?, button_action=?, updated_at=?
                   WHERE id=?::uuid""",
                clean.name, clean.enabled, clean.triggerType.wire(), clean.offsetValue, clean.offsetUnit.wire(),
                clean.audienceFilter.wire(), clean.frequency.wire(), clean.quietHoursEnabled, clean.quietHoursStart,
                clean.quietHoursEnd, clean.messageText, clean.buttonAction.wire(), now, id,
            )
        }
        if (n == 0) throw notFound("Rule not found")
        return get(id)
    }

    suspend fun delete(id: String) {
        val n = ctx.db.run { it.exec("DELETE FROM auto_message_rules WHERE id=?::uuid", id) }
        if (n == 0) throw notFound("Rule not found")
    }

    suspend fun estimate(req: AutoMessageEstimateReq): AutoMessageEstimateRes {
        if (req.offsetValue < 0) throw badRequest("Offset must be 0 or more")
        audienceAllowed(req.triggerType, req.audienceFilter)
        val draft = Draft(
            trigger = req.triggerType, offsetValue = req.offsetValue, offsetUnit = req.offsetUnit,
            audience = req.audienceFilter, frequency = req.frequency,
        )
        val n = ctx.db.run { sql -> matching(sql, draft, req.ruleId).size }
        return AutoMessageEstimateRes(n)
    }

    suspend fun testSend(ownerId: String, ruleId: String?, draft: AutoMessageTestReq?, api: TelegramApi?) {
        val bot = api ?: throw badRequest("Telegram bot is not set up")
        val owner = ctx.db.run { sql ->
            sql.one("SELECT telegram_id, lang, referral_code FROM users WHERE id=?::uuid", ownerId)
        } ?: throw notFound("Not found")
        val chat = owner.longOrNull("telegram_id") ?: throw badRequest("Link Telegram to the owner account first")
        val rule = resolveTestRule(ruleId, draft)
        val lang = Lang.of(owner.strOrNull("lang")) ?: Lang.DEFAULT
        val text = render(rule.messageText, SAMPLE_DAYS, SAMPLE_EXPIRES, sampleRef(owner.str("referral_code")), SAMPLE_TARIFF, lang)
        deliver(bot, chat, text, rule.buttonAction, lang)
    }

    /**
     * One scheduler pass: enabled rules in the list order, quiet hours, dedup, paced send, delivery log.
     * When the per-user interval is on, a user gets at most one auto-message in the tick, and a match
     * that is still inside the wait is left pending (no delivery row) so a later tick can send it.
     */
    suspend fun tick(api: TelegramApi?) {
        if (api == null) return
        val cooldown = ctx.db.run { sql -> readCooldown(sql) }
        val rules = ctx.db.run {
            it.query("SELECT * FROM auto_message_rules WHERE enabled = TRUE ORDER BY sort_order, created_at, name")
        }
        val lastSent = if (cooldown > 0) ctx.db.run { sql -> lastSentAt(sql) } else mutableMapOf()
        val sentThisTick = mutableSetOf<String>()
        var paced = false
        for (row in rules) {
            if (row.bool("quiet_hours_enabled") && !inQuietWindow(row.int("quiet_hours_start"), row.int("quiet_hours_end"))) continue
            val draft = row.toDraft()
            val people = ctx.db.run { sql -> matching(sql, draft, row.str("id")) }
            for (person in people) {
                if (cooldown > 0 && heldByCooldown(person.userId, lastSent, sentThisTick, cooldown)) continue
                if (paced && paceMs > 0) pause(paceMs)
                val status = sendOne(api, row, person)
                paced = true
                if (cooldown > 0) {
                    sentThisTick += person.userId
                    if (status == "sent") lastSent[person.userId] = ctx.now()
                }
            }
        }
    }

    internal suspend fun matchingNow(draft: Draft, ruleId: String? = null): List<Match> =
        ctx.db.run { sql -> matching(sql, draft, ruleId) }

    internal fun render(
        template: String,
        daysLeft: Int,
        expiresAt: String,
        refLink: String,
        tariff: String,
        lang: Lang = Lang.DEFAULT,
    ): String =
        template
            .replace("{tariff}", tariff)
            .replace("{days_left}", daysLeft.toString())
            .replace("{expires_at}", expiresAt)
            .replace("{ref_link}", refLink)

    internal fun tariffLabel(kind: String, storedName: String?, lang: Lang): String = when (kind) {
        "paid" -> storedName?.trim()?.takeIf { it.isNotEmpty() } ?: I18n.tr(lang, "paid")
        "trial" -> I18n.tr(lang, "trial")
        else -> I18n.tr(lang, "no active tariff")
    }

    /**
     * Send window in the service time zone: inclusive [start], exclusive [end].
     * Hours outside the window are quiet; due messages wait until the window opens.
     */
    internal fun inQuietWindow(start: Int, end: Int, at: Instant = ctx.now()): Boolean {
        val hour = at.atZone(zone).hour
        return if (start == end) true
        else if (start < end) hour in start until end
        else hour >= start || hour < end
    }

    private suspend fun get(id: String): AutoMessageRule = list().rules.firstOrNull { it.id == id } ?: throw notFound("Rule not found")

    private suspend fun resolveTestRule(ruleId: String?, draft: AutoMessageTestReq?): AutoMessageRuleReq {
        val saved = ruleId?.let { id ->
            ctx.db.run { it.one("SELECT * FROM auto_message_rules WHERE id=?::uuid", id) } ?: throw notFound("Rule not found")
        }
        if (saved == null && (draft?.messageText.isNullOrBlank() || draft?.buttonAction == null)) {
            throw badRequest("Message text is required")
        }
        val base = saved?.toReq()
        return validate(
            AutoMessageRuleReq(
                name = draft?.name ?: base?.name ?: "Test",
                enabled = draft?.enabled ?: base?.enabled ?: false,
                triggerType = draft?.triggerType ?: base?.triggerType ?: AutoMessageTrigger.EXPIRING_SOON,
                offsetValue = draft?.offsetValue ?: base?.offsetValue ?: 3,
                offsetUnit = draft?.offsetUnit ?: base?.offsetUnit ?: AutoMessageOffsetUnit.DAYS,
                audienceFilter = draft?.audienceFilter ?: base?.audienceFilter ?: AutoMessageAudience.ALL_TG,
                frequency = draft?.frequency ?: base?.frequency ?: AutoMessageFrequency.ONCE_EVER,
                quietHoursEnabled = draft?.quietHoursEnabled ?: base?.quietHoursEnabled ?: true,
                quietHoursStart = draft?.quietHoursStart ?: base?.quietHoursStart ?: 10,
                quietHoursEnd = draft?.quietHoursEnd ?: base?.quietHoursEnd ?: 21,
                messageText = draft?.messageText ?: base?.messageText ?: "",
                buttonAction = draft?.buttonAction ?: base?.buttonAction ?: AutoMessageButton.NONE,
            ),
        )
    }

    private fun validate(req: AutoMessageRuleReq): AutoMessageRuleReq {
        val name = req.name.trim()
        if (name.isEmpty() || name.length > 80) throw badRequest("Name must be 1 to 80 characters")
        if (req.offsetValue < 0) throw badRequest("Offset must be 0 or more")
        if (req.quietHoursStart !in 0..23 || req.quietHoursEnd !in 0..23) throw badRequest("Quiet hours must be 0 to 23")
        val text = req.messageText.trim()
        if (text.isEmpty() || text.length > 3500) throw badRequest("Message text must be 1 to 3500 characters")
        audienceAllowed(req.triggerType, req.audienceFilter)
        return req.copy(name = name, messageText = text)
    }

    private fun audienceAllowed(trigger: AutoMessageTrigger, audience: AutoMessageAudience) {
        if (trigger == AutoMessageTrigger.TRIAL_EXPIRED_AGO && audience == AutoMessageAudience.TRIAL_ONLY) {
            throw badRequest("Trial only cannot be used after the trial has ended")
        }
    }

    private fun matching(sql: Sql, draft: Draft, ruleId: String?): List<Match> {
        val now = ctx.now()
        val offset = draft.offset()
        val lookback = LOOKBACK
        val rows = candidates(sql, draft.trigger, now, offset, lookback)
        val seen = if (ruleId == null) emptySet() else deliveredKeys(sql, ruleId)
        return rows.mapNotNull { row ->
            if (!audienceOk(sql, row, draft.audience, now)) return@mapNotNull null
            val period = periodKey(draft, row, now)
            if (ruleId != null && alreadySent(seen, row.str("id"), period, draft.frequency)) return@mapNotNull null
            val accessEnd = row.instantOrNull("access_end")
            Match(
                userId = row.str("id"),
                chatId = row.long("telegram_id"),
                lang = Lang.of(row.strOrNull("lang")) ?: Lang.DEFAULT,
                referralCode = row.str("referral_code"),
                periodKey = period,
                expiresAt = row.instantOrNull("expires_at"),
                accessEnd = accessEnd,
                daysLeft = daysLeft(accessEnd, now),
                accessKind = row.str("access_kind"),
                tariffName = row.strOrNull("access_tariff"),
            )
        }
    }

    private fun candidates(sql: Sql, trigger: AutoMessageTrigger, now: Instant, offset: Duration, lookback: Duration): List<Row> {
        val anyActive = anyActiveSql("u")
        val everPaid = everPaidSql("u")
        val lastSeen = lastSeenSql("u")
        val trialEnd = trialEndSql("u")
        val reachable = "u.telegram_id IS NOT NULL AND u.tg_blocked_at IS NULL AND u.tg_notify = TRUE AND u.role <> 'owner'"
        val sqlText = when (trigger) {
            AutoMessageTrigger.EXPIRING_SOON ->
                """SELECT u.*, s.expires_at, s.id::text AS period_src
                   FROM users u
                   JOIN LATERAL (
                     SELECT id, expires_at FROM subscriptions
                     WHERE user_id = u.id AND status='active' AND started_at <= ? AND expires_at > ?
                       AND source NOT IN ('referral','test')
                     ORDER BY expires_at DESC LIMIT 1
                   ) s ON TRUE
                   WHERE $reachable AND s.expires_at <= ?"""
            AutoMessageTrigger.EXPIRED_AGO ->
                """SELECT u.*, s.expires_at, s.id::text AS period_src
                   FROM users u
                   JOIN LATERAL (
                     SELECT id, expires_at FROM subscriptions
                     WHERE user_id = u.id AND source NOT IN ('referral','test') AND status <> 'cancelled'
                     ORDER BY expires_at DESC LIMIT 1
                   ) s ON TRUE
                   WHERE $reachable AND s.expires_at <= ? AND NOT $anyActive"""
            AutoMessageTrigger.TRIAL_EXPIRING_SOON ->
                """SELECT u.*, $trialEnd AS expires_at, u.id::text AS period_src
                   FROM users u
                   WHERE $reachable AND $trialEnd IS NOT NULL AND $trialEnd > ? AND $trialEnd <= ?
                     AND NOT $anyActive"""
            AutoMessageTrigger.TRIAL_EXPIRED_AGO ->
                """SELECT u.*, $trialEnd AS expires_at, u.id::text AS period_src
                   FROM users u
                   WHERE $reachable AND $trialEnd IS NOT NULL AND $trialEnd <= ? AND NOT $everPaid AND NOT $anyActive"""
            AutoMessageTrigger.START_NO_PURCHASE ->
                """SELECT u.*, NULL::timestamptz AS expires_at, u.id::text AS period_src
                   FROM users u
                   WHERE $reachable AND u.created_at <= ? AND NOT $everPaid"""
            AutoMessageTrigger.REGISTERED_NOT_CONNECTED ->
                """SELECT u.*, NULL::timestamptz AS expires_at, u.id::text AS period_src
                   FROM users u
                   WHERE $reachable AND u.created_at <= ? AND $lastSeen IS NULL AND NOT ${paidActiveSql("u")}"""
            AutoMessageTrigger.FIRST_PAYMENT ->
                """SELECT u.*, p.started_at AS expires_at, p.id::text AS period_src
                   FROM users u
                   JOIN LATERAL (
                     SELECT id, started_at FROM subscriptions
                     WHERE user_id = u.id AND source NOT IN ('referral','test')
                     ORDER BY started_at ASC LIMIT 1
                   ) p ON TRUE
                   WHERE $reachable AND p.started_at <= ? AND p.started_at > ?"""
            AutoMessageTrigger.RENEWAL_PAYMENT ->
                """SELECT u.*, p.started_at AS expires_at, p.id::text AS period_src
                   FROM users u
                   JOIN LATERAL (
                     SELECT id, started_at FROM subscriptions
                     WHERE user_id = u.id AND source NOT IN ('referral','test')
                     ORDER BY started_at DESC LIMIT 1
                   ) p ON TRUE
                   WHERE $reachable AND p.started_at <= ? AND p.started_at > ?
                     AND (SELECT COUNT(*) FROM subscriptions s WHERE s.user_id = u.id AND s.source NOT IN ('referral','test')) >= 2"""
            AutoMessageTrigger.PENDING_PAYMENT ->
                """SELECT u.*, o.created_at AS expires_at, o.id::text AS period_src
                   FROM users u
                   JOIN LATERAL (
                     SELECT id, created_at FROM orders
                     WHERE user_id = u.id AND status='pending'
                     ORDER BY created_at DESC LIMIT 1
                   ) o ON TRUE
                   WHERE $reachable AND o.created_at <= ? AND o.created_at > ?
                     AND NOT EXISTS (
                       SELECT 1 FROM orders n WHERE n.user_id = u.id AND n.status='paid' AND n.created_at > o.created_at
                     )"""
            AutoMessageTrigger.PAID_NOT_CONNECTED ->
                """SELECT u.*, s.started_at AS expires_at, s.id::text AS period_src
                   FROM users u
                   JOIN LATERAL (
                     SELECT id, started_at FROM subscriptions
                     WHERE user_id = u.id AND status='active' AND started_at <= ? AND expires_at > ?
                       AND source NOT IN ('referral','test')
                     ORDER BY expires_at DESC LIMIT 1
                   ) s ON TRUE
                   WHERE $reachable AND $lastSeen IS NULL"""
            AutoMessageTrigger.INACTIVE_DAYS ->
                """SELECT u.*, $lastSeen AS expires_at, u.id::text AS period_src
                   FROM users u
                   WHERE $reachable AND $anyActive AND $lastSeen IS NOT NULL AND $lastSeen <= ?"""
            AutoMessageTrigger.REFERRAL_REGISTERED ->
                """SELECT u.*, i.created_at AS expires_at, i.id::text AS period_src
                   FROM users u
                   JOIN users i ON i.referred_by = u.id
                   WHERE $reachable AND i.created_at <= ? AND i.created_at > ?"""
            AutoMessageTrigger.REFERRAL_PAID ->
                """SELECT u.*, p.paid_at AS expires_at, i.id::text AS period_src
                   FROM users u
                   JOIN users i ON i.referred_by = u.id
                   JOIN LATERAL (
                     SELECT started_at AS paid_at FROM subscriptions
                     WHERE user_id = i.id AND source NOT IN ('referral','test')
                     ORDER BY started_at ASC LIMIT 1
                   ) p ON TRUE
                   WHERE $reachable AND p.paid_at <= ? AND p.paid_at > ?"""
        }
        val args: Array<Any?> = when (trigger) {
            AutoMessageTrigger.EXPIRING_SOON -> arrayOf(now, now, now.plus(offset))
            AutoMessageTrigger.EXPIRED_AGO -> arrayOf(now.minus(offset), now, now)
            AutoMessageTrigger.TRIAL_EXPIRING_SOON -> arrayOf(now, now.plus(offset), now, now)
            AutoMessageTrigger.TRIAL_EXPIRED_AGO -> arrayOf(now.minus(offset), now, now)
            AutoMessageTrigger.START_NO_PURCHASE -> arrayOf(now.minus(offset))
            AutoMessageTrigger.REGISTERED_NOT_CONNECTED -> arrayOf(now.minus(offset), now, now)
            AutoMessageTrigger.FIRST_PAYMENT, AutoMessageTrigger.RENEWAL_PAYMENT,
            AutoMessageTrigger.PENDING_PAYMENT, AutoMessageTrigger.REFERRAL_REGISTERED,
            AutoMessageTrigger.REFERRAL_PAID,
            -> arrayOf(now.minus(offset), now.minus(offset).minus(lookback))
            AutoMessageTrigger.PAID_NOT_CONNECTED -> arrayOf(now.minus(offset), now)
            AutoMessageTrigger.INACTIVE_DAYS -> arrayOf(now, now, now.minus(offset))
        }
        // Current access for placeholders: paid subscription, else a running trial, else none.
        // The trigger event stays in expires_at for once-per-period keys.
        val accessTrialEnd = trialEndSql("q")
        val wrapped = """SELECT q.*,
              CASE
                WHEN paid.expires_at IS NOT NULL THEN paid.expires_at
                WHEN $accessTrialEnd IS NOT NULL AND $accessTrialEnd > ? THEN $accessTrialEnd
                ELSE NULL
              END AS access_end,
              CASE
                WHEN paid.expires_at IS NOT NULL THEN 'paid'
                WHEN $accessTrialEnd IS NOT NULL AND $accessTrialEnd > ? THEN 'trial'
                ELSE 'none'
              END AS access_kind,
              paid.tariff_name AS access_tariff
            FROM ($sqlText) q
            LEFT JOIN LATERAL (
              SELECT expires_at, COALESCE(NULLIF(tariff_name, ''), (SELECT name FROM tariffs t WHERE t.id = subscriptions.tariff_id)) AS tariff_name
              FROM subscriptions
              WHERE user_id = q.id AND status='active' AND started_at <= ? AND expires_at > ?
                AND source NOT IN ('referral','test')
              ORDER BY expires_at DESC LIMIT 1
            ) paid ON TRUE"""
        // JDBC binds ? in SQL text order: trial checks, then the trigger query, then the paid join.
        return sql.query(wrapped, now, now, *args, now, now)
    }

    private fun audienceOk(sql: Sql, row: Row, audience: AutoMessageAudience, now: Instant): Boolean {
        val id = row.str("id")
        return when (audience) {
            AutoMessageAudience.ALL_TG -> true
            AutoMessageAudience.ACTIVE_SUB -> sql.one(
                "SELECT 1 AS one FROM users u WHERE u.id=?::uuid AND ${paidActiveSql("u")}",
                id, now, now,
            ) != null
            AutoMessageAudience.TRIAL_ONLY -> sql.one(
                """SELECT 1 AS one FROM users u WHERE u.id=?::uuid AND ${trialEndSql("u")} IS NOT NULL
                   AND ${trialEndSql("u")} > ? AND NOT ${anyActiveSql("u")}""",
                id, now, now, now,
            ) != null
            AutoMessageAudience.NO_SUB -> sql.one(
                "SELECT 1 AS one FROM users u WHERE u.id=?::uuid AND NOT ${anyActiveSql("u")}",
                id, now, now,
            ) != null
            AutoMessageAudience.PAST_BUYERS -> sql.one(
                "SELECT 1 AS one FROM users u WHERE u.id=?::uuid AND ${everPaidSql("u")} AND NOT ${paidActiveSql("u")}",
                id, now, now,
            ) != null
        }
    }

    private fun periodKey(draft: Draft, row: Row, now: Instant): String = when (draft.frequency) {
        AutoMessageFrequency.ONCE_EVER -> "ever"
        AutoMessageFrequency.ONCE_PER_7D -> "7d:${now.epochSecond / (7 * 24 * 3600)}"
        AutoMessageFrequency.ONCE_PER_30D -> "30d:${now.epochSecond / (30 * 24 * 3600)}"
        AutoMessageFrequency.ONCE_PER_PERIOD -> "p:${row.strOrNull("period_src") ?: row.str("id")}:${row.instantOrNull("expires_at") ?: ""}"
    }

    private fun deliveredKeys(sql: Sql, ruleId: String): Set<String> =
        sql.query(
            "SELECT user_id, period_key FROM auto_message_deliveries WHERE rule_id=?::uuid AND status IN ('sent','blocked')",
            ruleId,
        ).map { "${it.str("user_id")}|${it.str("period_key")}" }.toSet()

    private fun alreadySent(seen: Set<String>, userId: String, period: String, frequency: AutoMessageFrequency): Boolean {
        if ("$userId|$period" in seen) return true
        if (frequency == AutoMessageFrequency.ONCE_EVER && seen.any { it.startsWith("$userId|") }) return true
        return false
    }

    private fun readCooldown(sql: Sql): Int {
        val saved = sql.one("SELECT value FROM settings WHERE key=?", SETTINGS_KEY)?.json("value") ?: return DEFAULT_USER_COOLDOWN_MINUTES
        val n = runCatching { Protocols.decode<AutoMessageSettingsReq>(saved).userCooldownMinutes }.getOrNull()
        return if (n != null && n in 0..MAX_USER_COOLDOWN_MINUTES) n else DEFAULT_USER_COOLDOWN_MINUTES
    }

    private fun lastSentAt(sql: Sql): MutableMap<String, Instant> =
        sql.query(
            """SELECT user_id, MAX(sent_at) AS sent_at
               FROM auto_message_deliveries
               WHERE status='sent'
               GROUP BY user_id""",
        ).associate { it.str("user_id") to it.instant("sent_at") }.toMutableMap()

    private fun heldByCooldown(
        userId: String,
        lastSent: Map<String, Instant>,
        sentThisTick: Set<String>,
        minutes: Int,
    ): Boolean {
        if (userId in sentThisTick) return true
        val last = lastSent[userId] ?: return false
        return Duration.between(last, ctx.now()) < Duration.ofMinutes(minutes.toLong())
    }

    private suspend fun sendOne(api: TelegramApi, rule: Row, person: Match): String {
        val lang = person.lang
        val expires = person.accessEnd?.let { DATE.format(it.atZone(zone)) } ?: ""
        val tariff = tariffLabel(person.accessKind, person.tariffName, lang)
        val text = render(rule.str("message_text"), person.daysLeft, expires, refLink(person.referralCode), tariff, lang)
        val button = AutoMessageButton.entries.first { it.wire() == rule.str("button_action") }
        var status: String
        var error: String?
        try {
            deliver(api, person.chatId, text, button, lang)
            status = "sent"
            error = null
        } catch (e: TelegramException) {
            if (e.chatGone || e.code == 403) {
                status = "blocked"
                error = e.message
                ctx.db.run { it.exec("UPDATE users SET tg_blocked_at=? WHERE id=?::uuid", ctx.now(), person.userId) }
            } else {
                status = "failed"
                error = e.message
            }
        } catch (e: Exception) {
            status = "failed"
            error = e.message
        }
        ctx.db.run {
            it.exec(
                """INSERT INTO auto_message_deliveries (rule_id, user_id, period_key, status, error_detail, sent_at)
                   VALUES (?::uuid, ?::uuid, ?, ?, ?, ?)""",
                rule.str("id"), person.userId, person.periodKey, status, error?.take(500), ctx.now(),
            )
        }
        return status
    }

    private suspend fun deliver(api: TelegramApi, chatId: Long, text: String, button: AutoMessageButton, lang: Lang) {
        var attempt = 0
        while (true) {
            attempt++
            try {
                api.call("sendMessage", buildJsonObject {
                    put("chat_id", chatId)
                    put("text", text)
                    putJsonObject("link_preview_options") { put("is_disabled", true) }
                    markup(button, lang)?.let { put("reply_markup", it) }
                })
                return
            } catch (e: TelegramException) {
                if (e.code == 429 && attempt <= TelegramBroadcast.MAX_RETRIES) {
                    val wait = ((e.retryAfter ?: 1L).coerceIn(1, TelegramBroadcast.MAX_RETRY_AFTER_SEC)) * 1_000L
                    pause(wait)
                    continue
                }
                throw e
            }
        }
    }

    private fun markup(button: AutoMessageButton, lang: Lang) = when (button) {
        AutoMessageButton.NONE -> null
        AutoMessageButton.RENEW -> keyboard(I18n.tr(lang, "Extend subscription"), "pay")
        AutoMessageButton.GUIDE -> keyboard(I18n.tr(lang, "Connect VPN"), "connect")
        AutoMessageButton.SUPPORT -> keyboard(I18n.tr(lang, "Write to support"), "support")
    }

    private fun keyboard(label: String, data: String) = buildJsonObject {
        putJsonArray("inline_keyboard") {
            add(buildJsonArray {
                add(buildJsonObject { put("text", label); put("callback_data", data) })
            })
        }
    }

    private fun refLink(code: String) = referrals.telegramUrl(code) ?: referrals.webUrl(code)
    private fun sampleRef(code: String) = refLink(code)

    private fun daysLeft(expires: Instant?, now: Instant): Int {
        if (expires == null) return 0
        val hours = ChronoUnit.HOURS.between(now, expires)
        return if (hours <= 0) 0 else ((hours + 23) / 24).toInt()
    }

    private fun paidActiveSql(alias: String) =
        """EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = $alias.id AND s.status='active'
            AND s.started_at <= ? AND s.expires_at > ? AND s.source NOT IN ('referral','test'))"""

    private fun anyActiveSql(alias: String) =
        """EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = $alias.id AND s.status='active'
            AND s.started_at <= ? AND s.expires_at > ?)"""

    private fun everPaidSql(alias: String) =
        """EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = $alias.id AND s.source NOT IN ('referral','test'))"""

    private fun lastSeenSql(alias: String) =
        """(SELECT MAX(seen) FROM (
              SELECT t.last_seen_at AS seen FROM tunnels t JOIN devices d ON d.id = t.device_id WHERE d.user_id = $alias.id
              UNION ALL
              SELECT r.last_seen_at FROM vless_replicas r JOIN devices d ON d.id = r.device_id WHERE d.user_id = $alias.id
            ) x)"""

    private fun trialEndSql(alias: String): String {
        val days = ctx.live.plans.freeDays
        return if (days <= 0) "NULL::timestamptz"
        else "(COALESCE($alias.free_period_started_at, $alias.created_at) + interval '$days days')"
    }

    private fun Row.toDraft() = Draft(
        trigger = AutoMessageTrigger.entries.first { it.wire() == str("trigger_type") },
        offsetValue = int("offset_value"),
        offsetUnit = AutoMessageOffsetUnit.entries.first { it.wire() == str("offset_unit") },
        audience = AutoMessageAudience.entries.first { it.wire() == str("audience_filter") },
        frequency = AutoMessageFrequency.entries.first { it.wire() == str("frequency") },
    )

    private fun Row.toReq() = AutoMessageRuleReq(
        name = str("name"), enabled = bool("enabled"),
        triggerType = AutoMessageTrigger.entries.first { it.wire() == str("trigger_type") },
        offsetValue = int("offset_value"),
        offsetUnit = AutoMessageOffsetUnit.entries.first { it.wire() == str("offset_unit") },
        audienceFilter = AutoMessageAudience.entries.first { it.wire() == str("audience_filter") },
        frequency = AutoMessageFrequency.entries.first { it.wire() == str("frequency") },
        quietHoursEnabled = bool("quiet_hours_enabled"),
        quietHoursStart = int("quiet_hours_start"), quietHoursEnd = int("quiet_hours_end"),
        messageText = str("message_text"),
        buttonAction = AutoMessageButton.entries.first { it.wire() == str("button_action") },
    )

    private fun Row.toRule(sent: Int, blocked: Int, failed: Int, matching: Int) = AutoMessageRule(
        id = str("id"), name = str("name"), enabled = bool("enabled"),
        triggerType = AutoMessageTrigger.entries.first { it.wire() == str("trigger_type") },
        offsetValue = int("offset_value"),
        offsetUnit = AutoMessageOffsetUnit.entries.first { it.wire() == str("offset_unit") },
        audienceFilter = AutoMessageAudience.entries.first { it.wire() == str("audience_filter") },
        frequency = AutoMessageFrequency.entries.first { it.wire() == str("frequency") },
        quietHoursEnabled = bool("quiet_hours_enabled"),
        quietHoursStart = int("quiet_hours_start"), quietHoursEnd = int("quiet_hours_end"),
        messageText = str("message_text"),
        buttonAction = AutoMessageButton.entries.first { it.wire() == str("button_action") },
        createdAt = instant("created_at").toString(), updatedAt = instant("updated_at").toString(),
        sent = sent, blocked = blocked, failed = failed, matching = matching,
    )

    data class Draft(
        val trigger: AutoMessageTrigger,
        val offsetValue: Int,
        val offsetUnit: AutoMessageOffsetUnit,
        val audience: AutoMessageAudience,
        val frequency: AutoMessageFrequency,
    ) {
        fun offset(): Duration = when (offsetUnit) {
            AutoMessageOffsetUnit.MINUTES -> Duration.ofMinutes(offsetValue.toLong())
            AutoMessageOffsetUnit.HOURS -> Duration.ofHours(offsetValue.toLong())
            AutoMessageOffsetUnit.DAYS -> Duration.ofDays(offsetValue.toLong())
        }
    }

    data class Match(
        val userId: String,
        val chatId: Long,
        val lang: Lang,
        val referralCode: String,
        val periodKey: String,
        val expiresAt: Instant?,
        val accessEnd: Instant?,
        val daysLeft: Int,
        val accessKind: String,
        val tariffName: String?,
    )

    companion object {
        val LOOKBACK: Duration = Duration.ofDays(14)
        const val SAMPLE_DAYS = 3
        const val SAMPLE_EXPIRES = "31.12.2026"
        const val SAMPLE_TARIFF = "пробный"
        const val DEFAULT_USER_COOLDOWN_MINUTES = 5
        const val MAX_USER_COOLDOWN_MINUTES = 1440
        const val SETTINGS_KEY = "auto_messages"
        val DEFAULT_TZ_OFFSET: ZoneOffset = ZoneOffset.ofHours(3)
        private val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")

        /** Parse AUTO_MESSAGES_TZ_OFFSET (`+03:00`, `+3`, `3`). Blank = default +03:00. */
        fun parseTzOffset(raw: String?): ZoneOffset {
            val s = raw?.trim().orEmpty()
            if (s.isEmpty()) return DEFAULT_TZ_OFFSET
            val id = if (s[0] == '+' || s[0] == '-') s else "+$s"
            return try {
                ZoneOffset.of(id)
            } catch (_: Exception) {
                throw IllegalArgumentException("AUTO_MESSAGES_TZ_OFFSET must be a UTC offset such as +03:00")
            }
        }
    }
}

internal fun AutoMessageTrigger.wire() = when (this) {
    AutoMessageTrigger.EXPIRING_SOON -> "expiring_soon"
    AutoMessageTrigger.EXPIRED_AGO -> "expired_ago"
    AutoMessageTrigger.TRIAL_EXPIRING_SOON -> "trial_expiring_soon"
    AutoMessageTrigger.TRIAL_EXPIRED_AGO -> "trial_expired_ago"
    AutoMessageTrigger.START_NO_PURCHASE -> "start_no_purchase"
    AutoMessageTrigger.REGISTERED_NOT_CONNECTED -> "registered_not_connected"
    AutoMessageTrigger.FIRST_PAYMENT -> "first_payment"
    AutoMessageTrigger.RENEWAL_PAYMENT -> "renewal_payment"
    AutoMessageTrigger.PENDING_PAYMENT -> "pending_payment"
    AutoMessageTrigger.PAID_NOT_CONNECTED -> "paid_not_connected"
    AutoMessageTrigger.INACTIVE_DAYS -> "inactive_days"
    AutoMessageTrigger.REFERRAL_REGISTERED -> "referral_registered"
    AutoMessageTrigger.REFERRAL_PAID -> "referral_paid"
}

internal fun AutoMessageOffsetUnit.wire() = when (this) {
    AutoMessageOffsetUnit.MINUTES -> "minutes"
    AutoMessageOffsetUnit.HOURS -> "hours"
    AutoMessageOffsetUnit.DAYS -> "days"
}

internal fun AutoMessageAudience.wire() = when (this) {
    AutoMessageAudience.ALL_TG -> "all_tg"
    AutoMessageAudience.ACTIVE_SUB -> "active_sub"
    AutoMessageAudience.TRIAL_ONLY -> "trial_only"
    AutoMessageAudience.NO_SUB -> "no_sub"
    AutoMessageAudience.PAST_BUYERS -> "past_buyers"
}

internal fun AutoMessageFrequency.wire() = when (this) {
    AutoMessageFrequency.ONCE_EVER -> "once_ever"
    AutoMessageFrequency.ONCE_PER_PERIOD -> "once_per_period"
    AutoMessageFrequency.ONCE_PER_7D -> "once_per_7d"
    AutoMessageFrequency.ONCE_PER_30D -> "once_per_30d"
}

internal fun AutoMessageButton.wire() = when (this) {
    AutoMessageButton.RENEW -> "renew"
    AutoMessageButton.GUIDE -> "guide"
    AutoMessageButton.SUPPORT -> "support"
    AutoMessageButton.NONE -> "none"
}
