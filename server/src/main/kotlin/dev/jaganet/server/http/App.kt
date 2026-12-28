package dev.jaganet.server.http

import dev.jaganet.api.EmailStartReq
import dev.jaganet.api.EmailStartRes
import dev.jaganet.api.EmailVerifyReq
import dev.jaganet.api.ErrorBody
import dev.jaganet.api.ErrorCode
import dev.jaganet.api.ErrorRes
import dev.jaganet.api.ConnectionEventReq
import dev.jaganet.api.DevicesRes
import dev.jaganet.api.OkRes
import dev.jaganet.api.PairRedeemReq
import dev.jaganet.api.AppLoginStartReq
import dev.jaganet.api.AppLoginPollReq
import dev.jaganet.api.PaymentsRes
import dev.jaganet.api.Protocols
import dev.jaganet.api.RenameDeviceReq
import dev.jaganet.api.Role
import dev.jaganet.api.ServersRes
import dev.jaganet.api.StatsPeriod
import dev.jaganet.api.TunnelProvisionReq
import dev.jaganet.server.AppError
import dev.jaganet.server.Ctx
import dev.jaganet.server.Mode
import dev.jaganet.server.badRequest
import dev.jaganet.server.forbidden
import dev.jaganet.server.notFound
import dev.jaganet.server.services.Admin
import dev.jaganet.server.services.AuthService
import dev.jaganet.server.services.Billing
import dev.jaganet.server.services.Entitlements
import dev.jaganet.server.services.EmailSender
import dev.jaganet.server.monitor.AlertSink
import dev.jaganet.server.monitor.TelegramAlertSink
import dev.jaganet.server.monitor.LinuxProbe
import dev.jaganet.server.monitor.Monitor
import dev.jaganet.server.monitor.SystemProbe
import dev.jaganet.server.services.Finance
import dev.jaganet.server.services.Keys
import dev.jaganet.server.services.Settings
import dev.jaganet.server.services.Tariffs
import dev.jaganet.server.services.Nodes
import dev.jaganet.server.services.Payments
import dev.jaganet.server.services.Site
import dev.jaganet.server.services.Principal
import dev.jaganet.server.services.Referrals
import dev.jaganet.server.services.Stats
import dev.jaganet.server.services.SpeedLimits
import dev.jaganet.server.services.Traffic
import dev.jaganet.server.services.Tunnels
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.ratelimit.RateLimit
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import dev.jaganet.api.i18n.Lang
import io.ktor.http.ContentType
import io.ktor.http.withCharset
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import dev.jaganet.server.services.geoMirror
import java.io.File
import kotlin.time.Duration.Companion.minutes

/** All services wired together. */
class Services(val ctx: Ctx, probe: SystemProbe = LinuxProbe()) {
    val auth = AuthService(ctx)
    val ent = Entitlements(ctx)
    val tunnels = Tunnels(ctx, ent)
    val diagnostics = dev.jaganet.server.services.Diagnostics(ctx)
    val stats = Stats(ctx)
    val nodes = Nodes(ctx).also { kotlinx.coroutines.runBlocking { it.failInterrupted() } }
    val ipLimits = dev.jaganet.server.services.IpLimits(ctx, ent, nodes).also { nodes.ipLimits = it }
    val traffic = Traffic(ctx, ent, tunnels, SpeedLimits(ctx), ipLimits)
    val tariffs = Tariffs(ctx).also { kotlinx.coroutines.runBlocking { it.seedIfEmpty() } }
    val billing = Billing(ctx, tariffs)
    val referrals = Referrals(ctx) { bot?.username }
    val admin = Admin(ctx)
    val analytics = dev.jaganet.server.services.Analytics(ctx)
    val analyticsUsers = dev.jaganet.server.services.AnalyticsUsers(ctx)
    val keys = Keys(ctx, tunnels)
    /** One VLESS key per user, outside the device limit (issue #33). */
    val vlessKeys = dev.jaganet.server.services.VlessKeys(ctx, ent, tunnels)
    /** Admin control over users, payments and connections (issue #39). */
    val control by lazy { dev.jaganet.server.services.Control(ctx, ent, tunnels, keys, vlessKeys, nodes, ipLimits) }
    val testAccounts = dev.jaganet.server.services.TestAccounts(ctx, keys, tunnels)
    val settings = Settings(ctx)
    val finance = Finance(ctx)
    /** "Invite a friend, get +14 days" (issue #40): rewards on the invited person's first payment. */
    val referralRewards = dev.jaganet.server.services.ReferralRewards(
        ctx, referrals,
        telegram = { bot?.let { b -> { chat: Long, text: String -> b.sendText(chat, text) } } },
        // The status card in Telegram shows the new end date (issue #140).
        changed = { userId -> bot?.widgetChanged(userId) },
    )
    val payments = Payments(ctx, billing, keys, tariffs, referralRewards)
    val site = Site(ctx)
    /** The website's support form: e-mail to SUPPORT_EMAIL (default OWNER_EMAIL), plus the bot's support chat. */
    val support = dev.jaganet.server.services.Support(ctx) {
        bot?.let { b -> b.supportChat()?.let { chat -> { text: String -> b.sendText(chat, text) } } }
    }
    /** Set when TELEGRAM_BOT_TOKEN is configured and the bot started. */
    @Volatile var bot: dev.jaganet.server.telegram.TelegramBot? = null
    /** Bot API used by auto-messages; tests set a fake. */
    @Volatile var telegramApi: dev.jaganet.server.telegram.TelegramApi? = null
    val autoMessages = dev.jaganet.server.services.AutoMessages(ctx, referrals)
    val blocklists = dev.jaganet.server.services.Blocklists(ctx)
    /** geoip.dat / geosite.dat on disk, and the optional download from GEO_FILES_SOURCE_URL. */
    val geoFiles = dev.jaganet.server.services.GeoFiles(
        ctx.cfg.vlessSub.geoFilesDir?.let(::File),
        ctx.cfg.vlessSub.geoFilesSourceUrl,
    )
    /** Home-region addresses for choosing a geo mirror; reloaded when the file changes. */
    val homeCidrs = dev.jaganet.server.services.HomeCidrs(ctx.cfg.vlessSub.geoHomeCidrsFile?.let(::File))

