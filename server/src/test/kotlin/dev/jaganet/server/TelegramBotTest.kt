package dev.jaganet.server

import dev.jaganet.api.DeviceInfo
import dev.jaganet.api.DurationUnit
import dev.jaganet.api.Format
import dev.jaganet.api.LinkLoginReq
import dev.jaganet.api.Platform
import dev.jaganet.api.Protocols
import dev.jaganet.api.TariffReq
import dev.jaganet.api.TunnelProvisionReq
import dev.jaganet.api.Vless
import dev.jaganet.api.WireGuard
import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.db.Jsonb
import dev.jaganet.server.telegram.StartPayload
import dev.jaganet.server.telegram.TelegramAccounts
import dev.jaganet.server.telegram.TelegramApi
import dev.jaganet.server.telegram.TelegramBot
import dev.jaganet.server.telegram.TelegramException
import dev.jaganet.server.telegram.Upload
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.long
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import dev.jaganet.server.telegram.TelegramConfig
import dev.jaganet.server.telegram.TelegramRunner
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The text of a message or screen: its text, its caption, or the caption of its new picture. */
fun JsonObject.screenText(): String =
    (this["text"] ?: this["caption"] ?: this["media"]?.jsonObject?.get("caption"))?.jsonPrimitive?.content.orEmpty()

/**
 * A fake Bot API that numbers sent messages (support needs message ids) and can play "Telegram is down".
 * Pictures sent with a file get a file_id back ("fid-<n>"), as Telegram does. [delays] makes a method
 * slow (milliseconds, a real suspension), to measure what waits for what.
 */
class NumberedTelegram : TelegramApi {
    val calls = java.util.concurrent.CopyOnWriteArrayList<Pair<String, JsonObject>>()
    val uploads = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Upload>>()
    @Volatile var down = false
    /** Errors to throw for one method (sendWidget, editMessageWidgetData…), as Telegram would answer. */
    val fail = java.util.concurrent.ConcurrentHashMap<String, TelegramException>()
    /** Errors to throw once, then the method works again. */
    val failOnce = java.util.concurrent.ConcurrentHashMap<String, TelegramException>()
    /** Errors for every call whose chat_id is this chat. */
    val failChat = java.util.concurrent.ConcurrentHashMap<Long, TelegramException>()
    /** Errors for the next call whose chat_id is this chat. */
    val failOnceChat = java.util.concurrent.ConcurrentHashMap<Long, TelegramException>()
    /** Messages that copyMessage can no longer find, keyed as "chatId:messageId". */
    val goneMessages = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Milliseconds a method takes; "*" for every method. */
    val delays = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val next = java.util.concurrent.atomic.AtomicLong(100L)
    fun sent(method: String) = calls.filter { it.first == method }.map { it.second }
    fun texts(chat: Long) = calls.filter { it.first in SCREENS && it.second["chat_id"]!!.jsonPrimitive.content == chat.toString() }
        .map { it.second.screenText() }

    /** The last visible navigation screen (an edit, or a new message or picture with inline buttons). */
    fun lastScreen(): JsonObject = calls.last { it.first in EDITS || (it.first in SENDS && it.second.buttons().isNotEmpty()) }.second

    /** Message id the fake API would have returned for the last [method] call. */
    fun lastMessageId(method: String): Long {
        val allocate = ALLOCATE
        var next = 100L
        var found: Long? = null
        for ((m, _) in calls) if (m in allocate) {
            if (m == method) found = next
            next++
        }
        return found ?: error("no $method call")
    }

    /** The message that installed the persistent reply keyboard (the welcome animation, or a text message). */
    fun replyKeyboard(): JsonObject = calls.last { it.second.replyButtons().isNotEmpty() }.second

    /** Id of the last screen sent with inline buttons (a photo, an animation, or a text message). */
    fun screenId(): Long {
        var next = 100L
        var found: Long? = null
        for ((m, p) in calls) if (m in ALLOCATE) {
            if (m in SENDS && p.buttons().isNotEmpty()) found = next
            next++
        }
        return found ?: error("no screen with buttons")
    }

    override suspend fun call(method: String, params: JsonObject, upload: Upload?): JsonElement {
        (delays[method] ?: delays["*"])?.let { kotlinx.coroutines.delay(it) }
        if (down) throw TelegramException("$method: ConnectException", -1)
        calls += method to params
        fail[method]?.let { throw it }
        failOnce.remove(method)?.let { throw it }
        params["chat_id"]?.jsonPrimitive?.content?.toLongOrNull()?.let { chat ->
            failChat[chat]?.let { throw it }
            failOnceChat.remove(chat)?.let { throw it }
        }
        if (method == "copyMessage") {
            val from = params["from_chat_id"]?.jsonPrimitive?.content
            val mid = params["message_id"]?.jsonPrimitive?.content
            if (from != null && mid != null && "$from:$mid" in goneMessages) {
                throw TelegramException("copyMessage: Bad Request: message to copy not found", 400)
            }
        }
        upload?.let { uploads += method to it }
        return when (method) {
            "getMe" -> buildJsonObject { put("username", "boop_test_bot") }
            in ALLOCATE -> buildJsonObject {
                val id = next.getAndIncrement()
                put("message_id", id)
                if (upload != null && method == "sendPhoto") putJsonArray("photo") { addJsonObject { put("file_id", "fid-small-$id") }; addJsonObject { put("file_id", "fid-$id") } }
                if (upload != null && method == "sendAnimation") putJsonObject("animation") { put("file_id", "fid-$id") }
            }
            "editMessageMedia" -> buildJsonObject {
                put("message_id", params["message_id"]!!.jsonPrimitive.long)
                if (upload != null) putJsonArray("photo") { addJsonObject { put("file_id", "fid-edit-${next.getAndIncrement()}") } }
            }
            else -> JsonObject(emptyMap())
        }
    }

    companion object {
        val SENDS = setOf("sendMessage", "sendPhoto", "sendAnimation")
        val EDITS = setOf("editMessageText", "editMessageCaption", "editMessageMedia")
        val SCREENS = SENDS + EDITS
        val ALLOCATE = setOf("sendMessage", "sendPhoto", "sendAnimation", "sendDocument", "sendWidget", "forwardMessage", "copyMessage")
    }
}

private fun from(id: Long, username: String? = null) = buildJsonObject {
    put("id", id); put("is_bot", false); put("first_name", "T"); username?.let { put("username", it) }
}

private var updateId = 1L

fun tgMessage(chat: Long, text: String, fromId: Long = chat, messageId: Long = 1, replyTo: Long? = null, type: String = "private") = buildJsonObject {
    put("update_id", updateId++)
    putJsonObject("message") {
        put("message_id", messageId); put("from", from(fromId)); putJsonObject("chat") { put("id", chat); put("type", type) }; put("text", text)
        replyTo?.let { putJsonObject("reply_to_message") { put("message_id", it) } }
    }
}

/** my_chat_member: [status] is the bot's new status in [chat] (`kicked` = the user blocked or stopped the bot). */
fun tgMyChatMember(chat: Long, status: String, type: String = "private") = buildJsonObject {
    put("update_id", updateId++)
    putJsonObject("my_chat_member") {
        putJsonObject("chat") { put("id", chat); put("type", type) }
        put("from", from(if (chat > 0) chat else 1))
        put("date", 1)
        putJsonObject("old_chat_member") { put("status", "member") }
        putJsonObject("new_chat_member") { put("status", status) }
    }
}

fun tgPhoto(chat: Long, caption: String? = null, messageId: Long = 1) = buildJsonObject {
    put("update_id", updateId++)
    putJsonObject("message") {
        put("message_id", messageId); put("from", from(chat)); putJsonObject("chat") { put("id", chat); put("type", "private") }
        putJsonArray("photo") { addJsonObject { put("file_id", "pic") } }
        caption?.let { put("caption", it) }
    }
}

fun tgCallback(chat: Long, data: String, messageId: Long = 2, photo: Boolean = false) = buildJsonObject {
    put("update_id", updateId++)
    putJsonObject("callback_query") {
        put("id", "q$updateId"); put("from", from(chat)); put("data", data)
        putJsonObject("message") {
            put("message_id", messageId); putJsonObject("chat") { put("id", chat); put("type", "private") }
            if (photo) putJsonArray("photo") { addJsonObject { put("file_id", "x") } }
        }
    }
}

/** Every inline button of the last message: text to callback data, URL, mini app URL or the text it copies. */
fun JsonObject.buttons(): List<Pair<String, String>> =
    (this["reply_markup"]?.jsonObject?.get("inline_keyboard")?.jsonArray ?: emptyList()).flatMap { it.jsonArray }.map { b ->
        val o = b.jsonObject
        o["text"]!!.jsonPrimitive.content to (o["callback_data"] ?: o["url"] ?: o["web_app"]?.jsonObject?.get("url") ?: o["copy_text"]?.jsonObject?.get("text"))!!.jsonPrimitive.content
    }

/** Labels of a persistent reply keyboard, or an empty list when the message has none. */
fun JsonObject.replyButtons(): List<String> =
    (this["reply_markup"]?.jsonObject?.get("keyboard")?.jsonArray ?: emptyList()).flatMap { it.jsonArray }.map {
        it.jsonObject["text"]!!.jsonPrimitive.content
    }

/** Inline buttons as sent, including fields the text/action pair drops. */
fun JsonObject.inlineButtons(): List<JsonObject> =
    (this["reply_markup"]?.jsonObject?.get("inline_keyboard")?.jsonArray ?: emptyList()).flatMap { it.jsonArray }.map { it.jsonObject }

/** Reply-keyboard buttons as sent. */
fun JsonObject.replyButtonObjects(): List<JsonObject> =
    (this["reply_markup"]?.jsonObject?.get("keyboard")?.jsonArray ?: emptyList()).flatMap { it.jsonArray }.map { it.jsonObject }

/** The last outgoing message that carries inline buttons (the main menu, not the «Меню» keyboard installer). */
fun List<JsonObject>.lastInline(): JsonObject = last { it.buttons().isNotEmpty() }

