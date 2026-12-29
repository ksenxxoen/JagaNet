package dev.jaganet.server.telegram

import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.Ctx
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory

/** Who a broadcast goes to. */
enum class BroadcastAudience {
    /** Every account with a Telegram chat id that has not blocked the bot. */
    ALL,
    /** Active paid (or gift, invite, admin) subscription, and the owner. */
    PAID,
    /** Telegram users without an active subscription. */
    UNPAID,
}

/** Inline buttons attached under a broadcast message. */
enum class BroadcastButtons {
    /** No reply_markup. */
    NONE,
    /** Existing pay callback. */
    PAY,
    /** Existing connect callback. */
    CONNECT,
    /** Existing invite callback. */
    INVITE,
    /** Support prompt with the support account. */
    SUPPORT,
    /** Regular-user main menu, never the owner-only broadcast button. */
    MENU,
}

enum class BroadcastStep { AUDIENCE, MESSAGE, BUTTONS, CONFIRM }

data class BroadcastRecipient(val userId: String, val chatId: Long, val lang: Lang = Lang.DEFAULT)

data class BroadcastReport(
    val targeted: Int,
    val delivered: Int,
    val blocked: Int,
    val other: Int,
)

/** Owner draft kept in the database so Confirm still works after a restart. */
data class BroadcastDraft(
    val id: String,
    val step: BroadcastStep,
    val audience: BroadcastAudience? = null,
    val fromChat: Long? = null,
    val messageId: Long? = null,
    val previewChat: Long? = null,
    val previewMessageId: Long? = null,
    val buttons: BroadcastButtons? = null,
    val messageHtml: String? = null,
)

/** A broadcast that is sending or waiting to resume. */
data class BroadcastJob(
    val id: String,
    val authorId: String,
    val audience: String,
    val button: String,
    val previewChat: Long?,
    val previewMessageId: Long?,
    val source: String = "bot",
    val urlButtons: String? = null,
)

data class BroadcastAuthor(val userId: String, val chatId: Long, val lang: Lang)

/**
 * Audience queries, persisted drafts, and paced delivery for an owner broadcast.
 * Sending copies the preview the bot already placed in the author's chat, so deleting
 * the original message after the preview does not stop delivery.
 */