    /** The geo mirror for this subscription request, or null when no mirror URL is configured. */
    fun geoMirror(clientIp: String?) = ctx.cfg.vlessSub.geoMirror(homeCidrs.matches(clientIp))
    private fun alertSinks(): List<AlertSink> = buildList {
        val smtp = ctx.live.smtp
        if (smtp != null && ctx.live.alertEmails.isNotEmpty()) add(AlertSink { subj, text -> EmailSender(smtp).send(ctx.live.alertEmails, subj, text) })
        bot?.let { b -> ctx.live.alertTelegramChats.forEach { chat -> add(TelegramAlertSink { subj, text -> b.sendText(chat, "$subj\n\n$text") }) } }
    }
    val monitor = Monitor(
        ctx, probe,
        sinks = { alertSinks() },
        botAlive = { bot?.lastPollOk },
        botEnabled = ctx.cfg.telegramBotToken != null,
        botStats = { bot?.metrics?.snapshot() },
        blocklists = blocklists,
    )
    /** Per-node RTT samples, incident detection and latency alerts. */
    val latency = dev.jaganet.server.monitor.LatencyMonitor(ctx, sinks = { alertSinks() }).also { nodes.latency = it }
    /** Sticky per-user exit assignments for cascade entries. */
    val sticky = dev.jaganet.server.services.StickyBalancerService(ctx).also { nodes.sticky = it }
    /** The owner's status page in one answer (GET /admin/servers/overview). */
    val serversOverview = dev.jaganet.server.services.ServersOverview(ctx, nodes, monitor, latency)
    /** Optional hosting inventory for the topology view. Unset key = empty answers. */
    val hostkey = dev.jaganet.server.services.HostkeyClient(ctx)
    /** Live network graph for the admin topology view. */
    val topology = dev.jaganet.server.services.NetworkTopology(ctx, nodes, serversOverview, hostkey, blocklists, sticky)
}

@Serializable
data class SetLangReq(val lang: String)

/** GET /health: the panel is up, its mode and the VPN protocols it runs. */
@Serializable
data class HealthRes(val ok: Boolean, val mode: String, val protocols: List<String>)

/**
 * For responses that always had their null fields (they were built with buildJsonObject): the API's
 * JSON otherwise leaves nulls out (explicitNulls = false), and clients may tell "null" from "missing".
 */
@PublishedApi internal val keepingNulls = Json(Protocols.json) { explicitNulls = true }

suspend inline fun <reified T> ApplicationCall.respondKeepingNulls(value: T) =
    respondText(keepingNulls.encodeToString(serializer<T>(), value), ContentType.Application.Json.withCharset(Charsets.UTF_8))

private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
private val SIX = Regex("^\\d{6}$")
/** Sign-in endpoints: 10 a minute per address (1000 in tests). */
internal val AUTH_LIMIT = RateLimitName("auth")

suspend fun ApplicationCall.principal(s: Services): Principal = s.auth.authenticate(request.headers[HttpHeaders.Authorization])

