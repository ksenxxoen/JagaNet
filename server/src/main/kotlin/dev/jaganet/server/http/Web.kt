package dev.jaganet.server.http

import dev.jaganet.api.CreateOrderReq
import dev.jaganet.api.CreateReferralLinkReq
import dev.jaganet.api.Protocols
import dev.jaganet.api.ReferralPeriod
import dev.jaganet.api.RenameReferralLinkReq
import dev.jaganet.api.Role
import dev.jaganet.server.forbidden
import io.ktor.server.plugins.origin
import io.ktor.server.routing.patch
import dev.jaganet.api.Format
import dev.jaganet.api.KeysRes
import dev.jaganet.api.OkRes
import dev.jaganet.api.OrderStatus
import dev.jaganet.api.SiteInfo
import dev.jaganet.api.i18n.I18n
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import dev.jaganet.api.i18n.Lang
import dev.jaganet.server.notFound
import dev.jaganet.server.services.AppStores
import dev.jaganet.server.services.Channel
import dev.jaganet.server.services.KeyConfig
import dev.jaganet.server.services.Keys
import dev.jaganet.server.services.VlessKeys
import dev.jaganet.server.services.VlessLinks
import dev.jaganet.server.services.GeoFiles
import dev.jaganet.server.services.VlessSubscription
import dev.jaganet.server.services.SubscriptionLayout
import dev.jaganet.server.services.XrayConfigs
import io.ktor.server.http.content.LocalFileContent
import io.ktor.http.withCharset
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.launch
import io.ktor.server.http.content.staticResources
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.header
import io.ktor.server.request.receiveText
import dev.jaganet.server.services.PlategaProvider
import dev.jaganet.server.services.UpdateOutcome

/** /v1 endpoints the website uses for buying and VPN keys. */
fun Route.salesApi(s: Services) {
    get("/site") {
        call.respond(
            SiteInfo(
                androidAppUrl = s.site.androidAppUrl(),
                iosAppUrl = s.site.iosAppUrl(),
                telegramBotUrl = s.bot?.username?.let { "https://t.me/$it" },
                testPayments = s.payments.isTest,
                paymentsEnabled = s.payments.provider != null,
                emailSignIn = s.auth.emailSignInAvailable(),
                testCodes = s.ctx.live.showSignInCodes,
                referralsPublic = s.ctx.cfg.referralsPublic,
                inviteRewardDays = s.ctx.live.referralRewards.days,
                communityUrl = s.ctx.cfg.telegram.communityUrl,
            ),
        )
    }
    // The website's texts in one language (keys are the English texts).
    get("/i18n/{lang}") {
        val lang = Lang.of(call.parameters["lang"]) ?: Lang.DEFAULT
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respond(JsonObject(I18n.table(lang).mapValues { JsonPrimitive(it.value) }))
    }
    get("/keys") {
        val lang = call.apiLang()
        val p = call.principal(s)
        // The VLESS key only for callers that run VLESS (the website asks with vless): older apps see the list as before.
        val vless = if (call.supportsVless()) {
            runCatching { s.vlessKeys.ensureFor(p.user.id) }
            s.vlessKeys.key(p.user.id)
        } else null
        call.respond(KeysRes(s.keys.list(p.user.id).map { it.copy(name = keyName(it.name, lang)) }, vless))
    }
    post("/keys") {
        val userId = call.principal(s).user.id
        val key = s.keys.create(userId)
        // "A new device was connected" in Telegram, once per device (issue #87).
        s.bot?.deviceConnected(userId, key.id)
        call.respond(key.copy(name = keyName(key.name, call.apiLang())))
    }
    get("/keys/{id}/tunnel") { call.respond(s.keys.tunnel(call.principal(s).user.id, call.parameters["id"]!!)) }
    delete("/keys/{id}") {
        val userId = call.principal(s).user.id
        s.keys.remove(userId, call.parameters["id"]!!)
        s.bot?.widgetChanged(userId)
        call.respond(OkRes())
    }
    post("/orders") {
        val p = call.principal(s)
        val req = call.receive<CreateOrderReq>()
        // "telegram": the mini app (issue #87); after payment the bot sends the keys to the chat, as for orders made in the bot.
        val channel = when (req.channel) {
            "app" -> Channel.APP
            "telegram" -> Channel.TELEGRAM
            else -> Channel.WEB
        }
        call.respond(s.payments.create(p.user.id, req.tariffId, channel, call.apiLang()))
    }
    get("/orders/{id}") { call.respond(s.payments.getFor(call.principal(s).user.id, call.parameters["id"]!!)) }
}