class TelegramBroadcast(
    private val ctx: Ctx,
    private val api: TelegramApi,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val paceMs: Long = PACE_MS,
) {
    private val log = LoggerFactory.getLogger("telegram")

    suspend fun recipients(audience: BroadcastAudience): List<BroadcastRecipient> {
        val now = ctx.now()
        val paid = """(
            u.role = 'owner' OR EXISTS (
                SELECT 1 FROM subscriptions s
                WHERE s.user_id = u.id AND s.status = 'active' AND s.started_at <= ? AND s.expires_at > ?
            )
        )"""
        val filter = when (audience) {
            BroadcastAudience.ALL -> "TRUE"
            BroadcastAudience.PAID -> paid
            BroadcastAudience.UNPAID -> "NOT $paid"
        }
        val args: Array<Any?> = when (audience) {
            BroadcastAudience.ALL -> emptyArray()
            else -> arrayOf(now, now)
        }
        return ctx.db.run { sql ->
            sql.query(
                """SELECT u.id, u.telegram_id, u.lang FROM users u
                    WHERE u.telegram_id IS NOT NULL AND u.tg_blocked_at IS NULL AND $filter
                    ORDER BY u.telegram_id""",
                *args,
            ).map { BroadcastRecipient(it.str("id"), it.long("telegram_id"), Lang.of(it.strOrNull("lang")) ?: Lang.DEFAULT) }
        }
    }

    suspend fun count(audience: BroadcastAudience): Int = recipients(audience).size

    suspend fun loadDraft(authorId: String): BroadcastDraft? = ctx.db.run { sql ->
        sql.one(
            """SELECT id, step, audience, button, from_chat_id, source_message_id, preview_chat_id, preview_message_id, message_html
                FROM telegram_broadcasts WHERE author=?::uuid AND status='draft'""",
            authorId,
        )?.let { row ->
            BroadcastDraft(
                id = row.str("id"),
                step = stepOf(row.strOrNull("step")),
                audience = audienceOf(row.strOrNull("audience")),
                fromChat = row.longOrNull("from_chat_id"),
                messageId = row.longOrNull("source_message_id"),
                previewChat = row.longOrNull("preview_chat_id"),
                previewMessageId = row.longOrNull("preview_message_id"),
                buttons = buttonsOf(row.strOrNull("button")),
                messageHtml = row.strOrNull("message_html"),
            )
        }
    }

    suspend fun saveDraft(authorId: String, draft: BroadcastDraft): BroadcastDraft {
        val existing = loadDraft(authorId)
        val id = existing?.id ?: draft.id.ifBlank { null }
        return ctx.db.run { sql ->
            if (id != null) {
                sql.exec(
                    """UPDATE telegram_broadcasts SET audience=?, button=?, step=?, from_chat_id=?, source_message_id=?,
                        preview_chat_id=?, preview_message_id=?, message_html=?
                        WHERE id=?::uuid AND status='draft'""",
                    audienceKey(draft.audience), buttonsKey(draft.buttons), stepKey(draft.step),
                    draft.fromChat, draft.messageId, draft.previewChat, draft.previewMessageId, draft.messageHtml, id,
                )
                draft.copy(id = id)
            } else {
                val row = sql.one(
                    """INSERT INTO telegram_broadcasts (author, source, audience, button, status, step, from_chat_id, source_message_id,
                        preview_chat_id, preview_message_id, message_html, created_at)
                        VALUES (?::uuid, 'bot', ?, ?, 'draft', ?, ?, ?, ?, ?, ?, ?)
                        RETURNING id""",
                    authorId, audienceKey(draft.audience), buttonsKey(draft.buttons), stepKey(draft.step),
                    draft.fromChat, draft.messageId, draft.previewChat, draft.previewMessageId, draft.messageHtml, ctx.now(),
                )!!
                draft.copy(id = row.str("id"))
            }
        }
    }

    suspend fun clearDraft(authorId: String) {
        ctx.db.run { it.exec("DELETE FROM telegram_broadcasts WHERE author=?::uuid AND status='draft'", authorId) }
    }

    suspend fun sendingExists(): Boolean = ctx.db.run {
        it.one("SELECT 1 AS n FROM telegram_broadcasts WHERE status='sending' LIMIT 1") != null
    }

    /**
     * Turns the author's confirm draft into a sending job and snapshots the recipient list.
     * Returns null when the draft is not ready or another broadcast is already sending.
     */
    suspend fun beginSend(authorId: String): BroadcastJob? {
        val draft = loadDraft(authorId) ?: return null
        if (draft.step != BroadcastStep.CONFIRM) return null
        val audience = draft.audience ?: return null
        val buttons = draft.buttons ?: return null
        val previewChat = draft.previewChat ?: return null
        val previewMessageId = draft.previewMessageId ?: return null
        if (sendingExists()) return null
        val people = recipients(audience)
        val started = ctx.now()
        val moved = ctx.db.tx { sql ->
            val n = sql.exec(
                """UPDATE telegram_broadcasts SET status='sending', started_at=?, total=?, delivered=0, blocked=0, other_errors=0
                    WHERE id=?::uuid AND status='draft' AND step='confirm'""",
                started, people.size, draft.id,
            )
            if (n == 0) return@tx false
            for (person in people) {
                sql.exec(
                    """INSERT INTO telegram_broadcast_recipients (broadcast_id, user_id, status)
                        VALUES (?::uuid, ?::uuid, 'pending') ON CONFLICT DO NOTHING""",
                    draft.id, person.userId,
                )
            }
            true
        }
        if (!moved) return null
        log.info("Broadcast started id={} audience={} button={} total={}", draft.id, audienceKey(audience), buttonsKey(buttons), people.size)
        return BroadcastJob(draft.id, authorId, audienceKey(audience)!!, buttonsKey(buttons)!!, previewChat, previewMessageId, "bot")
    }

    suspend fun unfinished(): List<BroadcastJob> = ctx.db.run { sql ->
        sql.query(
            """SELECT id, author, audience, button, preview_chat_id, preview_message_id, source, url_buttons
                FROM telegram_broadcasts WHERE status='sending' ORDER BY started_at NULLS LAST, created_at""",
        ).map { row ->
            BroadcastJob(
                row.str("id"),
                row.str("author"),
                row.strOrNull("audience") ?: "all",
                row.strOrNull("button") ?: "none",
                row.longOrNull("preview_chat_id"),
                row.longOrNull("preview_message_id"),
                row.strOrNull("source") ?: "bot",
                row.strOrNull("url_buttons"),
            )
        }
    }

    suspend fun authorOf(broadcastId: String): BroadcastAuthor? = ctx.db.run { sql ->
        sql.one(
            """SELECT u.id, u.telegram_id, u.lang FROM telegram_broadcasts b
                JOIN users u ON u.id = b.author WHERE b.id=?::uuid AND u.telegram_id IS NOT NULL""",
            broadcastId,
        )?.let { BroadcastAuthor(it.str("id"), it.long("telegram_id"), Lang.of(it.strOrNull("lang")) ?: Lang.DEFAULT) }
    }

    /**
     * Copies the stored preview to every pending recipient of [broadcastId].
     * Recipients already recorded as delivered, blocked, or error are skipped.
     * [markupFor] builds the inline keyboard for that recipient, or null for none.
     * [onGone] is called with the user id when Telegram says the chat is gone.
     */
    suspend fun send(
        broadcastId: String,
        markupFor: (BroadcastRecipient) -> JsonObject? = { null },
        onGone: suspend (String) -> Unit = {},
    ): BroadcastReport {
        val job = ctx.db.run { sql ->
            sql.one(
                """SELECT preview_chat_id, preview_message_id, message_html, photo_bytes, photo_mime, total
                    FROM telegram_broadcasts WHERE id=?::uuid""",
                broadcastId,
            )
        } ?: return BroadcastReport(0, 0, 0, 0)
        val fromChat = job.longOrNull("preview_chat_id")
        val messageId = job.longOrNull("preview_message_id")
        val html = job.strOrNull("message_html")
        val photo = job["photo_bytes"] as? ByteArray
        val photoMime = job.strOrNull("photo_mime") ?: "image/jpeg"
        ensureRecipients(broadcastId)
        val pending = pendingRecipients(broadcastId)
        if (pending.size < job.int("total")) {
            log.info("Broadcast resumed id={} remaining={}", broadcastId, pending.size)
        }
        for ((i, person) in pending.withIndex()) {
            val chatId = person.chatId
            if (chatId == null) {
                record(broadcastId, person.userId, "error", null)
            } else {
                val markup = markupFor(BroadcastRecipient(person.userId, chatId, person.lang))
                val attempt = if (fromChat != null && messageId != null) {
                    deliver(fromChat, messageId, chatId, markup)
                } else {
                    deliverHtml(chatId, html.orEmpty(), photo, photoMime, markup)
                }
                when (attempt.delivery) {
                    Delivery.OK -> record(broadcastId, person.userId, "delivered", null)
                    Delivery.BLOCKED, Delivery.UNREACHABLE -> {
                        record(broadcastId, person.userId, "blocked", attempt.errorCode)
                        onGone(person.userId)
                    }
                    Delivery.OTHER -> record(broadcastId, person.userId, "error", attempt.errorCode)
                }
            }
            refreshCounters(broadcastId)
            if (i < pending.lastIndex && paceMs > 0) pause(paceMs)
        }
        val report = refreshCounters(broadcastId)
        ctx.db.run {
            it.exec(
                "UPDATE telegram_broadcasts SET status='done', finished_at=? WHERE id=?::uuid AND status='sending'",
                ctx.now(), broadcastId,
            )
        }
        log.info(
            "Broadcast finished id={} status=done total={} delivered={} blocked={} other_errors={}",
            broadcastId, report.targeted, report.delivered, report.blocked, report.other,
        )
        return report
    }

    /**
     * Copies [messageId] from [fromChat] to every recipient of [audience].
     * Used by tests that drive delivery without a stored draft.
     */
    suspend fun send(
        fromChat: Long,
        messageId: Long,
        audience: BroadcastAudience,
        markupFor: (BroadcastRecipient) -> JsonObject? = { null },
        onGone: suspend (String) -> Unit = {},
    ): BroadcastReport {
        val people = recipients(audience)
        var delivered = 0
        var blocked = 0
        var other = 0
        for ((i, person) in people.withIndex()) {
            when (deliver(fromChat, messageId, person.chatId, markupFor(person)).delivery) {
                Delivery.OK -> delivered++
                Delivery.BLOCKED, Delivery.UNREACHABLE -> {
                    blocked++
                    onGone(person.userId)
                }
                Delivery.OTHER -> other++
            }
            if (i < people.lastIndex && paceMs > 0) pause(paceMs)
        }
        return BroadcastReport(people.size, delivered, blocked, other)
    }

    private suspend fun ensureRecipients(broadcastId: String) {
        val existing = ctx.db.run {
            it.one("SELECT count(*)::int AS n FROM telegram_broadcast_recipients WHERE broadcast_id=?::uuid", broadcastId)!!.int("n")
        }
        if (existing > 0) return
        val row = ctx.db.run {
            it.one("SELECT audience, selected_user_ids FROM telegram_broadcasts WHERE id=?::uuid", broadcastId)
        } ?: return
        val people = recipientsFor(row.strOrNull("audience") ?: "all", parseIds(row.strOrNull("selected_user_ids")))
        ctx.db.tx { sql ->
            for (person in people) {
                sql.exec(
                    """INSERT INTO telegram_broadcast_recipients (broadcast_id, user_id, status)
                        VALUES (?::uuid, ?::uuid, 'pending') ON CONFLICT DO NOTHING""",
                    broadcastId, person.userId,
                )
            }
            sql.exec("UPDATE telegram_broadcasts SET total=? WHERE id=?::uuid", people.size, broadcastId)
        }
    }

    private data class Pending(val userId: String, val chatId: Long?, val lang: Lang)

    private suspend fun pendingRecipients(broadcastId: String): List<Pending> = ctx.db.run { sql ->
        sql.query(
            """SELECT r.user_id, u.telegram_id, u.lang FROM telegram_broadcast_recipients r
                JOIN users u ON u.id = r.user_id
                WHERE r.broadcast_id=?::uuid AND r.status='pending'
                ORDER BY u.telegram_id NULLS LAST""",
            broadcastId,
        ).map { Pending(it.str("user_id"), it.longOrNull("telegram_id"), Lang.of(it.strOrNull("lang")) ?: Lang.DEFAULT) }
    }

    private suspend fun record(broadcastId: String, userId: String, status: String, errorCode: Int?) {
        ctx.db.run {
            it.exec(
                """UPDATE telegram_broadcast_recipients SET status=?, telegram_error_code=?, sent_at=?
                    WHERE broadcast_id=?::uuid AND user_id=?::uuid AND status='pending'""",
                status, errorCode, ctx.now(), broadcastId, userId,
            )
        }
    }

    private suspend fun refreshCounters(broadcastId: String): BroadcastReport = ctx.db.run { sql ->
        val row = sql.one(
            """SELECT
                count(*)::int AS total,
                count(*) FILTER (WHERE status='delivered')::int AS delivered,
                count(*) FILTER (WHERE status='blocked')::int AS blocked,
                count(*) FILTER (WHERE status='error')::int AS other
                FROM telegram_broadcast_recipients WHERE broadcast_id=?::uuid""",
            broadcastId,
        )!!
        val report = BroadcastReport(row.int("total"), row.int("delivered"), row.int("blocked"), row.int("other"))
        sql.exec(
            "UPDATE telegram_broadcasts SET total=?, delivered=?, blocked=?, other_errors=? WHERE id=?::uuid",
            report.targeted, report.delivered, report.blocked, report.other, broadcastId,
        )
        report
    }

    suspend fun recipientsFor(audience: String, selected: List<String> = emptyList()): List<BroadcastRecipient> {
        if (audience == "selected") {
            if (selected.isEmpty()) return emptyList()
            return ctx.db.run { sql ->
                selected.mapNotNull { id ->
                    sql.one(
                        """SELECT id, telegram_id, lang FROM users
                            WHERE id=?::uuid AND telegram_id IS NOT NULL AND tg_blocked_at IS NULL""",
                        id,
                    )?.let { BroadcastRecipient(it.str("id"), it.long("telegram_id"), Lang.of(it.strOrNull("lang")) ?: Lang.DEFAULT) }
                }
            }
        }
        val mapped = when (audience) {
            "all", "all_tg" -> BroadcastAudience.ALL
            "paid", "active_sub" -> BroadcastAudience.PAID
            "unpaid", "no_sub" -> BroadcastAudience.UNPAID
            else -> null
        }
        if (mapped != null) return recipients(mapped)
        val now = ctx.now()
        val days = ctx.live.plans.freeDays
        val trialEnd = if (days <= 0) "NULL::timestamptz" else "(COALESCE(u.free_period_started_at, u.created_at) + interval '$days days')"
        val filter = when (audience) {
            "trial_only" -> "$trialEnd IS NOT NULL AND $trialEnd > ? AND NOT EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = u.id AND s.status='active' AND s.started_at <= ? AND s.expires_at > ?)"
            "past_buyers" -> "EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = u.id AND s.source NOT IN ('referral','test')) AND NOT EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = u.id AND s.status='active' AND s.started_at <= ? AND s.expires_at > ?)"
            else -> return emptyList()
        }
        val args: Array<Any?> = when (audience) {
            "trial_only" -> arrayOf(now, now, now)
            else -> arrayOf(now, now)
        }
        return ctx.db.run { sql ->
            sql.query(
                """SELECT u.id, u.telegram_id, u.lang FROM users u
                    WHERE u.telegram_id IS NOT NULL AND u.tg_blocked_at IS NULL AND $filter
                    ORDER BY u.telegram_id""",
                *args,
            ).map { BroadcastRecipient(it.str("id"), it.long("telegram_id"), Lang.of(it.strOrNull("lang")) ?: Lang.DEFAULT) }
        }
    }

    private suspend fun deliverHtml(chatId: Long, html: String, photo: ByteArray?, mime: String, markup: JsonObject?): Attempt {
        var attempt = 0
        while (true) {
            attempt++
            try {
                if (photo != null) {
                    val gif = mime == "image/gif"
                    api.call(
                        if (gif) "sendAnimation" else "sendPhoto",
                        buildJsonObject {
                            put("chat_id", chatId)
                            put("caption", html)
                            put("parse_mode", "HTML")
                            markup?.let { put("reply_markup", it) }
                        },
                        Upload(if (gif) "animation" else "photo", if (gif) "broadcast.gif" else "broadcast.jpg", mime, photo),
                    )
                } else {
                    api.call("sendMessage", buildJsonObject {
                        put("chat_id", chatId)
                        put("text", html)
                        put("parse_mode", "HTML")
                        putJsonObject("link_preview_options") { put("is_disabled", true) }
                        markup?.let { put("reply_markup", it) }
                    })
                }
                return Attempt(Delivery.OK, null)
            } catch (e: TelegramException) {
                if (e.code == 429 && attempt <= MAX_RETRIES) {
                    val wait = ((e.retryAfter ?: 1L).coerceIn(1, MAX_RETRY_AFTER_SEC)) * 1_000L
                    pause(wait)
                    continue
                }
                val delivery = when {
                    e.code == 403 -> Delivery.BLOCKED
                    e.chatGone || unreachable(e) -> Delivery.UNREACHABLE
                    else -> Delivery.OTHER
                }
                return Attempt(delivery, e.code.takeIf { it != 0 })
            }
        }
    }

    private suspend fun deliver(fromChat: Long, messageId: Long, chatId: Long, markup: JsonObject?): Attempt {
        var attempt = 0
        while (true) {
            attempt++
            try {
                api.call("copyMessage", buildJsonObject {
                    put("chat_id", chatId)
                    put("from_chat_id", fromChat)
                    put("message_id", messageId)
                    markup?.let { put("reply_markup", it) }
                })
                return Attempt(Delivery.OK, null)
            } catch (e: TelegramException) {
                if (e.code == 429 && attempt <= MAX_RETRIES) {
                    val wait = ((e.retryAfter ?: 1L).coerceIn(1, MAX_RETRY_AFTER_SEC)) * 1_000L
                    pause(wait)
                    continue
                }
                val delivery = when {
                    e.code == 403 -> Delivery.BLOCKED
                    e.chatGone || unreachable(e) -> Delivery.UNREACHABLE
                    else -> Delivery.OTHER
                }
                return Attempt(delivery, e.code.takeIf { it != 0 })
            }
        }
    }

    private fun unreachable(e: TelegramException): Boolean {
        if (e.code != 400) return false
        val m = e.message.orEmpty().lowercase()
        return "chat not found" in m || "user is deactivated" in m || "bot can't initiate" in m || "peer_id_invalid" in m
    }

    private data class Attempt(val delivery: Delivery, val errorCode: Int?)
    private enum class Delivery { OK, BLOCKED, UNREACHABLE, OTHER }

    companion object {
        /** About 22 messages per second. */
        const val PACE_MS = 45L
        const val MAX_RETRIES = 3
        const val MAX_RETRY_AFTER_SEC = 60L

        fun audienceKey(audience: BroadcastAudience?) = when (audience) {
            BroadcastAudience.ALL -> "all"
            BroadcastAudience.PAID -> "paid"
            BroadcastAudience.UNPAID -> "unpaid"
            null -> null
        }

        fun audienceOf(key: String?) = when (key) {
            "all" -> BroadcastAudience.ALL
            "paid" -> BroadcastAudience.PAID
            "unpaid" -> BroadcastAudience.UNPAID
            else -> null
        }

        fun buttonsKey(buttons: BroadcastButtons?) = when (buttons) {
            BroadcastButtons.NONE -> "none"
            BroadcastButtons.PAY -> "pay"
            BroadcastButtons.CONNECT -> "connect"
            BroadcastButtons.INVITE -> "invite"
            BroadcastButtons.SUPPORT -> "support"
            BroadcastButtons.MENU -> "menu"
            null -> null
        }

        fun buttonsOf(key: String?) = when (key) {
            "none" -> BroadcastButtons.NONE
            "pay", "renew" -> BroadcastButtons.PAY
            "connect", "guide" -> BroadcastButtons.CONNECT
            "invite" -> BroadcastButtons.INVITE
            "support" -> BroadcastButtons.SUPPORT
            "menu" -> BroadcastButtons.MENU
            else -> null
        }

        fun parseIds(raw: String?): List<String> =
            raw?.trim()?.removePrefix("[")?.removeSuffix("]")
                ?.split(',')
                ?.map { it.trim().trim('"') }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

        fun stepKey(step: BroadcastStep) = when (step) {
            BroadcastStep.AUDIENCE -> "audience"
            BroadcastStep.MESSAGE -> "message"
            BroadcastStep.BUTTONS -> "buttons"
            BroadcastStep.CONFIRM -> "confirm"
        }

        fun stepOf(key: String?) = when (key) {
            "message" -> BroadcastStep.MESSAGE
            "buttons" -> BroadcastStep.BUTTONS
            "confirm" -> BroadcastStep.CONFIRM
            else -> BroadcastStep.AUDIENCE
        }
    }
}
