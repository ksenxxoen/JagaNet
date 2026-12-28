package dev.jaganet.server

import dev.jaganet.api.Format
import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.telegram.BotMedia
import dev.jaganet.server.telegram.ChatLanes
import dev.jaganet.server.telegram.TelegramBot
import dev.jaganet.server.telegram.TelegramConfig
import dev.jaganet.server.telegram.TelegramException
import dev.jaganet.server.telegram.TelegramRunner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The bot's speed and its new screens (issue #160): taps never wait for answerCallbackQuery, a slow
 * Telegram call holds neither other users nor one chat for long, fast taps collapse to the last one,
 * banners go by file_id, and every number on the screens comes from the settings and tariffs.
 */
class TelegramSpeedTest {
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun ms(since: Long) = (System.nanoTime() - since) / 1_000_000L

    private suspend fun Harness.userIdOfTelegram(tgId: Long) = ctx.db.run { it.one("SELECT id FROM users WHERE telegram_id=?", tgId)!!.str("id") }

    /* ---------------- taps and queues ---------------- */

    @Test fun `answerCallbackQuery does not hold the screen, even when it hangs or fails`() = harness {
        val tg = NumberedTelegram()
        val sc = scope()
        val bot = TelegramBot(services, tg, sc)
        bot.handle(tgMessage(901, "/start"))
        val menuId = tg.screenId()

        tg.delays["answerCallbackQuery"] = 60_000
        val t0 = System.nanoTime()
        withTimeout(5_000) { bot.handle(tgCallback(901, "section:settings", messageId = menuId, photo = true)) }
        assertTrue(ms(t0) < 2_000, "the screen waited for the answer: ${ms(t0)} ms")
        assertTrue("Настройки" in tg.lastScreen().screenText())

        tg.delays.remove("answerCallbackQuery")
        tg.fail["answerCallbackQuery"] = TelegramException("answerCallbackQuery: Bad Request: query is too old", 400)
        bot.handle(tgCallback(901, "help", messageId = menuId))
        assertTrue("/start" in tg.lastScreen().screenText())
        sc.cancel()
    }

    @Test fun `a slow chat does not hold other chats, and one chat waits at most the stall time`() = runBlocking {
        val sc = scope()
        val done = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        val lanes = ChatLanes(sc, Duration.ofMillis(300), handle = { u ->
            val tag = u["tag"]!!.jsonPrimitive.content
            if (tag == "hang") gate.await()
            done += tag
        }, dropped = {})
        fun upd(tag: String) = buildJsonObject { put("tag", tag) }

        lanes.submit(1, upd("hang"))
        lanes.submit(2, upd("other"))
        withTimeout(1_000) { while ("other" !in done) delay(10) }
        // The same chat: the next update starts after the stall time, not after the hung one.
        val t0 = System.nanoTime()
        lanes.submit(1, upd("next"))
        withTimeout(2_000) { while ("next" !in done) delay(10) }
        assertTrue(ms(t0) in 200..1_500, "waited ${ms(t0)} ms")
        assertFalse("hang" in done)
        gate.complete(Unit)
        withTimeout(1_000) { while ("hang" !in done) delay(10) }
        sc.cancel()
    }

    @Test fun `fast repeated taps collapse to the last one, messages are all kept in order`() = runBlocking {
        val sc = scope()
        val done = CopyOnWriteArrayList<String>()
        val skipped = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()
        fun tap(tag: String) = buildJsonObject { put("tag", tag); put("callback_query", buildJsonObject { put("id", tag) }) }
        fun msg(tag: String) = buildJsonObject { put("tag", tag); put("message", buildJsonObject { }) }
        val lanes = ChatLanes(sc, Duration.ofSeconds(10), handle = { u ->
            val tag = u["tag"]!!.jsonPrimitive.content
            if (tag == "first") gate.await()
            done += tag
        }, dropped = { u -> skipped += u["tag"]!!.jsonPrimitive.content })

        lanes.submit(7, tap("first"))
        delay(50)
        for (t in listOf("tap1", "tap2")) lanes.submit(7, tap(t))
        lanes.submit(7, msg("text1"))
        for (t in listOf("tap3", "tap4")) lanes.submit(7, tap(t))
        lanes.submit(7, msg("text2"))
        gate.complete(Unit)
        withTimeout(2_000) { while (done.size < 4) delay(10) }
        delay(100)
        assertEquals(listOf("first", "text1", "tap4", "text2"), done.toList())
        assertEquals(setOf("tap1", "tap2", "tap3"), skipped.toSet())
        sc.cancel()
    }

