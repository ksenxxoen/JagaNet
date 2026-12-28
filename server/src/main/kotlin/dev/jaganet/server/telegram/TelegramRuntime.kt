package dev.jaganet.server.telegram

import dev.jaganet.server.http.Services
import dev.jaganet.server.services.Crypto
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("telegram")

/**
 * Updates the bot asks Telegram for: messages, button taps, and private-chat membership
 * (a block or stop clears the welcome, so the next /start shows it again). With the status card
 * on (issue #140) also the card's requests for fresh data.
 */
fun allowedUpdates(cfg: TelegramConfig): List<String> =
    listOf("message", "callback_query", "my_chat_member") + (if (cfg.widget != TelegramConfig.WIDGET_OFF) listOf("widget_query") else emptyList())

/** The webhook's secret: TELEGRAM_WEBHOOK_SECRET, else derived from AUTH_SECRET (Telegram allows A-Z a-z 0-9 _ -). */
fun webhookSecret(s: Services): String =
    s.ctx.cfg.telegram.webhookSecret ?: Crypto.hmac(s.ctx.cfg.authSecret, "telegram-webhook").take(48)

/**
 * Starts the bot when TELEGRAM_BOT_TOKEN is set (called from Main.kt). Long polling by default,
 * webhook with TELEGRAM_MODE=webhook. Everything runs in its own supervisor scope: when Telegram
 * is unreachable the bot keeps retrying, and nothing it does can stop the panel.
 */
fun Application.startTelegramBot(s: Services) {
    val token = s.ctx.cfg.telegramBotToken ?: return
    val cfg = s.ctx.cfg.telegram
    val scope = CoroutineScope(SupervisorJob(coroutineContext[kotlinx.coroutines.Job]) + Dispatchers.IO)
    val api = HttpTelegramApi(token, cfg)
    val bot = TelegramBot(s, api, scope)
    s.bot = bot
    s.telegramApi = api
    val runner = TelegramRunner(bot, api, cfg, s, scope)
    if (cfg.webhook) {
        val secret = webhookSecret(s)
        routing {
            post(TelegramConfig.WEBHOOK_PATH) {
                if (!Crypto.safeEqual(call.request.headers["X-Telegram-Bot-Api-Secret-Token"].orEmpty(), secret)) {
                    return@post call.respondText("forbidden", ContentType.Text.Plain, HttpStatusCode.Forbidden)
                }
                val update = runCatching { Json.parseToJsonElement(call.receiveText()).jsonObject }.getOrNull()
                // Answer at once: Telegram resends updates that take long, and our work may call Telegram back.
                if (update != null) runner.submit(update)
                call.respondText("ok")
            }
        }
    }
    scope.launch { runner.run(webhookSecret(s)) }
    // Reminders and status cards: background work with its own connections (never in front of a tap).
    scope.launch(BackgroundWork) {
        delay(60_000)
        while (true) {
            runCatching { bot.remind() }.onSuccess { if (it > 0) log.info("Telegram reminders sent: {}", it) }.onFailure { log.warn("Telegram reminders: ${it.message}") }
            // Status cards whose subscription has just ended show it (issue #140).
            runCatching { bot.expireWidgets() }.onFailure { log.warn("Telegram status cards: ${it.message}") }
            delay(10 * 60_000L)
        }
    }
    scope.launch(BackgroundWork) {
        delay(60_000)
        while (true) {
            runCatching { s.autoMessages.tick(api) }.onFailure { log.warn("Telegram auto-messages: ${it.message}") }
            delay(5 * 60_000L)
        }
    }
}

