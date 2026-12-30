package dev.jaganet.server

import dev.jaganet.api.AutoMessageAudience
import dev.jaganet.api.AutoMessageButton
import dev.jaganet.api.AutoMessageEstimateReq
import dev.jaganet.api.AutoMessageFrequency
import dev.jaganet.api.AutoMessageOffsetUnit
import dev.jaganet.api.AutoMessageRuleReq
import dev.jaganet.api.AutoMessageTrigger
import dev.jaganet.api.AutoMessagesRes
import dev.jaganet.server.services.AutoMessages
import dev.jaganet.server.telegram.TelegramApi
import dev.jaganet.server.telegram.TelegramException
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoMessagesTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class RecordingTelegram(
        private val fail: Map<Long, TelegramException> = emptyMap(),
    ) : TelegramApi {
        val sent = mutableListOf<JsonObject>()
        override suspend fun call(method: String, params: JsonObject, upload: dev.jaganet.server.telegram.Upload?): JsonElement {
            if (method == "sendMessage") {
                val chat = params["chat_id"]!!.jsonPrimitive.content.toLong()
                fail[chat]?.let { throw it }
                sent += params
            }
            return JsonObject(emptyMap())
        }
    }

    private suspend fun Harness.person(
        chat: Long,
        created: Instant = clock.minus(Duration.ofDays(10)),
        referredBy: String? = null,
    ): String {
        val id = UUID.randomUUID().toString()
        ctx.db.run {
            if (referredBy == null) {
                it.exec(
                    """INSERT INTO users (id, email, role, referral_code, created_at, telegram_id, tg_notify)
                       VALUES (?::uuid, ?, 'user', ?, ?, ?, TRUE)""",
                    id, "tg$chat@telegram.invalid", "ref$chat", created, chat,
                )
            } else {
                it.exec(
                    """INSERT INTO users (id, email, role, referral_code, referred_by, created_at, telegram_id, tg_notify)
                       VALUES (?::uuid, ?, 'user', ?, ?::uuid, ?, ?, TRUE)""",
                    id, "tg$chat@telegram.invalid", "ref$chat", referredBy, created, chat,
                )
            }
        }
        return id
    }

    private suspend fun Harness.paid(
        userId: String,
        start: Instant,
        end: Instant,
        renewal: Boolean = false,
        tariffName: String? = null,
    ) {
        ctx.db.run {
            it.exec(
                """INSERT INTO subscriptions (user_id, product_id, source, status, is_renewal, started_at, expires_at, external_id, tariff_name)
                   VALUES (?::uuid, 'pro', 'web', 'active', ?, ?, ?, ?, ?)""",
                userId, renewal, start, end, "ord-${UUID.randomUUID()}", tariffName,
            )
        }
    }

    private suspend fun Harness.order(userId: String, status: String, at: Instant) {
        ctx.db.run {
            it.exec(
                """INSERT INTO orders (user_id, product_id, channel, provider, amount_minor, currency, status, created_at, paid_at)
                   VALUES (?::uuid, 'pro', 'web', 'test', 100, 'RUB', ?, ?, ?)""",
                userId, status, at, if (status == "paid") at else null,
            )
        }
    }

    private suspend fun Harness.seen(userId: String, at: Instant?) {
        val device = UUID.randomUUID().toString()
        ctx.db.run {
            it.exec(
                "INSERT INTO devices (id, user_id, name, platform) VALUES (?::uuid, ?::uuid, 'Phone', 'ios')",
                device, userId,
            )
            it.exec(
                """INSERT INTO tunnels (device_id, server_id, protocol, address, peer_key, last_seen_at)
                   VALUES (?::uuid, 'n1', 'wireguard', ?, ?, ?)""",
                device, "10.8.0.${chatHost(userId)}", "pk-$device", at,
            )
        }
    }

    private fun draft(
        trigger: AutoMessageTrigger,
        offset: Int,
        unit: AutoMessageOffsetUnit = AutoMessageOffsetUnit.DAYS,
        audience: AutoMessageAudience = AutoMessageAudience.ALL_TG,
        frequency: AutoMessageFrequency = AutoMessageFrequency.ONCE_EVER,
    ) = AutoMessages.Draft(trigger, offset, unit, audience, frequency)

    private fun req(
        trigger: AutoMessageTrigger = AutoMessageTrigger.EXPIRING_SOON,
        enabled: Boolean = false,
        text: String = "Hi {days_left} {expires_at} {ref_link}",
    ) = AutoMessageRuleReq(
        name = "Rule",
        enabled = enabled,
        triggerType = trigger,
        offsetValue = 3,
        offsetUnit = AutoMessageOffsetUnit.DAYS,
        audienceFilter = AutoMessageAudience.ALL_TG,
        frequency = AutoMessageFrequency.ONCE_PER_PERIOD,
        messageText = text,
        buttonAction = AutoMessageButton.RENEW,
    )

    @Test fun `seeded rules stay disabled`() = harness {
        val rules = services.autoMessages.list().rules
        assertEquals(4, rules.size)
        assertTrue(rules.all { !it.enabled })
        assertEquals(
            setOf(
                "Напоминание до конца подписки",
                "Помощь после оплаты без подключения",
                "Продвижение подписки",
                "Возврат после окончания подписки",
            ),
            rules.map { it.name }.toSet(),
        )
        assertTrue(rules.none { "Дожим" in it.name })
    }

    @Test fun `all 13 triggers match the intended people`() = harness(mapOf("FREE_DAYS" to "10")) {
        val now = clock
        val expiring = person(101)
        paid(expiring, now.minus(Duration.ofDays(20)), now.plus(Duration.ofDays(2)))
        val later = person(102)
        paid(later, now.minus(Duration.ofDays(2)), now.plus(Duration.ofDays(20)))

        val expired = person(103)
        paid(expired, now.minus(Duration.ofDays(40)), now.minus(Duration.ofDays(5)))
        ctx.db.run { it.exec("UPDATE subscriptions SET status='expired' WHERE user_id=?::uuid", expired) }

        val trialSoon = person(104, created = now.minus(Duration.ofDays(8)))
        val trialOld = person(105, created = now.minus(Duration.ofDays(20)))

        val starter = person(106, created = now.minus(Duration.ofDays(3)))
        val buyer = person(107, created = now.minus(Duration.ofDays(3)))
        paid(buyer, now.minus(Duration.ofDays(2)), now.plus(Duration.ofDays(20)))

        val first = person(108)
        paid(first, now.minus(Duration.ofDays(4)), now.plus(Duration.ofDays(20)))

        val renewer = person(109)
        paid(renewer, now.minus(Duration.ofDays(40)), now.minus(Duration.ofDays(10)))
        paid(renewer, now.minus(Duration.ofDays(4)), now.plus(Duration.ofDays(20)), renewal = true)

        val pending = person(110)
        order(pending, "pending", now.minus(Duration.ofDays(4)))

        val idlePaid = person(111)
        paid(idlePaid, now.minus(Duration.ofDays(4)), now.plus(Duration.ofDays(20)))

        val inactive = person(112)
        paid(inactive, now.minus(Duration.ofDays(20)), now.plus(Duration.ofDays(10)))
        seen(inactive, now.minus(Duration.ofDays(5)))

        val inviter = person(113)
        person(114, created = now.minus(Duration.ofDays(4)), referredBy = inviter)
        val paidInviteeOwner = person(115)
        val invitee = person(116, created = now.minus(Duration.ofDays(20)), referredBy = paidInviteeOwner)
        paid(invitee, now.minus(Duration.ofDays(4)), now.plus(Duration.ofDays(20)))

        val svc = services.autoMessages
        assertEquals(setOf(expiring), svc.matchingNow(draft(AutoMessageTrigger.EXPIRING_SOON, 3)).map { it.userId }.toSet())
        assertEquals(setOf(expired), svc.matchingNow(draft(AutoMessageTrigger.EXPIRED_AGO, 3)).map { it.userId }.toSet())
        assertEquals(setOf(trialSoon), svc.matchingNow(draft(AutoMessageTrigger.TRIAL_EXPIRING_SOON, 3)).map { it.userId }.toSet())
        assertTrue(trialOld in svc.matchingNow(draft(AutoMessageTrigger.TRIAL_EXPIRED_AGO, 3)).map { it.userId })
        assertTrue(starter in svc.matchingNow(draft(AutoMessageTrigger.START_NO_PURCHASE, 1)).map { it.userId })
        assertFalse(buyer in svc.matchingNow(draft(AutoMessageTrigger.START_NO_PURCHASE, 1)).map { it.userId })
        val registered = svc.matchingNow(draft(AutoMessageTrigger.REGISTERED_NOT_CONNECTED, 1)).map { it.userId }.toSet()
        assertTrue(starter in registered)
        assertTrue(trialSoon in registered)
        assertTrue(trialOld in registered)
        assertFalse(buyer in registered)
        assertFalse(idlePaid in registered)
        assertFalse(inactive in registered)
        assertTrue(first in svc.matchingNow(draft(AutoMessageTrigger.FIRST_PAYMENT, 3)).map { it.userId })
        assertTrue(renewer in svc.matchingNow(draft(AutoMessageTrigger.RENEWAL_PAYMENT, 3)).map { it.userId })
        assertEquals(setOf(pending), svc.matchingNow(draft(AutoMessageTrigger.PENDING_PAYMENT, 3)).map { it.userId }.toSet())
        val paidIdle = svc.matchingNow(draft(AutoMessageTrigger.PAID_NOT_CONNECTED, 3)).map { it.userId }.toSet()
        assertTrue(idlePaid in paidIdle)
        assertFalse(starter in paidIdle)
        assertFalse(trialSoon in paidIdle)
        assertFalse(trialOld in paidIdle)
        assertEquals(setOf(inactive), svc.matchingNow(draft(AutoMessageTrigger.INACTIVE_DAYS, 3)).map { it.userId }.toSet())
        assertEquals(setOf(inviter), svc.matchingNow(draft(AutoMessageTrigger.REFERRAL_REGISTERED, 3)).map { it.userId }.toSet())
        assertEquals(setOf(paidInviteeOwner), svc.matchingNow(draft(AutoMessageTrigger.REFERRAL_PAID, 3)).map { it.userId }.toSet())
    }

    @Test fun `registered not connected waits the offset and skips recent signups`() = harness(mapOf("FREE_DAYS" to "10")) {
        val waiting = person(501, created = clock.minus(Duration.ofDays(2)))
        val recent = person(502, created = clock.minus(Duration.ofHours(6)))
        val connected = person(503, created = clock.minus(Duration.ofDays(2)))
        seen(connected, clock.minus(Duration.ofHours(1)))
        val paid = person(504, created = clock.minus(Duration.ofDays(2)))
        paid(paid, clock.minus(Duration.ofDays(1)), clock.plus(Duration.ofDays(20)))
        val ids = services.autoMessages.matchingNow(draft(AutoMessageTrigger.REGISTERED_NOT_CONNECTED, 1)).map { it.userId }.toSet()
        assertEquals(setOf(waiting), ids)
        assertFalse(recent in ids)
        assertFalse(connected in ids)
        assertFalse(paid in ids)
        val created = services.autoMessages.create(
            req(trigger = AutoMessageTrigger.REGISTERED_NOT_CONNECTED).copy(offsetValue = 1, audienceFilter = AutoMessageAudience.TRIAL_ONLY),
        )
        assertEquals(AutoMessageTrigger.REGISTERED_NOT_CONNECTED, created.triggerType)
        assertEquals(AutoMessageAudience.TRIAL_ONLY, created.audienceFilter)
    }

    @Test fun `trial only is rejected after the trial has ended`() = harness {
        val owner = signIn("owner@test.dev")
        val body = """{"name":"Ended","enabled":false,"triggerType":"trial_expired_ago","offsetValue":1,"offsetUnit":"days","audienceFilter":"trial_only","frequency":"once_ever","messageText":"Hi","buttonAction":"none"}"""
        val created = b.client.post("/v1/admin/auto-messages") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.BadRequest, created.status)
        assertTrue(created.bodyAsText().contains("Аудитория «Только пробный период» не подходит, когда пробный период уже закончился"))
        val estimate = b.client.post("/v1/admin/auto-messages/estimate") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"triggerType":"trial_expired_ago","offsetValue":1,"offsetUnit":"days","audienceFilter":"trial_only","frequency":"once_ever"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, estimate.status)
        val ok = b.client.post("/v1/admin/auto-messages/estimate") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"triggerType":"registered_not_connected","offsetValue":1,"offsetUnit":"days","audienceFilter":"trial_only","frequency":"once_ever"}""")
        }
        assertEquals(HttpStatusCode.OK, ok.status)
    }

    @Test fun `frequency skips people already reached and quiet hours hold sends`() = harness {
        val user = person(201)
        paid(user, clock.minus(Duration.ofDays(10)), clock.plus(Duration.ofDays(2)))
        val rule = services.autoMessages.create(req(enabled = true))
        val tg = RecordingTelegram()
        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.size)
        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.size)

        ctx.db.run { it.exec("DELETE FROM auto_message_deliveries") }
        clock = Instant.parse("2026-10-15T19:00:00Z")
        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.size)

        clock = Instant.parse("2026-10-15T12:00:00Z")
        assertTrue(services.autoMessages.inQuietWindow(10, 21, clock))
        assertTrue(services.autoMessages.inQuietWindow(10, 21, Instant.parse("2026-10-15T08:00:00Z")))
        assertFalse(services.autoMessages.inQuietWindow(10, 21, Instant.parse("2026-10-15T19:00:00Z")))
        assertEquals(
            "Hi 3 31.12.2026 https://example пробный",
            services.autoMessages.render("Hi {days_left} {expires_at} {ref_link} {tariff}", 3, "31.12.2026", "https://example", "пробный"),
        )
        assertEquals(rule.id, services.autoMessages.list().rules.first { it.id == rule.id }.id)
    }

    @Test fun `blocked chats are recorded and not retried`() = harness {
        val user = person(301)
        paid(user, clock.minus(Duration.ofDays(10)), clock.plus(Duration.ofDays(2)))
        services.autoMessages.create(req(enabled = true))
        val tg = RecordingTelegram(fail = mapOf(301L to TelegramException("Forbidden: bot was blocked by the user", 403)))
        services.autoMessages.tick(tg)
        val row = ctx.db.run { it.one("SELECT status FROM auto_message_deliveries") }!!
        assertEquals("blocked", row.str("status"))
        assertTrue(ctx.db.run { it.one("SELECT tg_blocked_at FROM users WHERE id=?::uuid", user) }!!.instantOrNull("tg_blocked_at") != null)
    }

    @Test fun `admin API is owner only and test send goes to the owner chat`() = harness {
        val owner = signIn("owner@test.dev")
        val user = signIn("user@test.dev")
        val guest = b.client.get("/v1/admin/auto-messages")
        assertEquals(HttpStatusCode.Unauthorized, guest.status)
        val denied = b.client.get("/v1/admin/auto-messages") { header("Authorization", "Bearer ${user.session.token}") }
        assertEquals(HttpStatusCode.Forbidden, denied.status)

        val listed = json.decodeFromString<AutoMessagesRes>(
            b.client.get("/v1/admin/auto-messages") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertEquals(4, listed.rules.size)
        assertEquals(5, listed.userCooldownMinutes)

        val estimate = json.decodeFromString<dev.jaganet.api.AutoMessageEstimateRes>(
            b.client.post("/v1/admin/auto-messages/estimate") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"triggerType":"start_no_purchase","offsetValue":1,"offsetUnit":"days","audienceFilter":"all_tg","frequency":"once_ever"}""")
            }.bodyAsText(),
        )
        assertTrue(estimate.matching >= 0)

        val tg = RecordingTelegram()
        services.telegramApi = tg
        ctx.db.run { it.exec("UPDATE users SET telegram_id=999, lang='en' WHERE role='owner'") }
        val other = person(401)
        val id = listed.rules.first().id
        val test = b.client.post("/v1/admin/auto-messages/$id/test") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageText":"Test {days_left}","buttonAction":"renew"}""")
        }
        assertEquals(HttpStatusCode.OK, test.status)
        assertEquals(1, tg.sent.size)
        assertEquals("999", tg.sent.single()["chat_id"]!!.jsonPrimitive.content)
        assertTrue(tg.sent.none { it["chat_id"]!!.jsonPrimitive.content == "401" })
        assertTrue(other.isNotEmpty())

        val support = b.client.post("/v1/admin/auto-messages/$id/test") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageText":"Need help?","buttonAction":"support"}""")
        }
        assertEquals(HttpStatusCode.OK, support.status)
        val markup = tg.sent.last()["reply_markup"]!!.jsonObject["inline_keyboard"]!!.jsonArray.single().jsonArray.single().jsonObject
        assertEquals("support", markup["callback_data"]!!.jsonPrimitive.content)
        assertTrue(markup["url"] == null)

        val guide = b.client.post("/v1/admin/auto-messages/$id/test") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageText":"Connect now","buttonAction":"guide"}""")
        }
        assertEquals(HttpStatusCode.OK, guide.status)
        val guideBtn = tg.sent.last()["reply_markup"]!!.jsonObject["inline_keyboard"]!!.jsonArray.single().jsonArray.single().jsonObject
        assertEquals("connect", guideBtn["callback_data"]!!.jsonPrimitive.content)
        assertEquals("Connect VPN", guideBtn["text"]!!.jsonPrimitive.content)
    }

    @Test fun `placeholders use current access, not the trigger event`() = harness(mapOf("FREE_DAYS" to "10")) {
        val trial = person(601, created = clock.minus(Duration.ofDays(2)))
        val paidUser = person(602)
        paid(paidUser, clock.minus(Duration.ofDays(4)), clock.plus(Duration.ofDays(20)), tariffName = "Pro 12")
        val none = person(603, created = clock.minus(Duration.ofDays(20)))
        val unnamed = person(604)
        paid(unnamed, clock.minus(Duration.ofDays(4)), clock.plus(Duration.ofDays(12)))
        ctx.db.run { it.exec("UPDATE users SET lang='en' WHERE id=?::uuid", unnamed) }

        val svc = services.autoMessages
        val trialMatch = svc.matchingNow(draft(AutoMessageTrigger.REGISTERED_NOT_CONNECTED, 1)).first { it.userId == trial }
        assertEquals(8, trialMatch.daysLeft)
        assertEquals(clock.minus(Duration.ofDays(2)).plus(Duration.ofDays(10)), trialMatch.accessEnd)
        assertEquals("trial", trialMatch.accessKind)

        val paidMatch = svc.matchingNow(draft(AutoMessageTrigger.FIRST_PAYMENT, 3)).first { it.userId == paidUser }
        assertEquals(20, paidMatch.daysLeft)
        assertEquals(clock.plus(Duration.ofDays(20)), paidMatch.accessEnd)
        assertEquals("paid", paidMatch.accessKind)
        assertEquals("Pro 12", paidMatch.tariffName)
        assertEquals(clock.minus(Duration.ofDays(4)), paidMatch.expiresAt)

        val noneMatch = svc.matchingNow(draft(AutoMessageTrigger.REGISTERED_NOT_CONNECTED, 1)).first { it.userId == none }
        assertEquals(0, noneMatch.daysLeft)
        assertEquals(null, noneMatch.accessEnd)
        assertEquals("none", noneMatch.accessKind)

        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.REGISTERED_NOT_CONNECTED, enabled = true, text = "{tariff}|{days_left}|{expires_at}").copy(offsetValue = 1),
        )
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.FIRST_PAYMENT, enabled = true, text = "{tariff}|{days_left}|{expires_at}").copy(offsetValue = 3),
        )
        val tg = RecordingTelegram()
        svc.tick(tg)
        val texts = tg.sent.associate { it["chat_id"]!!.jsonPrimitive.content to it["text"]!!.jsonPrimitive.content }
        assertEquals("пробный|8|23.10.2026", texts["601"])
        assertEquals("нет активного тарифа|0|", texts["603"])
        assertEquals("Pro 12|20|04.11.2026", texts["602"])
        assertEquals("paid|12|27.10.2026", texts["604"])
        assertEquals("trial", svc.tariffLabel("trial", null, dev.jaganet.api.i18n.Lang.EN))
        assertEquals("paid", svc.tariffLabel("paid", null, dev.jaganet.api.i18n.Lang.EN))
        assertEquals("no active tariff", svc.tariffLabel("none", null, dev.jaganet.api.i18n.Lang.EN))
        assertEquals("пробный", svc.tariffLabel("trial", null, dev.jaganet.api.i18n.Lang.RU))
        assertEquals("платный", svc.tariffLabel("paid", null, dev.jaganet.api.i18n.Lang.RU))
        assertEquals("нет активного тарифа", svc.tariffLabel("none", null, dev.jaganet.api.i18n.Lang.RU))
    }

    @Test fun `minute offsets match, estimate and persist`() = harness {
        val due = person(701, created = clock.minus(Duration.ofMinutes(40)))
        val recent = person(702, created = clock.minus(Duration.ofMinutes(10)))
        val ids = services.autoMessages.matchingNow(
            draft(AutoMessageTrigger.START_NO_PURCHASE, 30, AutoMessageOffsetUnit.MINUTES),
        ).map { it.userId }.toSet()
        assertTrue(due in ids)
        assertFalse(recent in ids)

        val created = services.autoMessages.create(
            req(trigger = AutoMessageTrigger.START_NO_PURCHASE).copy(offsetValue = 30, offsetUnit = AutoMessageOffsetUnit.MINUTES),
        )
        assertEquals(AutoMessageOffsetUnit.MINUTES, created.offsetUnit)
        assertEquals(30, created.offsetValue)

        val owner = signIn("owner@test.dev")
        val estimate = json.decodeFromString<dev.jaganet.api.AutoMessageEstimateRes>(
            b.client.post("/v1/admin/auto-messages/estimate") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"triggerType":"start_no_purchase","offsetValue":30,"offsetUnit":"minutes","audienceFilter":"all_tg","frequency":"once_ever"}""")
            }.bodyAsText(),
        )
        assertTrue(estimate.matching >= 1)
        assertEquals(
            "minutes",
            ctx.db.run { it.one("SELECT offset_unit FROM auto_message_rules WHERE id=?::uuid", created.id) }!!.str("offset_unit"),
        )
    }

    @Test fun `three matching rules send one message per tick and wait the cooldown`() = harness(mapOf("FREE_DAYS" to "10")) {
        val user = person(801, created = clock.minus(Duration.ofDays(20)))
        val first = services.autoMessages.create(
            req(trigger = AutoMessageTrigger.START_NO_PURCHASE, enabled = true, text = "first").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        val second = services.autoMessages.create(
            req(trigger = AutoMessageTrigger.REGISTERED_NOT_CONNECTED, enabled = true, text = "second").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        val third = services.autoMessages.create(
            req(trigger = AutoMessageTrigger.TRIAL_EXPIRED_AGO, enabled = true, text = "third").copy(
                offsetValue = 3, frequency = AutoMessageFrequency.ONCE_EVER, audienceFilter = AutoMessageAudience.ALL_TG,
            ),
        )
        val listed = services.autoMessages.list()
        assertEquals(5, listed.userCooldownMinutes)
        assertEquals(1, listed.rules.first { it.id == first.id }.matching)
        assertEquals(1, listed.rules.first { it.id == second.id }.matching)
        assertEquals(1, listed.rules.first { it.id == third.id }.matching)

        val tg = RecordingTelegram()
        services.autoMessages.tick(tg)
        assertEquals(listOf("first"), tg.sent.map { it["text"]!!.jsonPrimitive.content })
        assertEquals(1, ctx.db.run { it.one("SELECT COUNT(*) AS n FROM auto_message_deliveries") }!!.long("n"))
        assertEquals(1, services.autoMessages.list().rules.first { it.id == second.id }.matching)
        assertEquals(1, services.autoMessages.list().rules.first { it.id == third.id }.matching)

        clock = clock.plus(Duration.ofMinutes(4))
        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.size)

        clock = clock.plus(Duration.ofMinutes(1))
        services.autoMessages.tick(tg)
        assertEquals(listOf("first", "second"), tg.sent.map { it["text"]!!.jsonPrimitive.content })

        clock = clock.plus(Duration.ofMinutes(5))
        services.autoMessages.tick(tg)
        assertEquals(listOf("first", "second", "third"), tg.sent.map { it["text"]!!.jsonPrimitive.content })
        assertEquals(user, ctx.db.run { it.one("SELECT user_id FROM auto_message_deliveries WHERE rule_id=?::uuid", first.id) }!!.str("user_id"))
    }

    @Test fun `cooldown of zero sends every matching rule in one tick`() = harness(mapOf("FREE_DAYS" to "10")) {
        person(802, created = clock.minus(Duration.ofDays(20)))
        services.autoMessages.saveSettings(dev.jaganet.api.AutoMessageSettingsReq(0))
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.START_NO_PURCHASE, enabled = true, text = "first").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.REGISTERED_NOT_CONNECTED, enabled = true, text = "second").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.TRIAL_EXPIRED_AGO, enabled = true, text = "third").copy(
                offsetValue = 3, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        val tg = RecordingTelegram()
        services.autoMessages.tick(tg)
        assertEquals(listOf("first", "second", "third"), tg.sent.map { it["text"]!!.jsonPrimitive.content })
    }

    @Test fun `a match that expires during the wait is not sent later`() = harness(mapOf("FREE_DAYS" to "10")) {
        val user = person(803, created = clock.minus(Duration.ofDays(20)))
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.START_NO_PURCHASE, enabled = true, text = "first").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.REGISTERED_NOT_CONNECTED, enabled = true, text = "later").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        val tg = RecordingTelegram()
        services.autoMessages.tick(tg)
        assertEquals(listOf("first"), tg.sent.map { it["text"]!!.jsonPrimitive.content })
        seen(user, clock)
        clock = clock.plus(Duration.ofMinutes(5))
        services.autoMessages.tick(tg)
        assertEquals(listOf("first"), tg.sent.map { it["text"]!!.jsonPrimitive.content })
        assertEquals(1, ctx.db.run { it.one("SELECT COUNT(*) AS n FROM auto_message_deliveries") }!!.long("n"))
    }

    @Test fun `broadcasts and owner test sends do not start or reset the auto-message cooldown`() = harness(mapOf("FREE_DAYS" to "10")) {
        val user = person(804, created = clock.minus(Duration.ofDays(20)))
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.START_NO_PURCHASE, enabled = true, text = "auto").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        val owner = signIn("owner@test.dev")
        val tg = RecordingTelegram()
        services.telegramApi = tg
        ctx.db.run { it.exec("UPDATE users SET telegram_id=999, lang='en' WHERE role='owner'") }

        val started = b.client.post("/v1/admin/broadcasts") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageHtml":"Hello","audience":"all","button":"none"}""")
        }
        assertEquals(HttpStatusCode.OK, started.status)
        assertTrue(tg.sent.any { it["chat_id"]!!.jsonPrimitive.content == "804" })
        assertEquals(0, ctx.db.run { it.one("SELECT COUNT(*) AS n FROM auto_message_deliveries") }!!.long("n"))

        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.count { it["text"]?.jsonPrimitive?.content == "auto" })

        val ruleId = services.autoMessages.list().rules.first { it.messageText == "auto" }.id
        val test = b.client.post("/v1/admin/auto-messages/$ruleId/test") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageText":"owner test","buttonAction":"none"}""")
        }
        assertEquals(HttpStatusCode.OK, test.status)
        assertTrue(tg.sent.any { it["chat_id"]!!.jsonPrimitive.content == "999" && it["text"]!!.jsonPrimitive.content == "owner test" })

        clock = clock.plus(Duration.ofMinutes(1))
        val again = b.client.post("/v1/admin/broadcasts") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageHtml":"Second","audience":"all","button":"none"}""")
        }
        assertEquals(HttpStatusCode.OK, again.status)
        services.autoMessages.create(
            req(trigger = AutoMessageTrigger.REGISTERED_NOT_CONNECTED, enabled = true, text = "held").copy(
                offsetValue = 1, frequency = AutoMessageFrequency.ONCE_EVER,
            ),
        )
        services.autoMessages.tick(tg)
        assertTrue(tg.sent.none { it["text"]?.jsonPrimitive?.content == "held" })
        assertEquals(1, ctx.db.run { it.one("SELECT COUNT(*) AS n FROM auto_message_deliveries WHERE user_id=?::uuid", user) }!!.long("n"))

        clock = clock.plus(Duration.ofMinutes(4))
        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.count { it["text"]?.jsonPrimitive?.content == "held" })
    }

    @Test fun `cooldown setting is owner only and rejects values outside 0 to 1440`() = harness {
        val owner = signIn("owner@test.dev")
        val user = signIn("user@test.dev")
        val denied = b.client.put("/v1/admin/auto-messages/settings") {
            header("Authorization", "Bearer ${user.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"userCooldownMinutes":9}""")
        }
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        val bad = b.client.put("/v1/admin/auto-messages/settings") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"userCooldownMinutes":1441}""")
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        val saved = json.decodeFromString<AutoMessagesRes>(
            b.client.put("/v1/admin/auto-messages/settings") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"userCooldownMinutes":12}""")
            }.bodyAsText(),
        )
        assertEquals(12, saved.userCooldownMinutes)
        assertEquals(
            12,
            json.decodeFromString<AutoMessagesRes>(
                b.client.get("/v1/admin/auto-messages") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
            ).userCooldownMinutes,
        )
    }

    @Test fun `quiet hours use the service offset, not UTC`() = harness {
        val svc = services.autoMessages
        assertEquals(java.time.ZoneOffset.ofHours(3), Config.load(mapOf("JAGANET_MODE" to "test")).autoMessagesZone)
        assertEquals(java.time.ZoneOffset.ofHours(3), AutoMessages.parseTzOffset(null))
        assertEquals(java.time.ZoneOffset.ofHours(3), AutoMessages.parseTzOffset("  "))
        assertEquals(java.time.ZoneOffset.ofHours(3), AutoMessages.parseTzOffset("+03:00"))
        assertEquals(java.time.ZoneOffset.UTC, AutoMessages.parseTzOffset("+00:00"))
        assertEquals(java.time.ZoneOffset.ofHours(-5), AutoMessages.parseTzOffset("-05:00"))

        // 08:00 UTC = 11:00 at +03:00, inside 10–21.
        assertTrue(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T08:00:00Z")))
        // 19:00 UTC = 22:00 at +03:00, outside 10–21.
        assertFalse(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T19:00:00Z")))
        // Inclusive start: 07:00 UTC = 10:00 at +03:00.
        assertTrue(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T07:00:00Z")))
        assertFalse(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T06:59:59Z")))
        // Exclusive end: 18:00 UTC = 21:00 at +03:00.
        assertTrue(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T17:59:59Z")))
        assertFalse(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T18:00:00Z")))
    }

    @Test fun `quiet hours follow AUTO_MESSAGES_TZ_OFFSET`() = harness(mapOf("AUTO_MESSAGES_TZ_OFFSET" to "+00:00")) {
        val svc = services.autoMessages
        assertFalse(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T08:00:00Z")))
        assertTrue(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T12:00:00Z")))
        assertFalse(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T21:00:00Z")))
        assertTrue(svc.inQuietWindow(10, 21, Instant.parse("2026-10-15T10:00:00Z")))
    }

    @Test fun `due messages wait until the send window opens`() = harness {
        val user = person(901)
        paid(user, clock.minus(Duration.ofDays(10)), clock.plus(Duration.ofDays(2)))
        services.autoMessages.create(req(enabled = true))
        val tg = RecordingTelegram()

        clock = Instant.parse("2026-10-15T19:00:00Z")
        services.autoMessages.tick(tg)
        assertEquals(0, tg.sent.size)
        assertEquals(0, ctx.db.run { it.one("SELECT COUNT(*) AS n FROM auto_message_deliveries") }!!.long("n"))

        clock = Instant.parse("2026-10-16T07:00:00Z")
        services.autoMessages.tick(tg)
        assertEquals(1, tg.sent.size)
        assertEquals(1, ctx.db.run { it.one("SELECT COUNT(*) AS n FROM auto_message_deliveries") }!!.long("n"))
    }

    private fun chatHost(userId: String) = (userId.hashCode().and(0x7fffffff) % 200) + 2
}
