package dev.jaganet.server

import dev.jaganet.api.BroadcastDetailRes
import dev.jaganet.api.BroadcastEstimateRes
import dev.jaganet.api.BroadcastListRes
import dev.jaganet.api.BroadcastRow
import dev.jaganet.server.telegram.TelegramApi
import dev.jaganet.server.telegram.TelegramException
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
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminBroadcastTest {
    private val json = Json { ignoreUnknownKeys = true }

    private class RecordingTelegram(
        private val fail: Map<Long, TelegramException> = emptyMap(),
    ) : TelegramApi {
        val sent = mutableListOf<Pair<String, JsonObject>>()
        override suspend fun call(method: String, params: JsonObject, upload: dev.jaganet.server.telegram.Upload?): JsonElement {
            params["chat_id"]?.jsonPrimitive?.content?.toLongOrNull()?.let { chat -> fail[chat]?.let { throw it } }
            sent += method to params
            return JsonObject(emptyMap())
        }
    }

    @Test fun `admin broadcasts are owner only and send through the durable queue`() = harness {
        val owner = signIn("owner@test.dev")
        val user = signIn("user@test.dev")
        ctx.db.run { it.exec("UPDATE users SET telegram_id=9001 WHERE email='owner@test.dev'") }
        val guest = b.client.get("/v1/admin/broadcasts")
        assertEquals(HttpStatusCode.Unauthorized, guest.status)
        val denied = b.client.get("/v1/admin/broadcasts") { header("Authorization", "Bearer ${user.session.token}") }
        assertEquals(HttpStatusCode.Forbidden, denied.status)

        val tg = RecordingTelegram(fail = mapOf(42L to TelegramException("Forbidden: bot was blocked by the user", 403)))
        services.telegramApi = tg
        ctx.db.run {
            it.exec(
                """INSERT INTO users (id, email, role, referral_code, created_at, telegram_id, tg_notify)
                   VALUES (?::uuid, 'tg42@telegram.invalid', 'user', 'ref42', ?, 42, TRUE)""",
                java.util.UUID.randomUUID().toString(), clock,
            )
            it.exec(
                """INSERT INTO users (id, email, role, referral_code, created_at, telegram_id, tg_notify)
                   VALUES (?::uuid, 'tg43@telegram.invalid', 'user', 'ref43', ?, 43, TRUE)""",
                java.util.UUID.randomUUID().toString(), clock,
            )
        }

        val estimate = json.decodeFromString<BroadcastEstimateRes>(
            b.client.post("/v1/admin/broadcasts/estimate") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"audience":"all"}""")
            }.bodyAsText(),
        )
        assertTrue(estimate.matching >= 2)

        val started = json.decodeFromString<BroadcastRow>(
            b.client.post("/v1/admin/broadcasts") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"messageHtml":"<b>Hello</b>","audience":"all","button":"renew"}""")
            }.bodyAsText(),
        )
        assertEquals("done", started.status)
        assertEquals(started.total, started.delivered + started.blocked + started.otherErrors)
        assertTrue(started.blocked >= 1)
        assertTrue(tg.sent.any { it.first == "sendMessage" && it.second["text"]!!.jsonPrimitive.content.contains("Hello") })

        val listed = json.decodeFromString<BroadcastListRes>(
            b.client.get("/v1/admin/broadcasts") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertEquals(started.id, listed.broadcasts.first().id)
        assertEquals("site", listed.broadcasts.first().source)

        val detail = json.decodeFromString<BroadcastDetailRes>(
            b.client.get("/v1/admin/broadcasts/${started.id}?status=blocked") {
                header("Authorization", "Bearer ${owner.session.token}")
            }.bodyAsText(),
        )
        assertTrue(detail.recipients.all { it.status == "blocked" })
        assertTrue(detail.recipients.any { it.telegramErrorCode == 403 })

        val again = b.client.post("/v1/admin/broadcasts") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageHtml":"","audience":"all","button":"none"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, again.status)

        assertEquals(
            HttpStatusCode.BadRequest,
            b.client.post("/v1/admin/broadcasts") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"messageHtml":"Hi","audience":"all","button":"none","urlButtons":[{"text":"Open","url":"http://example.com"}]}""")
            }.status,
        )

        val formatted = json.decodeFromString<BroadcastRow>(
            b.client.post("/v1/admin/broadcasts") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"messageHtml":"<b>Hi</b> <blockquote expandable>Q</blockquote> <tg-spoiler>S</tg-spoiler>","audience":"all","button":"none","urlButtons":[{"text":"Open","url":"https://example.com"}]}""",
                )
            }.bodyAsText(),
        )
        assertEquals("done", formatted.status)
        assertEquals(1, formatted.urlButtons.size)
        assertTrue(tg.sent.any { it.second["text"]?.jsonPrimitive?.content?.contains("<blockquote expandable>") == true })
        assertTrue(tg.sent.any { it.second["reply_markup"] != null })
    }

    @Test fun `selected users and a test send stay on the owner chat`() = harness {
        val owner = signIn("owner@test.dev")
        ctx.db.run { it.exec("UPDATE users SET telegram_id=9001 WHERE email='owner@test.dev'") }
        val target = java.util.UUID.randomUUID().toString()
        ctx.db.run {
            it.exec(
                """INSERT INTO users (id, email, role, referral_code, created_at, telegram_id, tg_notify)
                   VALUES (?::uuid, 'pick@example.com', 'user', 'refpick', ?, 77, TRUE)""",
                target, clock,
            )
        }
        val tg = RecordingTelegram()
        services.telegramApi = tg
        val test = b.client.post("/v1/admin/broadcasts/test") {
            header("Authorization", "Bearer ${owner.session.token}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageHtml":"Test","audience":"selected","button":"none","userIds":["$target"]}""")
        }
        assertEquals(HttpStatusCode.OK, test.status)
        assertEquals(listOf(9001L), tg.sent.map { it.second["chat_id"]!!.jsonPrimitive.content.toLong() })

        val started = json.decodeFromString<BroadcastRow>(
            b.client.post("/v1/admin/broadcasts") {
                header("Authorization", "Bearer ${owner.session.token}")
                contentType(ContentType.Application.Json)
                setBody("""{"messageHtml":"Only one","audience":"selected","button":"none","userIds":["$target"]}""")
            }.bodyAsText(),
        )
        assertEquals("selected", started.audience)
        assertEquals(1, started.total)
        assertEquals(1, started.delivered)
        assertTrue(tg.sent.any { it.second["chat_id"]!!.jsonPrimitive.content == "77" })
    }
}
