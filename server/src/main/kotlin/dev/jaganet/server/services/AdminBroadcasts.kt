package dev.jaganet.server.services

import dev.jaganet.api.BroadcastDetailRes
import dev.jaganet.api.BroadcastEstimateReq
import dev.jaganet.api.BroadcastEstimateRes
import dev.jaganet.api.BroadcastListRes
import dev.jaganet.api.BroadcastRecipientRow
import dev.jaganet.api.BroadcastReq
import dev.jaganet.api.BroadcastRow
import dev.jaganet.api.BroadcastUrlButton
import dev.jaganet.api.i18n.I18n
import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.Ctx
import dev.jaganet.server.badRequest
import dev.jaganet.server.db.Row
import dev.jaganet.server.notFound
import dev.jaganet.server.telegram.BroadcastRecipient
import dev.jaganet.server.telegram.TelegramApi
import dev.jaganet.server.telegram.TelegramBroadcast
import dev.jaganet.server.telegram.Upload
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Base64
import java.util.UUID

/**
 * Admin-panel broadcasts. Uses the same tables and paced sender as the Telegram /broadcast flow.
 */
class AdminBroadcasts(private val ctx: Ctx) {
    private val engine = { api: TelegramApi -> TelegramBroadcast(ctx, api, paceMs = TelegramBroadcast.PACE_MS) }

    suspend fun list(): BroadcastListRes = ctx.db.run { sql ->
        BroadcastListRes(
            sql.query(
                """SELECT b.*, u.email, u.tg_username, u.telegram_id
                    FROM telegram_broadcasts b JOIN users u ON u.id = b.author
                    WHERE b.status <> 'draft'
                    ORDER BY b.created_at DESC, b.id DESC""",
            ).map { it.toRow() },
        )
    }

    suspend fun detail(id: String, status: String?): BroadcastDetailRes = ctx.db.run { sql ->
        val row = sql.one(
            """SELECT b.*, u.email, u.tg_username, u.telegram_id
                FROM telegram_broadcasts b JOIN users u ON u.id = b.author
                WHERE b.id=?::uuid AND b.status <> 'draft'""",
            id,
        ) ?: throw notFound("Not found")
        val filter = status?.takeIf { it in RECIPIENT_STATUSES }
        val recipients = sql.query(
            """SELECT r.user_id, r.status, r.telegram_error_code, r.sent_at,
                      u.email, u.telegram_id, u.tg_username
                FROM telegram_broadcast_recipients r JOIN users u ON u.id = r.user_id
                WHERE r.broadcast_id=?::uuid ${if (filter != null) "AND r.status=?" else ""}
                ORDER BY u.telegram_id NULLS LAST, u.email""",
            *if (filter != null) arrayOf(id, filter) else arrayOf(id),
        ).map {
            BroadcastRecipientRow(
                userId = it.str("user_id"),
                email = it.str("email"),
                telegramId = it.longOrNull("telegram_id"),
                telegramUsername = it.strOrNull("tg_username"),
                status = it.str("status"),
                telegramErrorCode = it.longOrNull("telegram_error_code")?.toInt(),
                sentAt = it.instantOrNull("sent_at")?.toString(),
            )
        }
        BroadcastDetailRes(row.toRow(), row.strOrNull("message_html").orEmpty(), row["photo_bytes"] != null, recipients)
    }

    suspend fun estimate(req: BroadcastEstimateReq): BroadcastEstimateRes {
        val audience = audienceOf(req.audience, req.userIds)
        val n = TelegramBroadcast(ctx, NoTelegram).recipientsFor(audience, req.userIds.orEmpty()).size
        return BroadcastEstimateRes(n)
    }

    suspend fun testSend(ownerId: String, req: BroadcastReq, api: TelegramApi?) {
        val bot = api ?: throw badRequest("Telegram bot is not set up")
        val clean = validate(req)
        val owner = ctx.db.run { it.one("SELECT telegram_id, lang FROM users WHERE id=?::uuid", ownerId) }
            ?: throw notFound("Not found")
        val chat = owner.longOrNull("telegram_id") ?: throw badRequest("Link Telegram to the owner account first")
        val lang = Lang.of(owner.strOrNull("lang")) ?: Lang.DEFAULT
        deliverOnce(bot, chat, clean, lang)
    }