/**
 * geoip.dat and geosite.dat from GEO_FILES_DIR. 404 when the directory is unset or the file is missing.
 * Streamed from disk, with the length, modification time, an ETag and a cache header.
 */
fun Route.geoFiles(s: Services) {
    for (name in GeoFiles.NAMES) {
        get("/geo/$name") {
            val file = GeoFiles.resolve(s.ctx.cfg.vlessSub.geoFilesDir, name) ?: throw notFound()
            call.response.header(HttpHeaders.ETag, GeoFiles.etag(file))
            call.response.header(HttpHeaders.LastModified, GeoFiles.httpDate(file.lastModified()))
            call.response.header(HttpHeaders.CacheControl, GeoFiles.CACHE_CONTROL)
            call.respond(LocalFileContent(file, ContentType.Application.OctetStream))
        }
    }
}

/**
 * The website (the React build, see WebUi.kt), the files of the server's own pages (resources/web:
 * favicon.svg, pages.css), key links and the test checkout.
 */
fun Route.website(s: Services) {
    geoFiles(s)
    webPages()
    plategaRoutes(s)
    staticResources("/", "web")
    referralRedirect(s)

    get("/download/android") {
        val apk = s.site.apkFile() ?: throw notFound("The Android app isn't uploaded yet")
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "Boop.apk").toString())
        call.respondFile(apk)
    }
    // Opt-in, same as the manifest: 404 until Boop.exe (or the bridge desktop.json names) is placed in DOWNLOADS_DIR.
    get("/download/windows") {
        val exe = s.site.desktopExe() ?: throw notFound("The Windows app isn't uploaded yet")
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, exe.name).toString())
        call.respondFile(exe)
    }
    // Fixed names only, never a path from the request.
    get("/download/windows/setup") {
        val f = s.site.desktopSetup() ?: throw notFound("The Windows installer isn't uploaded yet")
        val v = s.site.desktopManifest()?.let { it.installerVersion ?: it.version }?.filter { c -> c.isLetterOrDigit() || c in ".-_+" }
        val name = if (v.isNullOrEmpty()) "Boop-Setup.exe" else "Boop-Setup-$v.exe"
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, name).toString())
        call.respondFile(f)
    }
    get("/download/windows/bridge") {
        val f = s.site.desktopBridge() ?: throw notFound("The Windows bridge isn't uploaded yet")
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "Boop-bridge.exe").toString())
        call.respondFile(f)
    }

    // Opt-in too: 404 until boop-<distro>.deb is placed in DOWNLOADS_DIR.
    get("/download/linux/{distro}") {
        val distro = call.parameters["distro"]!!.trim().lowercase()
        val deb = s.site.linuxDeb(distro) ?: throw notFound("The Linux app isn't uploaded yet")
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, "boop_${distro}_amd64.deb").toString())
        call.respondFile(deb)
    }

    // Key links: the token is the secret. Never cache, never index, never leak it in a Referer.
    suspend fun ApplicationCall.key(): KeyConfig {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header("X-Robots-Tag", "noindex")
        response.header("Referrer-Policy", "no-referrer")
        return s.keys.byToken(parameters["token"]!!) ?: throw notFound("This key doesn't exist or was deleted")
    }
    fun ApplicationCall.secret() {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header("X-Robots-Tag", "noindex")
        response.header("Referrer-Policy", "no-referrer")
    }
    // The user's VLESS key: by its own token or by any of their AmneziaWG key links.
    suspend fun ApplicationCall.vless(lang: Lang = Lang.DEFAULT): VlessLinks {
        secret()
        val user = s.vlessKeys.userByToken(parameters["token"]!!) ?: throw notFound("This key doesn't exist or was deleted")
        return s.vlessKeys.links(user, lang) ?: throw notFound("This key doesn't exist or was deleted")
    }
    get("/k/{token}") {
        val token = call.parameters["token"]!!
        if (s.vlessKeys.isOwnToken(token)) {
            val v = call.vless(call.pageLang())
            val desktop = s.site.desktopManifest()
            val setup = desktop?.installerUrl?.takeIf { it.endsWith("/download/windows/setup") }
            val apps = VlessApps(
                android = listOfNotNull(s.site.androidAppUrl()?.let { "Boop for Android" to it }),
                ios = listOfNotNull(s.site.iosAppUrl()?.let { "Boop for iPhone" to it }),
                windows = setup != null || s.site.desktopExe() != null,
                windowsVersion = if (setup != null) desktop.installerVersion ?: desktop.version else desktop?.version,
                windowsHref = if (setup != null) "/download/windows/setup" else "/download/windows",
            )
            return@get call.respondText(Pages(call.pageLang()).vlessKey(v, s.ctx.cfg.publicUrl, apps), ContentType.Text.Html)
        }
        val k = call.key()
        val other = s.vlessKeys.userByToken(token)?.let { s.vlessKeys.links(it) }
        call.respondText(Pages(call.pageLang()).key(k, token, s, other), ContentType.Text.Html)
    }
    /**
     * The VLESS subscription with every location (issue #41). Base64 of the vless:// links for
     * Hiddify, v2rayNG and others; Xray configs with DNS and the QUIC block for Happ and v2RayTun
     * (issue #59); a sing-box or Clash Meta profile with an "Fastest" group for those clients
     * (User-Agent or ?format=json|singbox|clash), see VlessSubscription. Works with the
     * VLESS key's token and with the user's AmneziaWG key links. ?lang= names the backup links.
     */
    get("/k/{token}/vless") {
        val lang = Lang.of(call.request.queryParameters["lang"]) ?: Lang.DEFAULT
        val v = call.vless(lang)
        if (v.links.isEmpty()) throw notFound("This key is off until access is renewed")
        val expire = v.expiresAt?.let { runCatching { java.time.Instant.parse(it).epochSecond }.getOrNull() } ?: 0
        val (up, down) = s.vlessKeys.usage(v.userId)
        val entitlement = s.ctx.db.run { sql -> s.ent.entitlement(sql, v.userId) }
        val info = SubscriptionLayout.placeholders(entitlement, s.ctx.now(), lang)
        val base = s.ctx.cfg.publicUrl.trimEnd('/')
        call.response.header("profile-title", "base64:" + java.util.Base64.getEncoder().encodeToString("Boop VPN".toByteArray()))
        call.response.header("profile-update-interval", s.ctx.cfg.subscriptionUpdateIntervalHours.toString())
        call.response.header("subscription-userinfo", VlessSubscription.userInfo(up, down, s.vlessKeys.dataLimit(v.userId) ?: 0, expire))
        call.response.header("support-url", s.ctx.cfg.supportUrl ?: s.bot?.username?.let { "https://t.me/$it" } ?: base)
        call.response.header("profile-web-page-url", "$base/k/${call.parameters["token"]!!}")
        val ua = call.request.headers[HttpHeaders.UserAgent]
        val options = s.ctx.cfg.vlessSub
        val geo = s.geoMirror(call.clientIp())
        options.announce?.let { call.response.header("announce", VlessSubscription.announceHeader(it)) }
        var format = VlessSubscription.format(call.request.queryParameters["format"], ua, options)
        if (format == VlessSubscription.Format.SINGBOX && !VlessSubscription.hasSingBoxGroups(v.locations)) format = VlessSubscription.Format.BASE64
        if (format == VlessSubscription.Format.CLASH && !VlessSubscription.hasClashGroups(v.locations)) format = VlessSubscription.Format.BASE64
        // Happ and v2RayTun get a `routing` header with both the links and the Xray configs, consistent with the rules in those configs.
        if (format == VlessSubscription.Format.BASE64 || format == VlessSubscription.Format.XRAY_JSON) {
            VlessSubscription.routingHeader(ua, options, geo)?.let { call.response.header("routing", it) }
            // v2RayTun reads geo file URLs from these headers (its routing object has no such fields).
            if (geo != null && VlessSubscription.client(ua) == VlessSubscription.Client.V2RAYTUN) {
                call.response.header("geoipurl", geo.geoipUrl)
                call.response.header("geositeurl", geo.geositeUrl)
            }
        }
        when (format) {
            VlessSubscription.Format.BASE64 -> {
                call.respondText(VlessKeys.subscription(SubscriptionLayout.links(v.locations, lang, info)), ContentType.Text.Plain)
            }
            VlessSubscription.Format.XRAY_JSON -> call.respondText(XrayConfigs.subscription(v.locations, lang, options, info), ContentType.Application.Json)
            VlessSubscription.Format.SINGBOX -> call.respondText(VlessSubscription.singBox(v.locations, lang, options, info), ContentType.Application.Json)
            VlessSubscription.Format.CLASH -> call.respondText(VlessSubscription.clash(v.locations, lang, options, info), ContentType("text", "yaml").withCharset(Charsets.UTF_8))
        }
        call.application.launch {
            runCatching { s.analyticsUsers.trackSubscriptionFetch(v.userId, ua) }
        }
    }
    // QR codes: 0.png, 1.png… one per link; sub.png for the subscription URL.
    get("/k/{token}/vless/{file}") {
        val v = call.vless()
        val file = call.parameters["file"]!!
        val text = if (file == "sub.png") "${s.ctx.cfg.publicUrl.trimEnd('/')}/k/${call.parameters["token"]!!}/vless"
        else file.removeSuffix(".png").takeIf { file.endsWith(".png") }?.toIntOrNull()?.let { v.links.getOrNull(it) }
            ?: throw notFound("This key is off until access is renewed")
        call.respondBytes(Keys.qrPng(text), ContentType.Image.PNG)
    }
    // The file's old name (before the rename to Boop VPN): links already sent keep working.
    get("/k/{token}/JagaNet.conf") {
        val k = call.key()
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, Keys.CONFIG_FILE).toString())
        call.respondText(k.text, ContentType.Application.OctetStream)
    }
    get("/k/{token}/${Keys.CONFIG_FILE}") {
        val k = call.key()
        call.response.header(HttpHeaders.ContentDisposition, ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, Keys.CONFIG_FILE).toString())
        call.respondText(k.text, ContentType.Application.OctetStream)
    }
    get("/k/{token}/qr.png") {
        val k = call.key()
        call.respondBytes(Keys.qrPng(k.text), ContentType.Image.PNG)
    }

    // Test checkout: stands in for the real payment service until one is chosen.
    get("/pay/test/{id}") {
        if (!s.payments.isTest) throw notFound()
        val o = s.payments.get(call.parameters["id"]!!) ?: throw notFound("Order not found")
        val lang = call.pageLang()
        call.respondText(Pages(lang).checkout(o.id, o.terms.name, Format.money(o.amountMinor, o.currency, lang), o.status == OrderStatus.PAID), ContentType.Text.Html)
    }
    post("/pay/test/{id}") {
        if (!s.payments.isTest) throw notFound()
        val id = call.parameters["id"]!!
        s.payments.markPaid(id, "test-${System.currentTimeMillis()}")
        val o = s.payments.get(id) ?: throw notFound("Order not found")
        when (o.channel) {
            Channel.WEB -> call.respondRedirect("/#/account?order=${o.id}")
            Channel.TELEGRAM -> call.respondText(Pages(call.pageLang()).paidInTelegram(s.bot?.username), ContentType.Text.Html)
            Channel.APP -> call.respondText(Pages(call.pageLang()).paidInApp(), ContentType.Text.Html)
        }
    }
}

