package dev.jaganet.server

import com.sun.net.httpserver.HttpServer
import dev.jaganet.server.telegram.HttpTelegramApi
import dev.jaganet.server.telegram.TelegramBot
import dev.jaganet.server.telegram.TelegramConfig
import dev.jaganet.server.telegram.TelegramException
import dev.jaganet.server.telegram.TelegramRunner
import dev.jaganet.server.telegram.startTelegramBot
import dev.jaganet.server.telegram.webhookSecret
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A stand-in for api.telegram.org on localhost: answers the Bot API methods the bot uses and records
 * every call, so the real HTTP client, polling and webhook code run end to end without a real token.
 */
class StubBotApi(private val token: String) : AutoCloseable {
    val calls = CopyOnWriteArrayList<Pair<String, JsonObject>>()
    /** Updates the next getUpdates returns (then empty). */
    val pending = CopyOnWriteArrayList<JsonObject>()
    /** sendMessage answers 429 this many times first. */
    val tooMany = AtomicInteger(0)
    /** The next N requests of a method get no answer for [hangMs] (a stuck gateway). */
    val hang = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    @Volatile var hangMs = 5_000L
    /** getUpdates answers 502 this many times first. */
    val badGateway = AtomicInteger(0)
    /** When each call arrived (ms since the epoch), for timing checks. */
    val times = CopyOnWriteArrayList<Pair<String, Long>>()
    @Volatile var webhookUrl = ""
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val path = ex.requestURI.path
            val method = path.substringAfterLast('/')
            val body = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            val contentType = ex.requestHeaders.getFirst("Content-type").orEmpty()
            val params = if ("multipart/form-data" in contentType.lowercase()) formFields(body)
            else runCatching { Json.parseToJsonElement(body).jsonObject }.getOrDefault(JsonObject(emptyMap()))
            val (status, answer) = if (!path.startsWith("/bot$token/")) {
                401 to """{"ok":false,"error_code":401,"description":"Unauthorized"}"""
            } else {
                calls += method to params
                times += method to System.currentTimeMillis()
                if ((hang[method]?.getAndDecrement() ?: 0) > 0) Thread.sleep(hangMs)
                if (method == "getUpdates" && badGateway.getAndDecrement() > 0) {
                    val b = "<html>502</html>".toByteArray()
                    ex.sendResponseHeaders(502, b.size.toLong()); ex.responseBody.use { it.write(b) }
                    return@createContext
                }
                when (method) {
                    "getMe" -> 200 to """{"ok":true,"result":{"id":1,"is_bot":true,"username":"stub_bot"}}"""
                    "getUpdates" -> {
                        val list = pending.toList().also { pending.clear() }
                        200 to """{"ok":true,"result":[${list.joinToString(",")}]}"""
                    }
                    "sendMessage" -> if (tooMany.getAndDecrement() > 0) 429 to """{"ok":false,"error_code":429,"description":"Too Many Requests","parameters":{"retry_after":1}}"""
                    else 200 to """{"ok":true,"result":{"message_id":${calls.size}}}"""
                    "setWebhook" -> { webhookUrl = params["url"]!!.jsonPrimitive.content; 200 to """{"ok":true,"result":true}""" }
                    "getWebhookInfo" -> 200 to """{"ok":true,"result":{"url":"$webhookUrl"}}"""
                    else -> 200 to """{"ok":true,"result":true}"""
                }
            }
            val bytes = answer.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        // Requests in parallel, as a real server: a hung one must not hold the others.
        executor = java.util.concurrent.Executors.newCachedThreadPool()
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"
    fun sent(method: String) = calls.filter { it.first == method }.map { it.second }
    override fun close() = server.stop(0)
}