/** The last outgoing message that installs the persistent reply keyboard. */
fun List<JsonObject>.lastReply(): JsonObject = last { it.replyButtons().isNotEmpty() }

class TelegramBotTest {
    private val token = "123456:TEST-token"
    private val web = DeviceInfo("Website", Platform.OTHER)

    private fun Harness.bot(tg: TelegramApi) = TelegramBot(services, tg).also { services.bot = it; it.username = "boop_test_bot" }

    private suspend fun Harness.userIdOfTelegram(tgId: Long) = ctx.db.run { it.one("SELECT id FROM users WHERE telegram_id=?", tgId)?.str("id") }
    private suspend fun Harness.count(q: String, vararg a: Any?) = ctx.db.run { it.one(q, *a)!!.int("n") }

    private fun widget(fields: Map<String, String>, botToken: String = token): Map<String, String> {
        val check = fields.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }
        return fields + ("hash" to TelegramAccounts.widgetHash(check, botToken))
    }

    private suspend fun Harness.postWidget(fields: Map<String, String>, ref: String? = null) = b.createClient {}.post("/v1/auth/telegram") {
        contentType(ContentType.Application.Json)
        setBody(buildJsonObject {
            putJsonObject("auth") { for ((k, v) in fields) if (k == "id" || k == "auth_date") put(k, v.toLong()) else put(k, v) }
            ref?.let { put("referralCode", it) }
        }.toString())
    }

    /* ---------------- Login Widget ---------------- */

    @Test fun `Login Widget signature matches Telegram's algorithm`() {
        // Vector computed independently (Python hmac/hashlib) for the same data.
        val f = mapOf("id" to "424242", "first_name" to "Ivan", "username" to "ivan_tg", "auth_date" to "1792065600")
        assertEquals("998a53d347a64291ce64160b31ad8c8eba1c62411acbc58163ccce039a815783", TelegramAccounts.widgetHash(f.toSortedMap().entries.joinToString("\n") { "${it.key}=${it.value}" }, token))
        val now = Instant.ofEpochSecond(1792065600)
        val signed = f + ("hash" to "998a53d347a64291ce64160b31ad8c8eba1c62411acbc58163ccce039a815783")
        assertEquals(424242L, TelegramAccounts.verifyWidget(signed, token, now))
        // Wrong signature, changed field, other bot, no hash: refused.
        assertNull(TelegramAccounts.verifyWidget(signed + ("hash" to "0".repeat(64)), token, now))
        assertNull(TelegramAccounts.verifyWidget(signed + ("username" to "someone_else"), token, now))
        assertNull(TelegramAccounts.verifyWidget(signed, "654321:OTHER", now))
        assertNull(TelegramAccounts.verifyWidget(f, token, now))
        // auth_date: too old or from the future.
        assertNull(TelegramAccounts.verifyWidget(signed, token, now.plus(Duration.ofHours(2))))
        assertNull(TelegramAccounts.verifyWidget(signed, token, now.minus(Duration.ofMinutes(5))))
        assertEquals(424242L, TelegramAccounts.verifyWidget(signed, token, now.plus(Duration.ofMinutes(59))))
    }

    @Test fun `website sign-in with the Login Widget, and refusal with a bad signature`() = harness(mapOf("TELEGRAM_BOT_TOKEN" to token)) {
        val auth = mapOf("id" to "555", "first_name" to "Ann", "username" to "ann", "auth_date" to clock.epochSecond.toString())
        val ok = postWidget(widget(auth))
        assertEquals(HttpStatusCode.OK, ok.status, ok.bodyAsText())
        val tokenA = Json.parseToJsonElement(ok.bodyAsText()).jsonObject["token"]!!.jsonPrimitive.content
        assertEquals("tg555@telegram.invalid", client(tokenA).me().user.email)
        val names = ctx.db.run { it.one("SELECT tg_username, tg_first_name, tg_last_name FROM users WHERE telegram_id=555") }!!
        assertEquals("ann", names.str("tg_username"))
        assertEquals("Ann", names.str("tg_first_name"))
        assertNull(names.strOrNull("tg_last_name"))
        // Again: same account, no duplicate; an updated name is stored.
        assertEquals(HttpStatusCode.OK, postWidget(widget(auth + ("first_name" to "Anna") + ("last_name" to "Petrova"))).status)
        assertEquals(1, count("SELECT count(*)::int AS n FROM users WHERE telegram_id=555"))
        val updated = ctx.db.run { it.one("SELECT tg_first_name, tg_last_name FROM users WHERE telegram_id=555") }!!
        assertEquals("Anna", updated.str("tg_first_name"))
        assertEquals("Petrova", updated.str("tg_last_name"))

        val forged = postWidget(widget(auth, "999:attacker-bot"))
        assertEquals(HttpStatusCode.BadRequest, forged.status)
        assertTrue("INVALID_CODE" in forged.bodyAsText())
        val tampered = postWidget(widget(auth) + ("id" to "556"))
        assertEquals(HttpStatusCode.BadRequest, tampered.status)
        assertNull(userIdOfTelegram(556))
        val stale = postWidget(widget(auth + ("auth_date" to (clock.epochSecond - 7200).toString())))
        assertEquals(HttpStatusCode.BadRequest, stale.status)
    }

    @Test fun `widget sign-in is off without a bot token`() = harness {
        val r = postWidget(widget(mapOf("id" to "1", "auth_date" to clock.epochSecond.toString())))
        assertEquals(HttpStatusCode.NotFound, r.status)
    }

    /* ---------------- one-time login links ---------------- */

    @Test fun `the bot's website sign-in link works once and expires in 10 minutes`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(31, "/start login"))
        val url = tg.lastScreen().buttons().first().second
        assertTrue("#/login?token=" in url, url)
        val tokenA = url.substringAfter("token=")
        assertEquals("tg31@telegram.invalid", client().redeemLoginLink(LinkLoginReq(tokenA, web)).user.email)
        assertEquals("INVALID_CODE", code { client().redeemLoginLink(LinkLoginReq(tokenA, web)) })

        bot.handle(tgCallback(31, "login", messageId = tg.lastMessageId("sendMessage")))
        val tokenB = tg.lastScreen().buttons().first().second.substringAfter("token=")
        clock = clock.plus(Duration.ofMinutes(11))
        assertEquals("INVALID_CODE", code { client().redeemLoginLink(LinkLoginReq(tokenB, web)) })
    }

    /* ---------------- linking an e-mail account ---------------- */

    private suspend fun Harness.linkUrl(sessionToken: String): String {
        val r = b.createClient {}.post("/v1/telegram/link") { header("Authorization", "Bearer $sessionToken") }
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        return Json.parseToJsonElement(r.bodyAsText()).jsonObject["url"]!!.jsonPrimitive.content
    }

    @Test fun `Telegram links to an existing e-mail account without a duplicate`() = harness(mapOf("TELEGRAM_BOT_TOKEN" to token)) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val mail = signIn("ivan@example.com")
        // The person used the bot before: it made an empty Telegram account.
        bot.handle(tgMessage(77, "/start"))
        val placeholder = userIdOfTelegram(77)!!

        val url = linkUrl(mail.session.token)
        assertTrue(url.startsWith("https://t.me/boop_test_bot?start=link_"), url)
        bot.handle(tgMessage(77, "/start " + url.substringAfter("start=")))
        assertTrue("ivan@example.com" in tg.texts(77).last(), tg.texts(77).last())
        assertEquals(mail.session.user.id, userIdOfTelegram(77))
        assertEquals(1, count("SELECT count(*)::int AS n FROM users WHERE telegram_id=77"))
        assertEquals(0, count("SELECT count(*)::int AS n FROM users WHERE id=?::uuid", placeholder))

        // The bot and the Login Widget now open the e-mail account.
        bot.handle(tgMessage(77, "/login"))
        val t = tg.lastScreen().buttons().first().second.substringAfter("token=")
        assertEquals("ivan@example.com", client().redeemLoginLink(LinkLoginReq(t, web)).user.email)
        val w = postWidget(widget(mapOf("id" to "77", "auth_date" to clock.epochSecond.toString())))
        assertTrue("ivan@example.com" in w.bodyAsText())

        // The code works once.
        bot.handle(tgMessage(78, "/start " + url.substringAfter("start=")))
        assertTrue("использована или устарела" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
        assertEquals(mail.session.user.id, userIdOfTelegram(77))

        // Status for the website, then unlink.
        val raw = b.createClient {}
        val st = Json.parseToJsonElement(raw.get("/v1/telegram") { header("Authorization", "Bearer ${mail.session.token}") }.bodyAsText()).jsonObject
        assertEquals("true", st["linked"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, raw.delete("/v1/telegram/link") { header("Authorization", "Bearer ${mail.session.token}") }.status)
        assertNull(userIdOfTelegram(77))
    }

    @Test fun `linking refuses to swallow a Telegram account with purchases`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(88, "/start"))
        val tgUser = userIdOfTelegram(88)!!
        // Bought in the bot.
        services.payments.markPaid(services.payments.create(tgUser, tariff(MONTH), dev.jaganet.server.services.Channel.TELEGRAM).id)
        val mail = signIn("petr@example.com")
        bot.handle(tgMessage(88, "/start " + linkUrl(mail.session.token).substringAfter("start=")))
        assertTrue("свой аккаунт с подпиской" in tg.texts(88).last(), tg.texts(88).last())
        assertEquals(tgUser, userIdOfTelegram(88))
        assertEquals(2, count("SELECT count(*)::int AS n FROM users WHERE email IN ('petr@example.com','tg88@telegram.invalid')"))

        // A Telegram-only account can't unlink: it has nothing else to sign in with.
        bot.handle(tgMessage(88, "/login"))
        val s = client().redeemLoginLink(LinkLoginReq(tg.lastScreen().buttons().first().second.substringAfter("token="), web))
        assertEquals(HttpStatusCode.BadRequest, b.createClient {}.delete("/v1/telegram/link") { header("Authorization", "Bearer ${s.token}") }.status)
    }

    @Test fun `an account with another Telegram is not relinked`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val mail = signIn("olga@example.com")
        bot.handle(tgMessage(91, "/start " + linkUrl(mail.session.token).substringAfter("start=")))
        assertEquals(mail.session.user.id, userIdOfTelegram(91))
        bot.handle(tgMessage(92, "/start " + linkUrl(mail.session.token).substringAfter("start=")))
        assertEquals(mail.session.user.id, userIdOfTelegram(91))
        assertNotNull(userIdOfTelegram(92)).also { assertTrue(it != mail.session.user.id) }
    }

    /* ---------------- referral groundwork ---------------- */

    @Test fun `start ref_ remembers who invited`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val inviter = signIn("inviter@example.com")
        val code = services.referrals.stats(inviter.session.user.id, dev.jaganet.api.ReferralPeriod.D30).links.first { it.main }.code
        bot.handle(tgMessage(61, "/start ref_$code"))
        val row = ctx.db.run { it.one("SELECT referred_by::text AS r, tg_start_ref FROM users WHERE telegram_id=61") }!!
        assertEquals(inviter.session.user.id, row.str("r"))
        assertEquals(code, row.str("tg_start_ref"))
        // An unknown code is kept raw for later; a second /start changes nothing.
        bot.handle(tgMessage(62, "/start ref_nosuch-code"))
        assertEquals("NOSUCH-CODE", ctx.db.run { it.one("SELECT tg_start_ref FROM users WHERE telegram_id=62") }!!.str("tg_start_ref"))
        bot.handle(tgMessage(61, "/start ref_OTHER"))
        assertEquals(code, ctx.db.run { it.one("SELECT tg_start_ref FROM users WHERE telegram_id=61") }!!.str("tg_start_ref"))

        assertEquals("ABC", StartPayload.referral("ref_ABC"))
        assertEquals("ABC", StartPayload.referral("ABC"))
        assertNull(StartPayload.referral("login"))
        assertNull(StartPayload.referral("link_xyz"))
        assertNull(StartPayload.referral("ref_a b"))
    }

    @Test fun `a user blocked in the admin gets only support in the bot`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(71, "/start"))
        val id = userIdOfTelegram(71)!!
        ctx.db.run { it.exec("UPDATE users SET blocked_at=now(), blocked_reason='test' WHERE id=?::uuid", id) }
        tg.calls.clear()
        bot.handle(tgMessage(71, "/keys"))
        bot.handle(tgCallback(71, "pay"))
        val texts = tg.texts(71)
        assertEquals(2, texts.size)
        assertTrue(texts.all { it.startsWith("Аккаунт заблокирован") || it.startsWith("This account is blocked") }, texts.toString())
        assertTrue(tg.sent("sendPhoto").isEmpty())
        // Support still works: the button opens the support account prompt.
        tg.calls.clear()
        bot.handle(tgCallback(71, "support"))
        assertTrue(tg.texts(71).none { it.startsWith("Аккаунт заблокирован") })
        assertTrue("@BoopVPN_Sup" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
        assertTrue("https://t.me/BoopVPN_Sup" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
    }

    /* ---------------- keys and devices ---------------- */

    private val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"

    private suspend fun Harness.vlessNode() = ctx.db.run {
        val settings = Vless.NodeSettings(host = "fi1.vpn.example.com", publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = "fi1.vpn.example.com", transports = listOf(Vless.Transport("tcp", 443)))
        it.exec(
            "INSERT INTO servers (id, name, city, country_code, subnet, protocols, max_peers) VALUES ('v1','VLESS v1','Helsinki','FI','10.9.0.0/16',?,5)",
            Jsonb("""{"vless":${Protocols.encode(settings)}}"""),
        )
    }

    @Test fun `Connect VPN shows the subscription link with copy and QR buttons, app tips and no server names`() = harness {
        vlessNode()
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(41, "/keys"))
        val token = ctx.db.run { it.one("SELECT k.link_token FROM vless_keys k JOIN users u ON u.id = k.user_id WHERE u.telegram_id=41") }!!.str("link_token")
        // The QR code only when asked. The connect screen's banner is a JPEG, not that PNG.
        assertTrue(tg.uploads.none { it.second.contentType == "image/png" })
        val screen = tg.lastScreen()
        val text = screen.screenText()
        assertTrue("/k/$token/vless" in text, text)
        assertTrue("Ваша ссылка-подписка" in text && "Как подключиться" in text, text)
        assertTrue(listOf("Happ", "Incy", "Hiddify", "v2RayTun").zipWithNext().all { (x, y) -> text.indexOf(x) in 0 until text.indexOf(y) }, text)
        assertTrue("Не передавайте ссылку другим" in text, text)
        for (hidden in listOf("vless://", "VLESS", "Финляндия", "Helsinki", "fi1.vpn", "Reality", "AmneziaWG")) assertFalse(hidden in text, "$hidden in $text")
        val buttons = screen.buttons()
        val copy = screen["reply_markup"]!!.jsonObject["inline_keyboard"]!!.jsonArray[0].jsonArray[0].jsonObject
        assertTrue(copy["text"]!!.jsonPrimitive.content.endsWith("Скопировать ключ"), copy.toString())
        assertTrue(copy["copy_text"]!!.jsonObject["text"]!!.jsonPrimitive.content.endsWith("/k/$token/vless"))
        for (d in listOf("qr", "devices", "app", "support", "menu")) assertTrue(d in buttons.map { it.second }, "$d in $buttons")
        assertTrue(buttons.any { it.first.endsWith("Написать в поддержку") })

        bot.handle(tgCallback(41, "qr", messageId = tg.screenId(), photo = true))
        val photo = tg.uploads.single { it.second.contentType == "image/png" }.second
        assertEquals("image/png", photo.contentType)
        assertTrue("QR-код" in tg.sent("sendPhoto").last().screenText())
        // The link the bot gave is the real subscription.
        assertEquals(HttpStatusCode.OK, b.createClient {}.get("/k/$token/vless").status)
    }

    @Test fun `a payment in the bot still sends the key right away`() = harness {
        vlessNode()
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(42, "/start"))
        val uid = userIdOfTelegram(42)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.TELEGRAM).id)
        val text = tg.texts(42).takeLast(2).joinToString("\n")
        assertTrue("Оплата получена" in text && "/vless" in text, text)
        assertEquals("image/png", tg.uploads.single { it.second.contentType == "image/png" }.second.contentType)
        // The menu shows the new subscription at once (the cache is dropped by the payment).
        bot.handle(tgMessage(42, "/menu"))
        assertTrue("Подписка активна до" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
    }

    @Test fun `devices list and delete, within the plan's limit, the subscription key outside it`() = harness {
        vlessNode()
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(51, "/start"))
        val uid = userIdOfTelegram(51)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        services.vlessKeys.ensureFor(uid)
        // A phone with the Boop app, signed in through the bot's login link.
        bot.handle(tgMessage(51, "/login"))
        val s = client().redeemLoginLink(LinkLoginReq(tg.lastScreen().buttons().first().second.substringAfter("token="), DeviceInfo("Pixel", Platform.ANDROID)))
        client(s.token).provisionTunnel(TunnelProvisionReq(Protocols.AMNEZIAWG, clientParams = Protocols.encode(WireGuard.ClientParams(key(3)))))

        bot.handle(tgMessage(51, "/devices"))
        val msg = tg.lastScreen()
        val text = msg.screenText()
        // The paid key from markPaid and the phone; the VLESS key is not in the list.
        assertTrue("Устройства 2 из 5" in text, text)
        assertTrue("Pixel" in text, text)
        assertFalse("VLESS" in text, text)
        val del = msg.buttons().first { "Pixel" in it.first }.second
        bot.handle(tgCallback(51, del, messageId = tg.screenId(), photo = true))
        assertEquals("delok:" + del.removePrefix("del:"), tg.lastScreen().buttons().first().second)
        bot.handle(tgCallback(51, "delok:" + del.removePrefix("del:")))
        assertTrue("Устройство удалено" in tg.texts(51).last(), tg.texts(51).last())
        assertTrue("Устройства 1 из 5" in tg.texts(51).last())
        // The subscription key can't be deleted through the bot either.
        val bonus = ctx.db.run { it.one("SELECT device_id::text AS d FROM vless_keys WHERE user_id=?::uuid", uid) }!!.str("d")
        bot.handle(tgCallback(51, "delok:$bonus"))
        assertEquals(1, count("SELECT count(*)::int AS n FROM tunnels WHERE device_id=?::uuid", bonus))
    }

    /* ---------------- notifications ---------------- */

    private suspend fun Harness.subscriptionUntil(userId: String, end: Instant) = ctx.db.run {
        it.exec(
            "INSERT INTO subscriptions (user_id, product_id, source, external_id, started_at, expires_at, auto_renew, tariff_name, device_limit) VALUES (?::uuid,'t','web',?,?,?,false,'Pro',5)",
            userId, "test:${end.epochSecond}:$userId", clock.minus(Duration.ofDays(30)), end,
        )
    }

    @Test fun `reminders 3 days and 1 day before the end and at the end, once each, and unsubscribe`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(71, "/start"))
        bot.handle(tgMessage(72, "/start"))
        val a = userIdOfTelegram(71)!!
        val b2 = userIdOfTelegram(72)!!
        subscriptionUntil(a, clock.plus(Duration.ofHours(60)))
        subscriptionUntil(b2, clock.plus(Duration.ofHours(60)))
        // B turns them off in the bot.
        bot.handle(tgCallback(72, "notify:off"))
        assertTrue("выключены" in tg.texts(72).last())

        assertEquals(1, bot.remind())
        assertTrue("Подписка закончится" in tg.texts(71).last() && "Осталось 3 дня" in tg.texts(71).last(), tg.texts(71).last())
        assertTrue(tg.sent("sendMessage").last().buttons().any { it.second == "notify:off" })
        assertEquals(0, bot.remind())

        clock = clock.plus(Duration.ofHours(40))
        assertEquals(1, bot.remind())
        assertTrue("Остался 1 день" in tg.texts(71).last(), tg.texts(71).last())
        assertEquals(0, bot.remind())

        clock = clock.plus(Duration.ofHours(21))
        assertEquals(1, bot.remind())
        assertTrue("Подписка закончилась" in tg.texts(71).last())
        assertEquals(0, bot.remind())
        assertTrue(tg.texts(72).none { "Подписка закончи" in it || "Осталось" in it })

        // A renewal (new end date) starts the reminders over.
        subscriptionUntil(a, clock.plus(Duration.ofDays(2)))
        assertEquals(1, bot.remind())
    }

    @Test fun `a reminder that Telegram didn't take is tried again, and the panel keeps working`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(73, "/start"))
        subscriptionUntil(userIdOfTelegram(73)!!, clock.plus(Duration.ofHours(20)))
        tg.down = true
        assertEquals(0, bot.remind())
        assertEquals(0, count("SELECT count(*)::int AS n FROM telegram_notices"))
        tg.down = false
        assertEquals(1, bot.remind())
        // A payment while Telegram is down: paid and activated all the same.
        tg.down = true
        val order = services.payments.create(userIdOfTelegram(73)!!, tariff(MONTH), dev.jaganet.server.services.Channel.TELEGRAM)
        assertNotNull(services.payments.markPaid(order.id))
        assertEquals(dev.jaganet.api.OrderStatus.PAID, services.payments.get(order.id)!!.status)
        // Commands that reach the bot while Telegram fails throw TelegramException to the runtime, nothing else.
        assertTrue(runCatching { bot.handle(tgMessage(73, "/keys")) }.exceptionOrNull() is TelegramException)
    }

    @Test fun `payments on the website are announced to a linked Telegram`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val mail = signIn("web@example.com")
        bot.handle(tgMessage(81, "/start " + linkUrl(mail.session.token).substringAfter("start=")))
        buy(mail.api)
        assertTrue("Оплата получена" in tg.texts(81).last(), tg.texts(81).last())
    }

    /* ---------------- support ---------------- */

    private fun assertSupportPrompt(screen: JsonObject, url: String = "https://t.me/BoopVPN_Sup", account: String = "@BoopVPN_Sup") {
        val text = screen.screenText()
        assertTrue(account in text, text)
        assertTrue(url in text, text)
        assertFalse("JagaNet" in text, text)
        assertFalse("—" in text || "–" in text, text)
        val buttons = screen.buttons()
        assertTrue(buttons.any { it.first == "💬 Написать $account" && it.second == url }, buttons.toString())
        assertTrue(buttons.any { it.first == "⬅️ Меню" && it.second == "menu" }, buttons.toString())
    }

    @Test fun `support and the Support button offer the BoopVPN support account`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(21, "/start"))
        bot.handle(tgMessage(21, "hello?", messageId = 5))
        assertTrue(tg.sent("forwardMessage").isEmpty())

        bot.handle(tgMessage(21, "/support"))
        assertSupportPrompt(tg.lastScreen())
        bot.handle(tgCallback(21, "support", messageId = tg.screenId()))
        assertSupportPrompt(tg.lastScreen())
        bot.handle(tgMessage(21, "/support напишите мне", messageId = 6))
        assertSupportPrompt(tg.lastScreen())
        assertTrue(tg.sent("forwardMessage").isEmpty())

        bot.handle(tgMessage(21, "/help"))
        assertTrue("💬 Поддержка" to "support" in tg.lastScreen().buttons(), tg.lastScreen().buttons().toString())
        bot.handle(tgMessage(21, "/pay"))
        assertTrue(tg.lastScreen().buttons().any { it.second == "support" }, tg.lastScreen().buttons().toString())
        bot.handle(tgMessage(21, "/start support"))
        assertSupportPrompt(tg.lastScreen())
    }

    @Test fun `TELEGRAM_SUPPORT_URL overrides the support account on the prompt`() = harness(mapOf("TELEGRAM_SUPPORT_URL" to "https://t.me/example_support")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(22, "/support"))
        assertSupportPrompt(tg.lastScreen(), "https://t.me/example_support", "@example_support")
        bot.handle(tgMessage(22, "/help"))
        assertTrue("💬 Поддержка" to "support" in tg.lastScreen().buttons(), tg.lastScreen().buttons().toString())
    }

    @Test fun `an admin reply in the support chat still comes back to the user`() = harness(mapOf("TELEGRAM_SUPPORT_CHAT_ID" to "-1001")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(21, "/start"))
        val userId = userIdOfTelegram(21)!!
        ctx.db.run {
            it.exec(
                "INSERT INTO telegram_support_messages (admin_chat, admin_message_id, user_id, user_chat, created_at) VALUES (?,?,?::uuid,?,?)",
                -1001L, 500L, userId, 21L, clock,
            )
        }
        bot.handle(tgMessage(-1001, "Reinstall the app please", fromId = 999, messageId = 501, replyTo = 500, type = "supergroup"))
        assertTrue("Ответ поддержки" in tg.texts(21).last() && "Reinstall the app please" in tg.texts(21).last(), tg.texts(21).last())
        assertTrue("Отправлено пользователю" in tg.texts(-1001).last())
        assertTrue(tg.lastScreen().buttons().any { it.second == "support" }, tg.lastScreen().buttons().toString())
        bot.handle(tgMessage(-1001, "just talking", fromId = 999, messageId = 502, type = "supergroup"))
        assertNull(userIdOfTelegram(999))
    }

    @Test fun `the main menu has the new buttons and only Menu on the reply keyboard`() = harness(mapOf("TELEGRAM_NEWS_URL" to "https://t.me/example_news")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val site = "http://localhost:4000/?lang=ru"
        val sections = listOf(
            "🔑 Подключить VPN" to "connect",
            "💳 Продлить подписку" to "pay",
            "🌐 Сайт" to site,
            "📰 Новости" to "https://t.me/example_news",
            "⚙️ Настройки" to "section:settings",
            "🆘 Помощь" to "help",
            "🎁 Получить 14 дней бесплатно" to "invite",
        )
        fun assertMenu() {
            assertEquals(sections, tg.lastScreen().buttons())
            val kb = tg.replyKeyboard()
            assertEquals(listOf("Меню"), kb.replyButtons(), kb["reply_markup"].toString())
            assertTrue(kb["reply_markup"]!!.jsonObject["is_persistent"]!!.jsonPrimitive.content.toBoolean())
        }
        bot.handle(tgMessage(11, "/start"))
        // A new user: the welcome animation (it carries the «Меню» keyboard), then the menu photo. No edits, no deletes.
        assertEquals(listOf("sendAnimation", "sendPhoto"), tg.calls.map { it.first }.filter { it != "setMyCommands" })
        val welcome = tg.sent("sendAnimation").first()
        assertTrue(welcome.screenText().startsWith("BoopVPN: быстрый"), welcome.screenText())
        assertEquals(listOf("Меню"), welcome.replyButtons())
        val start = tg.lastScreen()
        assertTrue("Boop VPN" !in start.screenText())
        assertTrue("Открыть Boop" !in start.toString())
        assertMenu()

        bot.handle(tgMessage(11, "/menu"))
        assertMenu()
        val afterStart = tg.sent("sendPhoto").size
        bot.handle(tgMessage(11, "Меню"))
        assertMenu()
        // Later «Меню» taps edit the existing menu instead of sending another one; the keyboard is not installed again.
        assertEquals(afterStart, tg.sent("sendPhoto").size)
        assertTrue("Информация о подписке" in tg.lastScreen().screenText())
        // A second /start: no second welcome, one new menu message, the old one removed.
        tg.calls.clear()
        bot.handle(tgMessage(11, "/start"))
        assertEquals(listOf("sendPhoto", "deleteMessage"), tg.calls.map { it.first })
        assertTrue(tg.texts(11).none { it.startsWith("BoopVPN: быстрый") })

        // Labels from the older keyboards still open the same sections.
        bot.handle(tgMessage(11, "🔑 Ключи и подключения"))
        assertTrue(tg.lastScreen().buttons().any { it.second == "menu" })
        bot.handle(tgMessage(11, "⚙️ Настройки"))
        val settings = tg.lastScreen()
        assertTrue("pay" !in settings.buttons().map { it.second }, settings.toString())
        assertEquals(listOf("🔔 Уведомления", "🌐 Войти на сайте", "🗣️ Сменить язык / Language", "⬅️ Меню"), settings.buttons().map { it.first })
        assertTrue("Уведомления, язык и вход на сайт" in settings.screenText())
        bot.handle(tgMessage(11, "🆘 Помощь"))
        val help = tg.lastScreen()
        assertEquals(listOf("support", "menu"), help.buttons().map { it.second })
        for (c in listOf("/start", "/menu", "/keys", "/pay", "/devices", "/support", "/login")) assertTrue(c in help.screenText(), help.screenText())
        assertTrue("«Подключить VPN»" in help.screenText(), help.screenText())
        bot.handle(tgMessage(11, "🎁 Получить 14 дней бесплатно"))
        val invite = tg.texts(11).last()
        assertTrue("впервые оплатит подписку" in invite, invite)
        assertTrue("зарегистрируется" !in invite, invite)

        bot.handle(tgMessage(11, "/help"))
        for (c in listOf("/start", "/menu", "/keys", "/pay", "/support")) assertTrue(c in tg.texts(11).last())
        bot.prepare()
        val commands = tg.sent("setMyCommands").first()["commands"]!!.jsonArray.map { it.jsonObject["command"]!!.jsonPrimitive.content }
        assertTrue(commands.containsAll(listOf("start", "menu", "help", "keys", "pay", "support")), commands.toString())

        // After a restart (a new bot) the keyboard is remembered in the database: not installed again.
        val again = NumberedTelegram()
        bot(again).handle(tgMessage(11, "/menu"))
        assertTrue(again.sent("sendMessage").none { it.replyButtons().isNotEmpty() }, again.calls.toString())
        assertTrue(again.sent("deleteMessage").isEmpty())
    }

    @Test fun `connect and pay are primary and the site link is success in every language`() = harness(mapOf("TELEGRAM_NEWS_URL" to "https://t.me/example_news")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        fun assertColored(screen: JsonObject, site: String) {
            val buttons = screen.inlineButtons()
            assertTrue(buttons.any { it["callback_data"]?.jsonPrimitive?.content == "connect" }, buttons.toString())
            assertTrue(buttons.any { it["callback_data"]?.jsonPrimitive?.content == "pay" }, buttons.toString())
            assertTrue(buttons.any { it["url"]?.jsonPrimitive?.content == site }, buttons.toString())
            for (b in buttons) {
                val action = b["callback_data"]?.jsonPrimitive?.content ?: b["url"]?.jsonPrimitive?.content
                val expect = when (action) {
                    "connect", "pay" -> "primary"
                    site -> "success"
                    else -> null
                }
                if (expect == null) assertFalse(b.containsKey("style"), b.toString())
                else assertEquals(expect, b["style"]!!.jsonPrimitive.content, b.toString())
            }
        }

        bot.handle(tgMessage(11, "/start"))
        assertColored(tg.lastScreen(), "http://localhost:4000/?lang=ru")
        val welcomeKey = tg.sent("sendAnimation").single().replyButtonObjects().single()
        assertEquals("Меню", welcomeKey["text"]!!.jsonPrimitive.content)
        assertFalse(welcomeKey.containsKey("style"), welcomeKey.toString())

        // Same colors after the labels change.
        bot.handle(tgCallback(11, "lang:en", messageId = tg.screenId(), photo = true))
        val en = tg.lastScreen()
        assertTrue(en.buttons().any { it.first.endsWith("Connect VPN") && it.second == "connect" })
        assertTrue(en.buttons().any { it.first.endsWith("Extend subscription") && it.second == "pay" })
        assertColored(en, "http://localhost:4000/?lang=en")
        bot.handle(tgCallback(11, "lang:de", messageId = tg.screenId(), photo = true))
        val de = tg.lastScreen()
        assertTrue(de.buttons().any { it.first.endsWith("VPN verbinden") && it.second == "connect" })
        assertTrue(de.buttons().any { it.first.endsWith("Abo verlängern") && it.second == "pay" })
        assertColored(de, "http://localhost:4000/?lang=de")

        // Screens that do not offer those actions carry no color.
        bot.handle(tgCallback(11, "section:settings", messageId = tg.screenId(), photo = true))
        assertTrue(tg.lastScreen().inlineButtons().all { !it.containsKey("style") }, tg.lastScreen().inlineButtons().toString())
        bot.handle(tgMessage(11, "/pay"))
        assertTrue(tg.lastScreen().inlineButtons().all { !it.containsKey("style") }, tg.lastScreen().inlineButtons().toString())
        bot.handle(tgCallback(11, "connect", messageId = tg.screenId(), photo = true))
        assertTrue(tg.lastScreen().inlineButtons().all { !it.containsKey("style") }, tg.lastScreen().inlineButtons().toString())

        // The way back to connect is the same callback, so it is primary too. The other buttons are not.
        bot.handle(tgCallback(11, "devices", messageId = tg.screenId(), photo = true))
        val devices = tg.lastScreen().inlineButtons()
        assertEquals("primary", devices.single { it["callback_data"]?.jsonPrimitive?.content == "connect" }["style"]!!.jsonPrimitive.content)
        assertTrue(devices.filter { it["callback_data"]?.jsonPrimitive?.content != "connect" }.all { !it.containsKey("style") })

        // Free access (no end date) still offers connect and pay. Both are primary and Menu is not.
        bot.handle(tgMessage(11, "/status"))
        val freeStatus = tg.lastScreen().inlineButtons()
        assertEquals(listOf("connect", "pay", "menu"), freeStatus.map { it["callback_data"]!!.jsonPrimitive.content })
        assertEquals("primary", freeStatus[0]["style"]!!.jsonPrimitive.content)
        assertEquals("primary", freeStatus[1]["style"]!!.jsonPrimitive.content)
        assertFalse(freeStatus[2].containsKey("style"))
        val uid = userIdOfTelegram(11)!!
        subscriptionUntil(uid, clock.plus(Duration.ofHours(60)))
        bot.invalidate(uid)
        bot.handle(tgMessage(11, "/status"))
        val status = tg.lastScreen().inlineButtons()
        assertEquals(listOf("connect", "pay", "menu"), status.map { it["callback_data"]!!.jsonPrimitive.content })
        assertEquals("primary", status[0]["style"]!!.jsonPrimitive.content)
        assertEquals("primary", status[1]["style"]!!.jsonPrimitive.content)
        assertFalse(status[2].containsKey("style"))

        // The reminder uses the shorter label and the same callback.
        assertEquals(1, bot.remind())
        val reminder = tg.sent("sendMessage").last { it["chat_id"]!!.jsonPrimitive.content == "11" }.inlineButtons()
        assertEquals("pay", reminder[0]["callback_data"]!!.jsonPrimitive.content)
        assertEquals("primary", reminder[0]["style"]!!.jsonPrimitive.content)
        assertEquals("notify:off", reminder[1]["callback_data"]!!.jsonPrimitive.content)
        assertFalse(reminder[1].containsKey("style"))

        // A payment on the site announces connect, in the same color.
        bot.handle(tgMessage(12, "/start"))
        val payer = userIdOfTelegram(12)!!
        services.payments.markPaid(services.payments.create(payer, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        val notice = tg.sent("sendMessage").last { it["chat_id"]!!.jsonPrimitive.content == "12" }.inlineButtons().single()
        assertEquals("connect", notice["callback_data"]!!.jsonPrimitive.content)
        assertEquals("primary", notice["style"]!!.jsonPrimitive.content)
    }

    @Test fun `the status card uses the same button colors`() = harness(mapOf("TELEGRAM_WIDGET" to "all", "PUBLIC_URL" to "https://boop.example", "TELEGRAM_NEWS_URL" to "https://t.me/example_news")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(21, "/start"))
        val site = "https://boop.example/?lang=ru"
        val card = tg.sent("sendWidget").single().inlineButtons()
        for (b in card) {
            val action = b["callback_data"]?.jsonPrimitive?.content ?: b["url"]?.jsonPrimitive?.content
            val expect = when (action) {
                "connect", "pay" -> "primary"
                site -> "success"
                else -> null
            }
            if (expect == null) assertFalse(b.containsKey("style"), b.toString())
            else assertEquals(expect, b["style"]!!.jsonPrimitive.content, b.toString())
        }
        val welcomeKey = tg.sent("sendAnimation").single().replyButtonObjects().single()
        assertFalse(welcomeKey.containsKey("style"), welcomeKey.toString())

        val uid = userIdOfTelegram(21)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        bot.handle(tgMessage(21, "/status"))
        val status = tg.sent("sendWidget").last().inlineButtons()
        assertEquals("primary", status.first { it["callback_data"]?.jsonPrimitive?.content == "connect" }["style"]!!.jsonPrimitive.content)
        assertEquals("primary", status.first { it["callback_data"]?.jsonPrimitive?.content == "pay" }["style"]!!.jsonPrimitive.content)
        assertEquals("success", status.first { it["url"]?.jsonPrimitive?.content == site }["style"]!!.jsonPrimitive.content)
    }

    @Test fun `the welcome is shown again after the user blocks or stops the bot`() = harness(mapOf("TELEGRAM_SUPPORT_CHAT_ID" to "-10074")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val chat = 74L
        fun welcomeCount() = tg.sent("sendAnimation").size
        suspend fun welcomed() = ctx.db.run { it.one("SELECT tg_welcomed_at FROM users WHERE telegram_id=?", chat) }!!["tg_welcomed_at"]
        suspend fun blocked() = ctx.db.run { it.one("SELECT tg_blocked_at FROM users WHERE telegram_id=?", chat) }!!["tg_blocked_at"]

        bot.handle(tgMessage(chat, "/start"))
        assertEquals(1, welcomeCount())
        assertTrue(tg.sent("sendAnimation").single().screenText().startsWith("BoopVPN: быстрый"))
        assertEquals(listOf("Меню"), tg.sent("sendAnimation").single().replyButtons())
        val uid = userIdOfTelegram(chat)!!
        assertNotNull(welcomed())

        // Without a reset, a second /start does not show the welcome again.
        bot.handle(tgMessage(chat, "/start"))
        assertEquals(1, welcomeCount())
        assertNotNull(welcomed())

        // A failed edit still throws, and does not forget the welcome.
        tg.fail["editMessageMedia"] = TelegramException("editMessageMedia: Forbidden: bot was blocked by the user", 403)
        val edited = runCatching { bot.handle(tgMessage(chat, "Меню")) }.exceptionOrNull()
        assertTrue(edited is TelegramException && edited.chatGone, edited.toString())
        assertNotNull(welcomed())
        tg.fail.remove("editMessageMedia")

        // The user blocked or stopped the bot. The welcome is forgotten; nothing else is marked.
        val kicked = tgMyChatMember(chat, "kicked")
        assertEquals(chat, TelegramRunner.updateChatId(kicked))
        bot.handle(kicked)
        assertNull(welcomed())
        assertNull(blocked())
        // No account for this id: the update is ignored.
        bot.handle(tgMyChatMember(740001, "kicked"))

        bot.handle(tgMessage(chat, "/start"))
        assertEquals(2, welcomeCount())
        assertTrue(tg.sent("sendAnimation").last().screenText().startsWith("BoopVPN: быстрый"))
        assertNotNull(welcomed())

        // Only a private chat whose new status is kicked. A group, or any other status, leaves the welcome.
        bot.handle(tgMyChatMember(chat, "member"))
        bot.handle(tgMyChatMember(chat, "left"))
        bot.handle(tgMyChatMember(chat, "kicked", type = "group"))
        bot.handle(tgMyChatMember(-10074, "kicked", type = "supergroup"))
        assertNotNull(welcomed())

        // Opening support is not a gone private chat.
        bot.handle(tgCallback(chat, "support", messageId = tg.screenId(), photo = true))
        assertNotNull(welcomed())
        assertTrue("@BoopVPN_Sup" in tg.lastScreen().screenText(), tg.lastScreen().screenText())

        // A send into the private chat that fails because the chat is gone forgets the welcome, and the error still propagates.
        tg.fail["sendPhoto"] = TelegramException("sendPhoto: Bad Request: can't parse entities", 400)
        val refused = runCatching { bot.handle(tgMessage(chat, "/start")) }.exceptionOrNull()
        assertTrue(refused is TelegramException && !refused.chatGone, refused.toString())
        assertNotNull(welcomed())
        tg.fail["sendPhoto"] = TelegramException("sendPhoto: Forbidden: bot was blocked by the user", 403)
        val blockedSend = runCatching { bot.handle(tgMessage(chat, "/start")) }.exceptionOrNull()
        assertTrue(blockedSend is TelegramException && blockedSend.chatGone, blockedSend.toString())
        assertNull(welcomed())
        assertEquals(2, welcomeCount())
        tg.fail.remove("sendPhoto")

        bot.handle(tgMessage(chat, "/start"))
        assertEquals(3, welcomeCount())
        assertNotNull(welcomed())

        // "chat not found" is the same kind of failure.
        tg.fail["sendPhoto"] = TelegramException("sendPhoto: Bad Request: chat not found", 400)
        val notFound = runCatching { bot.handle(tgMessage(chat, "/start")) }.exceptionOrNull()
        assertTrue(notFound is TelegramException && notFound.chatGone, notFound.toString())
        assertNull(welcomed())
        tg.fail.remove("sendPhoto")
        bot.handle(tgMessage(chat, "/start"))
        assertEquals(4, welcomeCount())

        // A reminder send that fails still marks the user blocked, and also forgets the welcome.
        subscriptionUntil(uid, clock.plus(Duration.ofHours(20)))
        tg.fail["sendMessage"] = TelegramException("sendMessage: Forbidden: user is deactivated", 403)
        assertEquals(0, bot.remind())
        assertNull(welcomed())
        assertNotNull(blocked())
        tg.fail.remove("sendMessage")
        bot.handle(tgMessage(chat, "/start"))
        assertEquals(5, welcomeCount())
        assertNotNull(welcomed())
        assertNull(blocked())
    }

    @Test fun `a devices list with no devices does not ask to delete one`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(12, "/start"))
        bot.handle(tgCallback(12, "devices", messageId = tg.screenId(), photo = true))
        val text = tg.lastScreen().screenText()
        assertTrue("Подключённых устройств пока нет" in text, text)
        assertTrue("Ссылка-подписка из «Подключить VPN» не входит в лимит" in text, text)
        assertTrue("Удалите устройство" !in text, text)
    }

    @Test fun `inline taps edit the existing message`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(13, "/start"))
        val menuId = tg.screenId()
        val sent = tg.calls.count { it.first in NumberedTelegram.SENDS }
        bot.handle(tgCallback(13, "section:settings", messageId = menuId, photo = true))
        assertEquals(sent, tg.calls.count { it.first in NumberedTelegram.SENDS })
        assertEquals(menuId.toString(), tg.sent("editMessageMedia").last()["message_id"]!!.jsonPrimitive.content)
        assertTrue("pay" !in tg.lastScreen().buttons().map { it.second })
        bot.handle(tgCallback(13, "pay", messageId = menuId, photo = true))
        assertEquals(sent, tg.calls.count { it.first in NumberedTelegram.SENDS })
        assertTrue(tg.lastScreen().buttons().any { it.second.startsWith("buy:") || it.second == "menu" }, tg.lastScreen().buttons().toString())
    }

    /* ---- the community link (issue #91) ---- */

    private val community = "https://t.me/example"

    @Test fun `with TELEGRAM_COMMUNITY_URL the bot shows the group`() = harness(mapOf("TELEGRAM_COMMUNITY_URL" to community, "TELEGRAM_SUPPORT_CHAT_ID" to "-1001")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        val group = "👥 Наша группа в Telegram" to community
        bot.handle(tgMessage(31, "/start"))
        assertTrue(tg.lastScreen().buttons().none { it == group }, tg.lastScreen().toString())
        assertTrue(tg.replyKeyboard().replyButtons().none { "группа" in it })
        bot.handle(tgCallback(31, "menu", messageId = tg.screenId(), photo = true))
        assertTrue(tg.replyKeyboard().replyButtons().none { "группа" in it })
        bot.handle(tgMessage(31, "/help"))
        assertTrue("/community" in tg.texts(31).last() && community in tg.texts(31).last(), tg.texts(31).last())
        assertTrue(group in tg.lastScreen().buttons())
        bot.handle(tgMessage(31, "/community"))
        assertTrue(group in tg.lastScreen().buttons())
        bot.handle(tgCallback(31, "support", messageId = tg.lastScreen()["message_id"]!!.jsonPrimitive.content.toLong(), photo = true))
        val b = tg.lastScreen().buttons()
        assertTrue("https://t.me/BoopVPN_Sup" in b.map { it.second } && "menu" in b.map { it.second }, b.toString())
        assertTrue("@BoopVPN_Sup" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
        bot.prepare()
        for (call in tg.sent("setMyCommands")) {
            assertTrue("community" in call["commands"]!!.jsonArray.map { it.jsonObject["command"]!!.jsonPrimitive.content })
        }
    }

    @Test fun `without the community link there is no button and no command`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(32, "/start"))
        assertTrue(tg.lastScreen().buttons().none { "t.me/example" in it.second || "группа" in it.first })
        bot.handle(tgMessage(32, "/help"))
        assertFalse("/community" in tg.texts(32).last())
        bot.handle(tgMessage(32, "/community"))
        assertTrue(tg.lastScreen().buttons().none { "группа" in it.first })
        bot.prepare()
        for (call in tg.sent("setMyCommands")) {
            assertFalse("community" in call["commands"]!!.jsonArray.map { it.jsonObject["command"]!!.jsonPrimitive.content })
        }
    }

    @Test fun `only telegram links are accepted as the community`() {
        assertEquals(community, TelegramConfig.load(mapOf("TELEGRAM_COMMUNITY_URL" to "  $community ")).communityUrl)
        assertEquals("https://telegram.me/example", TelegramConfig.load(mapOf("TELEGRAM_COMMUNITY_URL" to "https://telegram.me/example")).communityUrl)
        for (bad in listOf("", "  ", "http://t.me/example", "https://example.com/x", "t.me/example", "javascript:alert(1)")) {
            assertNull(TelegramConfig.load(mapOf("TELEGRAM_COMMUNITY_URL" to bad)).communityUrl, bad)
        }
        assertNull(TelegramConfig.load(emptyMap()).communityUrl)
    }

    @Test fun `GET site carries communityUrl or null`() {
        harness(mapOf("TELEGRAM_COMMUNITY_URL" to community)) {
            assertEquals(community, client().site().communityUrl)
        }
        harness { assertNull(client().site().communityUrl) }
    }

    /* ---------------- the status card (issue #140) ---------------- */

    private val cardOn = mapOf("TELEGRAM_WIDGET" to "all", "TELEGRAM_MINIAPP" to "1", "PUBLIC_URL" to "https://boop.example")

    private fun JsonObject.data(): JsonObject = Json.parseToJsonElement(this["chat_data"]!!.jsonPrimitive.content).jsonObject

    @Test fun `with TELEGRAM_WIDGET off the bot sends the text menu as before`() = harness(mapOf("TELEGRAM_MINIAPP" to "1", "PUBLIC_URL" to "https://boop.example")) {
        assertEquals("off", TelegramConfig.load(emptyMap()).widget)
        assertEquals("off", TelegramConfig.load(mapOf("TELEGRAM_WIDGET" to "yes")).widget)
        assertEquals(listOf("message", "callback_query", "my_chat_member"), dev.jaganet.server.telegram.allowedUpdates(TelegramConfig.load(emptyMap())))
        assertEquals(
            listOf("message", "callback_query", "my_chat_member", "widget_query"),
            dev.jaganet.server.telegram.allowedUpdates(TelegramConfig.load(mapOf("TELEGRAM_WIDGET" to "all"))),
        )
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(601, "/start"))
        bot.handle(tgMessage(601, "/status"))
        bot.handle(tgCallback(601, "menu", messageId = tg.screenId(), photo = true))
        assertTrue(tg.sent("sendWidget").isEmpty())
        // The welcome animation and the menu photo; status and the menu tap edit that photo.
        assertEquals(1, tg.sent("sendAnimation").size)
        assertEquals(1, tg.sent("sendPhoto").size)
        assertEquals(1, tg.sent("editMessageCaption").size)
        assertEquals(1, tg.sent("editMessageMedia").size)
        val uid = userIdOfTelegram(601)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        assertTrue(tg.sent("editMessageWidgetData").isEmpty())
        assertEquals(0, count("SELECT count(*)::int AS n FROM telegram_widgets"))
    }

    @Test fun `start, menu and status send the card with a caption and the two buttons`() = harness(cardOn) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(602, "/start"))
        val card = tg.sent("sendWidget").single()
        assertTrue("Информация о подписке" in card["caption"]!!.jsonPrimitive.content, card.toString())
        assertEquals(
            listOf(
                "🔑 Подключить VPN" to "connect",
                "💳 Продлить подписку" to "pay",
                "🌐 Сайт" to "https://boop.example/?lang=ru",
                "⚙️ Настройки" to "section:settings",
                "🆘 Помощь" to "help",
                "🎁 Получить 14 дней бесплатно" to "invite",
            ),
            card.buttons(),
        )
        assertEquals(listOf("Меню"), tg.sent("sendAnimation").single().replyButtons())
        assertEquals("true", card["allow_queries"]!!.jsonPrimitive.content)
        assertEquals("active", card.data()["st"]!!.jsonPrimitive.content)
        val html = card["html"]!!.jsonPrimitive.content
        assertTrue("Подписка активна" in html && "lang=\"ru\"" in html && "{{" !in html)

        val uid = userIdOfTelegram(602)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        bot.handle(tgMessage(602, "/status"))
        val status = tg.sent("sendWidget").last()
        assertTrue("Подписка активна до" in status["caption"]!!.jsonPrimitive.content && "Устройства" in status["caption"]!!.jsonPrimitive.content)
        assertEquals("🎁 Получить 14 дней бесплатно" to "invite", status.buttons().last())
        assertEquals("💳 Продлить подписку" to "pay", status.buttons()[1])
        val d = status.data()
        assertEquals("active", d["st"]!!.jsonPrimitive.content)
        assertNotNull(d["exp"]); assertNotNull(d["from"])
        assertEquals(2, d["dev"]!!.jsonArray.size)
        // No subscription link and no keys in the card.
        for (c in tg.sent("sendWidget")) assertFalse("/k/" in c.toString() || "vless" in c.toString().lowercase(), c.toString())
        bot.handle(tgCallback(602, "menu"))
        assertEquals(3, tg.sent("sendWidget").size)
        // A new language: a new card in that language.
        bot.handle(tgCallback(602, "lang:en"))
        assertTrue("Subscription active" in tg.sent("sendWidget").last()["html"]!!.jsonPrimitive.content)
        assertEquals(1, count("SELECT count(*)::int AS n FROM telegram_widgets"))
    }

    @Test fun `without the mini app the card keeps the whole menu under it`() = harness(mapOf("TELEGRAM_WIDGET" to "all")) {
        val tg = NumberedTelegram()
        bot(tg).handle(tgMessage(603, "/start"))
        assertEquals(listOf("connect", "pay", "http://localhost:4000/?lang=ru", "section:settings", "help", "invite"), tg.sent("sendWidget").single().buttons().map { it.second })
        assertEquals(listOf("Меню"), tg.sent("sendAnimation").single().replyButtons())
    }

    @Test fun `TELEGRAM_WIDGET=owner shows the card to the owner only`() = harness(cardOn + ("TELEGRAM_WIDGET" to "owner")) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(604, "/start"))
        assertTrue(tg.sent("sendWidget").isEmpty())
        ctx.db.run { it.exec("UPDATE users SET role='owner' WHERE telegram_id=604") }
        bot.invalidate(userIdOfTelegram(604)!!)
        bot.handle(tgMessage(604, "/start"))
        assertEquals(1, tg.sent("sendWidget").size)
    }

    @Test fun `if sendWidget fails the text menu goes out`() = harness(cardOn) {
        val tg = NumberedTelegram()
        tg.fail["sendWidget"] = TelegramException("sendWidget: Bad Request: method not found", 400)
        bot(tg).handle(tgMessage(605, "/start"))
        assertEquals(1, tg.sent("sendWidget").size)
        assertEquals(
            listOf("connect", "pay", "https://boop.example/?lang=ru", "section:settings", "help", "invite"),
            tg.lastScreen().buttons().map { it.second },
        )
        assertEquals(listOf("Меню"), tg.replyKeyboard().replyButtons())
        assertEquals(0, count("SELECT count(*)::int AS n FROM telegram_widgets"))
    }

    @Test fun `payment, devices, admin changes and rewards update the last card in place`() = harness(cardOn) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(606, "/start"))
        bot.handle(tgMessage(606, "/start"))
        val lastCard = tg.lastMessageId("sendWidget")
        val uid = userIdOfTelegram(606)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        val edit = tg.sent("editMessageWidgetData").single()
        assertEquals("606", edit["chat_id"]!!.jsonPrimitive.content)
        assertEquals(lastCard.toString(), edit["message_id"]!!.jsonPrimitive.content)
        assertEquals("active", edit.data()["st"]!!.jsonPrimitive.content)
        // The edit is silent; the payment message still comes as a message.
        assertTrue("Оплата получена" in tg.texts(606).last())

        // A new key (device) and its removal.
        val web = signIn("card@example.com")
        ctx.db.run { it.exec("UPDATE users SET telegram_id=NULL WHERE id=?::uuid", uid) }
        ctx.db.run { it.exec("UPDATE users SET telegram_id=606 WHERE email='card@example.com'") }
        val webUid = userIdOfTelegram(606)!!
        ctx.db.run { it.exec("UPDATE telegram_widgets SET user_id=?::uuid", webUid) }
        buy(web.api)
        val before = tg.sent("editMessageWidgetData").size
        val key = web.api.createKey()
        assertTrue(tg.sent("editMessageWidgetData").size > before)
        val used = tg.sent("editMessageWidgetData").last().data()["dev"]!!.jsonArray[0].jsonPrimitive.content.toInt()
        b.createClient {}.delete("/v1/keys/${key.id}") { header("Authorization", "Bearer ${web.session.token}") }
        assertEquals(used - 1, tg.sent("editMessageWidgetData").last().data()["dev"]!!.jsonArray[0].jsonPrimitive.content.toInt())

        // The admin extends the subscription.
        val owner = signIn("owner@test.dev")
        val n = tg.sent("editMessageWidgetData").size
        val exp0 = tg.sent("editMessageWidgetData").last().data()["exp"]!!.jsonPrimitive.content
        val res = b.createClient {}.post("/v1/admin/users/$webUid/extend") {
            header("Authorization", "Bearer ${owner.session.token}"); contentType(ContentType.Application.Json); setBody("""{"days":5}""")
        }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        assertEquals(n + 1, tg.sent("editMessageWidgetData").size)
        assertTrue(Instant.parse(tg.sent("editMessageWidgetData").last().data()["exp"]!!.jsonPrimitive.content) > Instant.parse(exp0))
        // Every update has a newer revision.
        val revs = tg.sent("editMessageWidgetData").map { it.data()["r"]!!.jsonPrimitive.content.toLong() }
        assertEquals(revs.sorted(), revs)
        assertEquals(revs.toSet().size, revs.size)
    }

    @Test fun `an unchanged card is not an error, a gone chat is marked, a deleted card is forgotten`() = harness(cardOn) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(607, "/start"))
        val uid = userIdOfTelegram(607)!!
        tg.fail["editMessageWidgetData"] = TelegramException("editMessageWidgetData: Bad Request: message is not modified", 400)
        assertTrue(bot.refreshWidget(uid))
        tg.fail["editMessageWidgetData"] = TelegramException("editMessageWidgetData: Bad Request: message to edit not found", 400)
        assertFalse(bot.refreshWidget(uid))
        assertEquals(0, count("SELECT count(*)::int AS n FROM telegram_widgets"))

        bot.handle(tgMessage(607, "/start"))
        tg.fail["editMessageWidgetData"] = TelegramException("editMessageWidgetData: Forbidden: bot was blocked by the user", 403)
        assertFalse(bot.refreshWidget(uid))
        assertNotNull(ctx.db.run { it.one("SELECT tg_blocked_at FROM users WHERE id=?::uuid", uid) }!!["tg_blocked_at"])
        // An edit is not a send: the chat is marked blocked, and the welcome stays until a send fails or the user blocks the bot.
        assertNotNull(ctx.db.run { it.one("SELECT tg_welcomed_at FROM users WHERE id=?::uuid", uid) }!!["tg_welcomed_at"])
        // Telegram unreachable: the error goes to the caller (background work logs it), nothing else breaks.
        ctx.db.run { it.exec("UPDATE users SET tg_blocked_at=NULL WHERE id=?::uuid", uid) }
        tg.fail.remove("editMessageWidgetData")
        tg.down = true
        assertTrue(runCatching { bot.refreshWidget(uid) }.exceptionOrNull() is TelegramException)
        val order = services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB)
        assertNotNull(services.payments.markPaid(order.id))
    }

    @Test fun `the card shows the end when the subscription ends, reminders stay separate messages`() = harness(cardOn) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(608, "/start"))
        val uid = userIdOfTelegram(608)!!
        subscriptionUntil(uid, clock.plus(Duration.ofHours(20)))
        bot.handle(tgMessage(608, "/start"))
        assertEquals("active", tg.sent("sendWidget").last().data()["st"]!!.jsonPrimitive.content)
        assertEquals(1, bot.remind())
        assertTrue("Остался 1 день" in tg.texts(608).last(), tg.texts(608).last())
        assertEquals(0, bot.expireWidgets())

        clock = clock.plus(Duration.ofHours(21))
        assertEquals(1, bot.expireWidgets())
        val d = tg.sent("editMessageWidgetData").last().data()
        // Paid time is over; with no free-day limit the free plan continues.
        assertEquals("active", d["st"]!!.jsonPrimitive.content)
        assertEquals(0, bot.expireWidgets())
        assertEquals(1, bot.remind())
        assertTrue("Подписка закончилась" in tg.texts(608).last())
    }

    @Test fun `the card asks for fresh data and gets it`() = harness(cardOn) {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(609, "/start"))
        bot.handle(buildJsonObject {
            put("update_id", 9001)
            putJsonObject("widget_query") {
                put("id", "wq1"); put("from", buildJsonObject { put("id", 609); put("is_bot", false); put("first_name", "T") })
                putJsonObject("chat") { put("id", 609); put("type", "private") }
                put("message_id", 100); put("chat_instance", "1"); put("data", "s")
                putJsonObject("type") { put("type", "data") }
            }
        })
        val answer = tg.sent("answerWidgetQuery").single()
        assertEquals("wq1", answer["widget_query_id"]!!.jsonPrimitive.content)
        assertEquals("active", Json.parseToJsonElement(answer["data"]!!.jsonPrimitive.content).jsonObject["st"]!!.jsonPrimitive.content)
    }

    @Test fun `the card's HTML is under 3800 bytes after zlib level 9 in every language`() {
        for (lang in dev.jaganet.api.i18n.Lang.entries) {
            val html = dev.jaganet.server.telegram.StatusWidget.html(lang).toByteArray()
            val deflater = java.util.zip.Deflater(9)
            deflater.setInput(html); deflater.finish()
            val buf = ByteArray(65536)
            val size = deflater.deflate(buf) // with the zlib header and checksum, as Python's zlib.compress counts
            assertTrue(html.size <= 32768 && size < 3800, "$lang: ${html.size} bytes, $size compressed")
            assertFalse("{{" in String(html))
        }
        val data = dev.jaganet.server.telegram.StatusWidget.chatData(dev.jaganet.server.telegram.StatusWidget.State("active", Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2026-11-01T00:00:00Z"), 2, 5), 17)
        assertEquals("""{"v":1,"st":"active","exp":"2026-12-01T00:00:00Z","from":"2026-11-01T00:00:00Z","dev":[2,5],"r":17}""", data)
    }

    @Test fun `broadcast asks for buttons and copyMessage carries the chosen markup`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(701, "/start"))
        ctx.db.run { it.exec("UPDATE users SET role='owner' WHERE telegram_id=701") }
        bot.invalidate(userIdOfTelegram(701)!!)
        bot.handle(tgMessage(702, "/start"))

        bot.handle(tgMessage(701, "/broadcast"))
        bot.handle(tgCallback(701, "bc:all"))
        bot.handle(tgMessage(701, "Hello", messageId = 40))
        assertEquals(
            listOf("bc:btn:none", "bc:btn:pay", "bc:btn:connect", "bc:btn:invite", "bc:btn:support", "bc:btn:menu", "bc:cancel"),
            tg.lastScreen().buttons().map { it.second },
        )
        assertTrue("Предпросмотр рассылки" !in tg.lastScreen().screenText())

        bot.handle(tgCallback(701, "bc:btn:connect"))
        assertTrue("Кнопки: 🔑 Подключить VPN" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
        bot.handle(tgCallback(701, "bc:ok"))
        val copy = tg.sent("copyMessage").last { it["chat_id"]!!.jsonPrimitive.content == "702" }
        assertEquals(listOf("🔑 Подключить VPN" to "connect"), copy.buttons())

        bot.handle(tgMessage(701, "/broadcast"))
        bot.handle(tgCallback(701, "bc:all"))
        bot.handle(tgMessage(701, "Need help?", messageId = 42))
        bot.handle(tgCallback(701, "bc:btn:support"))
        bot.handle(tgCallback(701, "bc:ok"))
        val supportCopy = tg.sent("copyMessage").last { it["chat_id"]!!.jsonPrimitive.content == "702" }
        assertEquals(listOf("🆘 Поддержка" to "support"), supportCopy.buttons())
        bot.handle(tgCallback(702, "support"))
        assertSupportPrompt(tg.lastScreen())
    }

    @Test fun `broadcast main menu keyboard is the regular user menu without the owner button`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(711, "/start"))
        ctx.db.run { it.exec("UPDATE users SET role='owner' WHERE telegram_id=711") }
        bot.invalidate(userIdOfTelegram(711)!!)
        bot.handle(tgMessage(712, "/start"))
        val userMenu = tg.lastScreen().buttons().map { it.second }

        bot.handle(tgMessage(711, "/menu"))
        assertTrue(tg.lastScreen().buttons().any { it.second == "bc" })

        bot.handle(tgMessage(711, "/broadcast"))
        bot.handle(tgCallback(711, "bc:all"))
        bot.handle(tgMessage(711, "Open the menu", messageId = 41))
        bot.handle(tgCallback(711, "bc:btn:menu"))
        bot.handle(tgCallback(711, "bc:ok"))
        val delivered = tg.sent("copyMessage").last { it["chat_id"]!!.jsonPrimitive.content == "712" }.buttons()
        assertEquals(userMenu, delivered.map { it.second })
        assertTrue(delivered.none { it.second == "bc" || "Рассылка" in it.first }, delivered.toString())
    }

    @Test fun `a regular user cannot pick broadcast buttons`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(721, "/start"))
        bot.handle(tgCallback(721, "bc:btn:menu"))
        bot.handle(tgCallback(721, "bc:btn:pay"))
        assertTrue(tg.sent("copyMessage").isEmpty())
        assertTrue(tg.lastScreen().buttons().none { it.second.startsWith("bc") })
    }

    /* ---------------- tariff and payment screens ---------------- */

    @Test fun `the plan screen leaves a blank line after the title and lists each plan on two lines`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(1101, "/pay"))
        val text = tg.lastScreen().screenText()
        assertEquals(
            """
            💳 Выберите тариф

            Pro на год
            12 месяцев, 5 устройств, безлимитный трафик
            с 15 октября 2026 по 15 октября 2027

            Pro на месяц
            1 месяц, 5 устройств, безлимитный трафик
            с 15 октября 2026 по 15 ноября 2026
            """.trimIndent(),
            text,
        )
        assertFalse("—" in text || "–" in text, text)
        assertTrue(tg.lastScreen().buttons().any { it.second.startsWith("buy:") })
    }

    @Test fun `an active subscription on the plan screen starts with a green circle`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(1102, "/start"))
        val uid = userIdOfTelegram(1102)!!
        val until = clock.plus(Duration.ofDays(40))
        subscriptionUntil(uid, until)
        bot.invalidate(uid)
        bot.handle(tgMessage(1102, "/pay"))
        val text = tg.lastScreen().screenText()
        val date = Format.date(until.toString(), Lang.RU)
        assertTrue(text.startsWith("💳 Выберите тариф\n\n"), text)
        assertTrue("\n\n🟢 Ваша подписка активна до $date. Новая оплата продлит её." in text, text)
        assertFalse("—" in text || "–" in text, text)

        bot.handle(tgCallback(1102, "lang:en", messageId = tg.screenId(), photo = true))
        bot.handle(tgMessage(1102, "/pay"))
        val en = tg.lastScreen().screenText()
        assertTrue(en.startsWith("💳 Choose a plan\n\n"), en)
        assertTrue("🟢 Your subscription is active until ${Format.date(until.toString(), Lang.EN)}. A new payment adds to it." in en, en)

        bot.handle(tgCallback(1102, "lang:de", messageId = tg.screenId(), photo = true))
        bot.handle(tgMessage(1102, "/pay"))
        val de = tg.lastScreen().screenText()
        assertTrue(de.startsWith("💳 Wähle einen Tarif\n\n"), de)
        assertTrue("🟢 Dein Abo ist aktiv bis ${Format.date(until.toString(), Lang.DE)}. Eine neue Zahlung verlängert es." in de, de)
    }

    @Test fun `the payment screen shows the selected plan, devices, traffic and the next step`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(1103, "/pay"))
        val month = tariff(MONTH)
        val year = tariff(YEAR)
        bot.handle(tgCallback(1103, "buy:$month", messageId = tg.screenId(), photo = true))
        assertEquals(
            """
            Pro на месяц - 300 ₽ за 1 месяц

            📱 Устройства: до 5 штук
            🚀 Трафик: безлимитный
            ⚡ Доступ: мгновенно после оплаты
            📅 с 15 октября 2026 по 15 ноября 2026

            Нажмите кнопку ниже, чтобы перейти к оплате. Ключ придёт прямо в этот чат 👇
            """.trimIndent(),
            tg.lastScreen().screenText(),
        )
        assertTrue(tg.lastScreen().buttons().any { it.first == "Оплатить 300 ₽" }, tg.lastScreen().buttons().toString())
        assertFalse("—" in tg.lastScreen().screenText())

        bot.handle(tgCallback(1103, "pay", messageId = tg.screenId()))
        bot.handle(tgCallback(1103, "buy:$year", messageId = tg.screenId(), photo = true))
        assertEquals(
            """
            Pro на год - 2${'\u00A0'}500 ₽ за 12 месяцев

            📱 Устройства: до 5 штук
            🚀 Трафик: безлимитный
            ⚡ Доступ: мгновенно после оплаты
            📅 с 15 октября 2026 по 15 октября 2027

            Нажмите кнопку ниже, чтобы перейти к оплате. Ключ придёт прямо в этот чат 👇
            """.trimIndent(),
            tg.lastScreen().screenText(),
        )
    }

    @Test fun `the payment screen follows the language and a limited traffic plan`() = harness {
        val owner = signIn("owner@test.dev").api
        val week = owner.createTariff(TariffReq("Неделя", 7, DurationUnit.DAYS, 9_900, 199, deviceLimit = 1, trafficGb = 50, sort = 5)).tariffs.single { it.name == "Неделя" }
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(1104, "/start"))
        bot.handle(tgCallback(1104, "buy:${week.id}", messageId = tg.screenId(), photo = true))
        assertEquals(
            """
            Неделя - 99 ₽ за 7 дней

            📱 Устройства: до 1 штуки
            🚀 Трафик: 50,0 ГБ в месяц
            ⚡ Доступ: мгновенно после оплаты
            📅 с 15 октября 2026 по 22 октября 2026

            Нажмите кнопку ниже, чтобы перейти к оплате. Ключ придёт прямо в этот чат 👇
            """.trimIndent(),
            tg.lastScreen().screenText(),
        )

        bot.handle(tgCallback(1104, "lang:en", messageId = tg.screenId()))
        bot.handle(tgCallback(1104, "buy:${week.id}", messageId = tg.screenId()))
        assertEquals(
            """
            Неделя - ${Format.money(199, "EUR", Lang.EN)} for 7 days

            📱 Devices: up to 1 device
            🚀 Traffic: ${Format.bytes(50_000_000_000L, Lang.EN)} a month
            ⚡ Access: instantly after payment
            📅 15 Oct 2026 to 22 Oct 2026

            Tap the button below to go to payment. The key arrives right in this chat 👇
            """.trimIndent(),
            tg.lastScreen().screenText(),
        )

        bot.handle(tgCallback(1104, "lang:de", messageId = tg.screenId()))
        bot.handle(tgCallback(1104, "buy:${week.id}", messageId = tg.screenId()))
        assertEquals(
            """
            Неделя - ${Format.money(199, "EUR", Lang.DE)} für 7 Tage

            📱 Geräte: bis zu 1 Gerät
            🚀 Datenvolumen: ${Format.bytes(50_000_000_000L, Lang.DE)} pro Monat
            ⚡ Zugang: sofort nach der Zahlung
            📅 15. Oktober 2026 bis 22. Oktober 2026

            Tippe unten auf den Button, um zur Zahlung zu gehen. Der Schlüssel kommt direkt in diesen Chat 👇
            """.trimIndent(),
            tg.lastScreen().screenText(),
        )
        assertFalse("—" in tg.lastScreen().screenText())
    }
}