/**
 * Platega (issue #154): the callback set in Platega's dashboard (Settings → Callback URLs) as
 * PUBLIC_URL + [PlategaProvider.CALLBACK_PATH], and the page the buyer comes back to.
 */
fun Route.plategaRoutes(s: Services) {
    post(PlategaProvider.CALLBACK_PATH) {
        val p = s.payments.platega ?: throw notFound()
        // Only Platega knows the merchant id and the secret; anything else is refused before the body is read.
        if (!p.authentic(call.request.header("X-MerchantId"), call.request.header("X-Secret"))) {
            return@post call.respondText("Unauthorized", status = HttpStatusCode.Unauthorized)
        }
        val update = p.parseCallback(call.receiveText().take(64 * 1024))
            ?: return@post call.respondText("Bad callback", status = HttpStatusCode.BadRequest)
        when (s.payments.providerUpdate(PlategaProvider.ID, update)) {
            // Not ours yet (or never): an error, so Platega delivers it again later.
            UpdateOutcome.UNKNOWN_ORDER -> call.respondText("Unknown payment", status = HttpStatusCode.NotFound)
            else -> call.respondText("OK")
        }
    }
    // Platega's return and failedUrl: back to where the order was made; the account and the mini app show whether it was paid.
    get("/pay/return/{id}") {
        val o = s.payments.get(call.parameters["id"]!!) ?: return@get call.respondRedirect("/#/account")
        val bot = s.bot?.username
        when {
            o.channel == Channel.TELEGRAM && bot != null -> call.respondRedirect("https://t.me/$bot")
            else -> call.respondRedirect("/#/account?order=${o.id}")
        }
    }
}