    @Test fun `through the runner a hung Telegram call of one user does not delay another`() = harness {
        val tg = NumberedTelegram()
        val sc = scope()
        val bot = TelegramBot(services, tg, sc)
        val runner = TelegramRunner(bot, tg, TelegramConfig(), services, sc, stall = Duration.ofMillis(500))
        runner.submit(tgMessage(911, "/start"))
        runner.submit(tgMessage(912, "/start"))
        withTimeout(5_000) { while (tg.texts(911).size < 2 || tg.texts(912).size < 2) delay(20) }

        // Every edit for chat 911 hangs; chat 912 still gets its screen at once.
        val slow = object : dev.jaganet.server.telegram.TelegramApi {
            override suspend fun call(method: String, params: JsonObject, upload: dev.jaganet.server.telegram.Upload?): kotlinx.serialization.json.JsonElement {
                if (params["chat_id"]?.jsonPrimitive?.content == "911" && method.startsWith("edit")) delay(30_000)
                return tg.call(method, params, upload)
            }
        }
        val bot2 = TelegramBot(services, slow, sc)
        val runner2 = TelegramRunner(bot2, slow, TelegramConfig(), services, sc, stall = Duration.ofMillis(500))
        runner2.submit(tgCallback(911, "help", messageId = 100, photo = true))
        val before = tg.sent("editMessageMedia").size
        val t0 = System.nanoTime()
        runner2.submit(tgCallback(912, "help", messageId = 101, photo = true))
        withTimeout(3_000) { while (tg.sent("editMessageMedia").size == before) delay(10) }
        assertTrue(ms(t0) < 1_500, "chat 912 waited ${ms(t0)} ms")
        assertEquals("912", tg.sent("editMessageMedia").last()["chat_id"]!!.jsonPrimitive.content)
        sc.cancel()
    }

    /* ---------------- banners by file_id ---------------- */

    private val jpeg = ByteArray(2_000) { it.toByte() }
    private val mp4 = ByteArray(3_000) { (it * 7).toByte() }

    private fun Harness.mediaBot(tg: NumberedTelegram, files: Map<String, ByteArray>) =
        TelegramBot(services, tg, media = BotMedia(ctx) { files[it] })

