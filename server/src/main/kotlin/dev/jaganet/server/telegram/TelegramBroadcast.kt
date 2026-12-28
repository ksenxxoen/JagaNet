package dev.jaganet.server.telegram

import dev.jaganet.server.Ctx
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Who a broadcast goes to. */
enum class BroadcastAudience {
    /** Every account with a Telegram chat id that has not blocked the bot. */
    ALL,
    /** Active paid (or gift, invite, admin) subscription, and the owner. */
    PAID,
    /** Telegram users without an active subscription. */
    UNPAID,
}

data class BroadcastRecipient(val userId: String, val chatId: Long)

data class BroadcastReport(
    val targeted: Int,
    val delivered: Int,
    val blocked: Int,
    val other: Int,
)

/**
 * Audience queries and paced delivery for an owner broadcast. Sending copies the owner's
 * original message so formatting and a photo with caption stay as they were typed.
 */
class TelegramBroadcast(
    private val ctx: Ctx,
    private val api: TelegramApi,
    private val pause: suspend (Long) -> Unit = { delay(it) },
    private val paceMs: Long = PACE_MS,
) {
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
                """SELECT u.id, u.telegram_id FROM users u
                    WHERE u.telegram_id IS NOT NULL AND u.tg_blocked_at IS NULL AND $filter
                    ORDER BY u.telegram_id""",
                *args,
            ).map { BroadcastRecipient(it.str("id"), it.long("telegram_id")) }
        }
    }

    suspend fun count(audience: BroadcastAudience): Int = recipients(audience).size

    /**
     * Copies [messageId] from [fromChat] to every recipient of [audience].
     * [onGone] is called with the user id when Telegram says the chat is gone.
     */
    suspend fun send(
        fromChat: Long,
        messageId: Long,
        audience: BroadcastAudience,
        onGone: suspend (String) -> Unit = {},
    ): BroadcastReport {
        val people = recipients(audience)
        var delivered = 0
        var blocked = 0
        var other = 0
        for ((i, person) in people.withIndex()) {
            when (deliver(fromChat, messageId, person.chatId)) {
                Delivery.OK -> delivered++
                Delivery.BLOCKED -> {
                    blocked++
                    onGone(person.userId)
                }
                Delivery.UNREACHABLE -> {
                    blocked++
                    onGone(person.userId)
                }
                Delivery.OTHER -> other++
            }
            if (i < people.lastIndex && paceMs > 0) pause(paceMs)
        }
        return BroadcastReport(people.size, delivered, blocked, other)
    }

    private suspend fun deliver(fromChat: Long, messageId: Long, chatId: Long): Delivery {
        var attempt = 0
        while (true) {
            attempt++
            try {
                api.call("copyMessage", buildJsonObject {
                    put("chat_id", chatId)
                    put("from_chat_id", fromChat)
                    put("message_id", messageId)
                })
                return Delivery.OK
            } catch (e: TelegramException) {
                if (e.code == 429 && attempt <= MAX_RETRIES) {
                    val wait = ((e.retryAfter ?: 1L).coerceIn(1, MAX_RETRY_AFTER_SEC)) * 1_000L
                    pause(wait)
                    continue
                }
                return when {
                    e.code == 403 -> Delivery.BLOCKED
                    e.chatGone || unreachable(e) -> Delivery.UNREACHABLE
                    else -> Delivery.OTHER
                }
            }
        }
    }

    private fun unreachable(e: TelegramException): Boolean {
        if (e.code != 400) return false
        val m = e.message.orEmpty().lowercase()
        return "chat not found" in m || "user is deactivated" in m || "bot can't initiate" in m || "peer_id_invalid" in m
    }

    private enum class Delivery { OK, BLOCKED, UNREACHABLE, OTHER }

    companion object {
        /** About 22 messages per second. */
        const val PACE_MS = 45L
        const val MAX_RETRIES = 3
        const val MAX_RETRY_AFTER_SEC = 60L
    }
}