/** Keys are stored as "VPN key", "VPN key 2"…; shown in the reader's language. */
fun keyName(name: String, lang: Lang): String =
    Regex("^VPN key( \\d+)?$").matchEntire(name)?.let { I18n.tr(lang, "VPN key") + it.groupValues[1] } ?: name

fun esc(v: String) = v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")

/** What the key page links to besides the stores: our own apps and the Windows installer. */
internal data class VlessApps(
    val android: List<Pair<String, String>> = emptyList(),
    val ios: List<Pair<String, String>> = emptyList(),
    val windows: Boolean = false,
    val windowsVersion: String? = null,
    val windowsHref: String = "/download/windows",
)

/** Pages rendered by the server, in one language. */
internal class Pages(val lang: Lang) {
    fun t(en: String, vararg args: Pair<String, Any?>) = esc(I18n.tr(lang, en, *args))

    private fun page(title: String, body: String) = """<!doctype html>
<html lang="${lang.code}"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="robots" content="noindex"><title>$title | Boop</title>
<link rel="preconnect" href="https://fonts.googleapis.com"><link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
<link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700;800&display=swap" rel="stylesheet">
<link rel="icon" href="/favicon.svg" type="image/svg+xml"><link rel="stylesheet" href="/pages.css"></head>
<body><header class="top"><div class="top-in"><a class="logo" href="/"><img src="/favicon.svg" alt="">Boop</a>
<nav class="nav"><span class="langs">${Lang.entries.joinToString("") { l -> """<a class="${if (l == lang) "on" else ""}" href="?lang=${l.code}" hreflang="${l.code}">${l.code.uppercase()}</a>""" }}</span></nav></div></header>
<main class="narrow">$body</main></body></html>"""

