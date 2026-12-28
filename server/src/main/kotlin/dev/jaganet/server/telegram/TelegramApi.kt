package dev.jaganet.server.telegram

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** A file sent with sendPhoto / sendAnimation / sendDocument / editMessageMedia. */
class Upload(val field: String, val fileName: String, val contentType: String, val bytes: ByteArray)

/** The Telegram Bot API calls the bot needs. Tests use a fake. */
interface TelegramApi {
    /** Calls [method] and returns its "result". */
    suspend fun call(method: String, params: JsonObject, upload: Upload? = null): JsonElement
}

/**
 * [code] is Telegram's error_code (403 = the user blocked the bot), 0 when there was no answer,
 * -1 when the connection could not be made (nothing was sent). [timeout]: no answer in time.
 * [retryAfter] is Telegram's wait in seconds on 429, when it sent one.
 */
open class TelegramException(
    message: String,
    val code: Int = 0,
    val timeout: Boolean = false,
    val retryAfter: Long? = null,
) : Exception(message) {
    /** The chat is gone for good: blocked, deleted, never started. Retrying won't help. */
    val chatGone get() = code == 403 || (code == 400 && "chat not found" in (message ?: ""))
}

/**
 * Marks work that nobody is waiting for (reminders, status cards, notices after a payment): it goes
 * through its own HTTP connections, a few at a time, so it never queues in front of a user's tap.
 */
object BackgroundWork : AbstractCoroutineContextElement(Key) {
    object Key : CoroutineContext.Key<BackgroundWork>
}

/**
 * Timeouts of the Bot API client (issue #160). The Bot API answers in well under a second; the
 * gateway in front of it sometimes takes 3-10 s or never answers. So: short timeouts, a second
 * identical request (a "hedge") when the first is slow and the method is safe to repeat, and no
 * multi-second pauses between attempts.
 */
data class TelegramTiming(
    /** One ordinary call (answer, edit, send without a file). */
    val call: Duration = Duration.ofSeconds(5),
    /** Calls that carry a file (a banner's first upload, a QR code). */
    val upload: Duration = Duration.ofSeconds(20),
    val connect: Duration = Duration.ofSeconds(3),
    /** A repeatable call still unanswered after this gets a second, parallel request. */
    val hedgeAfter: Duration = Duration.ofMillis(1200),
    /** Pause before the one retry after a failed connection or a 5xx. */
    val retryPause: Duration = Duration.ofMillis(250),
    /** getUpdates: its HTTP timeout is Telegram's long-poll timeout plus this. */
    val pollExtra: Duration = Duration.ofSeconds(10),
    /** Background calls running at the same time. */
    val backgroundParallel: Int = 2,
)

/**
 * Bot API over HTTPS. Never throws anything but [TelegramException] (or cancellation), so callers can
 * treat "Telegram is unreachable" as one ordinary case. The URL holds the token and never reaches
 * a log or an exception message.
 *
 * Three HTTP clients, so slow work never blocks fast work: one for long polling (getUpdates holds
 * its connection for up to [TelegramTiming.pollExtra] + 25 s), one for the user's taps, one for
 * [BackgroundWork]. HTTP/1.1 with keep-alive: a stalled connection then delays only its own request
 * (HTTP/2 would put every call on one connection, and one stall would hold them all).
 *
 * Retries: a call that could not connect (nothing was sent) or got a 5xx is tried once more after
 * [TelegramTiming.retryPause]; 429 waits retry_after when it is short (≤ 5 s); timeouts of methods
 * that are safe to repeat are covered by the hedge. Sending a message is never repeated after a
 * timeout: it may have arrived, and a duplicate is worse than a retry tap.
 */
