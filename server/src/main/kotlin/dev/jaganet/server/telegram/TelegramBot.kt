package dev.jaganet.server.telegram

import dev.jaganet.api.AccessKey
import dev.jaganet.api.Entitlement
import dev.jaganet.api.Format
import dev.jaganet.api.PlanId
import dev.jaganet.api.ReferralPeriod
import dev.jaganet.api.Tariff
import dev.jaganet.api.i18n.I18n
import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.AppError
import dev.jaganet.server.http.Services
import dev.jaganet.server.http.keyName
import dev.jaganet.server.http.translate
import dev.jaganet.server.services.AccessKind
import dev.jaganet.server.services.Channel
import dev.jaganet.server.services.Keys
import dev.jaganet.server.services.Order
import dev.jaganet.server.services.PaidListener
import dev.jaganet.server.services.Terms
import dev.jaganet.server.services.VlessLinks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One button: opens a URL, opens the mini app at [webApp] (issue #87), copies [copy] to the clipboard
 * (issue #160), or sends callback [data] back to the bot.
 * [style] is an optional color ("primary", "success", "danger"). It is left out of the markup when unset.
 */
data class Btn(
    val text: String,
    val data: String? = null,
    val url: String? = null,
    val webApp: String? = null,
    val copy: String? = null,
    val style: String? = null,
)

/**
 * Who we are talking to: their account, chat and language. [editMessageId] is the message they
 * tapped, [editMedia] whether it is a picture (then only its caption or picture can be edited).
 */
class Who(val userId: String, val chat: Long, val lang: Lang, val tgId: Long = chat, val editMessageId: Long? = null, val editMedia: Boolean = false) {
    fun t(en: String, vararg args: Pair<String, Any?>) = I18n.tr(lang, en, *args)
    fun tp(n: Number, forms: String, vararg args: Pair<String, Any?>) = I18n.plural(lang, n.toLong(), forms, *args)
    fun editing(messageId: Long?, media: Boolean = false) = Who(userId, chat, lang, tgId, messageId, media)
    fun withLang(l: Lang) = Who(userId, chat, l, tgId, editMessageId, editMedia)
}

/**
 * The Telegram bot (issue #38): everything without the website. Sign-up on /start, buying and
 * renewing through the site's payment service, the subscription link and QR code, devices,
 * reminders before the subscription ends, the support account, sign-in on the website.
 *
 * Transport (long polling or webhook) lives in TelegramRuntime.kt; this class only answers updates,
 * so tests drive it with a fake [TelegramApi]. Every Telegram call may fail (Telegram unreachable):
 * failures stay inside the bot and never reach the panel's own requests. [scope] runs work that
 * other parts of the panel trigger (a payment) in the background; null = inline (tests).
 */
class TelegramBot(
    private val s: Services,
    rawApi: TelegramApi,
    private val scope: CoroutineScope? = null,
    /** The banners and the welcome animation; tests pass their own files. */
    val media: BotMedia = BotMedia(s.ctx),
    /** Pause between broadcast copies and after 429; tests can shorten it. */
    private val broadcastPause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val broadcastPaceMs: Long = TelegramBroadcast.PACE_MS,
) {
    private val log = LoggerFactory.getLogger("telegram")
    private val ctx = s.ctx
    /** Speed of the Bot API and of answering (issue #160), for the monitoring page. */
    val metrics = BotMetrics({ ctx.now() })
    private val api: TelegramApi = WelcomeResetOnGoneChat(MeteredTelegramApi(rawApi, metrics)) { telegramId ->
        forgetWelcome(telegramId)
        runCatching { s.analyticsUsers.markBotBlocked(telegramId) }
    }
    /** What the menu shows about a user, for a few seconds (issue #160); dropped on payments, admin changes and devices. */
    private val accountCache = TtlCache<String, Account>(java.time.Duration.ofSeconds(15))
    private val tariffCache = TtlCache<Lang, List<Tariff>>(java.time.Duration.ofSeconds(20))
    val accounts = TelegramAccounts(ctx, s.auth, s.tunnels)
    @Volatile var username: String? = null
        internal set
    /** Last time Telegram answered (monitoring checks it). */
    @Volatile var lastPollOk: Instant? = null
        internal set

    /** Telegram users who pressed Support: their next messages go to the support chat, until this time. */
    private val supportMode = ConcurrentHashMap<Long, Instant>()
    /** Last navigation message in each chat (and whether it is a picture), so taps can edit it instead of sending a new one. */
    private val lastNav = ConcurrentHashMap<Long, Nav>()
    /** Users whose chat has the «Меню» reply keyboard (also kept in users.tg_keyboard_at). */
    private val keyboardReady = ConcurrentHashMap.newKeySet<String>()
    private val broadcastRunning = AtomicBoolean(false)
    private val broadcasts = TelegramBroadcast(ctx, api, broadcastPause, broadcastPaceMs)

    private data class Nav(val id: Long, val media: Boolean)

    init {
        s.payments.listeners.add(PaidListener { order, key, until -> background { onPaid(order, key, until) } })
    }

    /** Work other parts of the panel trigger; [lowPriority] goes through the background connections ([BackgroundWork]). */
    private suspend fun background(lowPriority: Boolean = false, block: suspend () -> Unit) {
        val sc = scope
        if (sc == null) {
            runCatching { if (lowPriority) withContext(BackgroundWork) { block() } else block() }.onFailure { log.warn("telegram: ${it.message}") }
            return
        }
        sc.launch(if (lowPriority) BackgroundWork else kotlin.coroutines.EmptyCoroutineContext) { runCatching { block() }.onFailure { log.warn("telegram: ${it.message}") } }
    }

    /**
     * Starts [block] right here and lets the caller go on as soon as it waits for the network:
     * answering a tap or deleting an old message never delays the next screen. Failures are only logged.
     */
    private suspend fun detach(block: suspend () -> Unit) {
        val sc = scope
        if (sc == null) {
            // Tests: inline, so what they check has happened.
            runCatching { block() }.onFailure { log.debug("telegram: ${it.message}") }
            return
        }
        sc.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatching { block() }.onFailure { log.debug("telegram: ${it.message}") }
        }
    }

    /** Drops what the menu remembers about [userId]: after a payment, an admin change, a device change. */
    fun invalidate(userId: String) = accountCache.invalidate(userId)

    /** The admin changed the tariffs. */
    fun tariffsChanged() = tariffCache.clear()

    /** A tap skipped because a newer one came (see [ChatLanes]): only stop its spinner. */
    suspend fun answerStale(update: JsonObject) {
        val id = update["callback_query"]?.jsonObject?.get("id")?.jsonPrimitive?.content ?: return
        api.call("answerCallbackQuery", buildJsonObject { put("callback_query_id", id) })
    }

    /** getMe and the command menu. Throws when Telegram can't be reached (the runtime retries). */
    suspend fun prepare() {
        username = api.call("getMe", JsonObject(emptyMap())).jsonObject["username"]?.jsonPrimitive?.content
        lastPollOk = ctx.now()
        // Command menu: Russian for everyone, German and English for Telegram set to those languages.
        for (lang in Lang.entries) runCatching {
            api.call("setMyCommands", buildJsonObject {
                if (lang != Lang.DEFAULT) put("language_code", lang.code)
                putJsonArray("commands") {
                    for ((c, d) in commands()) addJsonObject { put("command", c); put("description", I18n.tr(lang, d)) }
                }
            })
        }
        // The menu button next to the message field: the mini app when it is on (the only "Open Boop" entry), else Telegram's own (the commands).
        runCatching {
            val url = miniAppUrl()
            api.call("setChatMenuButton", buildJsonObject {
                putJsonObject("menu_button") {
                    if (url == null) put("type", "default")
                    else {
                        put("type", "web_app"); put("text", I18n.tr(Lang.DEFAULT, "Open"))
                        putJsonObject("web_app") { put("url", url) }
                    }
                }
            })
        }.onFailure { log.warn("telegram: setChatMenuButton failed: ${it.message}") }
        resumeBroadcasts()
    }

    /** Continues a broadcast that was sending when the process stopped. Tests call this after a restart. */
    suspend fun resumeBroadcasts() {
        background(lowPriority = true) { resumeBroadcastsNow() }
    }

    /** The command menu: the usual commands, and /community only while the community link is set. */
    private fun commands(): List<Pair<String, String>> =
        if (communityUrl() != null) COMMANDS + ("community" to "Our Telegram group") else COMMANDS

    private fun communityUrl(): String? = ctx.cfg.telegram.communityUrl

    /** "👥 Our Telegram group" as a row of its own, or nothing while the link is not set. */
    private fun communityRow(u: Who): List<List<Btn>> =
        communityUrl()?.let { listOf(listOf(Btn("👥 " + u.t("Our Telegram group"), url = it))) } ?: emptyList()

    /** The mini app's address, at [screen] (#/pay, #/devices…); null while the mini app is off. */
    fun miniAppUrl(screen: String? = null): String? =
        ctx.cfg.telegram.miniAppUrl(ctx.cfg.publicUrl)?.let { if (screen == null) it else "$it#/$screen" }

    /** The support chat: TELEGRAM_SUPPORT_CHAT_ID, else the first alert chat. */
    fun supportChat(): Long? = ctx.cfg.telegram.supportChatId ?: ctx.live.alertTelegramChats.firstOrNull()

    suspend fun handle(update: JsonObject) {
        val started = System.nanoTime()
        val trace = UpdateTrace()
        try {
            lastPollOk = ctx.now()
            withContext(trace) {
                update["message"]?.jsonObject?.let { onMessage(it) }
                update["callback_query"]?.jsonObject?.let { onCallback(it) }
                update["widget_query"]?.jsonObject?.let { onWidgetQuery(it) }
                update["my_chat_member"]?.jsonObject?.let { onMyChatMember(it) }
            }
            telegramIdOf(update)?.let { id -> runCatching { s.analyticsUsers.touchBot(id) } }
        } finally {
            val ms = (System.nanoTime() - started) / 1_000_000L
            metrics.update(ms, trace.slowest)
            // The slowest Bot API call says where the time went (method and ms only: no token, no chat).
            if (ms >= 1_000) log.warn("update handled in {} ms, slowest call: {}", ms, trace.slowest ?: "none")
            else log.debug("update handled in {} ms", ms)
        }
    }

    /**
     * Private chat membership. When the user blocks or stops the bot (`kicked`), the welcome is
     * forgotten, so the next /start shows it again. In a private chat the chat id is that user's id.
     */
    private suspend fun onMyChatMember(m: JsonObject) {
        val chat = m["chat"]?.jsonObject ?: return
        if (chat["type"]?.jsonPrimitive?.content != "private") return
        if (m["new_chat_member"]?.jsonObject?.get("status")?.jsonPrimitive?.content != "kicked") return
        chat["id"]?.jsonPrimitive?.longOrNull?.let { forgetWelcome(it) }
    }

    /* ---------------- messages ---------------- */

    private suspend fun onMessage(m: JsonObject) {
        val from = m["from"]?.jsonObject ?: return
        if (from["is_bot"]?.jsonPrimitive?.content == "true") return
        val chatObj = m["chat"]!!.jsonObject
        val chat = chatObj["id"]!!.jsonPrimitive.long
        val private = (chatObj["type"]?.jsonPrimitive?.content ?: "private") == "private"
        val text = (m["text"] ?: m["caption"])?.jsonPrimitive?.content?.trim().orEmpty()
        val cmd = text.substringBefore(' ').substringBefore('@').lowercase().takeIf { it.startsWith("/") }
        val arg = text.substringAfter(' ', "").trim()

        // The support chat: a reply to a forwarded message goes back to that user.
        if (chat == supportChat() && m["reply_to_message"] != null && adminReply(chat, m)) return
        if (cmd == "/myid") return sendText(chat, I18n.tr(Lang.DEFAULT, "This chat's id is {id}. Put it in ALERT_TELEGRAM_CHAT_IDS to get server alerts here.", "id" to chat))
        // Groups (the support chat, alert chats) are not customers.
        if (!private) return

        val tg = tgUser(from)
        if (cmd == "/start" && arg.startsWith(LINK_PREFIX)) return linkAction(tg, chat, arg.removePrefix(LINK_PREFIX))
        val ref = if (cmd == "/start") StartPayload.referral(arg) else null
        // A referral link opened in Telegram (t.me/<bot>?start=ref_<code>) counts as a click.
        if (ref != null) s.referrals.click(ref, "tg:${tg.id}", "telegram", null)
        val who = who(tg, chat, ref)
        // Blocked by the admin (issue #39): only support is left, as on the site (every request gets 403).
        if (isBlocked(who) && !(cmd == "/support" || (cmd == null && (supportMode[tg.id] ?: Instant.MIN) > ctx.now()))) return blockedNotice(who)

        if (broadcastIncoming(who, m, cmd, text)) return

        // Persistent reply keyboard «Меню», and stale section labels from the old five-button keyboard. Not forwarded to support.
        val tap = if (cmd == null) replyTap(text) else null
        if (cmd == "/menu" || tap != null) {
            supportMode.remove(tg.id)
            return if (cmd == "/menu" || tap == "menu") menu(who) else open(who, tap!!)
        }

        // "/support" always opens the support account prompt. Leftover in-bot support sessions still forward.
        if (cmd == "/support") {
            supportMode.remove(tg.id)
            return supportAction(who)
        }
        if (cmd == null) {
            val until = supportMode[tg.id]
            if (until != null && until > ctx.now()) return forwardToSupport(who, tg, m)
            return hint(who)
        }
        supportMode.remove(tg.id)
        when (cmd) {
            "/start" -> when (arg.lowercase()) {
                StartPayload.LOGIN -> loginAction(who)
                StartPayload.KEYS -> connectAction(who)
                StartPayload.PAY -> payAction(who)
                StartPayload.SUPPORT -> supportAction(who)
                StartPayload.DEVICES -> devicesAction(who)
                else -> startAction(who)
            }
            "/menu" -> menu(who)
            "/help" -> helpAction(who)
            "/keys", "/key" -> connectAction(who)
            "/pay", "/buy" -> payAction(who)
            "/devices" -> devicesAction(who)
            "/community" -> if (communityUrl() != null) communityAction(who) else menu(who)
            "/status" -> statusAction(who)
            "/app" -> appAction(who)
            "/login" -> loginAction(who)
            "/invite" -> inviteAction(who)
            "/language" -> languageAction(who)
            "/notifications" -> notifyAction(who)
            "/broadcast" -> if (account(who.userId).owner) broadcastStart(who) else menu(who)
            else -> menu(who)
        }
    }

    private suspend fun onCallback(q: JsonObject) {
        // Stop the button's spinner at once, without waiting for the answer (issue #160): the screen
        // below is drawn meanwhile, and a lost answer only leaves the spinner a little longer.
        val queryId = q["id"]!!.jsonPrimitive.content
        detach { api.call("answerCallbackQuery", buildJsonObject { put("callback_query_id", queryId) }) }
        val from = q["from"]!!.jsonObject
        val msg = q["message"]?.jsonObject
        val chat = msg?.get("chat")?.jsonObject?.get("id")?.jsonPrimitive?.long ?: from["id"]!!.jsonPrimitive.long
        val tg = tgUser(from)
        val picture = msg != null && listOf("photo", "animation", "video", "document").any { msg[it] != null }
        val who = who(tg, chat).editing(msg?.get("message_id")?.jsonPrimitive?.longOrNull, picture)
        val data = q["data"]?.jsonPrimitive?.content.orEmpty()
        if (isBlocked(who) && data != "support") return blockedNotice(who)
        if (data != "support") supportMode.remove(tg.id)
        if (data == "bc" || data.startsWith("bc:")) return broadcastCallback(who, data)
        when {
            data.startsWith("lang:") -> {
                val lang = Lang.of(data.removePrefix("lang:")) ?: Lang.DEFAULT
                ctx.db.run { it.exec("UPDATE users SET lang=? WHERE id=?::uuid", lang.code, who.userId) }
                menu(who.withLang(lang))
            }
            data.startsWith("buy:") -> buyAction(who, data.removePrefix("buy:"))
            data.startsWith("del:") -> deleteAsk(who, data.removePrefix("del:"))
            data.startsWith("delok:") -> deleteDevice(who, data.removePrefix("delok:"))
            else -> open(who, data)
        }
    }

    /** Opens a screen by callback data or a reply-keyboard tap. Unknown data shows the main menu. */
    private suspend fun open(u: Who, data: String) {
        when {
            // "section:keys", "keys" and "key": buttons of older messages still in chats.
            data == "connect" || data == "section:keys" || data == "keys" || data == "key" -> connectAction(u)
            data == "qr" -> qrAction(u)
            data == "section:settings" -> settingsSection(u)
            data == "pay" -> payAction(u)
            data == "devices" -> devicesAction(u)
            data == "notify" -> notifyAction(u)
            data == "notify:on" || data == "notify:off" -> {
                ctx.db.run { it.exec("UPDATE users SET tg_notify=? WHERE id=?::uuid", data == "notify:on", u.userId) }
                notifyAction(u)
            }
            data == "support" -> supportAction(u)
            data == "help" -> helpAction(u)
            data == "app" -> appAction(u)
            data == "status" -> statusAction(u)
            data == "invite" -> inviteAction(u)
            data == "login" -> loginAction(u)
            data == "language" -> languageAction(u)
            else -> menu(u)
        }
    }

    /* ---------------- menu ---------------- */

    /**
     * Bare /start (or a referral link): the welcome when this chat has not seen it yet (or the user
     * has blocked or stopped the bot since), then the menu as a new message at the bottom of the
     * chat (the previous menu is removed in the background).
     */
    private suspend fun startAction(u: Who) {
        welcomeOnce(u)
        menu(u, fresh = true)
    }

    /**
     * The welcome (issue #160): the animation with its caption the first time someone opens the
     * bot (users.tg_welcomed_at; people who used the bot before the redesign are marked by the
     * migration). Shown again once that mark is cleared, which happens when the user blocks or
     * stops the bot. It carries the «Меню» keyboard, so a new chat needs no extra message for it.
     * Without the animation file the same text goes as a message.
     */
    private suspend fun welcomeOnce(u: Who) {
        val first = ctx.db.run {
            it.one("UPDATE users SET tg_welcomed_at=? WHERE id=?::uuid AND tg_welcomed_at IS NULL RETURNING 1 AS one", ctx.now(), u.userId)
        } != null
        if (!first) return
        val text = welcomeText(u)
        try {
            val ref = media.ref(BotMedia.WELCOME)
            if (ref != null && text.length <= CAPTION_MAX) sendMedia(u, ref, text, menuKeyboard(u))
            else api.call("sendMessage", buildJsonObject {
                put("chat_id", u.chat); put("text", text)
                put("link_preview_options", buildJsonObject { put("is_disabled", true) })
                put("reply_markup", menuKeyboard(u))
            })
            keyboardInstalled(u)
        } catch (e: TelegramException) {
            if (e.chatGone) throw e
            log.warn("telegram: welcome not sent: ${e.message}")
        }
    }

    private fun welcomeText(u: Who) = buildString {
        appendLine(u.t("BoopVPN is a fast, stable and easy VPN. Connect in a few seconds and try it for free!"))
        appendLine()
        appendLine("🚀 " + u.t("High speed"))
        appendLine("🌍 " + u.t("Access to all websites"))
        appendLine("🎥 " + u.t("YouTube in 8K without ads"))
        ctx.live.plans.freeDays.takeIf { it > 0 }?.let { appendLine("🎁 " + u.t("Trial {days} free", "days" to u.tp(it, "{n} day|{n} days"))) }
        rewardDays()?.let { appendLine("👫 " + u.t("+{days} for each friend", "days" to u.tp(it, "{n} day|{n} days"))) }
        appendLine()
        append(u.t("Start the bot with /start"))
    }

    /**
     * The main menu (issue #160): what the subscription is (plan, traffic, devices, until when) and
     * the buttons. [fresh] sends it as a new message (/start), else it replaces the screen the user tapped.
     */
    private suspend fun menu(u: Who, head: String? = null, fresh: Boolean = false) {
        val acc = account(u.userId)
        val text = menuText(u, acc, head)
        if (sendCard(u, text)) return ensureKeyboard(u)
        val buttons = mainButtons(u, acc.owner)
        if (fresh) showNew(u, text, buttons, BotMedia.MENU) else show(u, text, buttons, BotMedia.MENU)
        ensureKeyboard(u)
    }

    private fun menuText(u: Who, a: Account, head: String?): String = buildString {
        head?.let { appendLine(it); appendLine() }
        val e = a.ent
        val pro = e.plan == PlanId.PRO
        appendLine("📦 " + u.t("Subscription info"))
        appendLine("💎 " + u.t("Plan: {plan}", "plan" to if (pro) "Pro" else u.t("Trial")))
        val limit = e.monthlyDataLimitBytes
        appendLine("📊 " + u.t("Traffic: {used} / {limit}", "used" to gb(a.usage, u.lang), "limit" to (limit?.let { gb(it, u.lang) } ?: u.t("unlimited"))))
        appendLine("📱 " + u.t("Devices: {used} of {limit}", "used" to a.devices, "limit" to e.deviceLimit))
        appendLine()
        append(
            when {
                pro -> "✅ " + u.t("Subscription active until {date}.", "date" to Format.date(a.proUntil.toString(), u.lang))
                e.freeEnded -> "⛔ " + u.t("The trial has ended.")
                e.expiresAt != null -> "🎁 " + u.t("Trial until {date}.", "date" to Format.date(e.expiresAt, u.lang))
                else -> u.t("No end date")
            },
        )
    }

    /** "12,3 ГБ": gigabytes with one decimal, as in the design. */
    private fun gb(bytes: Long, lang: Lang): String {
        val tenths = Math.round(bytes / 1e8)
        return "${tenths / 10}${if (lang == Lang.EN) "." else ","}${tenths % 10} " + (if (lang == Lang.RU) "ГБ" else "GB")
    }

    /**
     * The main menu's buttons: connect, pay (the order flow starts here), the website and the news,
     * settings and help, and the invite entry while invite rewards are on.
     */
    private fun mainButtons(u: Who, owner: Boolean = false): List<List<Btn>> = buildList {
        add(listOf(Btn("🔑 " + u.t("Connect VPN"), "connect")))
        add(listOf(Btn("💳 " + u.t("Extend subscription"), "pay")))
        add(listOfNotNull(Btn("🌐 " + u.t("Website"), url = siteUrl(u)), ctx.cfg.telegram.newsUrl?.let { Btn("📰 " + u.t("News"), url = it) }))
        add(listOf(Btn("⚙️ " + u.t("Settings"), "section:settings"), Btn("🆘 " + u.t("Help"), "help")))
        rewardDays()?.let { add(listOf(Btn("🎁 " + u.tp(it, "Get {n} day free|Get {n} days free"), "invite"))) }
        if (owner) add(listOf(Btn("📢 " + u.t("Broadcast"), "bc")))
    }

    private fun siteUrl(u: Who) = "${ctx.cfg.publicUrl.trimEnd('/')}/?lang=${u.lang.code}"

    /** Days a friend brings, or null while invite rewards are off (then no invite button and no line about it). */
    private fun rewardDays(): Int? = ctx.live.referralRewards.takeIf { it.enabled }?.days

    /** Persistent reply keyboard: only «Меню», which reopens the main menu. */
    private fun menuKeyboard(u: Who) = buildJsonObject {
        put("keyboard", JsonArray(listOf(buildJsonArray { add(replyButton(Btn(u.t("Menu")))) })))
        put("resize_keyboard", true)
        put("is_persistent", true)
    }

    /** One reply-keyboard button. [Btn.style] is written only when it is set. */
    private fun replyButton(raw: Btn) = buildJsonObject {
        val b = raw.colored()
        put("text", b.text)
        b.style?.let { put("style", it) }
    }

    private suspend fun keyboardInstalled(u: Who) {
        keyboardReady += u.userId
        ctx.db.run { it.exec("UPDATE users SET tg_keyboard_at=? WHERE id=?::uuid", ctx.now(), u.userId) }
    }

    /**
     * The «Меню» keyboard, once per chat (users.tg_keyboard_at, issue #160): a message that carries it
     * and is deleted right away (the keyboard stays). In the background: the menu never waits for it.
     */
    private suspend fun ensureKeyboard(u: Who) {
        if (u.userId in keyboardReady) return
        if (ctx.db.run { it.one("SELECT tg_keyboard_at FROM users WHERE id=?::uuid", u.userId) }?.get("tg_keyboard_at") != null) {
            keyboardReady += u.userId
            return
        }
        keyboardReady += u.userId
        detach {
            val result = try {
                api.call("sendMessage", buildJsonObject {
                    put("chat_id", u.chat)
                    put("text", u.t("Menu"))
                    put("reply_markup", menuKeyboard(u))
                })
            } catch (e: TelegramException) {
                keyboardReady -= u.userId
                throw e
            }
            messageId(result)?.let { id -> runCatching { api.call("deleteMessage", buildJsonObject { put("chat_id", u.chat); put("message_id", id) }) } }
            keyboardInstalled(u)
        }
    }

    /** A reply-keyboard tap: "menu", a section label from an older keyboard, or null if this is ordinary text. */
    private fun replyTap(text: String): String? {
        if (Lang.entries.any { I18n.tr(it, "Menu") == text }) return "menu"
        fun match(en: String, emoji: String) = Lang.entries.any { "$emoji " + I18n.tr(it, en) == text }
        return when {
            match("Keys and connections", "🔑") || match("Connect VPN", "🔑") -> "connect"
            match("Settings", "⚙️") -> "section:settings"
            match("Help", "🆘") -> "help"
            match("Get 14 days free", "🎁") -> "invite"
            else -> null
        }
    }

    private fun backButtons(u: Who, to: String = "menu") = listOf(listOf(Btn("⬅️ " + when (to) {
        "connect" -> u.t("Connect VPN")
        "section:settings" -> u.t("Settings")
        "help" -> u.t("Help")
        else -> u.t("Menu")
    }, to)))

    /** «Поддержка»: opens the support prompt with the support account. */
    private fun supportBtn(u: Who, label: String) = Btn(label, "support")

    /**
     * «Подключить VPN» (issue #160): the subscription link in the screen itself, how to connect, and
     * buttons to copy the key and to get its QR code (sent only when asked). Devices and the app
     * are one tap away from here. Without VLESS nodes: the AmneziaWG key as before.
     */
    private suspend fun connectAction(u: Who) {
        runCatching { s.vlessKeys.ensureFor(u.userId) }.onFailure { log.warn("VLESS key for ${u.userId}: ${it.message}") }
        val v = s.vlessKeys.links(u.userId)
        if (v == null || v.links.isEmpty()) return keysAction(u)
        val sub = subscriptionUrl(v)
        val text = buildString {
            appendLine("🔑 " + u.t("Your subscription link"))
            appendLine(sub)
            appendLine()
            appendLine("🔗 " + u.t("How to connect"))
            appendLine(u.t("1. Install Happ, Incy, Hiddify or v2RayTun from the App Store or Google Play."))
            appendLine(u.t("2. Add the link in the app with + and Import from clipboard, or scan the QR code."))
            appendLine(u.t("3. Connect."))
            appendLine()
            append("⚠️ " + u.t("Keep the link private. Anyone who has it uses your subscription."))
        }
        val buttons = listOf(
            listOf(Btn("📋 " + u.t("Copy key"), copy = sub), Btn("🔳 " + u.t("Open QR code"), "qr")),
            listOf(Btn("📱 " + u.t("Devices"), "devices"), Btn("📲 " + u.t("Get the app"), "app")),
            listOf(supportBtn(u, "💬 " + u.t("Write to support"))),
        ) + backButtons(u)
        show(u, text, buttons, BotMedia.CONNECT)
    }

    private fun subscriptionUrl(v: VlessLinks) = "${ctx.cfg.publicUrl.trimEnd('/')}/k/${v.token}/vless"

    /** «Открыть QR-код»: the subscription's QR code as a new picture under the screen. */
    private suspend fun qrAction(u: Who) {
        val v = s.vlessKeys.links(u.userId)?.takeIf { it.links.isNotEmpty() } ?: return connectAction(u)
        api.call(
            "sendPhoto",
            buildJsonObject { put("chat_id", u.chat); put("caption", u.t("QR code of your subscription. Scan it in the app.")) },
            Upload("photo", "boop-subscription.png", "image/png", Keys.qrPng(subscriptionUrl(v))),
        )
    }

    private suspend fun settingsSection(u: Who) = show(
        u,
        "⚙️ " + u.t("Settings") + "\n\n" + u.t("Notifications, language and sign-in on the website."),
        listOf(
            listOf(Btn("🔔 " + u.t("Notifications"), "notify")),
            listOf(Btn("🌐 " + u.t("Sign in on the website"), "login")),
            listOf(Btn("🗣️ " + u.t("Change language / Language"), "language")),
        ) + backButtons(u),
        BotMedia.SETTINGS,
    )

    private suspend fun isBlocked(u: Who): Boolean =
        ctx.db.run { it.one("SELECT blocked_at FROM users WHERE id=?::uuid", u.userId) }?.get("blocked_at") != null

    private suspend fun blockedNotice(u: Who) = show(
        u, u.t("This account is blocked. To find out why, write to support."),
        listOf(listOf(supportBtn(u, "💬 " + u.t("Support")))),
    )

    private suspend fun hint(u: Who) = show(
        u, u.t("Choose what to do in the menu. To write to support, tap Support."),
        listOf(listOf(supportBtn(u, "💬 " + u.t("Support")), Btn("⬅️ " + u.t("Menu"), "menu"))),
    )

    private suspend fun helpAction(u: Who) = show(
        u,
        buildString {
            appendLine("🆘 " + u.t("Commands"))
            appendLine("/start  " + u.t("Plans and menu"))
            appendLine("/menu  " + u.t("Menu"))
            appendLine("/keys  " + u.t("Connect VPN"))
            appendLine("/pay  " + u.t("Buy or extend the subscription"))
            appendLine("/devices  " + u.t("Devices"))
            appendLine("/support  " + u.t("Write to support"))
            appendLine("/login  " + u.t("Sign in on the website"))
            communityUrl()?.let { appendLine("/community  " + u.t("Our Telegram group")) }
            appendLine()
            append(u.t("How to connect is in Connect VPN. Questions? Write to support."))
            communityUrl()?.let { appendLine(); appendLine(); append(u.t("Our Telegram group") + ": " + it) }
        },
        listOf(listOf(supportBtn(u, "💬 " + u.t("Support")))) + communityRow(u) + backButtons(u),
        BotMedia.HELP,
    )

    private suspend fun communityAction(u: Who) =
        show(u, "👥 " + u.t("Chat with other BoopVPN users and follow the news in our Telegram group."), communityRow(u) + backButtons(u))

    private suspend fun languageAction(u: Who) =
        show(u, u.t("Choose a language"), listOf(Lang.entries.map { Btn(it.nativeName + (if (it == u.lang) " (" + u.t("current") + ")" else ""), "lang:${it.code}") }) + backButtons(u, "section:settings"))

    /* ---------------- buying ---------------- */

    /** The plans on sale (a few seconds' cache, dropped when the admin edits them). */
    private suspend fun onSale(lang: Lang): List<Tariff> = tariffCache.get(lang) { s.tariffs.onSale(lang) }

    /**
     * «Продлить подписку» (issue #160): the active plans with their real prices and terms, the current
     * end date, the invite entry while rewards are on, support and the menu.
     */
    private suspend fun payAction(u: Who) {
        if (s.payments.provider == null) return show(u, translate(u.lang, "Payments are temporarily unavailable"), backButtons(u))
        val tariffs = onSale(u.lang)
        if (tariffs.isEmpty()) return show(u, u.t("No plans on sale right now."), backButtons(u))
        val paidUntil = ctx.db.run { sql -> s.ent.paidUntil(sql, u.userId) }
        val text = buildString {
            append("💳 " + u.t("Choose a plan"))
            for (t in tariffs) {
                val (start, end) = ctx.db.run { sql -> s.ent.nextPaidPeriod(sql, u.userId, Terms(t.id, t.name, t.durationValue, t.durationUnit, t.deviceLimit, t.monthlyDataLimitBytes)) }
                appendLine(); appendLine()
                appendLine(t.name)
                append("${period(t, u.lang)}, ${Format.terms(t.deviceLimit, t.monthlyDataLimitBytes, u.lang)}")
                appendLine()
                append(u.t("{from} to {to}", "from" to Format.date(start.toString(), u.lang), "to" to Format.date(end.toString(), u.lang)))
            }
            if (paidUntil != null) {
                appendLine(); appendLine()
                append("🟢 " + u.t("Your subscription is active until {date}. A new payment adds to it.", "date" to Format.date(paidUntil.toString(), u.lang)))
            }
        }
        val gift = rewardDays()?.let { listOf(listOf(Btn("🎁 " + u.tp(it, "{n} day of Pro for a friend|{n} days of Pro for a friend"), "invite"))) }.orEmpty()
        show(
            u, text,
            buyButtons(u, tariffs) + gift + listOf(listOf(supportBtn(u, "🆘 " + u.t("Support")), Btn("⬅️ " + u.t("Menu"), "menu"))),
            BotMedia.PAY,
        )
    }

    private suspend fun buyAction(u: Who, tariffId: String) {
        // Not from the cache: what is bought must be on sale right now.
        val tariff = s.tariffs.onSale(u.lang).firstOrNull { it.id == tariffId }
            ?: return show(u, translate(u.lang, "This plan is no longer on sale"), buyButtons(u))
        val order = try {
            s.payments.create(u.userId, tariff.id, Channel.TELEGRAM, u.lang)
        } catch (e: AppError) {
            return show(u, u.t("Sorry, buying isn't available right now.") + "\n" + translate(u.lang, e.message ?: "", e.args))
        }
        val price = Format.money(tariff.priceMinor, tariff.currency, u.lang)
        val traffic = tariff.monthlyDataLimitBytes?.let { u.t("{data} a month", "data" to Format.bytes(it, u.lang)) }
            ?: u.t("unlimited traffic")
        val text = buildString {
            appendLine("${tariff.name} - $price ${u.t("for {period}", "period" to period(tariff, u.lang))}")
            appendLine()
            appendLine("📱 " + u.t("Devices") + ": " + u.tp(tariff.deviceLimit, "up to {n} device|up to {n} devices"))
            appendLine("🚀 " + u.t("Traffic: {traffic}", "traffic" to traffic))
            appendLine("⚡ " + u.t("Access: instantly after payment"))
            val (start, end) = ctx.db.run { sql ->
                s.ent.nextPaidPeriod(sql, u.userId, Terms(tariff.id, tariff.name, tariff.durationValue, tariff.durationUnit, tariff.deviceLimit, tariff.monthlyDataLimitBytes))
            }
            appendLine("📅 " + u.t("{from} to {to}", "from" to Format.date(start.toString(), u.lang), "to" to Format.date(end.toString(), u.lang)))
            appendLine()
            append(u.t("Tap the button below to go to payment. The key arrives right in this chat 👇"))
        }
        val url = order.checkoutUrl?.let { withLang(it, u.lang) }
        show(u, text, listOf(listOf(Btn(u.t("Pay {price}", "price" to price), url = url))) + backButtons(u))
    }

    /** A paid order: the date, and for orders from the bot the keys right away. Runs in the background. */
    private suspend fun onPaid(order: Order, key: AccessKey?, until: Instant) {
        val row = ctx.db.run { it.one("SELECT telegram_id, lang, tg_notify FROM users WHERE id=?::uuid", order.userId) } ?: return
        val chat = row.longOrNull("telegram_id") ?: return
        invalidate(order.userId)
        val u = Who(order.userId, chat, Lang.of(row.strOrNull("lang")) ?: Lang.DEFAULT)
        val head = u.t("Payment received. Pro is active until {date}.", "date" to Format.date(until.toString(), u.lang))
        // The status card first: its update is silent, the messages below come with a notification.
        runCatching { refreshWidget(order.userId) }.onFailure { log.warn("telegram: status card after payment: ${it.message}") }
        try {
            when {
                order.channel == Channel.TELEGRAM -> keysAction(u, head, key, asNotice = true)
                row.bool("tg_notify") -> send(u, "✅ $head", listOf(listOf(Btn("🔑 " + u.t("Connect VPN"), "connect"))))
            }
        } catch (e: TelegramException) {
            if (e.chatGone) markBlocked(u.userId)
            throw e
        }
    }

    /* ---------------- keys ---------------- */

    /**
     * The subscription link (/k/<token>/vless) with its QR code and the key page (/k/<token>), with
     * short app instructions. No server or protocol names. Without VLESS nodes: the AmneziaWG key as before.
     */
    private suspend fun keysAction(u: Who, head: String? = null, paidKey: AccessKey? = null, asNotice: Boolean = false) {
        runCatching { s.vlessKeys.ensureFor(u.userId) }.onFailure { log.warn("VLESS key for ${u.userId}: ${it.message}") }
        val v = s.vlessKeys.links(u.userId)
        if (v != null && v.links.isNotEmpty()) return sendSubscription(u, v, head, asNotice)
        val active = proUntil(u.userId) != null
        val existing = paidKey ?: s.keys.list(u.userId).firstOrNull()
        if (existing == null && !active) {
            val text = if (v != null) u.t("Your key is off until the subscription is renewed.") else u.t("You don't have an active subscription yet. Choose a plan.")
            val out = listOfNotNull(head, text).joinToString("\n\n")
            val buttons = buyButtons(u) + backButtons(u)
            return if (asNotice) send(u, out, buttons) else show(u, out, buttons)
        }
        val key = existing ?: try {
            s.keys.create(u.userId)
        } catch (e: AppError) {
            val out = u.t("Couldn't make a key.") + "\n" + translate(u.lang, e.message ?: "", e.args)
            return if (asNotice) send(u, out, backButtons(u)) else show(u, out, backButtons(u))
        }
        sendKey(u, key, head ?: u.t("Your VPN key"))
    }

    private suspend fun sendSubscription(u: Who, v: VlessLinks, head: String?, asNotice: Boolean = false) {
        val base = "${ctx.cfg.publicUrl.trimEnd('/')}/k/${v.token}"
        val sub = "$base/vless"
        api.call(
            "sendPhoto",
            buildJsonObject { put("chat_id", u.chat); put("caption", listOfNotNull(head, u.t("QR code of your subscription. Scan it in the app.")).joinToString("\n\n")) },
            Upload("photo", "boop-subscription.png", "image/png", Keys.qrPng(sub)),
        )
        val text = buildString {
            appendLine("🔑 " + u.t("Your subscription link"))
            appendLine(sub)
            appendLine()
            appendLine(u.t("Key page with QR code and copy buttons"))
            appendLine("$base?lang=${u.lang.code}")
            appendLine()
            appendLine(u.t("How to connect"))
            appendLine(u.t("1. Install Happ or v2RayTun (buttons below). Hiddify works too."))
            appendLine(u.t("2. Copy the subscription link and add it in the app with + and Import from clipboard, or scan the QR code."))
            appendLine(u.t("3. Connect."))
            appendLine()
            append(u.t("Keep the link private. Anyone who has it uses your subscription."))
        }
        val buttons = buildList {
            add(listOf(Btn("Happ", url = HAPP_URL), Btn("v2RayTun", url = V2RAYTUN_URL)))
            add(listOf(Btn("Hiddify", url = HIDDIFY_URL)))
            add(listOf(Btn(u.t("Open key page"), url = withLang(base, u.lang))))
            add(listOf(Btn("📱 " + u.t("Devices"), "devices"), Btn("⬅️ " + u.t("Menu"), "menu")))
        }
        if (asNotice) send(u, text, buttons) else show(u, text, buttons)
    }

    /** AmneziaWG key: QR code photo with setup steps, then the .conf file. */
    private suspend fun sendKey(u: Who, key: AccessKey, head: String) {
        val cfg = s.keys.config(u.userId, key.id) ?: return show(u, u.t("That key was deleted. Tap /key for a new one."))
        val caption = buildString {
            appendLine(head)
            appendLine()
            appendLine(u.t("How to connect"))
            appendLine(u.t("1. Install AmneziaVPN (button below) or our BoopVPN app."))
            appendLine(u.t("2. Scan this QR code in the app from another screen or import the {file} file below.", "file" to Keys.CONFIG_FILE))
            appendLine(u.t("3. Connect."))
            appendLine()
            append(u.t("Keep the key private. Anyone who has it uses your subscription."))
        }
        val buttons = buildList {
            add(listOf(Btn(u.t("Open key page"), url = withLang(key.pageUrl, u.lang))))
            s.site.otherApps.forEach { (n, url) -> add(listOf(Btn(n, url = url))) }
            s.site.androidAppUrl()?.let { add(listOf(Btn(u.t("BoopVPN for Android"), url = it))) }
            add(listOf(Btn("📱 " + u.t("Devices"), "devices"), Btn("⬅️ " + u.t("Menu"), "menu")))
        }
        api.call("sendPhoto", buildJsonObject { put("chat_id", u.chat); put("caption", caption); put("reply_markup", keyboard(buttons)) },
            Upload("photo", "jaganet-key.png", "image/png", Keys.qrPng(cfg.text)))
        api.call("sendDocument", buildJsonObject { put("chat_id", u.chat) },
            Upload("document", Keys.CONFIG_FILE, "application/octet-stream", cfg.text.toByteArray()))
    }

    /* ---------------- devices ---------------- */

    private data class Dev(val id: String, val name: String, val seen: Instant?)

    /** Devices that count against the plan (with a tunnel). The subscription key (#33) is outside the limit. */
    private suspend fun devicesOf(userId: String): Pair<List<Dev>, Int> = ctx.db.run { sql ->
        val list = sql.query(
            """SELECT d.id, d.name, t.last_seen_at FROM devices d JOIN tunnels t ON t.device_id = d.id
                WHERE d.user_id=?::uuid AND d.removed_at IS NULL AND d.kind = 'device' ORDER BY d.created_at""",
            userId,
        ).map { Dev(it.str("id"), it.str("name"), it.instantOrNull("last_seen_at")) }
        list to s.ent.entitlement(sql, userId).deviceLimit
    }

    private suspend fun devicesAction(u: Who, head: String? = null) {
        val (list, limit) = devicesOf(u.userId)
        val text = buildString {
            head?.let { appendLine(it); appendLine() }
            appendLine("📱 " + u.t("Devices {used} of {limit}", "used" to list.size, "limit" to limit))
            if (list.isEmpty()) appendLine(u.t("No devices connected yet."))
            list.forEachIndexed { i, d ->
                val online = d.seen != null && Duration.between(d.seen, ctx.now()) < Duration.ofMinutes(3)
                val status = if (online) u.t("online") else d.seen?.let { u.t("last seen {date}", "date" to Format.date(it.toString(), u.lang)) } ?: u.t("not connected yet")
                appendLine("${i + 1}. ${keyName(d.name, u.lang)}, $status")
            }
            appendLine()
            append(u.t("The subscription link from Connect VPN is not counted."))
            if (list.isNotEmpty()) append(" " + u.t("Delete a device to free a place."))
        }
        val buttons = list.map { d -> listOf(Btn("🗑 " + keyName(d.name, u.lang).take(40), "del:${d.id}")) } + backButtons(u, "connect")
        show(u, text, buttons)
    }

    private suspend fun deleteAsk(u: Who, id: String) {
        val d = devicesOf(u.userId).first.firstOrNull { it.id == id } ?: return devicesAction(u, u.t("Device not found"))
        show(
            u, u.t("Delete {name}? It stops connecting.", "name" to keyName(d.name, u.lang)),
            listOf(listOf(Btn(u.t("Delete"), "delok:${d.id}"), Btn(u.t("Cancel"), "devices"))),
        )
    }

    private suspend fun deleteDevice(u: Who, id: String) {
        if (devicesOf(u.userId).first.none { it.id == id }) return devicesAction(u, u.t("Device not found"))
        val head = try {
            s.tunnels.removeFor(u.userId, id)
            widgetChanged(u.userId)
            invalidate(u.userId)
            "✅ " + u.t("Device deleted.")
        } catch (e: AppError) {
            translate(u.lang, e.message ?: "", e.args)
        }
        devicesAction(u, head)
    }

    /* ---------------- notifications ---------------- */

    private suspend fun notifyAction(u: Who) {
        val on = ctx.db.run { it.one("SELECT tg_notify FROM users WHERE id=?::uuid", u.userId) }?.bool("tg_notify") ?: true
        val text = if (on) u.t("Notifications are on. We remind you 3 days and 1 day before the subscription ends, when it ends, and confirm payments.")
        else u.t("Notifications are off. You won't get reminders before the subscription ends.")
        val toggle = if (on) Btn("🔕 " + u.t("Turn off"), "notify:off") else Btn("🔔 " + u.t("Turn on"), "notify:on")
        show(u, text, listOf(listOf(toggle)) + backButtons(u, "section:settings"))
    }

    /**
     * Reminders: 3 days and 1 day before the subscription ends and when it ends (once per end date,
     * so a renewal starts over). Users who turned them off or blocked the bot are skipped; the owner
     * (no end date) too. Ends older than 2 days are not announced (no flood after a long outage).
     * Returns how many were sent.
     */
    suspend fun remind(): Int {
        val now = ctx.now()
        val due = ctx.db.run { sql ->
            sql.query(
                """SELECT u.id, u.telegram_id, u.lang, max(s.expires_at) AS e FROM users u JOIN subscriptions s ON s.user_id = u.id AND s.status = 'active'
                    WHERE u.telegram_id IS NOT NULL AND u.tg_notify AND u.tg_blocked_at IS NULL AND u.role <> 'owner'
                    GROUP BY u.id HAVING max(s.expires_at) > ? AND max(s.expires_at) <= ?""",
                now.minus(Duration.ofDays(2)), now.plus(Duration.ofDays(3)),
            )
        }
        var sent = 0
        for (r in due) {
            val end = r.instant("e")
            val left = Duration.between(now, end)
            val kind = when {
                left <= Duration.ZERO -> "ended"
                left <= Duration.ofDays(1) -> "1d"
                else -> "3d"
            }
            val fresh = ctx.db.run {
                it.one("INSERT INTO telegram_notices (user_id, kind, expires_at, sent_at) VALUES (?::uuid,?,?,?) ON CONFLICT DO NOTHING RETURNING 1 AS one", r.str("id"), kind, end, now)
            } != null
            if (!fresh) continue
            val u = Who(r.str("id"), r.long("telegram_id"), Lang.of(r.strOrNull("lang")) ?: Lang.DEFAULT)
            try {
                val text = if (kind == "ended") "⛔ " + u.t("Your subscription has ended. Renew it to keep using the VPN.")
                else {
                    val days = ((left.toHours() + 23) / 24).coerceAtLeast(1)
                    "⏳ " + u.t("Your subscription ends on {date}.", "date" to Format.date(end.toString(), u.lang)) + " " + u.tp(days, "{n} day left|{n} days left")
                }
                send(u, text, listOf(listOf(Btn("💳 " + u.t("Extend"), "pay"))) + listOf(listOf(Btn("🔕 " + u.t("Turn off notifications"), "notify:off"))))
                sent++
            } catch (e: TelegramException) {
                if (e.chatGone) markBlocked(u.userId)
                // Telegram unreachable: forget it was sent, the next round tries again.
                else ctx.db.run { it.exec("DELETE FROM telegram_notices WHERE user_id=?::uuid AND kind=? AND expires_at=?", u.userId, kind, end) }
                if (!e.chatGone) break
            }
        }
        return sent
    }

    private suspend fun markBlocked(userId: String) = ctx.db.run { it.exec("UPDATE users SET tg_blocked_at=? WHERE id=?::uuid", ctx.now(), userId) }

    /** The next /start shows the welcome again. No row for an unknown Telegram id is fine. */
    private suspend fun forgetWelcome(telegramId: Long) =
        ctx.db.run { it.exec("UPDATE users SET tg_welcomed_at=NULL WHERE telegram_id=?", telegramId) }

    /** "A new device was connected" for [deviceId], in the background (the request that made the device never waits for Telegram). */
    suspend fun deviceConnected(userId: String, deviceId: String) = background(lowPriority = true) {
        invalidate(userId)
        runCatching { refreshWidget(userId) }.onFailure { log.warn("telegram: status card: ${it.message}") }
        notifyNewDevice(userId, deviceId)
    }

    /**
     * "A new device was connected" (issue #87): once per device (telegram_device_notices), only for
     * the user's own devices with a tunnel (not the VLESS key, not the mini app's service device),
     * only to a linked Telegram with notifications on that hasn't blocked the bot. Returns whether it was sent.
     */
    suspend fun notifyNewDevice(userId: String, deviceId: String): Boolean {
        val row = ctx.db.run { sql ->
            sql.one(
                """SELECT u.telegram_id, u.lang, d.name FROM devices d JOIN users u ON u.id = d.user_id JOIN tunnels t ON t.device_id = d.id
                    WHERE d.id=?::uuid AND d.user_id=?::uuid AND d.removed_at IS NULL AND d.kind = 'device' AND d.service IS NULL
                      AND u.telegram_id IS NOT NULL AND u.tg_notify AND u.tg_blocked_at IS NULL""",
                deviceId, userId,
            )
        } ?: return false
        val fresh = ctx.db.run {
            it.one("INSERT INTO telegram_device_notices (device_id, user_id, sent_at) VALUES (?::uuid,?::uuid,?) ON CONFLICT DO NOTHING RETURNING 1 AS one", deviceId, userId, ctx.now())
        } != null
        if (!fresh) return false
        val u = Who(userId, row.long("telegram_id"), Lang.of(row.strOrNull("lang")) ?: Lang.DEFAULT)
        val text = "📱 " + u.t("A new device was connected to your subscription, {name}.", "name" to keyName(row.str("name"), u.lang)) + "\n\n" +
            u.t("If it wasn't you, delete it and write to support.")
        val buttons = listOf(listOf(Btn("📱 " + u.t("Devices"), "devices"), Btn("⬅️ " + u.t("Menu"), "menu")))
        try {
            send(u, text, buttons)
        } catch (e: TelegramException) {
            if (e.chatGone) markBlocked(userId)
            else ctx.db.run { it.exec("DELETE FROM telegram_device_notices WHERE device_id=?::uuid", deviceId) }
            throw e
        }
        return true
    }

    /* ---------------- support ---------------- */

    private suspend fun supportAction(u: Who) {
        val url = ctx.cfg.telegram.supportAccountUrl()
        val account = ctx.cfg.telegram.supportAccountLabel(url)
        val write = if (account.startsWith("@")) u.t("Write to {account}", "account" to account) else u.t("Write to support")
        val text = buildString {
            appendLine("💬 " + u.t("Write to support"))
            appendLine()
            appendLine(u.t("Write to {account} in Telegram. We will help you.", "account" to account))
            append(url)
        }
        show(u, text, listOf(listOf(Btn("💬 $write", url = url))) + backButtons(u))
    }

    /** The user's message to the support chat: a header with who it is, then the message itself. */
    private suspend fun forwardToSupport(u: Who, tg: TgUser, m: JsonObject) {
        val chat = supportChat() ?: return send(u, u.t("Support chat isn't set up yet. Please try later."), backButtons(u))
        supportMode[tg.id] = ctx.now().plus(SUPPORT_WINDOW)
        val email = ctx.db.run { it.one("SELECT email FROM users WHERE id=?::uuid", u.userId) }?.str("email").orEmpty()
        val until = proUntil(u.userId)
        val admin = Who(u.userId, chat, Lang.DEFAULT)
        val header = buildString {
            appendLine("💬 " + admin.t("Support request"))
            appendLine(listOfNotNull(tg.firstName, tg.username?.let { "@$it" }, "id ${tg.id}").joinToString(", "))
            if (!TelegramAccounts.isPlaceholder(email)) appendLine(email)
            appendLine(until?.let { admin.t("Subscription active until {date}.", "date" to Format.date(it.toString(), Lang.DEFAULT)) } ?: admin.t("No active subscription."))
            append(admin.t("Reply to this message to answer the user."))
        }
        try {
            val headId = messageId(api.call("sendMessage", buildJsonObject { put("chat_id", chat); put("text", header) }))
            val fwdId = messageId(api.call("forwardMessage", buildJsonObject {
                put("chat_id", chat); put("from_chat_id", u.chat); put("message_id", m["message_id"]!!.jsonPrimitive.long)
            }))
            ctx.db.run { sql ->
                for (id in listOfNotNull(headId, fwdId)) sql.exec(
                    "INSERT INTO telegram_support_messages (admin_chat, admin_message_id, user_id, user_chat, created_at) VALUES (?,?,?::uuid,?,?) ON CONFLICT DO NOTHING",
                    chat, id, u.userId, u.chat, ctx.now(),
                )
            }
        } catch (e: TelegramException) {
            log.warn("support forward failed: ${e.message}")
            return send(u, u.t("Couldn't send the message to support. Please try again later."), backButtons(u))
        }
        send(u, "✅ " + u.t("Sent to support. The answer comes here."), backButtons(u))
    }

    /** An admin replied in the support chat: text goes with a heading, anything else is copied. */
    private suspend fun adminReply(chat: Long, m: JsonObject): Boolean {
        val replyTo = m["reply_to_message"]!!.jsonObject["message_id"]?.jsonPrimitive?.longOrNull ?: return false
        val row = ctx.db.run {
            it.one(
                "SELECT s.user_chat, u.lang FROM telegram_support_messages s LEFT JOIN users u ON u.id = s.user_id WHERE s.admin_chat=? AND s.admin_message_id=?",
                chat, replyTo,
            )
        } ?: return false
        val userChat = row.long("user_chat")
        val u = Who("", userChat, Lang.of(row.strOrNull("lang")) ?: Lang.DEFAULT)
        val admin = Who("", chat, Lang.DEFAULT)
        val ok = runCatching {
            val text = m["text"]?.jsonPrimitive?.content
            val buttons = listOf(listOf(Btn("💬 " + u.t("Reply"), "support"), Btn("⬅️ " + u.t("Menu"), "menu")))
            if (text != null) send(u, "💬 " + u.t("Support answer") + "\n\n" + text, buttons)
            else api.call("copyMessage", buildJsonObject { put("chat_id", userChat); put("from_chat_id", chat); put("message_id", m["message_id"]!!.jsonPrimitive.long) })
        }
        val note = if (ok.isSuccess) "✅ " + admin.t("Sent to the user.") else admin.t("Couldn't deliver the answer. The user may have blocked the bot.")
        runCatching {
            api.call("sendMessage", buildJsonObject {
                put("chat_id", chat); put("text", note)
                putJsonObject("reply_parameters") { put("message_id", m["message_id"]!!.jsonPrimitive.long); put("allow_sending_without_reply", true) }
            })
        }
        return true
    }

    /* ---------------- sign-in and linking ---------------- */

    /** A one-time link that signs this Telegram account in on the website (no e-mail needed). */
    private suspend fun loginAction(u: Who) {
        val link = s.auth.createLoginLink(u.userId, LOGIN_LINK_TTL).replace("/#/", "/?lang=${u.lang.code}#/")
        show(u, u.t("Open this link to sign in on the website. It works once, within 10 minutes."), listOf(listOf(Btn(u.t("Sign in on the website"), url = link))) + backButtons(u, "section:settings"))
    }

    /** /start link_<code> from the website's account page. */
    private suspend fun linkAction(tg: TgUser, chat: Long, code: String) {
        val (result, email) = accounts.link(code, tg)
        val acc = accounts.findOrCreate(tg)
        val u = Who(acc.userId, chat, acc.lang ?: Lang.DEFAULT, tg.id)
        val text = when (result) {
            LinkResult.LINKED -> "✅ " + u.t("Telegram is linked to {email}. Sign in with either of them.", "email" to email)
            LinkResult.ALREADY -> u.t("Telegram is already linked to {email}.", "email" to email)
            LinkResult.INVALID -> u.t("This link is used or has expired. Get a new one in your account on the website.")
            LinkResult.ACCOUNT_HAS_OTHER -> u.t("Another Telegram is linked to {email}. Unlink it in your account on the website first.", "email" to email)
            LinkResult.TELEGRAM_ON_OTHER -> u.t("This Telegram is linked to another account. Unlink it there first.")
            LinkResult.TELEGRAM_HAS_PURCHASES -> u.t("This Telegram has its own account with a subscription. Write to support and we will move it.")
        }
        menu(u, text)
    }

    /* ---------------- older screens ---------------- */

    private suspend fun appAction(u: Who) {
        val pair = s.auth.createPairingCodeFor(u.userId)
        val links = buildList {
            s.site.androidAppUrl()?.let { add(listOf(Btn(u.t("BoopVPN for Android"), url = it))) }
            s.site.iosAppUrl()?.let { add(listOf(Btn(u.t("BoopVPN for iPhone"), url = it))) }
        }
        show(
            u,
            buildString {
                appendLine(u.t("Install the BoopVPN app, tap Sign in with a device code and enter this code"))
                appendLine()
                appendLine(pair.code)
                appendLine()
                append(u.t("The code works for 10 minutes. The app uses this same subscription."))
            },
            links + backButtons(u, "connect"),
        )
    }

    /**
     * "Invite a friend" (issue #40): the user's links to the website and to this bot, what an invite earns,
     * and how many came, paid and how many days it brought. Admins also get the 30-day referral funnel.
     */
    private suspend fun inviteAction(u: Who) {
        val inv = s.referralRewards.invite(u.userId)
        val admin = referralsFor(u.userId)
        val text = buildString {
            if (inv.enabled) {
                val days = u.tp(inv.rewardDays, "{n} day|{n} days")
                appendLine("🎁 " + u.tp(inv.rewardDays, "Get {n} day free|Get {n} days free"))
                appendLine()
                // The bonus is for the inviter, after the friend's first payment (or sign-up, if so configured).
                appendLine(
                    if (inv.condition == "signup") u.t("Send your link to a friend. When they sign up, you get {days} of Pro.", "days" to days)
                    else u.t("Send your link to a friend. When they pay for a subscription for the first time, you get {days} of Pro.", "days" to days),
                )
                if (inv.inviteeDays > 0) appendLine(u.t("Your friend gets {days} of Pro too.", "days" to u.tp(inv.inviteeDays, "{n} day|{n} days")))
                appendLine()
            }
            appendLine("🌐 " + u.t("Link to the website"))
            appendLine(inv.webUrl)
            inv.telegramUrl?.let { appendLine("🤖 " + u.t("Link to this bot")); appendLine(it) }
            appendLine()
            appendLine("👫 " + u.t("Invited {n}", "n" to inv.invited))
            appendLine("💳 " + u.t("Paid {n}", "n" to inv.paid))
            append("🎁 " + u.t("Days received {n}", "n" to inv.daysEarned))
            if (admin) {
                val f = s.referrals.stats(u.userId, ReferralPeriod.D30).totals
                appendLine(); appendLine()
                appendLine("📈 " + u.t("Last 30 days"))
                appendLine(u.t("Clicks {n}", "n" to f.clicks))
                appendLine(u.t("Sign-ups {n}", "n" to f.signups))
                appendLine(u.t("Paid {n}", "n" to f.paidUsers))
                append(u.t("Detailed statistics and extra links for each campaign are in your account on the website."))
            }
        }
        val page = if (admin) "#/referrals" else "#/invite"
        show(u, text, listOf(listOf(Btn("🌐 " + u.t("Open statistics"), url = "${ctx.cfg.publicUrl.trimEnd('/')}/?lang=${u.lang.code}$page"))) + backButtons(u), BotMedia.INVITE)
    }

    private suspend fun statusAction(u: Who) {
        val access = ctx.db.run { sql -> s.ent.currentAccess(sql, u.userId) }
        if (access.kind == AccessKind.NONE) {
            val ended = access.entitlement.freeEnded || access.hadSubscription
            val msg = if (ended) u.t("The trial has ended.") else u.t("No active subscription.")
            if (sendCard(u, msg)) return
            return show(u, msg, buyButtons(u) + backButtons(u))
        }
        val (devices, limit) = devicesOf(u.userId)
        val until = access.accessUntil
        val text = when {
            access.kind == AccessKind.FREE_PERIOD && until != null ->
                u.t("Trial until {date}.", "date" to Format.date(until.toString(), u.lang))
            until != null ->
                u.t("Subscription active until {date}.", "date" to Format.date(until.toString(), u.lang))
            else -> u.t("No end date")
        } + "\n" + u.t("Devices {used} of {limit}", "used" to devices.size, "limit" to limit)
        if (sendCard(u, text)) return
        show(
            u, text,
            listOf(listOf(Btn("🔑 " + u.t("Connect VPN"), "connect")), listOf(Btn("💳 " + u.t("Extend subscription"), "pay"), Btn("⬅️ " + u.t("Menu"), "menu"))),
        )
    }

    /* ---------------- status card (issue #140) ---------------- */

    /** Whether [u] gets the status card instead of the text menu: TELEGRAM_WIDGET=all, or =owner and this is the owner. */
    private suspend fun widgetFor(userId: String): Boolean = when (ctx.cfg.telegram.widget) {
        TelegramConfig.WIDGET_ALL -> true
        TelegramConfig.WIDGET_OWNER -> account(userId).owner
        else -> false
    }

    /** What the card of [userId] shows now. */
    private suspend fun widgetState(userId: String): StatusWidget.State {
        val (devices, limit) = devicesOf(userId)
        return ctx.db.run { sql ->
            val access = s.ent.currentAccess(sql, userId)
            when (access.kind) {
                AccessKind.PAID, AccessKind.FREE_PERIOD ->
                    StatusWidget.State(StatusWidget.ACTIVE, access.accessUntil, access.periodStart, devices.size, limit)
                AccessKind.NONE ->
                    StatusWidget.State(
                        if (access.accessUntil != null || access.hadSubscription) StatusWidget.ENDED else StatusWidget.NONE,
                        access.accessUntil, access.periodStart, devices.size, limit,
                    )
            }
        }
    }

    /** The same buttons as the text menu (buy / extend and the sections), under the card. The mini app stays on the chat menu button. */
    private suspend fun cardButtons(u: Who) = mainButtons(u, account(u.userId).owner)

    /**
     * Sends the status card with [caption] (what older Telegram apps show instead) when the card is on
     * for this user, and remembers it as their last card. False when it is off or sendWidget failed:
     * then the caller sends the text menu as before. A chat that is gone throws, as any message would.
     */
    private suspend fun sendCard(u: Who, caption: String): Boolean {
        if (!widgetFor(u.userId)) return false
        val state = widgetState(u.userId)
        val revision = ctx.now().toEpochMilli()
        val result = try {
            api.call("sendWidget", buildJsonObject {
                put("chat_id", u.chat)
                put("html", StatusWidget.html(u.lang))
                put("chat_data", StatusWidget.chatData(state, revision))
                put("caption", caption)
                put("allow_queries", true)
                put("reply_markup", keyboard(cardButtons(u)))
            })
        } catch (e: TelegramException) {
            if (e.chatGone) throw e
            log.warn("telegram: sendWidget failed, sending the text menu: ${e.message}")
            return false
        }
        val messageId = messageId(result) ?: return true
        ctx.db.run {
            it.exec(
                """INSERT INTO telegram_widgets (user_id, chat_id, message_id, revision, status, expires_at, sent_at, updated_at) VALUES (?::uuid,?,?,?,?,?,?,?)
                    ON CONFLICT (user_id) DO UPDATE SET chat_id=EXCLUDED.chat_id, message_id=EXCLUDED.message_id, revision=EXCLUDED.revision,
                      status=EXCLUDED.status, expires_at=EXCLUDED.expires_at, sent_at=EXCLUDED.sent_at, updated_at=EXCLUDED.updated_at""",
                u.userId, u.chat, messageId, revision, state.status, state.expires, ctx.now(), ctx.now(),
            )
        }
        return true
    }

    /** [refreshWidget] in the background: payments, admin changes, rewards and devices never wait for Telegram. */
    suspend fun widgetChanged(userId: String) {
        invalidate(userId)
        background(lowPriority = true) { refreshWidget(userId) }
    }

    /**
     * Updates the user's last card in place (editMessageWidgetData: silent, no "edited" mark).
     * Returns false when there is nothing to update. "Message is not modified" counts as done; a chat
     * that is gone marks the user as having blocked the bot; a deleted card is forgotten.
     */
    suspend fun refreshWidget(userId: String): Boolean {
        if (ctx.cfg.telegram.widget == TelegramConfig.WIDGET_OFF) return false
        val row = ctx.db.run {
            it.one("SELECT w.chat_id, w.message_id, w.revision FROM telegram_widgets w JOIN users u ON u.id = w.user_id WHERE w.user_id=?::uuid AND u.tg_blocked_at IS NULL", userId)
        } ?: return false
        val state = widgetState(userId)
        val revision = maxOf(ctx.now().toEpochMilli(), row.long("revision") + 1)
        try {
            api.call("editMessageWidgetData", buildJsonObject {
                put("chat_id", row.long("chat_id")); put("message_id", row.long("message_id"))
                put("chat_data", StatusWidget.chatData(state, revision))
            })
        } catch (e: TelegramException) {
            val msg = e.message.orEmpty()
            when {
                "message is not modified" in msg -> Unit
                e.chatGone -> { markBlocked(userId); return false }
                e.code == 400 && ("message to edit not found" in msg || "MESSAGE_ID_INVALID" in msg) -> {
                    ctx.db.run { it.exec("DELETE FROM telegram_widgets WHERE user_id=?::uuid AND message_id=?", userId, row.long("message_id")) }
                    return false
                }
                else -> throw e
            }
        }
        ctx.db.run {
            it.exec(
                "UPDATE telegram_widgets SET revision=?, status=?, expires_at=?, updated_at=? WHERE user_id=?::uuid AND message_id=?",
                revision, state.status, state.expires, ctx.now(), userId, row.long("message_id"),
            )
        }
        return true
    }

    /** Cards that still say "active" after the end date: updated in the reminders' round. Returns how many. */
    suspend fun expireWidgets(): Int {
        if (ctx.cfg.telegram.widget == TelegramConfig.WIDGET_OFF) return 0
        val due = ctx.db.run { it.query(
                """SELECT w.user_id FROM telegram_widgets w JOIN users u ON u.id = w.user_id
                    WHERE w.status='active' AND w.expires_at <= ? AND u.tg_blocked_at IS NULL ORDER BY w.expires_at LIMIT 200""",
                ctx.now(),
            ) }
        var n = 0
        for (r in due) if (refreshWidget(r.str("user_id"))) n++
        return n
    }

    /** The card asks for fresh data when it comes on screen: the answer is the same chat data an update would write. */
    private suspend fun onWidgetQuery(q: JsonObject) {
        val id = q["id"]?.jsonPrimitive?.content ?: return
        val tgId = q["from"]?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull
        val userId = tgId?.let { t -> ctx.db.run { it.one("SELECT id FROM users WHERE telegram_id=?", t) }?.str("id") }
        val data = if (userId != null && q["data"]?.jsonPrimitive?.content == "s") StatusWidget.chatData(widgetState(userId), ctx.now().toEpochMilli()) else null
        api.call("answerWidgetQuery", buildJsonObject { put("widget_query_id", id); data?.let { put("data", it) } })
    }

    /* ---------------- helpers ---------------- */

    private fun period(t: Tariff, lang: Lang) = Format.period(t.durationValue, t.durationUnit, lang)

    private suspend fun buyButtons(u: Who, tariffs: List<Tariff>? = null): List<List<Btn>> = (tariffs ?: onSale(u.lang)).map { t ->
        listOf(Btn(u.t("{product} for {price}", "product" to t.name, "price" to Format.money(t.priceMinor, t.currency, u.lang)), data = "buy:${t.id}"))
    }

    /** Whether this user sees the referral program's numbers (admins only, unless REFERRALS_PUBLIC=1). */
    private suspend fun referralsFor(userId: String): Boolean = ctx.cfg.referralsPublic || account(userId).owner

    /** End of the paid (or gift) subscription, far future for the owner, null on the free plan. */
    private suspend fun proUntil(userId: String): Instant? = account(userId).proUntil

    /** What the menu shows about a user: plan, traffic this month, devices; whether they are the owner. */
    private class Account(val ent: Entitlement, val owner: Boolean, val usage: Long, val devices: Int) {
        val proUntil: Instant? get() = if (ent.plan != PlanId.PRO) null else ent.expiresAt?.let(Instant::parse) ?: FOREVER
    }

    /** One database round (one connection, the queries back to back), kept a few seconds ([invalidate] drops it). */
    private suspend fun account(userId: String): Account = accountCache.get(userId) {
        ctx.db.run { sql ->
            val e = s.ent.entitlement(sql, userId)
            val owner = sql.one("SELECT 1 FROM users WHERE id=?::uuid AND role='owner'", userId) != null
            val devices = sql.one(
                """SELECT count(DISTINCT d.id)::int AS n FROM devices d JOIN tunnels t ON t.device_id = d.id
                    WHERE d.user_id=?::uuid AND d.removed_at IS NULL AND d.kind = 'device'""",
                userId,
            )!!.int("n")
            Account(e, owner, s.ent.monthlyUsageBytes(sql, userId), devices)
        }
    }

    private fun tgUser(from: JsonObject) = TgUser(
        from["id"]!!.jsonPrimitive.long,
        from["username"]?.jsonPrimitive?.content,
        from["first_name"]?.jsonPrimitive?.content,
        from["last_name"]?.jsonPrimitive?.content,
    )

    /** The account for this Telegram user (made on first contact) and their language. */
    private fun telegramIdOf(update: JsonObject): Long? {
        update["message"]?.jsonObject?.get("from")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
        update["callback_query"]?.jsonObject?.get("from")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
        update["widget_query"]?.jsonObject?.get("from")?.jsonObject?.get("id")?.jsonPrimitive?.longOrNull?.let { return it }
        return null
    }

    private suspend fun who(tg: TgUser, chat: Long, ref: String? = null): Who {
        val acc = accounts.findOrCreate(tg, ref)
        return Who(acc.userId, chat, acc.lang ?: Lang.DEFAULT, tg.id)
    }

    /** Our own pages get ?lang=; a payment service's link (Platega) is left exactly as it was given. */
    private fun withLang(url: String, lang: Lang) =
        if (!url.startsWith(ctx.cfg.publicUrl.trimEnd('/') + "/")) url else url + (if ('?' in url) "&" else "?") + "lang=" + lang.code

    private fun messageId(result: JsonElement): Long? = (result as? JsonObject)?.get("message_id")?.jsonPrimitive?.longOrNull

    private fun keyboard(rows: List<List<Btn>>) = buildJsonObject {
        put("inline_keyboard", JsonArray(rows.map { row ->
            buildJsonArray {
                for (raw in row) addJsonObject {
                    val b = raw.colored()
                    put("text", b.text)
                    when {
                        b.webApp != null -> putJsonObject("web_app") { put("url", b.webApp) }
                        b.url != null -> put("url", b.url)
                        b.copy != null -> putJsonObject("copy_text") { put("text", b.copy) }
                        else -> put("callback_data", b.data ?: "menu")
                    }
                    b.style?.let { put("style", it) }
                }
            }
        }))
    }

    /**
     * Color from what the button does, not from its label, so every language gets the same color.
     * Connect and extend (callbacks `connect` and `pay`) are primary. The link to the site is success.
     * A style set on the button itself is kept. Anything else stays uncolored and the field is omitted.
     */
    private fun Btn.colored(): Btn = if (style != null) this else copy(style = when {
        data == "connect" || data == "pay" -> "primary"
        url != null && isSiteHome(url) -> "success"
        else -> null
    })

    /** The main menu's link to the site: the public address with only `?lang=`, in any language. */
    private fun isSiteHome(url: String): Boolean {
        val root = ctx.cfg.publicUrl.trimEnd('/')
        return Lang.entries.any { url == "$root/?lang=${it.code}" }
    }

    /** Plain message to a chat (server alerts). */
    suspend fun sendText(chat: Long, text: String) {
        api.call("sendMessage", buildJsonObject { put("chat_id", chat); put("text", text); put("link_preview_options", buildJsonObject { put("is_disabled", true) }) })
    }

    /**
     * Navigation reply in one Bot API call (issue #160): edits the message the user tapped, or the last
     * menu message in this chat; a new message only when there is nothing to edit.
     * A screen with a [banner] is a picture with the text as its caption: a picture message gets the
     * new picture and caption (editMessageMedia, by file_id); a screen without its own banner keeps
     * the picture and changes the caption. A text message can't become a picture: then the screen is
     * a new message and the old menu goes in the background. Without the banner file, plain text as before.
     */
    private suspend fun show(u: Who, text: String, buttons: List<List<Btn>> = emptyList(), banner: String? = null) {
        val ref = if (banner != null && text.length <= CAPTION_MAX) media.ref(banner) else null
        val nav = lastNav[u.chat]
        val target = u.editMessageId?.let { Nav(it, u.editMedia) } ?: nav
        if (target != null) {
            val done = when {
                ref != null && target.media -> editMedia(u, target.id, ref, text, buttons)
                ref == null && target.media -> text.length <= CAPTION_MAX && editCaption(u, target.id, text, buttons)
                ref == null -> editMessage(u, target.id, text, buttons)
                else -> false
            }
            if (done) return
        }
        sendScreen(u, text, buttons, ref)
        // The old menu message would stay above the new one: remove it (only our own menu message, never a notice).
        if (target != null && nav != null && nav.id == target.id) deleteLater(u.chat, target.id)
    }

    /** A screen as a new message at the bottom of the chat (/start); the previous menu message goes. */
    private suspend fun showNew(u: Who, text: String, buttons: List<List<Btn>>, banner: String?) {
        val previous = lastNav[u.chat]
        val ref = if (banner != null && text.length <= CAPTION_MAX) media.ref(banner) else null
        sendScreen(u, text, buttons, ref)
        if (previous != null && previous.id != lastNav[u.chat]?.id) deleteLater(u.chat, previous.id)
    }

    private suspend fun sendScreen(u: Who, text: String, buttons: List<List<Btn>>, ref: BotMedia.Ref?) {
        val markup = if (buttons.isNotEmpty()) keyboard(buttons) else null
        val result = if (ref != null) sendMedia(u, ref, text, markup) else api.call("sendMessage", buildJsonObject {
            put("chat_id", u.chat); put("text", text)
            put("link_preview_options", buildJsonObject { put("is_disabled", true) })
            markup?.let { put("reply_markup", it) }
        })
        messageId(result)?.let { lastNav[u.chat] = Nav(it, ref != null) }
    }

    /**
     * Sends a picture or the animation: by file_id when Telegram has it, else uploads the file once
     * and keeps the new id. A file_id Telegram no longer knows is forgotten and the file uploaded again (once).
     */
    private suspend fun sendMedia(u: Who, ref: BotMedia.Ref, caption: String, markup: JsonObject?): JsonElement {
        val kind = ref.asset.kind
        fun params(fileId: String?) = buildJsonObject {
            put("chat_id", u.chat); put("caption", caption)
            fileId?.let { put(kind.field, it) }
            markup?.let { put("reply_markup", it) }
        }
        if (ref.fileId != null) {
            try {
                return api.call(kind.method, params(ref.fileId))
            } catch (e: TelegramException) {
                if (!BotMedia.badFileId(e)) throw e
                media.forget(ref.asset)
            }
        }
        return api.call(kind.method, params(null), ref.asset.upload()).also { media.remember(ref.asset, it) }
    }

    /** The picture and caption of a picture message, in one call. False when the message can't be edited. */
    private suspend fun editMedia(u: Who, messageId: Long, ref: BotMedia.Ref, caption: String, buttons: List<List<Btn>>): Boolean {
        suspend fun attempt(fileId: String?) = api.call(
            "editMessageMedia",
            buildJsonObject {
                put("chat_id", u.chat); put("message_id", messageId)
                putJsonObject("media") {
                    put("type", ref.asset.kind.mediaType)
                    put("media", fileId ?: "attach://banner")
                    put("caption", caption)
                }
                put("reply_markup", keyboard(buttons))
            },
            if (fileId == null) ref.asset.upload("banner") else null,
        ).also { if (fileId == null) media.remember(ref.asset, it) }
        return edited(u, messageId, media = true) {
            try {
                attempt(ref.fileId)
            } catch (e: TelegramException) {
                if (ref.fileId == null || !BotMedia.badFileId(e)) throw e
                media.forget(ref.asset)
                attempt(null)
            }
        }
    }

    private suspend fun editCaption(u: Who, messageId: Long, caption: String, buttons: List<List<Btn>>): Boolean = edited(u, messageId, media = true) {
        api.call("editMessageCaption", buildJsonObject {
            put("chat_id", u.chat); put("message_id", messageId); put("caption", caption)
            put("reply_markup", keyboard(buttons))
        })
    }

    private suspend fun editMessage(u: Who, messageId: Long, text: String, buttons: List<List<Btn>>): Boolean = edited(u, messageId, media = false) {
        api.call("editMessageText", buildJsonObject {
            put("chat_id", u.chat); put("message_id", messageId); put("text", text)
            put("link_preview_options", buildJsonObject { put("is_disabled", true) })
            put("reply_markup", keyboard(buttons))
        })
    }

    /** Runs an edit: "message is not modified" counts as done; other refusals (400) mean "send a new message instead". */
    private suspend fun edited(u: Who, messageId: Long, media: Boolean, call: suspend () -> Unit): Boolean {
        try {
            call()
        } catch (e: TelegramException) {
            if (e.chatGone) throw e
            if ("message is not modified" !in e.message.orEmpty()) {
                if (e.code == 400) return false
                throw e
            }
        }
        lastNav[u.chat] = Nav(messageId, media)
        return true
    }

    private suspend fun deleteLater(chat: Long, messageId: Long) = detach {
        api.call("deleteMessage", buildJsonObject { put("chat_id", chat); put("message_id", messageId) })
    }

    /* ---------------- owner broadcast ---------------- */

    private suspend fun broadcastStart(u: Who) {
        if (!account(u.userId).owner) return menu(u)
        supportMode.remove(u.tgId)
        broadcasts.saveDraft(u.userId, BroadcastDraft("", BroadcastStep.AUDIENCE))
        show(
            u,
            "📢 " + u.t("Broadcast") + "\n\n" + u.t("Choose who should get the message."),
            listOf(
                listOf(Btn(u.t("All bot users"), "bc:all")),
                listOf(Btn(u.t("Users with an active subscription"), "bc:paid")),
                listOf(Btn(u.t("Users without an active subscription"), "bc:free")),
                listOf(Btn(u.t("Cancel"), "bc:cancel")),
            ),
        )
    }

    private suspend fun broadcastCallback(u: Who, data: String) {
        if (!account(u.userId).owner) return menu(u)
        when (data) {
            "bc" -> broadcastStart(u)
            "bc:cancel" -> broadcastCancel(u)
            "bc:all" -> broadcastAudience(u, BroadcastAudience.ALL)
            "bc:paid" -> broadcastAudience(u, BroadcastAudience.PAID)
            "bc:free" -> broadcastAudience(u, BroadcastAudience.UNPAID)
            "bc:btn:none" -> broadcastButtons(u, BroadcastButtons.NONE)
            "bc:btn:pay" -> broadcastButtons(u, BroadcastButtons.PAY)
            "bc:btn:connect" -> broadcastButtons(u, BroadcastButtons.CONNECT)
            "bc:btn:invite" -> broadcastButtons(u, BroadcastButtons.INVITE)
            "bc:btn:support" -> broadcastButtons(u, BroadcastButtons.SUPPORT)
            "bc:btn:menu" -> broadcastButtons(u, BroadcastButtons.MENU)
            "bc:ok" -> broadcastConfirm(u)
            else -> broadcastStart(u)
        }
    }

    private suspend fun broadcastAudience(u: Who, audience: BroadcastAudience) {
        broadcasts.saveDraft(u.userId, BroadcastDraft("", BroadcastStep.MESSAGE, audience))
        show(
            u,
            u.t("Send the message to broadcast. Text or a photo with a caption."),
            listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))),
        )
    }

    private suspend fun broadcastCancel(u: Who) {
        broadcasts.clearDraft(u.userId)
        menu(u, u.t("Broadcast cancelled."))
    }

    /**
     * Owner messages while a draft is open. Returns true when the update is consumed.
     * Non-owners never have a draft; a leftover draft is dropped.
     */
    private suspend fun broadcastIncoming(u: Who, m: JsonObject, cmd: String?, text: String): Boolean {
        val draft = broadcasts.loadDraft(u.userId) ?: return false
        if (!account(u.userId).owner) {
            broadcasts.clearDraft(u.userId)
            return false
        }
        if (cmd == "/broadcast") {
            broadcastStart(u)
            return true
        }
        if (cmd == "/menu" || cmd == "/start") {
            broadcasts.clearDraft(u.userId)
            return false
        }
        if (cmd != null) {
            broadcasts.clearDraft(u.userId)
            return false
        }
        if (replyTap(text) != null) {
            broadcasts.clearDraft(u.userId)
            return false
        }
        if (draft.step != BroadcastStep.MESSAGE) {
            when (draft.step) {
                BroadcastStep.BUTTONS -> showBroadcastButtons(u)
                BroadcastStep.CONFIRM -> show(u, u.t("Nothing is sent until you confirm."), listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))))
                else -> show(u, u.t("Choose who should get the message."), listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))))
            }
            return true
        }
        val photo = m["photo"] != null
        val body = m["text"] != null || photo
        if (!body || (text.isEmpty() && !photo)) {
            show(u, u.t("Send a text or a photo."), listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))))
            return true
        }
        val messageId = m["message_id"]?.jsonPrimitive?.longOrNull ?: return true
        broadcasts.saveDraft(
            u.userId,
            BroadcastDraft("", BroadcastStep.MESSAGE, draft.audience, messageHtml = text.ifBlank { null }),
        )
        broadcastAskButtons(u, draft.audience ?: BroadcastAudience.ALL, u.chat, messageId)
        return true
    }

    private suspend fun broadcastAskButtons(u: Who, audience: BroadcastAudience, fromChat: Long, messageId: Long) {
        val current = broadcasts.loadDraft(u.userId)
        broadcasts.saveDraft(
            u.userId,
            BroadcastDraft("", BroadcastStep.BUTTONS, audience, fromChat, messageId, messageHtml = current?.messageHtml),
        )
        showBroadcastButtons(u)
    }

    private suspend fun showBroadcastButtons(u: Who) {
        show(
            u,
            u.t("Choose which buttons to attach under the message."),
            listOf(
                listOf(Btn(u.t("No buttons"), "bc:btn:none")),
                listOf(Btn("💳 " + u.t("Pay / Extend"), "bc:btn:pay")),
                listOf(Btn("🔑 " + u.t("Connect VPN"), "bc:btn:connect")),
                listOf(Btn("🎁 " + u.t("Invite a friend"), "bc:btn:invite")),
                listOf(Btn("🆘 " + u.t("Support"), "bc:btn:support")),
                listOf(Btn("📋 " + u.t("Main menu (all menu)"), "bc:btn:menu")),
                listOf(Btn(u.t("Cancel"), "bc:cancel")),
            ),
        )
    }

    private suspend fun broadcastButtons(u: Who, buttons: BroadcastButtons) {
        val draft = broadcasts.loadDraft(u.userId)
        if (draft == null || draft.step != BroadcastStep.BUTTONS || draft.audience == null || draft.fromChat == null || draft.messageId == null) {
            return broadcastStart(u)
        }
        broadcastPreview(u, draft.audience, draft.fromChat, draft.messageId, buttons)
    }

    private suspend fun broadcastPreview(
        u: Who,
        audience: BroadcastAudience,
        fromChat: Long,
        messageId: Long,
        buttons: BroadcastButtons,
    ) {
        val markup = broadcastMarkup(BroadcastRecipient(u.userId, u.chat, u.lang), buttons)
        val previewId = try {
            messageId(api.call("copyMessage", buildJsonObject {
                put("chat_id", u.chat)
                put("from_chat_id", fromChat)
                put("message_id", messageId)
                markup?.let { put("reply_markup", it) }
            }))
        } catch (e: TelegramException) {
            if (e.chatGone) throw e
            broadcasts.saveDraft(u.userId, BroadcastDraft("", BroadcastStep.MESSAGE, audience))
            show(u, u.t("Couldn't copy the message. Send it again."), listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))))
            return
        }
        if (previewId == null) {
            broadcasts.saveDraft(u.userId, BroadcastDraft("", BroadcastStep.MESSAGE, audience))
            show(u, u.t("Couldn't copy the message. Send it again."), listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))))
            return
        }
        val n = broadcasts.count(audience)
        broadcasts.saveDraft(
            u.userId,
            BroadcastDraft(
                "", BroadcastStep.CONFIRM, audience, fromChat, messageId, u.chat, previewId, buttons,
                broadcasts.loadDraft(u.userId)?.messageHtml,
            ),
        )
        val confirm = if (n > 0) listOf(Btn(u.t("Confirm"), "bc:ok"), Btn(u.t("Cancel"), "bc:cancel"))
        else listOf(Btn(u.t("Cancel"), "bc:cancel"))
        val text = buildString {
            appendLine(u.t("This is a preview. The broadcast has not been sent yet, press Confirm."))
            appendLine(u.t("Preview of the broadcast"))
            appendLine(audienceLabel(u, audience))
            appendLine(u.tp(n, "{n} recipient|{n} recipients"))
            appendLine(u.t("Buttons: {choice}", "choice" to broadcastButtonsLabel(u, buttons)))
            if (n == 0) appendLine(u.t("No recipients in this group."))
            append(u.t("Nothing is sent until you confirm."))
        }
        show(u, text, listOf(confirm))
    }

    private fun audienceLabel(u: Who, audience: BroadcastAudience) = when (audience) {
        BroadcastAudience.ALL -> u.t("All bot users")
        BroadcastAudience.PAID -> u.t("Users with an active subscription")
        BroadcastAudience.UNPAID -> u.t("Users without an active subscription")
    }

    private fun broadcastButtonsLabel(u: Who, buttons: BroadcastButtons) = when (buttons) {
        BroadcastButtons.NONE -> u.t("No buttons")
        BroadcastButtons.PAY -> "💳 " + u.t("Pay / Extend")
        BroadcastButtons.CONNECT -> "🔑 " + u.t("Connect VPN")
        BroadcastButtons.INVITE -> "🎁 " + u.t("Invite a friend")
        BroadcastButtons.SUPPORT -> "🆘 " + u.t("Support")
        BroadcastButtons.MENU -> "📋 " + u.t("Main menu (all menu)")
    }

    /** Keyboard attached under a delivered broadcast, in the recipient's language. */
    private fun attachedBroadcastButtons(u: Who, buttons: BroadcastButtons): List<List<Btn>> = when (buttons) {
        BroadcastButtons.NONE -> emptyList()
        BroadcastButtons.PAY -> listOf(listOf(Btn("💳 " + u.t("Pay / Extend"), "pay")))
        BroadcastButtons.CONNECT -> listOf(listOf(Btn("🔑 " + u.t("Connect VPN"), "connect")))
        BroadcastButtons.INVITE -> listOf(listOf(Btn("🎁 " + u.t("Invite a friend"), "invite")))
        BroadcastButtons.SUPPORT -> listOf(listOf(supportBtn(u, "🆘 " + u.t("Support"))))
        BroadcastButtons.MENU -> mainButtons(u, owner = false)
    }

    private fun broadcastMarkup(person: BroadcastRecipient, buttons: BroadcastButtons): JsonObject? {
        val rows = attachedBroadcastButtons(Who(person.userId, person.chatId, person.lang), buttons)
        return if (rows.isEmpty()) null else keyboard(rows)
    }

    /** Site broadcasts use the auto-message button labels; bot broadcasts keep the existing ones. */
    private fun siteOrBotMarkup(person: BroadcastRecipient, job: BroadcastJob, mapped: BroadcastButtons): JsonObject? {
        val who = Who(person.userId, person.chatId, person.lang)
        val rows = if (job.source == "site") {
            val preset = when (job.button) {
                "renew", "pay" -> listOf(listOf(Btn(who.t("Extend subscription"), "pay")))
                "guide", "connect" -> listOf(listOf(Btn(who.t("Connect VPN"), "connect")))
                "support" -> listOf(listOf(supportBtn(who, who.t("Write to support"))))
                else -> emptyList()
            }
            preset + s.broadcasts.parseUrlButtons(job.urlButtons).map { listOf(Btn(it.text, url = it.url)) }
        } else {
            attachedBroadcastButtons(who, mapped)
        }
        return if (rows.isEmpty()) null else keyboard(rows)
    }

    private suspend fun broadcastConfirm(u: Who) {
        val draft = broadcasts.loadDraft(u.userId)
        if (draft == null || draft.step != BroadcastStep.CONFIRM || draft.audience == null || draft.previewChat == null || draft.previewMessageId == null || draft.buttons == null) {
            return broadcastStart(u)
        }
        if (broadcasts.sendingExists() || !broadcastRunning.compareAndSet(false, true)) {
            show(u, u.t("A broadcast is already running."), listOf(listOf(Btn(u.t("Cancel"), "bc:cancel"))))
            return
        }
        val job = broadcasts.beginSend(u.userId)
        if (job == null) {
            broadcastRunning.set(false)
            return broadcastStart(u)
        }
        show(u, u.t("Broadcast started."))
        val buttons = TelegramBroadcast.buttonsOf(job.button) ?: BroadcastButtons.NONE
        background(lowPriority = true) {
            try {
                val report = broadcasts.send(job.id, markupFor = { person -> siteOrBotMarkup(person, job, buttons) }) { userId -> markBlocked(userId) }
                send(u, broadcastReport(u, report))
            } finally {
                broadcastRunning.set(false)
            }
        }
    }

    private suspend fun resumeBroadcastsNow() {
        val jobs = broadcasts.unfinished()
        if (jobs.isEmpty()) return
        if (!broadcastRunning.compareAndSet(false, true)) return
        try {
            for (job in jobs) {
                val buttons = TelegramBroadcast.buttonsOf(job.button) ?: BroadcastButtons.NONE
                val report = broadcasts.send(job.id, markupFor = { person -> siteOrBotMarkup(person, job, buttons) }) { userId -> markBlocked(userId) }
                val author = broadcasts.authorOf(job.id) ?: continue
                val who = Who(author.userId, author.chatId, author.lang, author.chatId)
                runCatching { send(who, broadcastReport(who, report)) }
            }
        } finally {
            broadcastRunning.set(false)
        }
    }

    private fun broadcastReport(u: Who, r: BroadcastReport) = buildString {
        appendLine(u.t("Broadcast finished."))
        appendLine(u.t("Targeted {n}", "n" to r.targeted))
        appendLine(u.t("Delivered {n}", "n" to r.delivered))
        appendLine(u.t("Blocked or unreachable {n}", "n" to r.blocked))
        append(u.t("Other errors {n}", "n" to r.other))
    }

    /** A new message (payments, reminders, support). Does not replace the last menu message. */
    private suspend fun send(u: Who, text: String, buttons: List<List<Btn>> = emptyList()) {
        api.call("sendMessage", buildJsonObject {
            put("chat_id", u.chat); put("text", text)
            put("link_preview_options", buildJsonObject { put("is_disabled", true) })
            if (buttons.isNotEmpty()) put("reply_markup", keyboard(buttons))
        })
    }

    companion object {
        const val LINK_PREFIX = "link_"
        val LOGIN_LINK_TTL: Duration = Duration.ofMinutes(10)
        val SUPPORT_WINDOW: Duration = Duration.ofMinutes(30)
        const val HAPP_URL = "https://www.happ.su/main/"
        const val V2RAYTUN_URL = "https://v2raytun.com/"
        const val HIDDIFY_URL = "https://hiddify.com/"
        /** Telegram's limit for a picture's caption; a longer screen goes as text. */
        const val CAPTION_MAX = 1024
        private val FOREVER: Instant = Instant.parse("2999-12-31T00:00:00Z")

        val COMMANDS = listOf(
            "start" to "Plans and menu",
            "menu" to "Menu",
            "keys" to "Connect VPN",
            "pay" to "Buy or extend the subscription",
            "devices" to "Devices",
            "support" to "Write to support",
            "help" to "Help",
            "login" to "Sign in on the website",
        )
    }
}

