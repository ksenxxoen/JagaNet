package dev.jaganet.server

import dev.jaganet.api.BillingSource
import dev.jaganet.api.CreateOrderReq
import dev.jaganet.api.DeviceInfo
import dev.jaganet.api.OrderStatus
import dev.jaganet.api.PairRedeemReq
import dev.jaganet.api.PlanId
import dev.jaganet.api.Platform
import dev.jaganet.server.services.Channel
import dev.jaganet.server.services.Keys
import dev.jaganet.server.telegram.TelegramApi
import dev.jaganet.server.telegram.TelegramBot
import dev.jaganet.server.telegram.Upload
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeysAndSalesTest {
    @Test fun `makes WireGuard key pairs like wg genkey and wg pubkey`() {
        // RFC 7748 section 6.1: Alice's private key and the public key it gives.
        val alice = HexFormat.of().parseHex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val fixed = object : SecureRandom() { override fun nextBytes(b: ByteArray) { alice.copyInto(b) } }
        val (priv, pub) = Keys.newKeyPair(fixed)
        val hex = { b64: String -> HexFormat.of().formatHex(java.util.Base64.getDecoder().decode(b64)) }
        assertEquals("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a", hex(priv))
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", hex(pub))
    }

    @Test fun `a website purchase activates Pro and delivers a VPN key that any app can import`() = harness {
        val a = signIn("web@example.com")
        val order = a.api.createOrder(CreateOrderReq(tariff(MONTH)))
        assertEquals(OrderStatus.PENDING, order.status)
        assertEquals("₽300.00", order.amount)
        assertTrue(order.checkoutUrl!!.endsWith("/pay/test/${order.id}"))
        assertEquals(PlanId.FREE, a.api.me().entitlement.plan)

        // The test checkout's "Pay" button.
        val pay = b.createClient { followRedirects = false }.post("/pay/test/${order.id}")
        assertEquals(HttpStatusCode.Found, pay.status)
        assertEquals(OrderStatus.PAID, a.api.order(order.id).status)
        val e = a.api.me().entitlement
        assertEquals(PlanId.PRO, e.plan)
        assertEquals(BillingSource.WEB, e.source)
        assertEquals(MONTH, e.tariffName)
        assertEquals(Instant.parse("2026-11-15T12:00:00Z"), Instant.parse(e.expiresAt))

        val key = a.api.keys().keys.single()
        assertEquals("amneziawg", key.protocol)
        val conf = b.client.get(key.configUrl.removePrefix(cfg.publicUrl)).bodyAsText()
        assertTrue(conf.startsWith("[Interface]\nPrivateKey = "), conf)
        assertTrue("Jc = 5" in conf && "S1 = 86" in conf && "Endpoint = n1:51821" in conf, conf)
        val png = b.client.get(key.qrUrl.removePrefix(cfg.publicUrl)).bodyAsBytes()
        assertEquals(listOf(0x89, 'P'.code, 'N'.code, 'G'.code), png.take(4).map { it.toInt() and 0xFF })
        assertTrue("Как подключиться" in b.client.get(key.pageUrl.removePrefix(cfg.publicUrl)).bodyAsText())
        assertTrue("So verbindest du dich" in b.client.get(key.pageUrl.removePrefix(cfg.publicUrl) + "?lang=de").bodyAsText())

        // The key is a device of the user, with its own peer on the node.
        assertTrue(a.api.devices().devices.any { it.id == key.id && it.tunnelAddress != null })

        // Paying the same order twice does nothing; a second order stacks after the first.
        assertNull(services.payments.markPaid(order.id))
        buy(a.api, MONTH)
        assertEquals(Instant.parse("2026-12-15T12:00:00Z"), Instant.parse(a.api.me().entitlement.expiresAt))
        assertEquals(1, a.api.keys().keys.size)

        // Deleting the key kills its link.
        a.api.deleteKey(key.id)
        assertEquals(HttpStatusCode.NotFound, b.client.get(key.configUrl.removePrefix(cfg.publicUrl)).status)
    }

    @Test fun `orders are private to their buyer`() = harness {
        val a = signIn("a@example.com")
        val o = a.api.createOrder(CreateOrderReq(tariff(YEAR)))
        assertEquals("NOT_FOUND", code { signIn("b@example.com").api.order(o.id) })
    }

    @Test fun `the Telegram bot sells Pro and sends the key to the chat`() = harness {
        val tg = FakeTelegram()
        val bot = TelegramBot(services, tg)
        services.bot = bot

        bot.handle(message(chat = 42, text = "/start"))
        assertTrue("\"pay\"" in tg.lastScreen()["reply_markup"].toString(), tg.lastScreen().toString())
        assertTrue("Настройки" in tg.lastScreen()["reply_markup"].toString())
        bot.handle(callback(chat = 42, data = "pay", messageId = 100, photo = true))
        val menu = tg.lastScreen()
        assertEquals(42L, menu["chat_id"]!!.jsonPrimitive.content.toLong())
        val year = tariff(YEAR)
        assertTrue("buy:$year" in menu["reply_markup"].toString())
        assertTrue("Pro на год\n12 месяцев, 5 устройств, безлимитный трафик" in menu.screenText())

        bot.handle(callback(chat = 42, data = "buy:$year", messageId = 100, photo = true))
        val payUrl = tg.lastScreen()["reply_markup"]!!.jsonObject["inline_keyboard"]!!.jsonArray[0].jsonArray[0].jsonObject["url"]!!.jsonPrimitive.content
        val orderId = payUrl.substringAfterLast('/').substringBefore('?')

        val paid = services.payments.markPaid(orderId)!!
        assertEquals(Channel.TELEGRAM, paid.channel)
        val keyFiles = tg.uploads.filter { it.fileName == "jaganet-key.png" || it.fileName == Keys.CONFIG_FILE }
        assertEquals(listOf("photo", "document"), keyFiles.map { it.field })
        assertTrue(String(keyFiles.last().bytes).startsWith("[Interface]"))
        assertTrue("Pro действует до" in tg.sent("sendPhoto").last()["caption"]!!.jsonPrimitive.content)

        // "Get the app" hands out a device code that signs the app into the same account.
        bot.handle(callback(chat = 42, data = "app", messageId = 100, photo = true))
        val code = Regex("\\b\\d{6}\\b").find(tg.lastScreen().screenText())!!.value
        val s = client().redeemPairing(PairRedeemReq(code, DeviceInfo("Phone", Platform.ANDROID)))
        assertEquals("tg42@telegram.invalid", s.user.email)
        assertEquals(PlanId.PRO, client(s.token).me().entitlement.plan)

        // Same Telegram user → same account; /key resends the existing key.
        val documents = tg.uploads.count { it.field == "document" }
        bot.handle(message(chat = 42, text = "/key"))
        assertEquals(documents + 1, tg.uploads.count { it.field == "document" })
        assertEquals(1, client(s.token).keys().keys.size)
    }

    @Test fun `the bot speaks Russian by default and switches language`() = harness {
        val tg = FakeTelegram()
        val bot = TelegramBot(services, tg)
        bot.handle(message(chat = 9, text = "/pay"))
        val ruMenu = tg.lastScreen()["reply_markup"].toString()
        assertTrue("Pro на год за 2\u00A0500 ₽" in ruMenu, ruMenu)
        bot.handle(callback(chat = 9, data = "lang:de", messageId = 100, photo = true))
        val menuId = tg.lastScreen()["message_id"]!!.jsonPrimitive.content.toLong()
        bot.handle(callback(chat = 9, data = "pay", messageId = menuId, photo = true))
        val deMenu = tg.lastScreen()["reply_markup"].toString()
        assertTrue("Pro на год für 48,00 €" in deMenu, deMenu)
        bot.handle(message(chat = 9, text = "/status"))
        assertEquals("Unbefristet\nGeräte 0 von 1", tg.lastScreen().screenText())
    }

    @Test fun `API errors come in the requested language`() = harness {
        val ru = dev.jaganet.api.ApiClient("", b.createClient {}, { null }, lang = { "ru" })
        val de = dev.jaganet.api.ApiClient("", b.createClient {}, { null }, lang = { "de" })
        suspend fun msg(c: dev.jaganet.api.ApiClient) =
            runCatching { c.verifyEmail(dev.jaganet.api.EmailVerifyReq("x@example.com", "123456", DeviceInfo("p", Platform.IOS))) }.exceptionOrNull()!!.message
        assertEquals("Срок действия кода истёк, запросите новый", msg(ru))
        assertEquals("Der Code ist abgelaufen, fordere einen neuen an", msg(de))
        // Prices follow the language: rubles for Russian, euros for German.
        assertEquals(listOf("RUB" to 250_000L), ru.plans().tariffs.filter { it.name == YEAR }.map { it.currency to it.priceMinor })
        assertEquals(listOf("EUR" to 4_800L), de.plans().tariffs.filter { it.name == YEAR }.map { it.currency to it.priceMinor })
    }

    @Test fun `the bot asks free users to buy before giving a key`() = harness {
        val tg = FakeTelegram()
        val bot = TelegramBot(services, tg)
        bot.handle(message(chat = 7, text = "/key"))
        assertTrue("buy:" in tg.lastScreen()["reply_markup"].toString())
        assertTrue(tg.uploads.isEmpty())
    }
}