/** Text fields of a multipart Bot API upload. The file part follows them and is not a parameter. */
private fun formFields(raw: String): JsonObject {
    val map = linkedMapOf<String, JsonElement>()
    var i = 0
    while (i < raw.length) {
        val nameKey = raw.indexOf("name=\"", i)
        if (nameKey < 0) break
        val nameStart = nameKey + 6
        val nameEnd = raw.indexOf('"', nameStart)
        if (nameEnd < 0) break
        val headerEnd = raw.indexOf("\r\n\r\n", nameEnd)
        if (headerEnd < 0) break
        val header = raw.substring(nameEnd, headerEnd)
        val valueStart = headerEnd + 4
        val valueEnd = raw.indexOf("\r\n--", valueStart).let { if (it < 0) raw.length else it }
        if ("filename=" !in header) {
            val text = raw.substring(valueStart, valueEnd)
            map[raw.substring(nameStart, nameEnd)] = if (text.startsWith("{") || text.startsWith("[")) {
                runCatching { Json.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
            } else {
                JsonPrimitive(text)
            }
        }
        if ("filename=" in header) break
        i = valueEnd + 4
    }
    return JsonObject(map)
}

class TelegramTransportTest {
    private val token = "777:STUB-token"
    private val fast = dev.jaganet.server.telegram.TelegramTiming(
        call = java.time.Duration.ofSeconds(1), hedgeAfter = java.time.Duration.ofMillis(300), retryPause = java.time.Duration.ofMillis(50),
    )

    @Test fun `a slow edit gets a second request and the first answer wins`() = kotlinx.coroutines.runBlocking {
        StubBotApi(token).use { stub ->
            val api = HttpTelegramApi(token, TelegramConfig(apiUrl = stub.url), fast)
            stub.hang["editMessageText"] = AtomicInteger(1)
            val t0 = System.nanoTime()
            api.call("editMessageText", buildJsonObject { put("chat_id", 1); put("message_id", 2); put("text", "x") })
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ms < 900, "took $ms ms")
            assertEquals(2, stub.sent("editMessageText").size)
        }
    }

    @Test fun `a UI call gives up within its budget, and a message is never sent twice`() = kotlinx.coroutines.runBlocking {
        StubBotApi(token).use { stub ->
            val api = HttpTelegramApi(token, TelegramConfig(apiUrl = stub.url), fast)
            stub.hang["editMessageText"] = AtomicInteger(10)
            var t0 = System.nanoTime()
            val e = runCatching { api.call("editMessageText", buildJsonObject { put("chat_id", 1); put("message_id", 2); put("text", "x") }) }.exceptionOrNull()
            assertTrue(e is TelegramException && e.timeout, e.toString())
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000, "edit budget")

            stub.hang["sendMessage"] = AtomicInteger(10)
            t0 = System.nanoTime()
            val e2 = runCatching { api.call("sendMessage", buildJsonObject { put("chat_id", 1); put("text", "x") }) }.exceptionOrNull()
            assertTrue(e2 is TelegramException && e2.timeout, e2.toString())
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000, "send budget")
            assertEquals(1, stub.sent("sendMessage").size, "a timed-out message is not repeated")
        }
    }

    @Test fun `after a failed getUpdates the next one comes in about a second`() = harness {
        StubBotApi(token).use { stub ->
            val cfg = TelegramConfig(apiUrl = stub.url)
            val api = HttpTelegramApi(token, cfg, fast)
            val bot = TelegramBot(services, api)
            stub.badGateway.set(1)
            TelegramRunner(bot, api, cfg, services, pollTimeout = 0).run("unused", maxPolls = 2)
            val polls = stub.times.filter { it.first == "getUpdates" }.map { it.second }
            assertEquals(2, polls.size)
            val gap = polls[1] - polls[0]
            assertTrue(gap in 800..2_500, "retried after $gap ms")
            assertEquals(1, bot.metrics.snapshot().errors)
            assertEquals(1_000L, TelegramRunner.backoff(1))
            assertEquals(60_000L, TelegramRunner.backoff(20))
        }
    }

    @Test fun `long polling against a stub Bot API answers a user`() = harness {
        StubBotApi(token).use { stub ->
            val cfg = TelegramConfig(apiUrl = stub.url)
            val api = HttpTelegramApi(token, cfg)
            val bot = TelegramBot(services, api)
            stub.pending += tgMessage(33, "/start")
            TelegramRunner(bot, api, cfg, services).run("unused", maxPolls = 2)
            assertEquals("stub_bot", bot.username)
            assertTrue(stub.sent("deleteWebhook").isNotEmpty(), "a webhook left over would block polling")
            assertTrue(stub.sent("setMyCommands").isNotEmpty())
            val polled = stub.sent("getUpdates").first()["allowed_updates"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(listOf("message", "callback_query", "my_chat_member"), polled)
            // A new user: the welcome animation with the «Меню» keyboard, then the menu photo. No edits, no deletes.
            val welcome = stub.sent("sendAnimation")
            val menu = stub.sent("sendPhoto")
            assertEquals(1, welcome.size)
            assertEquals(1, menu.size)
            assertEquals("33", welcome[0]["chat_id"]!!.jsonPrimitive.content)
            assertEquals("33", menu[0]["chat_id"]!!.jsonPrimitive.content)
            assertTrue("Меню" in welcome[0]["reply_markup"].toString())
            assertTrue("Подключить VPN" !in welcome[0]["reply_markup"].toString())
            assertTrue("Подключить VPN" in menu[0]["reply_markup"].toString())
            assertTrue("\"pay\"" in menu[0]["reply_markup"].toString(), menu[0]["reply_markup"].toString())
            assertTrue(stub.sent("editMessageText").isEmpty() && stub.sent("editMessageCaption").isEmpty() && stub.sent("editMessageMedia").isEmpty() && stub.sent("deleteMessage").isEmpty())
            assertTrue(bot.lastPollOk != null)
        }
    }

    @Test fun `429 is retried after retry_after, other errors are reported`() = kotlinx.coroutines.runBlocking {
        StubBotApi(token).use { stub ->
            val api = HttpTelegramApi(token, TelegramConfig(apiUrl = stub.url))
            stub.tooMany.set(1)
            api.call("sendMessage", buildJsonObject { put("chat_id", 1); put("text", "x") })
            assertEquals(2, stub.sent("sendMessage").size)
            // A wrong token: an error with Telegram's code, and the token is not in the message.
            val e = runCatching { HttpTelegramApi("1:WRONG", TelegramConfig(apiUrl = stub.url)).call("getMe", JsonObject(emptyMap())) }.exceptionOrNull()
            assertTrue(e is TelegramException && e.code == 401, e.toString())
            assertTrue("WRONG" !in e.message.orEmpty())
        }
    }

    @Test fun `unreachable Telegram fails fast and the runner keeps retrying quietly`() = harness {
        val closed = ServerSocket(0).use { it.localPort }
        val cfg = TelegramConfig(apiUrl = "http://127.0.0.1:$closed")
        val api = HttpTelegramApi(token, cfg)
        val started = System.nanoTime()
        val e = runCatching { api.call("sendMessage", buildJsonObject { put("chat_id", 1); put("text", "x") }) }.exceptionOrNull()
        assertTrue(e is TelegramException && e.code == -1, e.toString())
        assertTrue((System.nanoTime() - started) / 1_000_000 < 15_000, "gave up in time")
        val bot = TelegramBot(services, api)
        try {
            withTimeout(3_000) { TelegramRunner(bot, api, cfg, services).run("unused") }
            fail("the runner returned")
        } catch (_: TimeoutCancellationException) {
            // Still retrying: nothing else escaped.
        }
        assertNull(bot.username)
        // The panel answers meanwhile.
        assertEquals(HttpStatusCode.OK, b.createClient {}.post("/v1/auth/email/start") { contentType(ContentType.Application.Json); setBody("""{"email":"x@example.com"}""") }.status)
    }

    @Test fun `webhook mode registers the webhook and takes updates only with the secret`() {
        StubBotApi(token).use { stub ->
            harness(mapOf("TELEGRAM_BOT_TOKEN" to token, "TELEGRAM_MODE" to "webhook", "TELEGRAM_API_URL" to stub.url, "PUBLIC_URL" to "https://vpn.example.com")) {
                b.application { startTelegramBot(services) }
                val raw = b.createClient {}
                val update = tgMessage(44, "/start").toString()
                val denied = raw.post("/telegram/webhook") { contentType(ContentType.Application.Json); setBody(update) }
                assertEquals(HttpStatusCode.Forbidden, denied.status)
                val wrong = raw.post("/telegram/webhook") { header("X-Telegram-Bot-Api-Secret-Token", "nope"); contentType(ContentType.Application.Json); setBody(update) }
                assertEquals(HttpStatusCode.Forbidden, wrong.status)
                val ok = raw.post("/telegram/webhook") { header("X-Telegram-Bot-Api-Secret-Token", webhookSecret(services)); contentType(ContentType.Application.Json); setBody(update) }
                assertEquals(HttpStatusCode.OK, ok.status)
                // Handled in the background: wait for the answer and the webhook registration.
                repeat(100) { if (stub.sent("sendAnimation").isEmpty() || stub.sent("setWebhook").isEmpty()) delay(100) }
                assertEquals("44", stub.sent("sendAnimation").first()["chat_id"]!!.jsonPrimitive.content)
                val set = stub.sent("setWebhook").single()
                assertEquals("https://vpn.example.com/telegram/webhook", set["url"]!!.jsonPrimitive.content)
                assertEquals(webhookSecret(services), set["secret_token"]!!.jsonPrimitive.content)
                assertEquals(listOf("message", "callback_query", "my_chat_member"), set["allowed_updates"]!!.jsonArray.map { it.jsonPrimitive.content })
                assertTrue(stub.sent("getUpdates").isEmpty())
                assertTrue(stub.calls.none { it.first == "getUpdates" })
            }
        }
    }
}