    /**
     * The VLESS key's page (issue #88): the subscription only, no single keys. The QR and the one
     * button are the subscription link; below, "add to app" links and the apps for Android, iOS and PC.
     * The single keys stay served at /k/{token}/vless/{n}.png for old links.
     */
    fun vlessKey(v: VlessLinks, publicUrl: String, apps: VlessApps = VlessApps()): String {
        val base = "/k/" + esc(v.token)
        val subRaw = "${publicUrl.trimEnd('/')}/k/${v.token}/vless"
        val sub = esc(subRaw)
        val body = if (v.links.isEmpty()) {
            """<div class="card"><p class="notice bad">${t("This key is off until access is renewed")}</p></div>"""
        } else {
            """<div class="card keycard">
  <img class="qr" src="$base/vless/sub.png" alt="${t("QR code of your VPN key")}" width="280" height="280">
  <div>
    <div class="formrow two"><input class="mono" id="vsub" readonly value="$sub"></div>
    <div class="keyactions"><button class="btn" data-copy="vsub" type="button">${t("Copy subscription link")}</button></div>
    <div class="keyactions">
      <a class="btn secondary" href="happ://add/$sub">${t("Add to app")}: Happ</a>
      <a class="btn secondary" href="v2raytun://import/$sub">${t("Add to app")}: v2RayTun</a>
    </div>
  </div>
</div>"""
        }
        fun links(list: List<Pair<String, String>>) = list.joinToString("") { (n, u) ->
            """<li><a href="${esc(u)}" rel="noreferrer">${if (n.startsWith("Boop for")) t(n) else esc(n)}</a></li>"""
        }
        val android = links(apps.android + AppStores.androidApps)
        val ios = links(apps.ios + AppStores.iosApps)
        val pc = if (apps.windows) {
            """<li><a href="${apps.windowsHref}">${t("Download Boop for Windows")}</a>${apps.windowsVersion?.let { " <span class=\"muted\">${t("version {version}", "version" to it)}</span>" } ?: ""}</li>"""
        } else ""
        return page(t("Your VPN key"), """
<div class="head"><div><h1>${t("Your VPN key")}</h1><p class="muted">${esc(v.name)}</p></div></div>
$body
<h2>${t("How to connect")}</h2>
<ol class="steps">
  <li><b>${t("Install an app")}</b>
    <p class="muted">${t("Android")}</p><ul>$android</ul>
    <p class="muted">${t("iOS")}</p><ul>$ios</ul>
    ${if (pc.isNotEmpty()) """<p class="muted">${t("Computer")}</p><ul>$pc</ul>""" else ""}
  </li>
  <li><b>${t("Add the key")}</b></li>
  <li><b>${t("Turn on the VPN")}</b></li>
</ol>
<p class="notice bad">${t("Don't share this link")}</p>
<script>for(const b of document.querySelectorAll('[data-copy]'))b.onclick=async e=>{await navigator.clipboard.writeText(document.getElementById(b.dataset.copy).value);e.target.textContent=${jsString(I18n.tr(lang, "Copied"))}};</script>
""")
    }