private fun from(id: Long) = buildJsonObject { put("id", id); put("is_bot", false); put("first_name", "T") }

private fun message(chat: Long, text: String) = buildJsonObject {
    put("update_id", 1)
    putJsonObject("message") {
        put("message_id", 1); put("from", from(chat)); putJsonObject("chat") { put("id", chat) }; put("text", text)
    }
}

private fun callback(chat: Long, data: String, messageId: Long = 2, photo: Boolean = false) = buildJsonObject {
    put("update_id", 2)
    putJsonObject("callback_query") {
        put("id", "q1"); put("from", from(chat)); put("data", data)
        putJsonObject("message") {
            put("message_id", messageId); putJsonObject("chat") { put("id", chat) }
            if (photo) putJsonObject("photo") { put("file_id", "x") }
        }
    }
}

class FakeTelegram : TelegramApi {
    val calls = mutableListOf<Pair<String, JsonObject>>()
    val uploads = mutableListOf<Upload>()
    private var next = 100L
    fun sent(method: String) = calls.filter { it.first == method }.map { it.second }
    fun lastScreen(): JsonObject = calls.last {
        val edit = it.first == "editMessageText" || it.first == "editMessageCaption" || it.first == "editMessageMedia"
        val send = it.first == "sendMessage" || it.first == "sendPhoto" || it.first == "sendAnimation"
        edit || (send && it.second.buttons().isNotEmpty())
    }.second

    override suspend fun call(method: String, params: JsonObject, upload: Upload?): JsonElement {
        calls += method to params
        upload?.let(uploads::add)
        return when (method) {
            "getMe" -> buildJsonObject { put("username", "jaganet_test_bot") }
            "sendMessage", "sendPhoto", "sendDocument", "sendWidget" -> buildJsonObject { put("message_id", next++) }
            else -> JsonObject(emptyMap())
        }
    }
}