/**
 * A send into a private chat that fails because the chat is gone (blocked, deactivated, or not
 * found) forgets the welcome, so the next /start shows it again. The error is rethrown, so
 * callers keep their own handling of it.
 */
private class WelcomeResetOnGoneChat(
    private val inner: TelegramApi,
    private val forget: suspend (Long) -> Unit,
) : TelegramApi {
    override suspend fun call(method: String, params: JsonObject, upload: Upload?): JsonElement {
        try {
            return inner.call(method, params, upload)
        } catch (e: TelegramException) {
            if (e.chatGone) privateSendChat(method, params)?.let { forget(it) }
            throw e
        }
    }

    /** Chat id of a send into a private chat, or null. Private chats have a positive id. */
    private fun privateSendChat(method: String, params: JsonObject): Long? {
        if (!(method.startsWith("send") || method == "copyMessage" || method == "forwardMessage")) return null
        val chat = params["chat_id"]?.jsonPrimitive?.longOrNull ?: return null
        return chat.takeIf { it > 0 }
    }
}

/** What follows /start (t.me/<bot>?start=<payload>). */
object StartPayload {
    const val LOGIN = "login"
    const val KEYS = "keys"
    const val PAY = "pay"
    const val SUPPORT = "support"
    const val DEVICES = "devices"
    const val REF_PREFIX = "ref_"
    private val CODE = Regex("^[A-Za-z0-9-]{3,32}$")
    /** Screens of the bot and of the mini app (its startapp parameter): never referral codes. */
    private val SCREENS = setOf(LOGIN, KEYS, PAY, SUPPORT, DEVICES, "menu", "home", "profile")

    /**
     * The referral code in a /start payload (or the mini app's start_param): `ref_<code>` (issue #38),
     * or a bare code as in links made before it. Screens (login, keys…) and link codes are not referral codes.
     */
    fun referral(payload: String): String? {
        val p = payload.trim()
        if (p.isEmpty() || p.lowercase() in SCREENS || p.startsWith(TelegramBot.LINK_PREFIX)) return null
        val code = if (p.startsWith(REF_PREFIX, ignoreCase = true)) p.substring(REF_PREFIX.length) else p
        return code.takeIf { CODE.matches(it) }
    }
}