    suspend fun start(ownerId: String, req: BroadcastReq, api: TelegramApi?): BroadcastRow {
        val bot = api ?: throw badRequest("Telegram bot is not set up")
        val clean = validate(req)
        val audience = audienceOf(clean.audience, clean.userIds)
        val people = TelegramBroadcast(ctx, bot).recipientsFor(audience, clean.userIds.orEmpty())
        if (people.isEmpty()) throw badRequest("No recipients in this group.")
        if (ctx.db.run { it.one("SELECT 1 AS n FROM telegram_broadcasts WHERE status='sending' LIMIT 1") } != null) {
            throw badRequest("A broadcast is already running.")
        }
        val id = UUID.randomUUID().toString()
        val now = ctx.now()
        val photo = clean.photoBytes
        ctx.db.tx { sql ->
            sql.exec(
                """INSERT INTO telegram_broadcasts (
                    id, author, source, audience, button, status, message_html, photo_bytes, photo_mime,
                    selected_user_ids, url_buttons, created_at, started_at, total
                ) VALUES (?::uuid, ?::uuid, 'site', ?, ?, 'sending', ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, ownerId, audience, clean.button, clean.messageHtml, photo, clean.photoMime,
                clean.userIds?.let { idsJson(it) }, urlButtonsJson(clean.urlButtons), now, now, people.size,
            )
            for (person in people) {
                sql.exec(
                    """INSERT INTO telegram_broadcast_recipients (broadcast_id, user_id, status)
                        VALUES (?::uuid, ?::uuid, 'pending')""",
                    id, person.userId,
                )
            }
        }
        return detail(id, null).broadcast
    }

    suspend fun run(id: String, api: TelegramApi, markupFor: (BroadcastRecipient) -> kotlinx.serialization.json.JsonObject?, onGone: suspend (String) -> Unit) {
        engine(api).send(id, markupFor, onGone)
    }

    fun markup(button: String, lang: Lang, urlButtons: List<BroadcastUrlButton> = emptyList()): kotlinx.serialization.json.JsonObject? {
        val rows = mutableListOf<kotlinx.serialization.json.JsonArray>()
        when (button) {
            "renew", "pay" -> rows += callbackRow(I18n.tr(lang, "Extend subscription"), "pay")
            "guide", "connect" -> rows += callbackRow(I18n.tr(lang, "Connect VPN"), "connect")
            "support" -> rows += callbackRow(I18n.tr(lang, "Write to support"), "support")
        }
        for (b in urlButtons) rows += urlRow(b.text, b.url)
        if (rows.isEmpty()) return null
        return buildJsonObject {
            putJsonArray("inline_keyboard") { rows.forEach { add(it) } }
        }
    }

    fun parseUrlButtons(raw: String?): List<BroadcastUrlButton> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            kotlinx.serialization.json.Json.decodeFromString<List<BroadcastUrlButton>>(raw)
        }.getOrDefault(emptyList())
    }

    private suspend fun deliverOnce(api: TelegramApi, chat: Long, req: CleanBroadcast, lang: Lang) {
        val markup = markup(req.button, lang, req.urlButtons)
        if (req.photoBytes != null) {
            val gif = req.photoMime == "image/gif"
            api.call(
                if (gif) "sendAnimation" else "sendPhoto",
                buildJsonObject {
                    put("chat_id", chat)
                    put("caption", req.messageHtml)
                    put("parse_mode", "HTML")
                    markup?.let { put("reply_markup", it) }
                },
                Upload(if (gif) "animation" else "photo", if (gif) "broadcast.gif" else "broadcast.jpg", req.photoMime ?: "image/jpeg", req.photoBytes),
            )
        } else {
            api.call("sendMessage", buildJsonObject {
                put("chat_id", chat)
                put("text", req.messageHtml)
                put("parse_mode", "HTML")
                put("link_preview_options", buildJsonObject { put("is_disabled", true) })
                markup?.let { put("reply_markup", it) }
            })
        }
    }

    private fun validate(req: BroadcastReq): CleanBroadcast {
        val html = sanitize(req.messageHtml.trim())
        if (html.isEmpty()) throw badRequest("Enter the message text")
        val photo = req.photoBase64?.takeIf { it.isNotBlank() }?.let {
            runCatching { Base64.getDecoder().decode(it.substringAfter("base64,", it)) }.getOrElse { throw badRequest("The picture could not be read") }
        }
        if (photo != null && photo.size > 10_000_000) throw badRequest("The picture is too large")
        val mime = req.photoMime?.lowercase()?.takeIf { it in PHOTO_TYPES }
        if (photo != null && mime == null) throw badRequest("Use a JPG, PNG, WEBP or GIF picture")
        val plain = visibleText(html)
        val limit = if (photo != null) 1024 else 4096
        if (plain.length > limit) throw badRequest("The message is too long")
        val button = req.button.trim().lowercase()
        if (button !in BUTTONS) throw badRequest("Unknown button")
        val audience = req.audience.trim().lowercase()
        if (audience !in AUDIENCES) throw badRequest("Unknown audience")
        val ids = req.userIds.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (audience == "selected" && ids.isEmpty()) throw badRequest("Choose at least one user")
        if (ids.size > 500) throw badRequest("Too many selected users")
        val urlButtons = req.urlButtons.orEmpty().map { btn ->
            val text = btn.text.trim()
            val url = btn.url.trim()
            if (text.isEmpty() || text.length > 64) throw badRequest("Enter the button text")
            if (!url.startsWith("https://") || url.length > 2048) throw badRequest("The button link must start with https")
            BroadcastUrlButton(text, url)
        }
        if (urlButtons.size > 8) throw badRequest("Too many buttons")
        return CleanBroadcast(html, audience, button, ids.ifEmpty { null }, photo, mime, urlButtons)
    }

    private fun audienceOf(audience: String?, userIds: List<String>?): String {
        val key = audience?.trim()?.lowercase().orEmpty()
        if (key !in AUDIENCES) throw badRequest("Unknown audience")
        if (key == "selected" && userIds.isNullOrEmpty()) throw badRequest("Choose at least one user")
        return key
    }

    private fun sanitize(html: String): String {
        var s = html
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val tags = listOf("b", "strong", "i", "em", "u", "ins", "s", "strike", "del", "code", "pre", "tg-spoiler", "blockquote")
        for (tag in tags) {
            s = s.replace("&lt;$tag&gt;", "<$tag>", ignoreCase = true)
            s = s.replace("&lt;/$tag&gt;", "</$tag>", ignoreCase = true)
        }
        s = s.replace("&lt;blockquote expandable&gt;", "<blockquote expandable>", ignoreCase = true)
        s = s.replace("&lt;blockquote expandable=\"\"&gt;", "<blockquote expandable>", ignoreCase = true)
        s = Regex("""&lt;pre&gt;&lt;code class="language-([a-zA-Z0-9_+-]+)"&gt;""", RegexOption.IGNORE_CASE).replace(s) {
            "<pre><code class=\"language-${it.groupValues[1]}\">"
        }
        s = s.replace("&lt;/code&gt;&lt;/pre&gt;", "</code></pre>", ignoreCase = true)
        s = Regex("""&lt;span class="tg-spoiler"&gt;""", RegexOption.IGNORE_CASE).replace(s, "<tg-spoiler>")
        s = s.replace("&lt;/span&gt;", "</tg-spoiler>", ignoreCase = true)
        s = Regex("""&lt;a\b[^&]*href="([^"]+)"[^&]*&gt;""", RegexOption.IGNORE_CASE).replace(s) { m ->
            val href = m.groupValues[1]
            if (href.startsWith("http://") || href.startsWith("https://") || href.startsWith("tg://")) "<a href=\"$href\">" else m.value
        }
        s = s.replace("&lt;/a&gt;", "</a>", ignoreCase = true)
        s = s.replace("&lt;p&gt;", "", ignoreCase = true)
        s = s.replace("&lt;/p&gt;", "\n", ignoreCase = true)
        s = s.replace("&lt;br&gt;", "\n", ignoreCase = true)
        s = s.replace("&lt;br/&gt;", "\n", ignoreCase = true)
        s = s.replace("&lt;br /&gt;", "\n", ignoreCase = true)
        return s.trim()
    }

    private fun visibleText(html: String) = html
        .replace(Regex("<[^>]+>"), "")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")

    private fun callbackRow(label: String, data: String) = buildJsonArray {
        add(buildJsonObject { put("text", label); put("callback_data", data) })
    }

    private fun urlRow(label: String, url: String) = buildJsonArray {
        add(buildJsonObject { put("text", label); put("url", url) })
    }

    private fun urlButtonsJson(buttons: List<BroadcastUrlButton>) =
        if (buttons.isEmpty()) null else kotlinx.serialization.json.Json.encodeToString(buttons)

    private fun idsJson(ids: List<String>) = ids.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

    private fun Row.toRow() = BroadcastRow(
        id = str("id"),
        createdAt = instant("created_at").toString(),
        startedAt = instantOrNull("started_at")?.toString(),
        finishedAt = instantOrNull("finished_at")?.toString(),
        authorEmail = str("email"),
        authorUsername = strOrNull("tg_username"),
        authorTelegramId = longOrNull("telegram_id"),
        source = strOrNull("source") ?: "bot",
        audience = strOrNull("audience") ?: "all",
        selectedCount = TelegramBroadcast.parseIds(strOrNull("selected_user_ids")).size,
        button = strOrNull("button") ?: "none",
        status = str("status"),
        total = int("total"),
        delivered = int("delivered"),
        blocked = int("blocked"),
        otherErrors = int("other_errors"),
        preview = strOrNull("message_html"),
        urlButtons = parseUrlButtons(strOrNull("url_buttons")),
    )

    private data class CleanBroadcast(
        val messageHtml: String,
        val audience: String,
        val button: String,
        val userIds: List<String>?,
        val photoBytes: ByteArray?,
        val photoMime: String?,
        val urlButtons: List<BroadcastUrlButton>,
    )

    private object NoTelegram : TelegramApi {
        override suspend fun call(method: String, params: kotlinx.serialization.json.JsonObject, upload: Upload?) =
            kotlinx.serialization.json.JsonObject(emptyMap())
    }

    companion object {
        val AUDIENCES = setOf("all", "paid", "unpaid", "all_tg", "active_sub", "trial_only", "no_sub", "past_buyers", "selected")
        val BUTTONS = setOf("none", "renew", "guide", "support", "pay", "connect")
        val RECIPIENT_STATUSES = setOf("pending", "delivered", "blocked", "error")
        val PHOTO_TYPES = setOf("image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif")
    }
}