    @Test fun `banners are uploaded once, then sent by file_id, and a refused id is uploaded again once`() = harness {
        val files = mapOf(BotMedia.WELCOME to mp4, BotMedia.MENU to jpeg, BotMedia.SETTINGS to jpeg.copyOf(1_500))
        val tg = NumberedTelegram()
        val bot = mediaBot(tg, files)
        bot.handle(tgMessage(921, "/start"))
        // The welcome animation (with the «Меню» keyboard), then the menu banner: two uploads.
        val anim = tg.sent("sendAnimation").single()
        assertTrue(anim.screenText().startsWith("BoopVPN"), anim.toString())
        assertTrue("Меню" in anim["reply_markup"].toString())
        assertEquals(listOf("sendAnimation", "sendPhoto"), tg.uploads.map { it.first })
        assertEquals("video/mp4", tg.uploads[0].second.contentType)
        assertEquals("image/jpeg", tg.uploads[1].second.contentType)
        assertEquals(2, ctx.db.run { it.one("SELECT count(*)::int AS n FROM telegram_media") }!!.int("n"))

        // Another user: the same banner by its file_id, no upload.
        bot.handle(tgMessage(922, "/start"))
        assertEquals(2, tg.uploads.size)
        val photo = tg.sent("sendPhoto").last()
        assertEquals(tg.sent("sendAnimation").size, 2)
        assertTrue(photo["photo"]!!.jsonPrimitive.content.startsWith("fid-"), photo.toString())

        // Taps on the picture: a screen with its own banner changes picture and caption in one call, by file_id.
        val menuId = tg.lastMessageId("sendPhoto")
        tg.calls.clear()
        bot.handle(tgCallback(922, "section:settings", messageId = menuId, photo = true))
        assertEquals(listOf("editMessageMedia"), tg.calls.map { it.first }.filter { it != "answerCallbackQuery" })
        val edit = tg.sent("editMessageMedia").single()
        assertEquals("photo", edit["media"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue("Настройки" in edit.screenText())
        // A screen without its own banner keeps the picture and changes the caption.
        bot.handle(tgCallback(922, "notify", messageId = menuId, photo = true))
        assertTrue("Уведомления" in tg.sent("editMessageCaption").single().screenText())
        // No help banner: still one call, the caption.
        bot.handle(tgCallback(922, "help", messageId = menuId, photo = true))
        assertEquals(2, tg.sent("editMessageCaption").size)

        // A new bot (after a restart) reads the ids from the database.
        val tg2 = NumberedTelegram()
        mediaBot(tg2, files).handle(tgMessage(923, "/menu"))
        assertTrue(tg2.uploads.isEmpty())
        // Telegram no longer knows the id: forgotten, uploaded again, once.
        val tg3 = NumberedTelegram()
        tg3.failOnce["sendPhoto"] = TelegramException("sendPhoto: Bad Request: wrong file identifier/HTTP URL specified", 400)
        val bot3 = mediaBot(tg3, files)
        bot3.handle(tgMessage(924, "/menu"))
        assertEquals(2, tg3.sent("sendPhoto").size)
        assertEquals(1, tg3.uploads.size)
        bot3.handle(tgMessage(925, "/menu"))
        assertEquals(1, tg3.uploads.size)
    }

    @Test fun `without the files every screen is text, as before`() = harness {
        val tg = NumberedTelegram()
        val bot = mediaBot(tg, emptyMap())
        bot.handle(tgMessage(931, "/start"))
        bot.handle(tgCallback(931, "pay", messageId = tg.lastMessageId("sendMessage")))
        bot.handle(tgCallback(931, "invite", messageId = tg.lastMessageId("sendMessage")))
        assertTrue(tg.sent("sendPhoto").isEmpty() && tg.sent("sendAnimation").isEmpty() && tg.uploads.isEmpty())
        assertTrue(tg.sent("editMessageText").size >= 2)
    }

    @Test fun `the banners in the repository are small`() {
        val dir = File("src/main/resources/${BotMedia.DIR}")
        val files = dir.listFiles()?.filter { it.isFile && it.extension in setOf("jpg", "mp4", "png", "gif") }.orEmpty()
        for (f in files) {
            assertTrue(f.name in BotMedia.ALL, "unknown file ${f.name}")
            val limit = if (f.extension == "mp4") 300_000 else 150_000
            assertTrue(f.length() <= limit, "${f.name}: ${f.length()} bytes, limit $limit")
        }
        // Classpath and files agree: what is in the repository is what the bot sends.
        for (name in BotMedia.ALL) assertEquals(File(dir, name).isFile, BotMedia.resource(name) != null, name)
    }

    /* ---------------- texts from the settings ---------------- */

    private val plans = mapOf("FREE_DAYS" to "10", "FREE_MONTHLY_GB" to "50", "FREE_DEVICE_LIMIT" to "3")

    @Test fun `the menu shows the free plan, then the ended trial, then Pro, all from the settings`() = harness(plans) {
        val tg = NumberedTelegram()
        val bot = TelegramBot(services, tg)
        bot.handle(tgMessage(941, "/start"))
        val welcome = tg.sent("sendAnimation").first().screenText()
        assertTrue("Пробный период 10 дней бесплатно" in welcome, welcome)
        assertTrue("+14 дней за каждого друга" in welcome, welcome)
        assertTrue("Запуск бота: /start" in welcome, welcome)
        var menu = tg.lastScreen().screenText()
        assertTrue("💎 Тариф: Пробный период" in menu, menu)
        assertTrue("📊 Трафик: 0,0 ГБ / 50,0 ГБ" in menu, menu)
        assertTrue("📱 Устройства: 0 из 3" in menu, menu)
        assertTrue("🎁 Пробный период до 25 октября 2026" in menu, menu)

        val uid = userIdOfTelegram(941)
        clock = clock.plus(Duration.ofDays(11))
        bot.invalidate(uid)
        bot.handle(tgMessage(941, "/menu"))
        menu = tg.lastScreen().screenText()
        assertTrue("⛔ Пробный период закончился" in menu, menu)

        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), dev.jaganet.server.services.Channel.WEB).id)
        bot.handle(tgMessage(941, "/menu"))
        menu = tg.lastScreen().screenText()
        assertTrue("💎 Тариф: Pro" in menu && "/ без лимита" in menu, menu)
        // markPaid issues a key: one device of the tariff's five.
        assertTrue("📱 Устройства: 1 из 5" in menu, menu)
        assertTrue("✅ Подписка активна до" in menu, menu)
    }

    @Test fun `the pay screen lists the plans on sale with their real prices and terms`() = harness {
        val tg = NumberedTelegram()
        val bot = TelegramBot(services, tg).also { services.bot = it }
        bot.handle(tgMessage(951, "/pay"))
        val screen = tg.lastScreen()
        val onSale = services.tariffs.onSale(Lang.RU)
        assertTrue(onSale.size >= 2)
        val buttons = screen.buttons()
        for (t in onSale) {
            val price = Format.money(t.priceMinor, t.currency, Lang.RU)
            assertTrue(buttons.any { it.second == "buy:${t.id}" && price in it.first && t.name in it.first }, "$price in $buttons")
            assertTrue(Format.terms(t.deviceLimit, t.monthlyDataLimitBytes, Lang.RU) in screen.screenText(), screen.screenText())
        }
        assertTrue("🎁 14 дней Pro за друга" to "invite" in buttons, buttons.toString())
        assertEquals(listOf("support", "menu"), buttons.takeLast(2).map { it.second })
        // No zero-price plan is made for the gift.
        assertTrue(onSale.none { it.priceMinor == 0L })

        // The admin changes a price: the bot shows it at once (the cache is dropped).
        val owner = signIn("owner@test.dev")
        val t = services.tariffs.all().first { it.name == MONTH }
        val res = b.createClient {}.put("/v1/admin/tariffs/${t.id}") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(dev.jaganet.api.TariffReq.serializer(), dev.jaganet.api.TariffReq(MONTH, 1, dev.jaganet.api.DurationUnit.MONTHS, 12_300, 500, 5, sort = 1)))
        }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        bot.handle(tgMessage(951, "/pay"))
        assertTrue(tg.lastScreen().buttons().any { "123" in it.first }, tg.lastScreen().buttons().toString())
    }

    @Test fun `rewards off, no news and no group hide their buttons and lines`() = harness(mapOf("REFERRAL_REWARD_DAYS" to "0")) {
        val tg = NumberedTelegram()
        val bot = TelegramBot(services, tg)
        bot.handle(tgMessage(961, "/start"))
        val welcome = tg.sent("sendAnimation").first().screenText()
        assertFalse("каждого друга" in welcome || "бесплатно\n" in welcome.substringAfter("YouTube"), welcome)
        val menu = tg.lastScreen().buttons()
        assertTrue(menu.none { it.second == "invite" || "Новости" in it.first || "группа" in it.first }, menu.toString())
        bot.handle(tgMessage(961, "/pay"))
        assertTrue(tg.lastScreen().buttons().none { it.second == "invite" })
        bot.handle(tgMessage(961, "/help"))
        assertFalse("/community" in tg.lastScreen().screenText())
        assertTrue(tg.lastScreen().buttons().none { "группа" in it.first })
    }

    @Test fun `with news, group and a support account the buttons open them`() = harness(
        mapOf("TELEGRAM_NEWS_URL" to "https://t.me/example_news", "TELEGRAM_COMMUNITY_URL" to "https://t.me/example_group", "TELEGRAM_SUPPORT_URL" to "https://t.me/example_support"),
    ) {
        val tg = NumberedTelegram()
        val bot = TelegramBot(services, tg)
        bot.handle(tgMessage(971, "/start"))
        assertTrue("📰 Новости" to "https://t.me/example_news" in tg.lastScreen().buttons())
        bot.handle(tgMessage(971, "/help"))
        val help = tg.lastScreen()
        assertTrue("💬 Поддержка" to "support" in help.buttons(), help.buttons().toString())
        assertTrue("👥 Наша группа в Telegram" to "https://t.me/example_group" in help.buttons())
        assertTrue("/community" in help.screenText())
        bot.handle(tgMessage(971, "/pay"))
        assertTrue("🆘 Поддержка" to "support" in tg.lastScreen().buttons())
        bot.handle(tgMessage(971, "/support"))
        val support = tg.lastScreen()
        assertTrue("@example_support" in support.screenText(), support.screenText())
        assertTrue("https://t.me/example_support" in support.screenText(), support.screenText())
        assertTrue(support.buttons().any { it.second == "https://t.me/example_support" }, support.buttons().toString())
        assertNull(TelegramConfig.load(mapOf("TELEGRAM_NEWS_URL" to "http://insecure.example")).newsUrl)
        assertNull(TelegramConfig.load(mapOf("TELEGRAM_SUPPORT_URL" to "javascript:alert(1)")).supportUrl)
        assertEquals("https://t.me/BoopVPN_Sup", TelegramConfig.load(emptyMap()).supportAccountUrl())
        assertEquals("@BoopVPN_Sup", TelegramConfig.load(emptyMap()).supportAccountLabel())
        assertNull(TelegramConfig.load(emptyMap()).newsUrl)
    }

    @Test fun `the invite screen shows the 30-day block only to those with referral analytics`() = harness(mapOf("REFERRALS_PUBLIC" to "0")) {
        val tg = NumberedTelegram()
        val bot = TelegramBot(services, tg)
        bot.handle(tgMessage(981, "/invite"))
        var text = tg.lastScreen().screenText()
        assertTrue("🎁 Получить 14 дней бесплатно" in text, text)
        assertTrue("Ссылка на сайт" in text && "Приглашено 0" in text && "Оплатили 0" in text && "Получено дней 0" in text, text)
        assertFalse("Последние 30 дней" in text, text)
        assertTrue(tg.lastScreen().buttons().first().second.endsWith("#/invite"))

        ctx.db.run { it.exec("UPDATE users SET role='owner' WHERE telegram_id=981") }
        bot.invalidate(userIdOfTelegram(981))
        bot.handle(tgMessage(981, "/invite"))
        text = tg.lastScreen().screenText()
        assertTrue("Последние 30 дней" in text && "Переходы" in text && "Регистрации" in text, text)
        assertTrue("для каждой кампании" in text, text)
        assertTrue(tg.lastScreen().buttons().first().second.endsWith("#/referrals"))
    }

    @Test fun `a start with a referral code still counts the click`() = harness {
        val inviter = signIn("inviter2@example.com")
        val code = services.referrals.stats(inviter.session.user.id, dev.jaganet.api.ReferralPeriod.D30).links.first { it.main }.code
        val bot = TelegramBot(services, NumberedTelegram())
        bot.handle(tgMessage(991, "/start ref_$code"))
        assertEquals(1, ctx.db.run { it.one("SELECT count(*)::int AS n FROM referral_clicks WHERE channel='telegram'") }!!.int("n"))
        assertEquals(1, services.referrals.stats(inviter.session.user.id, dev.jaganet.api.ReferralPeriod.D30).totals.signups)
    }

    @Test fun `every update is timed, with the slowest call`() = harness {
        val tg = NumberedTelegram()
        val bot = TelegramBot(services, tg)
        tg.delays["sendAnimation"] = 30
        tg.delays["sendPhoto"] = 30
        bot.handle(tgMessage(995, "/start"))
        val snap = bot.metrics.snapshot()
        assertEquals(1, snap.updates)
        assertTrue(snap.updateP50!! >= 60, snap.toString())
        assertNotNull(snap.byMethod.firstOrNull { it.first == "sendAnimation" })
        assertNotNull(snap.byMethod.firstOrNull { it.first == "sendPhoto" })
        tg.fail["editMessageMedia"] = TelegramException("editMessageMedia: HttpTimeoutException", 0, timeout = true)
        runCatching { bot.handle(tgCallback(995, "help", messageId = tg.screenId(), photo = true)) }
        assertEquals(1, bot.metrics.snapshot().timeouts)
    }

    /* ---------------- before / after ---------------- */

    /**
     * A typical tap on a fake Bot API where every call takes [latency]: before issue #160 a tap cost
     * answerCallbackQuery and then editMessageText one after another (2 × latency); now the answer
     * goes in parallel and the screen is one call. Printed for the pull request.
     */
    @Test fun `a tap costs one Bot API round trip`() = harness {
        for (latency in listOf(200L, 2_000L)) {
            val tg = NumberedTelegram()
            val sc = scope()
            val bot = TelegramBot(services, tg, sc)
            val chat = 996 + latency
            bot.handle(tgMessage(chat, "/start"))
            val menuId = tg.screenId()
            tg.delays["*"] = latency
            val t0 = System.nanoTime()
            bot.handle(tgCallback(chat, "section:settings", messageId = menuId, photo = true))
            val tap = ms(t0)
            val t1 = System.nanoTime()
            bot.handle(tgMessage(chat, "/start"))
            val start = ms(t1)
            // A new user's first /start: the welcome animation, then the menu photo (two calls, in this order).
            val t2 = System.nanoTime()
            bot.handle(tgMessage(chat + 1, "/start"))
            val first = ms(t2)
            println("issue160 latency=$latency ms: tap $tap ms, repeated /start $start ms, first /start $first ms")
            assertTrue(first < latency * 2.5 + 300, "first /start took $first ms at $latency ms per call")
            assertTrue(tap < latency * 1.5 + 300, "tap took $tap ms at $latency ms per call")
            assertTrue(start < latency * 1.5 + 300, "/start took $start ms at $latency ms per call")
            sc.cancel()
        }
    }
}