class HttpTelegramApi(
    token: String,
    private val cfg: TelegramConfig = TelegramConfig(),
    private val timing: TelegramTiming = TelegramTiming(),
) : TelegramApi {
    private val base = "${cfg.apiUrl.trimEnd('/')}/bot$token/"

    private fun client(): HttpClient = HttpClient.newBuilder().connectTimeout(timing.connect).version(HttpClient.Version.HTTP_1_1).apply {
        cfg.proxy?.let { p ->
            val u = URI(if ("://" in p) p else "http://$p")
            proxy(ProxySelector.of(InetSocketAddress(u.host, if (u.port > 0) u.port else 8080)))
        }
    }.build()

    private val pollHttp = client()
    private val uiHttp = client()
    private val backgroundHttp = client()
    private val backgroundSlots = Semaphore(timing.backgroundParallel.coerceAtLeast(1))

    override suspend fun call(method: String, params: JsonObject, upload: Upload?): JsonElement {
        if (method == "getUpdates") {
            // Long polling waits up to its own timeout on Telegram's side. One attempt: the runner retries.
            val wait = params["timeout"]?.jsonPrimitive?.intOrNull ?: 0
            return once(pollHttp, method, params, upload, Duration.ofSeconds(wait.toLong()).plus(timing.pollExtra))
        }
        if (coroutineContext[BackgroundWork.Key] != null) {
            return backgroundSlots.withPermit { withRetry(backgroundHttp, method, params, upload) }
        }
        return withRetry(uiHttp, method, params, upload)
    }

    private suspend fun withRetry(http: HttpClient, method: String, params: JsonObject, upload: Upload?): JsonElement {
        var attempt = 0
        while (true) {
            attempt++
            try {
                return if (upload == null && method in REPEATABLE) hedged(http, method, params) else once(http, method, params, upload, timeoutFor(upload))
            } catch (e: TelegramException) {
                val retryAfter = (e as? RetryLater)?.seconds
                val retry = attempt < 2 && when {
                    retryAfter != null -> retryAfter <= 5
                    else -> e.code == -1 || e.code >= 500
                }
                if (!retry) throw e
                delay(if (retryAfter != null) retryAfter * 1_000L else timing.retryPause.toMillis())
            }
        }
    }

    private fun timeoutFor(upload: Upload?) = if (upload != null) timing.upload else timing.call

    /**
     * The request, and when it hasn't answered after [TelegramTiming.hedgeAfter] a second identical
     * one on another connection; the first success wins and the other is cancelled.
     */
    private suspend fun hedged(http: HttpClient, method: String, params: JsonObject): JsonElement = coroutineScope {
        val first = async { runCatching { once(http, method, params, null, timing.call) } }
        val early = withTimeoutOrNull(timing.hedgeAfter.toMillis()) { first.await() }
        if (early != null) return@coroutineScope early.getOrThrow()
        val second = async { runCatching { once(http, method, params, null, timing.call) } }
        val (winner, other) = select {
            first.onAwait { it to second }
            second.onAwait { it to first }
        }
        if (winner.isSuccess) {
            other.cancel()
            return@coroutineScope winner.getOrThrow()
        }
        // The faster one failed: the other may still succeed.
        val late = other.await()
        if (late.isSuccess) late.getOrThrow() else winner.getOrThrow()
    }

    private class RetryLater(message: String, val seconds: Long) : TelegramException(message, 429, retryAfter = seconds)

    private suspend fun once(http: HttpClient, method: String, params: JsonObject, upload: Upload?, timeout: Duration): JsonElement {
        val req = HttpRequest.newBuilder(URI.create(base + method)).timeout(timeout)
        if (upload == null) {
            req.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(params.toString()))
        } else {
            val boundary = "jaganet-" + UUID.randomUUID()
            req.header("Content-Type", "multipart/form-data; boundary=$boundary").POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, params, upload)))
        }
        val res = try {
            http.sendAsync(req.build(), HttpResponse.BodyHandlers.ofString()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never put the URL in the message: it holds the token.
            val connect = e is ConnectException || e is HttpConnectTimeoutException || e.cause is ConnectException || e.cause is HttpConnectTimeoutException
            val timedOut = !connect && (e is HttpTimeoutException || e.cause is HttpTimeoutException)
            throw TelegramException("$method: ${e.javaClass.simpleName}", if (connect) -1 else 0, timeout = timedOut || e is HttpConnectTimeoutException)
        }
        val body = runCatching { Json.parseToJsonElement(res.body()).jsonObject }.getOrNull()
            ?: throw TelegramException("$method: HTTP ${res.statusCode()}", res.statusCode())
        if (body["ok"]?.jsonPrimitive?.boolean != true) {
            val code = body["error_code"]?.jsonPrimitive?.intOrNull ?: res.statusCode()
            val description = "$method: ${body["description"]?.jsonPrimitive?.content}"
            val after = body["parameters"]?.jsonObject?.get("retry_after")?.jsonPrimitive?.longOrNull
            throw if (code == 429 && after != null) RetryLater(description, after) else TelegramException(description, code)
        }
        return body["result"]!!
    }

    private fun multipart(boundary: String, params: JsonObject, upload: Upload): ByteArray {
        val out = ByteArrayOutputStream()
        fun w(s: String) = out.write(s.toByteArray())
        for ((k, v) in params) {
            // Strings go as-is; objects (reply_markup, media) as JSON text.
            val text = if (v is JsonPrimitive && v.isString) v.content else v.toString()
            w("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$text\r\n")
        }
        w("--$boundary\r\nContent-Disposition: form-data; name=\"${upload.field}\"; filename=\"${upload.fileName}\"\r\nContent-Type: ${upload.contentType}\r\n\r\n")
        out.write(upload.bytes)
        w("\r\n--$boundary--\r\n")
        return out.toByteArray()
    }

    companion object {
        /** Methods where a second identical request does no harm: edits, answers, reads, settings. Sending is not among them. */
        val REPEATABLE = setOf(
            "answerCallbackQuery", "editMessageText", "editMessageCaption", "editMessageMedia", "editMessageReplyMarkup",
            "deleteMessage", "getMe", "getWebhookInfo", "setMyCommands", "setChatMenuButton", "deleteWebhook",
            "editMessageWidgetData", "answerWidgetQuery",
        )
    }
}
