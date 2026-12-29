package dev.jaganet.server

import dev.jaganet.server.services.Channel
import dev.jaganet.server.telegram.BroadcastAudience
import dev.jaganet.server.telegram.TelegramBot
import dev.jaganet.server.telegram.TelegramBroadcast
import dev.jaganet.server.telegram.TelegramException
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TelegramBroadcastTest {
    private suspend fun Harness.userIdOfTelegram(tgId: Long) =
        ctx.db.run { it.one("SELECT id FROM users WHERE telegram_id=?", tgId)?.str("id") }

    private fun Harness.bot(
        tg: NumberedTelegram,
        pause: suspend (Long) -> Unit = {},
    ) = TelegramBot(services, tg, broadcastPause = pause, broadcastPaceMs = 0).also {
        services.bot = it
        it.username = "boop_test_bot"
    }

    private suspend fun Harness.makeOwner(bot: TelegramBot, chat: Long) {
        bot.handle(tgMessage(chat, "/start"))
        ctx.db.run { it.exec("UPDATE users SET role='owner' WHERE telegram_id=?", chat) }
        bot.invalidate(userIdOfTelegram(chat)!!)
    }

    private suspend fun Harness.pay(chat: Long) {
        val uid = userIdOfTelegram(chat)!!
        services.payments.markPaid(services.payments.create(uid, tariff(MONTH), Channel.TELEGRAM).id)
    }

    private fun NumberedTelegram.copiesTo(chat: Long) =
        sent("copyMessage").filter { it["chat_id"]!!.jsonPrimitive.content == chat.toString() }

    private fun NumberedTelegram.broadcastCopies() =
        sent("copyMessage").filter { it["from_chat_id"] != null }

    @Test fun `only the owner sees broadcast and a regular user is denied`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        bot.handle(tgMessage(11, "/start"))
        assertTrue(tg.lastScreen().buttons().none { it.second == "bc" || it.first.contains("Рассылка") })

        bot.handle(tgMessage(11, "/broadcast"))
        assertTrue(tg.lastScreen().buttons().none { it.second.startsWith("bc") })
        assertTrue("Выберите, кому отправить" !in tg.lastScreen().screenText())

        bot.handle(tgCallback(11, "bc"))
        bot.handle(tgCallback(11, "bc:all"))
        bot.handle(tgCallback(11, "bc:btn:pay"))
        bot.handle(tgCallback(11, "bc:btn:menu"))
        bot.handle(tgCallback(11, "bc:ok"))
        assertTrue(tg.sent("copyMessage").isEmpty())
        assertTrue("Рассылка запущена" !in tg.texts(11).joinToString())

        makeOwner(bot, 12)
        bot.handle(tgMessage(12, "/menu"))
        assertTrue(tg.lastScreen().buttons().any { it.second == "bc" })
        bot.handle(tgMessage(12, "/broadcast"))
        assertTrue("Выберите, кому отправить сообщение." in tg.lastScreen().screenText())
        assertEquals(listOf("bc:all", "bc:paid", "bc:free", "bc:cancel"), tg.lastScreen().buttons().map { it.second })
    }

    @Test fun `audience filters count telegram users by subscription`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 21)
        bot.handle(tgMessage(22, "/start"))
        bot.handle(tgMessage(23, "/start"))
        pay(22)
        ctx.db.run { it.exec("UPDATE users SET tg_blocked_at=? WHERE telegram_id=23", ctx.now()) }

        val q = TelegramBroadcast(ctx, tg, pause = {}, paceMs = 0)
        assertEquals(2, q.count(BroadcastAudience.ALL))
        assertEquals(2, q.count(BroadcastAudience.PAID))
        assertEquals(0, q.count(BroadcastAudience.UNPAID))

        bot.handle(tgMessage(24, "/start"))
        assertEquals(3, q.count(BroadcastAudience.ALL))
        assertEquals(2, q.count(BroadcastAudience.PAID))
        assertEquals(1, q.count(BroadcastAudience.UNPAID))
        assertEquals(listOf(24L), q.recipients(BroadcastAudience.UNPAID).map { it.chatId })
    }

    @Test fun `confirm sends and cancel does not`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 31)
        bot.handle(tgMessage(32, "/start"))
        bot.handle(tgMessage(33, "/start"))

        bot.handle(tgMessage(31, "/broadcast"))
        bot.handle(tgCallback(31, "bc:all"))
        bot.handle(tgMessage(31, "Hello everyone", messageId = 50))
        assertTrue("Выберите, какие кнопки будут под сообщением." in tg.lastScreen().screenText())
        assertEquals(
            listOf("bc:btn:none", "bc:btn:pay", "bc:btn:connect", "bc:btn:invite", "bc:btn:support", "bc:btn:menu", "bc:cancel"),
            tg.lastScreen().buttons().map { it.second },
        )
        assertTrue(tg.copiesTo(31).isEmpty())
        bot.handle(tgCallback(31, "bc:btn:none"))
        val preview = tg.lastScreen().screenText()
        assertTrue("Это предпросмотр. Рассылка ещё не отправлена, нажмите «Подтвердить»." in preview, preview)
        assertTrue("Предпросмотр рассылки" in preview, preview)
        assertTrue("Все пользователи бота" in preview, preview)
        assertTrue("3 получателя" in preview, preview)
        assertTrue("Кнопки: Без кнопок" in preview, preview)
        assertTrue("Пока вы не подтвердите, ничего не отправится." in preview)
        assertEquals(listOf("bc:ok", "bc:cancel"), tg.lastScreen().buttons().map { it.second })
        assertEquals(1, tg.copiesTo(31).size)
        assertTrue(tg.copiesTo(31).single()["reply_markup"] == null)
        assertTrue(tg.copiesTo(32).isEmpty() && tg.copiesTo(33).isEmpty())

        bot.handle(tgCallback(31, "bc:cancel"))
        assertTrue("Рассылка отменена" in tg.lastScreen().screenText())
        assertTrue(tg.copiesTo(32).isEmpty() && tg.copiesTo(33).isEmpty())

        bot.handle(tgMessage(31, "/broadcast"))
        bot.handle(tgCallback(31, "bc:all"))
        bot.handle(tgMessage(31, "Hello everyone", messageId = 51))
        bot.handle(tgCallback(31, "bc:btn:none"))
        bot.handle(tgCallback(31, "bc:ok"))
        assertEquals(1, tg.copiesTo(32).size)
        assertEquals(1, tg.copiesTo(33).size)
        val report = tg.texts(31).last { "Рассылка завершена" in it }
        assertTrue("Получателей 3" in report, report)
        assertTrue("Доставлено 3" in report, report)
        assertTrue("Заблокировали бота или недоступны 0" in report, report)

        bot.handle(tgCallback(31, "bc:ok"))
        assertEquals(1, tg.copiesTo(32).size)
        assertEquals(1, tg.copiesTo(33).size)
    }

    @Test fun `429 waits retry_after and retries the same chat`() = harness {
        val pauses = mutableListOf<Long>()
        val tg = NumberedTelegram()
        val bot = bot(tg) { pauses += it }
        makeOwner(bot, 41)
        bot.handle(tgMessage(42, "/start"))
        tg.failOnceChat[42] = TelegramException("copyMessage: Too Many Requests", 429, retryAfter = 2)

        bot.handle(tgMessage(41, "/broadcast"))
        bot.handle(tgCallback(41, "bc:all"))
        bot.handle(tgMessage(41, "Ping", messageId = 60))
        bot.handle(tgCallback(41, "bc:btn:none"))
        bot.handle(tgCallback(41, "bc:ok"))

        assertTrue(pauses.contains(2_000L), pauses.toString())
        assertEquals(2, tg.copiesTo(42).size)
        val report = tg.texts(41).last { "Рассылка завершена" in it }
        assertTrue("Доставлено 2" in report, report)
        assertTrue("Другие ошибки 0" in report, report)
    }

    @Test fun `403 blocked user is skipped and the rest still get the message`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 51)
        bot.handle(tgMessage(52, "/start"))
        bot.handle(tgMessage(53, "/start"))
        tg.failChat[52] = TelegramException("copyMessage: Forbidden: bot was blocked by the user", 403)

        bot.handle(tgMessage(51, "/broadcast"))
        bot.handle(tgCallback(51, "bc:all"))
        bot.handle(tgMessage(51, "Ping", messageId = 70))
        bot.handle(tgCallback(51, "bc:btn:none"))
        bot.handle(tgCallback(51, "bc:ok"))

        assertEquals(1, tg.copiesTo(52).size)
        assertEquals(1, tg.copiesTo(53).size)
        val report = tg.texts(51).last { "Рассылка завершена" in it }
        assertTrue("Получателей 3" in report, report)
        assertTrue("Доставлено 2" in report, report)
        assertTrue("Заблокировали бота или недоступны 1" in report, report)
        assertTrue(ctx.db.run { it.one("SELECT tg_blocked_at FROM users WHERE telegram_id=52") }!!["tg_blocked_at"] != null)
    }

    @Test fun `400 chat not found does not abort the broadcast`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 61)
        bot.handle(tgMessage(62, "/start"))
        tg.failChat[62] = TelegramException("copyMessage: Bad Request: chat not found", 400)

        bot.handle(tgMessage(61, "/broadcast"))
        bot.handle(tgCallback(61, "bc:all"))
        bot.handle(tgPhoto(61, "News", messageId = 80))
        bot.handle(tgCallback(61, "bc:btn:none"))
        assertTrue("2 получателя" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
        bot.handle(tgCallback(61, "bc:ok"))
        val report = tg.texts(61).last { "Рассылка завершена" in it }
        assertTrue("Доставлено 1" in report, report)
        assertTrue("Заблокировали бота или недоступны 1" in report, report)
        assertEquals(1, tg.copiesTo(62).size)
        assertEquals(1, tg.copiesTo(61).count { it["message_id"]!!.jsonPrimitive.content == "80" })
        assertEquals(2, tg.copiesTo(61).size)
    }

    @Test fun `paid audience skips users without a subscription`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 71)
        bot.handle(tgMessage(72, "/start"))
        bot.handle(tgMessage(73, "/start"))
        pay(72)

        bot.handle(tgMessage(71, "/broadcast"))
        bot.handle(tgCallback(71, "bc:paid"))
        bot.handle(tgMessage(71, "Paid only", messageId = 90))
        bot.handle(tgCallback(71, "bc:btn:none"))
        assertTrue("2 получателя" in tg.lastScreen().screenText(), tg.lastScreen().screenText())
        bot.handle(tgCallback(71, "bc:ok"))
        assertEquals(1, tg.copiesTo(72).size)
        assertTrue(tg.copiesTo(73).isEmpty())
        assertFalse(tg.broadcastCopies().any { it["chat_id"]!!.jsonPrimitive.content == "73" })
    }

    @Test fun `button picker attaches the chosen keyboard and localizes it per recipient`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 81)
        bot.handle(tgMessage(82, "/start"))
        bot.handle(tgMessage(83, "/start"))
        ctx.db.run { it.exec("UPDATE users SET lang='en' WHERE telegram_id=83") }

        bot.handle(tgMessage(81, "/broadcast"))
        bot.handle(tgCallback(81, "bc:all"))
        bot.handle(tgMessage(81, "Pay now", messageId = 100))
        bot.handle(tgCallback(81, "bc:btn:pay"))
        val preview = tg.lastScreen().screenText()
        assertTrue("Кнопки: 💳 Оплатить / Продлить" in preview, preview)
        val previewCopy = tg.copiesTo(81).single()
        assertEquals(listOf("💳 Оплатить / Продлить" to "pay"), previewCopy.buttons())

        bot.handle(tgCallback(81, "bc:ok"))
        assertEquals(listOf("💳 Оплатить / Продлить" to "pay"), tg.copiesTo(82).single().buttons())
        assertEquals(listOf("💳 Pay / Extend" to "pay"), tg.copiesTo(83).single().buttons())
        assertTrue(tg.copiesTo(82).single()["reply_markup"] != null)
    }

    @Test fun `main menu broadcast keyboard never includes the owner broadcast button`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 91)
        bot.handle(tgMessage(92, "/start"))

        bot.handle(tgMessage(91, "/broadcast"))
        bot.handle(tgCallback(91, "bc:all"))
        bot.handle(tgMessage(91, "Menu please", messageId = 110))
        bot.handle(tgCallback(91, "bc:btn:menu"))
        assertTrue("Кнопки: 📋 Главное меню (Все меню)" in tg.lastScreen().screenText(), tg.lastScreen().screenText())

        val previewButtons = tg.copiesTo(91).single().buttons()
        assertTrue(previewButtons.any { it.second == "connect" })
        assertTrue(previewButtons.any { it.second == "pay" })
        assertTrue(previewButtons.none { it.second == "bc" || it.first.contains("Рассылка") }, previewButtons.toString())

        bot.handle(tgCallback(91, "bc:ok"))
        val delivered = tg.copiesTo(92).single().buttons()
        assertEquals(previewButtons.map { it.second }, delivered.map { it.second })
        assertTrue(delivered.none { it.second == "bc" || it.first.contains("Рассылка") }, delivered.toString())
        val markup = tg.copiesTo(92).single()["reply_markup"]!!.jsonObject["inline_keyboard"]!!.jsonArray
        assertTrue(markup.isNotEmpty())
    }

    @Test fun `deleted original still delivers from the preview copy`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 101)
        bot.handle(tgMessage(102, "/start"))
        bot.handle(tgMessage(103, "/start"))

        bot.handle(tgMessage(101, "/broadcast"))
        bot.handle(tgCallback(101, "bc:all"))
        bot.handle(tgMessage(101, "Keep this", messageId = 120))
        bot.handle(tgCallback(101, "bc:btn:none"))
        val previewId = tg.lastMessageId("copyMessage")
        tg.goneMessages += "101:120"

        bot.handle(tgCallback(101, "bc:ok"))
        assertEquals(1, tg.copiesTo(102).size)
        assertEquals(1, tg.copiesTo(103).size)
        assertEquals(previewId.toString(), tg.copiesTo(102).single()["message_id"]!!.jsonPrimitive.content)
        assertEquals(previewId.toString(), tg.copiesTo(103).single()["message_id"]!!.jsonPrimitive.content)
        val report = tg.texts(101).last { "Рассылка завершена" in it }
        assertTrue("Доставлено 3" in report, report)
    }

    @Test fun `restart between preview and confirm still sends`() = harness {
        val tg = NumberedTelegram()
        val first = bot(tg)
        makeOwner(first, 111)
        first.handle(tgMessage(112, "/start"))
        first.handle(tgMessage(113, "/start"))

        first.handle(tgMessage(111, "/broadcast"))
        first.handle(tgCallback(111, "bc:all"))
        first.handle(tgMessage(111, "After restart", messageId = 130))
        first.handle(tgCallback(111, "bc:btn:none"))
        assertTrue(tg.copiesTo(112).isEmpty())

        val restarted = bot(tg)
        restarted.handle(tgCallback(111, "bc:ok"))
        assertEquals(1, tg.copiesTo(112).size)
        assertEquals(1, tg.copiesTo(113).size)
        val report = tg.texts(111).last { "Рассылка завершена" in it }
        assertTrue("Доставлено 3" in report, report)
        assertEquals(
            "done",
            ctx.db.run { it.one("SELECT status FROM telegram_broadcasts WHERE status='done'") }!!.str("status"),
        )
    }

    @Test fun `restart mid send resumes without duplicate copies`() = harness {
        val tg = NumberedTelegram()
        var pauses = 0
        val first = TelegramBot(services, tg, broadcastPause = {
            pauses++
            if (pauses == 1) error("simulated restart")
        }, broadcastPaceMs = 1).also {
            services.bot = it
            it.username = "boop_test_bot"
        }
        makeOwner(first, 121)
        first.handle(tgMessage(122, "/start"))
        first.handle(tgMessage(123, "/start"))

        first.handle(tgMessage(121, "/broadcast"))
        first.handle(tgCallback(121, "bc:all"))
        first.handle(tgMessage(121, "Resume me", messageId = 140))
        first.handle(tgCallback(121, "bc:btn:none"))
        first.handle(tgCallback(121, "bc:ok"))

        assertEquals(2, tg.copiesTo(121).size)
        assertTrue(tg.copiesTo(122).isEmpty())
        assertTrue(tg.copiesTo(123).isEmpty())
        assertEquals(
            "sending",
            ctx.db.run { it.one("SELECT status FROM telegram_broadcasts") }!!.str("status"),
        )
        assertTrue(tg.texts(121).none { "Рассылка завершена" in it })

        val restarted = bot(tg)
        restarted.resumeBroadcasts()
        assertEquals(1, tg.copiesTo(122).size)
        assertEquals(1, tg.copiesTo(123).size)
        assertEquals(2, tg.copiesTo(121).size)
        val report = tg.texts(121).last { "Рассылка завершена" in it }
        assertTrue("Получателей 3" in report, report)
        assertTrue("Доставлено 3" in report, report)
        val row = ctx.db.run { it.one("SELECT status, total, delivered, blocked, other_errors FROM telegram_broadcasts") }!!
        assertEquals("done", row.str("status"))
        assertEquals(3, row.int("total"))
        assertEquals(3, row.int("delivered"))
        assertEquals(0, row.int("blocked"))
        assertEquals(0, row.int("other_errors"))
        val pending = ctx.db.run { it.one("SELECT count(*)::int AS n FROM telegram_broadcast_recipients WHERE status='pending'") }!!.int("n")
        assertEquals(0, pending)
    }

    @Test fun `counters match delivered blocked and other errors`() = harness {
        val tg = NumberedTelegram()
        val bot = bot(tg)
        makeOwner(bot, 131)
        bot.handle(tgMessage(132, "/start"))
        bot.handle(tgMessage(133, "/start"))
        bot.handle(tgMessage(134, "/start"))
        tg.failChat[132] = TelegramException("copyMessage: Forbidden: bot was blocked by the user", 403)
        tg.failChat[133] = TelegramException("copyMessage: Bad Request: chat not found", 400)
        tg.failChat[134] = TelegramException("copyMessage: Internal Server Error", 500)

        bot.handle(tgMessage(131, "/broadcast"))
        bot.handle(tgCallback(131, "bc:all"))
        bot.handle(tgMessage(131, "Counts", messageId = 150))
        bot.handle(tgCallback(131, "bc:btn:none"))
        bot.handle(tgCallback(131, "bc:ok"))

        val report = tg.texts(131).last { "Рассылка завершена" in it }
        assertTrue("Получателей 4" in report, report)
        assertTrue("Доставлено 1" in report, report)
        assertTrue("Заблокировали бота или недоступны 2" in report, report)
        assertTrue("Другие ошибки 1" in report, report)

        val row = ctx.db.run { it.one("SELECT status, total, delivered, blocked, other_errors FROM telegram_broadcasts WHERE status='done'") }!!
        assertEquals(4, row.int("total"))
        assertEquals(1, row.int("delivered"))
        assertEquals(2, row.int("blocked"))
        assertEquals(1, row.int("other_errors"))

        val results = ctx.db.run {
            it.query(
                """SELECT u.telegram_id, r.status, r.telegram_error_code
                    FROM telegram_broadcast_recipients r JOIN users u ON u.id = r.user_id
                    ORDER BY u.telegram_id""",
            )
        }
        assertEquals(listOf(131L, 132L, 133L, 134L), results.map { it.long("telegram_id") })
        assertEquals(listOf("delivered", "blocked", "blocked", "error"), results.map { it.str("status") })
        assertEquals(listOf(null, 403, 400, 500), results.map { it.longOrNull("telegram_error_code")?.toInt() })
    }
}