    fun key(k: KeyConfig, token: String, s: Services, vless: VlessLinks? = null): String {
        val base = "/k/" + esc(token)
        val ours = s.site.androidAppUrl()?.let { """<li><a href="${esc(it)}">${t("Boop for Android")}</a></li>""" } ?: ""
        val others = s.site.otherApps.joinToString("") { (n, u) -> """<li><a href="${esc(u)}" rel="noreferrer">${esc(n)}</a></li>""" }
        return page(t("Your VPN key"), """
<div class="head"><div><h1>${t("Your VPN key")}</h1><p class="muted">${esc(keyName(k.name, lang))}, ${esc(k.location)}</p></div></div>
<div class="card keycard">
  <img class="qr" src="$base/qr.png" alt="${t("QR code of your VPN key")}" width="280" height="280">
  <div class="keyactions">
    <a class="btn" href="$base/${Keys.CONFIG_FILE}" download>${t("Download {file}", "file" to Keys.CONFIG_FILE)}</a>
    <button class="btn secondary" id="copy" type="button">${t("Copy config text")}</button>
  </div>
</div>
<div class="card section">
  <h3>${t("Key for AmneziaVPN")}</h3>
  <div class="formrow two"><input class="mono" id="vpnkey" readonly value="${esc(Keys.vpnLink(k.text))}"><button class="btn" id="copykey" type="button">${t("Copy key")}</button></div>
</div>
${vless?.takeIf { it.links.isNotEmpty() }?.let { v -> """<div class="card section"><div class="card-h"><h3>${t("One more key")}</h3><a class="btn secondary" href="/k/${esc(v.token)}?lang=${lang.code}">${esc(v.name)}</a></div>
  <p class="muted">${t("For Happ, v2RayTun, Hiddify and v2rayNG")}</p></div>""" } ?: ""}
<h2>${t("How to connect")}</h2>
<ol class="steps">
  <li><b>${t("Install an app")}</b><ul>$ours$others</ul></li>
  <li><b>${t("Add the key")}</b></li>
  <li><b>${t("Turn on the VPN")}</b></li>
</ol>
<p class="notice bad">${t("Don't share this link")}</p>
<textarea id="cfg" hidden>${esc(k.text)}</textarea>
<script>const cp=(b,v)=>b.onclick=async e=>{await navigator.clipboard.writeText(document.getElementById(v).value);e.target.textContent=${jsString(I18n.tr(lang, "Copied"))}};
cp(document.getElementById('copy'),'cfg');cp(document.getElementById('copykey'),'vpnkey');</script>
""")
    }