/** Connects to Telegram and keeps receiving updates. Split out so tests can run it against a fake Bot API. */
class TelegramRunner(
    private val bot: TelegramBot,
    private val api: TelegramApi,
    private val cfg: TelegramConfig,
    private val s: Services,
    private val scope: CoroutineScope? = null,
    /** Telegram's long-poll timeout in seconds; the HTTP timeout is this plus [TelegramTiming.pollExtra]. */
    private val pollTimeout: Int = POLL_TIMEOUT,
    /** How long one update may hold its chat's queue before the next one starts (see [ChatLanes]). */
    stall: Duration = Duration.ofSeconds(6),
) {
    private val lanes = scope?.let { sc -> ChatLanes(sc, stall, handle = { u -> handleSafely(u) }, dropped = { u -> bot.answerStale(u) }) }

    suspend fun run(secret: String, maxPolls: Int = Int.MAX_VALUE) {
        var failures = 0
        while (true) {
            try {
                bot.prepare()
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                log.warn("Telegram unreachable (getMe): ${e.message}; retrying")
                delay(backoff(failures))
            }
        }
        log.info("Telegram bot @{} is running ({})", bot.username, cfg.mode)
        if (cfg.webhook) keepWebhook(secret) else poll(maxPolls)
    }

    /** One update from polling or the webhook: in order per chat, stale taps skipped; inline without a scope (tests). */
    suspend fun submit(update: JsonObject) {
        val l = lanes ?: return handleSafely(update)
        val chat = updateChatId(update)
        if (chat == null) scope!!.launch { handleSafely(update) } else l.submit(chat, update)
    }

    private suspend fun handleSafely(update: JsonObject) {
        try {
            bot.handle(update)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.error("update failed", e)
        }
    }

    private suspend fun poll(maxPolls: Int) {
        // A webhook left from an earlier setup would make getUpdates fail with 409.
        runCatching { api.call("deleteWebhook", buildJsonObject { put("drop_pending_updates", false) }) }
        var offset = 0L
        var failures = 0
        repeat(maxPolls) {
            val updates = try {
                api.call("getUpdates", buildJsonObject {
                    put("offset", offset); put("timeout", pollTimeout)
                    putJsonArray("allowed_updates") { allowedUpdates(cfg).forEach { add(it) } }
                }).jsonArray.also { bot.lastPollOk = s.ctx.now(); failures = 0 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                log.warn("getUpdates: ${e.message}")
                bot.metrics.call("getUpdates", 0, error = true, timeout = (e as? TelegramException)?.timeout == true)
                delay(backoff(failures))
                return@repeat
            }
            for (u in updates) {
                val update = u.jsonObject
                offset = update["update_id"]!!.jsonPrimitive.long + 1
                submit(update)
            }
        }
    }

    /** Registers the webhook (again after failures) and checks it every minute for the monitoring page. */
    private suspend fun keepWebhook(secret: String) {
        val url = cfg.webhookUrl ?: (s.ctx.cfg.publicUrl.trimEnd('/') + TelegramConfig.WEBHOOK_PATH)
        var set = false
        var failures = 0
        while (true) {
            try {
                if (!set) {
                    api.call("setWebhook", buildJsonObject {
                        put("url", url); put("secret_token", secret)
                        putJsonArray("allowed_updates") { allowedUpdates(cfg).forEach { add(it) } }
                    })
                    set = true
                    log.info("Telegram webhook set to {}", url)
                }
                val info = api.call("getWebhookInfo", JsonObject(emptyMap())).jsonObject
                if (info["url"]?.jsonPrimitive?.content != url) set = false else bot.lastPollOk = s.ctx.now()
                failures = 0
                delay(60_000)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures++
                log.warn("Telegram webhook: ${e.message}")
                delay(backoff(failures))
            }
        }
    }

    companion object {
        /** Seconds Telegram holds getUpdates open (issue #160: shorter than the gateway's idle limits). */
        const val POLL_TIMEOUT = 25

        /**
         * Pause after the n-th failure in a row: 1 s, 2 s, 4 s… up to a minute. One lost request
         * (the gateway dropped it) costs a second, not five; only a run of failures backs off for long.
         */
        fun backoff(failures: Int): Long = (1_000L shl (failures - 1).coerceIn(0, 6)).coerceAtMost(60_000L)

        fun updateChatId(u: JsonObject): Long? {
            val msg = u["message"]?.jsonObject ?: u["callback_query"]?.jsonObject?.get("message")?.jsonObject
            msg?.get("chat")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
            u["callback_query"]?.jsonObject?.get("from")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
            u["widget_query"]?.jsonObject?.get("from")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
            u["my_chat_member"]?.jsonObject?.get("chat")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
            return null
        }
    }
}

/**
 * Updates of one chat run one after another, so a user's messages are answered in order; chats
 * don't wait for each other. Two guards against a slow Telegram (issue #160):
 *  - taps (callback queries) still waiting when a newer tap of the same chat arrives are skipped:
 *    only the latest screen is drawn, the skipped ones just get their answerCallbackQuery ([dropped]);
 *  - one update holds its chat for at most [stall]: if it is still waiting for Telegram after that,
 *    it finishes in the background and the next update of the chat starts.
 */
class ChatLanes(
    private val scope: CoroutineScope,
    private val stall: Duration,
    private val handle: suspend (JsonObject) -> Unit,
    private val dropped: suspend (JsonObject) -> Unit,
) {
    private class Lane {
        val queue = ArrayDeque<JsonObject>()
        var running = false
        var closed = false
    }

    private val lanes = ConcurrentHashMap<Long, Lane>()

    fun submit(chat: Long, update: JsonObject) {
        while (true) {
            val lane = lanes.computeIfAbsent(chat) { Lane() }
            val stale = mutableListOf<JsonObject>()
            val start = synchronized(lane) {
                if (lane.closed) null
                else {
                    if (isTap(update)) lane.queue.removeAll { old -> isTap(old).also { if (it) stale += old } }
                    lane.queue.addLast(update)
                    (!lane.running).also { lane.running = true }
                }
            } ?: continue
            for (old in stale) scope.launch { runCatching { dropped(old) } }
            if (start) scope.launch { drain(chat, lane) }
            return
        }
    }

    private suspend fun drain(chat: Long, lane: Lane) {
        while (true) {
            val next = synchronized(lane) {
                lane.queue.removeFirstOrNull() ?: run {
                    lane.running = false
                    lane.closed = true
                    lanes.remove(chat, lane)
                    null
                }
            } ?: return
            val job = scope.launch { handle(next) }
            withTimeoutOrNull(stall.toMillis()) { job.join() }
        }
    }

    private fun isTap(u: JsonObject) = u["callback_query"] != null
}