/** ?supportedProtocols=…: the protocols the asking app runs; null for apps from before VLESS. */
fun ApplicationCall.supportedProtocols(): Set<String>? = request.queryParameters["supportedProtocols"]
    ?.split(',')?.map { it.trim().lowercase() }?.filter { Protocols.ID.matches(it) }?.toSet()

fun ApplicationCall.supportsVless(): Boolean = supportedProtocols()?.contains(Protocols.VLESS) == true

fun Application.jaganet(s: Services) {
    val ctx = s.ctx
    install(ContentNegotiation) { json(Protocols.json) }
    if (ctx.cfg.mode != Mode.PRODUCTION) install(CORS) {
        anyHost()
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
    }
    install(RateLimit) {
        register(AUTH_LIMIT) { rateLimiter(limit = if (ctx.cfg.mode == Mode.TEST) 1000 else 10, refillPeriod = 1.minutes) }
    }
    install(StatusPages) {
        suspend fun ApplicationCall.err(status: Int, code: ErrorCode, msg: String) =
            respond(HttpStatusCode.fromValue(status), ErrorRes(ErrorBody(code, msg)))
        exception<AppError> { call, e -> call.err(e.status, e.code, translate(call.apiLang(), e.message ?: "", e.args)) }
        exception<BadRequestException> { call, e -> call.err(400, ErrorCode.BAD_REQUEST, e.cause?.message ?: e.message ?: "Bad request") }
        exception<SerializationException> { call, e -> call.err(400, ErrorCode.BAD_REQUEST, e.message ?: "Bad request") }
        exception<IllegalArgumentException> { call, e -> call.err(400, ErrorCode.BAD_REQUEST, e.message ?: "Bad request") }
        status(HttpStatusCode.TooManyRequests) { call, _ -> call.err(429, ErrorCode.TOO_MANY_ATTEMPTS, translate(call.apiLang(), "Too many requests, wait a minute")) }
        exception<Throwable> { call, e ->
            call.application.environment.log.error("unhandled", e)
            call.err(500, ErrorCode.INTERNAL, translate(call.apiLang(), "Something went wrong"))
        }
    }

    suspend fun ApplicationCall.owner(): Principal = principal(s).also { if (it.user.role != Role.OWNER) throw forbidden() }
    fun email(e: String) = e.trim().lowercase().also { if (!EMAIL.matches(it) || it.length > 254) throw badRequest("Invalid email") }
    fun code(c: String) = c.also { if (!SIX.matches(it)) throw badRequest("Code must be 6 digits") }

    routing {
        legalPages()
        website(s)
        miniAppPage(s)
        ownerLoginLink(s)
        nodeFiles()
        get("/health") {
            call.respond(HealthRes(ok = true, mode = ctx.cfg.mode.name.lowercase(), protocols = ctx.drivers.ids().toList()))
        }

        route("/v1") {
            // Public and opt-in: 404 until DOWNLOADS_DIR has Boop.exe and desktop.json.
            // Older clients never call it. No auth, so an update can be fetched signed out.
            // Without ?platform= (all Windows clients) the answer is the Windows build, as before;
            // ?platform=linux&distro=ubuntu24.04 is the Linux .deb (desktop-linux.json + boop-<distro>.deb).
            get("/app/desktop") {
                val q = call.request.queryParameters
                val m = s.site.desktopManifest(q["platform"], q["distro"]) ?: throw notFound("No desktop build is published")
                call.response.header(HttpHeaders.CacheControl, "no-cache")
                call.respond(m)
            }
            rateLimit(AUTH_LIMIT) {
                post("/auth/email/start") {
                    val b = call.receive<EmailStartReq>()
                    val code = s.auth.startEmailLogin(email(b.email), b.referralCode?.trim()?.take(32), call.apiLang())
                    call.respond(EmailStartRes(devCode = code.takeIf { ctx.live.showSignInCodes }))
                }
                post("/auth/email/verify") {
                    val b = call.receive<EmailVerifyReq>()
                    val session = s.auth.verifyEmailLogin(email(b.email), code(b.code), b.device)
                    call.rememberClient(s, session.user.id)
                    call.respond(session)
                }
                post("/auth/pair/redeem") {
                    val b = call.receive<PairRedeemReq>()
                    val session = s.auth.redeemPairingCode(code(b.code), b.device)
                    call.rememberClient(s, session.user.id)
                    call.respond(session)
                }
                post("/auth/app/start") { call.respond(s.auth.startAppLogin(call.receive<AppLoginStartReq>().device)) }
            }
            // The app asks every couple of seconds; the secret is what protects it.
            post("/auth/app/poll") {
                val b = call.receive<AppLoginPollReq>()
                call.respond(s.auth.pollAppLogin(b.id.trim(), b.secret))
            }
            get("/auth/app/{id}") {
                call.principal(s)
                call.respond(s.auth.appLogin(call.parameters["id"]!!))
            }
            post("/auth/app/{id}/allow") {
                s.auth.allowAppLogin(call.principal(s), call.parameters["id"]!!)
                call.respond(OkRes())
            }
            post("/auth/logout") {
                s.auth.logout(call.principal(s))
                call.respond(OkRes())
            }

            get("/me") {
                val p = call.principal(s)
                call.rememberClient(s, p.user.id)
                call.respond(s.ent.me(p))
            }
            get("/me/payments") { call.respond(PaymentsRes(s.ent.payments(call.principal(s)))) }
            // The interface language of the account (bot messages, e-mails), chosen in the Telegram mini app.
            put("/me/lang") {
                val p = call.principal(s)
                val lang = Lang.of(call.receive<SetLangReq>().lang) ?: throw badRequest("Unknown language")
                ctx.db.run { it.exec("UPDATE users SET lang=? WHERE id=?::uuid", lang.code, p.user.id) }
                call.respond(OkRes())
            }
            delete("/me") {
                val p = call.principal(s)
                ctx.db.tx { sql ->
                    sql.query("SELECT id FROM devices WHERE user_id=?::uuid", p.user.id).forEach { s.tunnels.revoke(sql, it.str("id")) }
                    sql.exec("DELETE FROM users WHERE id=?::uuid", p.user.id)
                }
                call.respond(OkRes())
            }

            get("/servers") {
                call.principal(s)
                // ?supportedProtocols=amneziawg,vless: the protocols this app runs. Without it (apps
                // from before VLESS) opt-in protocols are left out, see Protocols.OPT_IN.
                val supported = call.supportedProtocols()
                call.respond(ServersRes(s.tunnels.servers(supported), ctx.live.notice))
            }
            post("/tunnel") {
                val p = call.principal(s)
                // A service session (the Telegram mini app's) is not a device: it never gets a tunnel.
                if (p.service != null) throw forbidden()
                val b = call.receive<TunnelProvisionReq>()
                if (!Protocols.ID.matches(b.protocol)) throw badRequest("Invalid protocol id")
                val config = s.tunnels.provision(p, b)
                // "A new device was connected" in Telegram, once per device (issue #87).
                s.bot?.deviceConnected(p.user.id, p.deviceId)
                call.respond(config)
            }
            get("/tunnel") { call.respond(s.tunnels.current(call.principal(s))) }
            post("/tunnel/events") {
                val p = call.principal(s)
                s.tunnels.connectionEvent(p, call.receive<ConnectionEventReq>())
                call.respond(OkRes())
            }

            get("/devices") {
                val p = call.principal(s)
                val lang = call.apiLang()
                // The VLESS key (outside the limit) only for apps that run VLESS; older apps see their devices as before.
                call.respond(DevicesRes(s.tunnels.devices(p, call.supportsVless()).map { it.copy(name = keyName(it.name, lang)) }, s.ent.me(p).entitlement.deviceLimit))
            }
            patch("/devices/{id}") {
                val p = call.principal(s)
                s.tunnels.rename(p, call.parameters["id"]!!, call.receive<RenameDeviceReq>().name)
                call.respond(OkRes())
            }
            delete("/devices/{id}") {
                val p = call.principal(s)
                s.tunnels.remove(p, call.parameters["id"]!!)
                s.bot?.widgetChanged(p.user.id)
                call.respond(OkRes())
            }
            post("/devices/pairing-code") { call.respond(s.auth.createPairingCode(call.principal(s))) }

            get("/stats") {
                val p = call.principal(s)
                val period = call.request.queryParameters["period"]?.let { q -> StatsPeriod.entries.firstOrNull { it.name.equals(q, true) } ?: throw badRequest("Invalid period") }
                call.respond(s.stats.get(p, period ?: StatsPeriod.WEEK))
            }

            get("/billing/plans") { call.respond(s.billing.plans(call.apiLang())) }

            monitorApi(s)
            adminApi(s)
            nodeApi(s)
            diagnosticsApi(s)
            controlApi(s)
            // The app's invite summary: for everyone while invite rewards are on (issue #40).
            get("/referrals") {
                val p = call.principal(s)
                if (!s.invitesFor(p.user.role)) throw notFound("The referral program is not available")
                call.respond(s.referrals.get(p))
            }
            referralApi(s)
            referralRewardsApi(s)
            salesApi(s)
            telegramWebApi(s)
            supportApi(s)
            with(OpenApi) { openApiDocument(s) }
            get("/admin/overview") {
                call.owner()
                call.respond(s.admin.overview(call.apiLang()))
            }
        }
    }
}