    fun checkout(id: String, product: String, amount: String, paid: Boolean) = page(t("Payment"), """
<div class="card signbox center">
  <span class="tag">${t("Test payment")}</span>
  <h1>${esc(product)}</h1>
  <div class="price">${esc(amount)}</div>
  ${if (paid) """<p class="muted">${t("This order is already paid.")}</p><a class="btn" href="/#/account">${t("Go to my account")}</a>"""
    else """<form method="post" action="/pay/test/${esc(id)}?lang=${lang.code}"><button class="btn" type="submit">${t("Pay {amount} (test)", "amount" to amount)}</button></form>"""}
</div>""")

    fun paidInTelegram(bot: String?) = page(t("Payment received"), """
<div class="card signbox center"><h1>${t("Payment received")}</h1>
<p class="muted">${t("The key is in the Telegram chat")}</p>
${bot?.let { """<a class="btn" href="https://t.me/${esc(it)}">${t("Back to Telegram")}</a>""" } ?: ""}</div>""")

    fun paidInApp() = page(t("Payment received"), """
<div class="card signbox center"><h1>${t("Payment received")}</h1>
<p class="muted">${t("Pro is on")}</p></div>""")

    private fun jsString(v: String) = "'" + v.replace("\\", "\\\\").replace("'", "\\'") + "'"
}

private fun period(q: String?): ReferralPeriod =
    ReferralPeriod.entries.firstOrNull { Protocols.json.encodeToString(ReferralPeriod.serializer(), it).trim('"') == q } ?: ReferralPeriod.D30

/** The referral program is shown to admins (owners) only, unless REFERRALS_PUBLIC=1; for everyone else it does not exist. */
fun Services.referralsFor(role: Role) = role == Role.OWNER || ctx.cfg.referralsPublic

fun Services.requireReferrals(role: Role) {
    if (!referralsFor(role)) throw notFound("The referral program is not available")
}

/** /v1 endpoints of the referral program. */
fun Route.referralApi(s: Services) {
    get("/referrals/stats") {
        val p = call.principal(s).also { s.requireReferrals(it.user.role) }
        call.respond(s.referrals.stats(p.user.id, period(call.request.queryParameters["period"])))
    }
    post("/referrals/links") {
        val p = call.principal(s).also { s.requireReferrals(it.user.role) }
        val b = call.receive<CreateReferralLinkReq>()
        call.respond(s.referrals.createLink(p.user.id, b.name, b.code))
    }
    patch("/referrals/links/{id}") {
        s.referrals.rename(call.principal(s).also { s.requireReferrals(it.user.role) }.user.id, call.parameters["id"]!!, call.receive<RenameReferralLinkReq>().name)
        call.respond(OkRes())
    }
    delete("/referrals/links/{id}") {
        s.referrals.archive(call.principal(s).also { s.requireReferrals(it.user.role) }.user.id, call.parameters["id"]!!)
        call.respond(OkRes())
    }
    get("/admin/referrals") {
        val p = call.principal(s)
        if (p.user.role != Role.OWNER) throw forbidden()
        call.respond(s.referrals.admin(period(call.request.queryParameters["period"])))
    }
}

/**
 * A referral link: count the visit, remember nothing about the person but a hashed key
 * (IP + browser) for unique visitors, then open the website with the code, which it keeps
 * until sign-up.
 */
fun Route.referralRedirect(s: Services) {
    get("/r/{code}") {
        val q = call.request.queryParameters
        val ip = call.request.headers["X-Forwarded-For"]?.substringBefore(',')?.trim() ?: call.request.origin.remoteHost
        val ua = call.request.headers[HttpHeaders.UserAgent].orEmpty()
        val referer = call.request.headers[HttpHeaders.Referrer]?.let { runCatching { java.net.URI(it).host }.getOrNull() }
            ?.removePrefix("www.")?.takeIf { it != java.net.URI(s.ctx.cfg.publicUrl).host }
        val code = s.referrals.click(call.parameters["code"]!!, "$ip|$ua", "web", q["utm_source"]?.takeIf { it.isNotBlank() } ?: referer)
        val lang = Lang.of(q["lang"])?.let { "&lang=${it.code}" } ?: ""
        call.respondRedirect(if (code != null) "/?ref=${java.net.URLEncoder.encode(code, "UTF-8")}$lang" else "/")
    }
}
