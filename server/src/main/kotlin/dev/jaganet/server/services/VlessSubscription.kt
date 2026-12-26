package dev.jaganet.server.services

import dev.jaganet.api.Vless
import dev.jaganet.api.i18n.Lang
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.util.Base64
import java.util.UUID

/** A DNS-over-HTTPS server for the clients' remote DNS, from VLESS_SUB_DNS: `https://<host>[:port][/path]`. */
data class DohServer(val url: String, val host: String, val port: Int, val path: String) {
    /** True when [host] is an IP address, so the client needs no other DNS to reach it. */
    val isIp: Boolean get() = IP.matches(host)

    companion object {
        private val IP = Regex("^(\\d{1,3}(\\.\\d{1,3}){3}|[0-9A-Fa-f:]*:[0-9A-Fa-f:.]*)$")

        fun parse(url: String): DohServer {
            val u = runCatching { URI(url.trim()) }.getOrNull()
            require(u != null && u.scheme == "https" && !u.host.isNullOrBlank() && u.rawQuery == null && u.rawFragment == null && u.userInfo == null) {
                "VLESS_SUB_DNS: \"$url\" is not a DNS-over-HTTPS address (https://host/dns-query)"
            }
            val host = u.host.removePrefix("[").removeSuffix("]")
            val path = u.rawPath?.takeIf { it.isNotEmpty() } ?: "/dns-query"
            return DohServer(url.trim(), host, if (u.port > 0) u.port else 443, path)
        }
    }
}

/**
 * What a VLESS subscription tells the clients besides the links (issue #59), from the environment;
 * every part is on unless switched off.
 *  - VLESS_SUB_DNS: remote DNS servers, DNS over HTTPS through the tunnel, comma-separated
 *    (default `https://1.1.1.1/dns-query,https://8.8.8.8/dns-query`); `0`, `off` or empty: none
 *    (the clients keep their own DNS settings; the sing-box profile keeps its old 1.1.1.1).
 *  - VLESS_SUB_BLOCK_QUIC=0: no UDP 443 (QUIC) block in the clients' routing.
 *  - VLESS_SUB_XRAY_JSON=0: Happ and v2RayTun get the base64 links (with their routing header)
 *    instead of full Xray configs, unless [regionalDirect] is on (see below).
 *  - VLESS_SUB_REGIONAL_DIRECT=1 (off unless set): regional direct routing, see [RegionalRouting]:
 *    lists come from REGIONAL_ROUTING_FILE (empty / no-op when unset or missing). Happ (1.63.1+)
 *    and v2RayTun then get the Xray configs even if VLESS_SUB_XRAY_JSON=0, so each entry carries
 *    the rules inline; the `routing` header stays consistent with them.
 *    VLESS_SUB_REGIONAL_DIRECT_EXTRA / VLESS_SUB_REGIONAL_PROXY_EXTRA: comma-separated
 *    domains added to the direct / forced lists.
 *  - VLESS_SUB_ANNOUNCE: text shown at the top of a Happ subscription (the `announce` header,
 *    base64-encoded). Use `\n` for line breaks, or prefix the value with `base64:`. Empty or
 *    `off`: no header. Describe only the badges actually used on the entries.
 *  - VLESS_SUB_GEO_URL_HOME / VLESS_SUB_GEO_URL_OTHER: base URLs (a trailing slash is added if
 *    missing) for geoip.dat and geosite.dat in Happ's routing profile. Both set: a client in the
 *    home region ([geoHomeCidrsFile]) gets HOME, every other address gets OTHER. One set: that
 *    URL for everyone. Neither set: the profile is unchanged. GEO_FILES_DIR is the directory the
 *    panel serves those files from and the clock for Happ's LastUpdated. GEO_FILES_SOURCE_URL is
 *    the base URL the background refresh downloads them from.
 */
data class SubscriptionOptions(
    val dns: List<DohServer> = DEFAULT_DNS.map { DohServer.parse(it) },
    val blockQuic: Boolean = true,
    val xrayJson: Boolean = true,
    val regionalDirect: Boolean = false,
    val regionalDirectExtra: List<String> = emptyList(),
    val regionalProxyExtra: List<String> = emptyList(),
    /** Lists from REGIONAL_ROUTING_FILE; empty when unset or missing. */
    val regional: RegionalProfile = RegionalProfile(),
    /** Plain text for Happ's `announce` header; null = do not send the header. */
    val announce: String? = null,
    /** Base URL ending with `/`, or null when unset. */
    val geoUrlHome: String? = null,
    /** Base URL ending with `/`, or null when unset. */
    val geoUrlOther: String? = null,
    /** Directory of geoip.dat and geosite.dat, or null when the panel does not serve them. */
    val geoFilesDir: String? = null,
    /** Base URL the refresh downloads geo files from, or null when the refresh is off. */
    val geoFilesSourceUrl: String? = null,
    /** Text file of home-region CIDRs, or null when unset. */
    val geoHomeCidrsFile: String? = null,
) {
    companion object {
        val DEFAULT_DNS = listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query")

        fun load(env: Map<String, String>): SubscriptionOptions {
            fun on(k: String) = env[k]?.trim()?.lowercase() !in setOf("0", "false", "off", "no")
            val dns = env["VLESS_SUB_DNS"]?.trim()?.let { v ->
                if (v.lowercase() in setOf("", "0", "off", "false", "none")) emptyList()
                else v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { DohServer.parse(it) }
            } ?: DEFAULT_DNS.map { DohServer.parse(it) }
            fun names(k: String) = env[k]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { RegionalRouting.parseName(it, k) }.orEmpty()
            return SubscriptionOptions(
                dns, on("VLESS_SUB_BLOCK_QUIC"), on("VLESS_SUB_XRAY_JSON"),
                regionalDirect = env["VLESS_SUB_REGIONAL_DIRECT"]?.trim()?.lowercase() in setOf("1", "true", "on", "yes"),
                regionalDirectExtra = names("VLESS_SUB_REGIONAL_DIRECT_EXTRA"), regionalProxyExtra = names("VLESS_SUB_REGIONAL_PROXY_EXTRA"),
                regional = RegionalRouting.load(env["REGIONAL_ROUTING_FILE"]),
                announce = parseAnnounce(env["VLESS_SUB_ANNOUNCE"]),
                geoUrlHome = parseBaseUrl(env["VLESS_SUB_GEO_URL_HOME"], "VLESS_SUB_GEO_URL_HOME"),
                geoUrlOther = parseBaseUrl(env["VLESS_SUB_GEO_URL_OTHER"], "VLESS_SUB_GEO_URL_OTHER"),
                geoFilesDir = env["GEO_FILES_DIR"]?.trim()?.takeIf { it.isNotEmpty() },
                geoFilesSourceUrl = parseBaseUrl(env["GEO_FILES_SOURCE_URL"], "GEO_FILES_SOURCE_URL"),
                geoHomeCidrsFile = env["GEO_HOME_CIDRS_FILE"]?.trim()?.takeIf { it.isNotEmpty() },
            )
        }

        /** An http(s) base URL ending with `/`, or null when unset. A missing slash is added. */
        fun parseBaseUrl(raw: String?, key: String): String? {
            val v = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val withSlash = if (v.endsWith("/")) v else "$v/"
            val u = runCatching { URI(withSlash) }.getOrNull()
            require(u != null && (u.scheme == "http" || u.scheme == "https") && !u.host.isNullOrBlank() && u.rawQuery == null && u.rawFragment == null && u.userInfo == null) {
                "$key must be an http(s) base URL"
            }
            return withSlash
        }

        /** Reads VLESS_SUB_ANNOUNCE: raw text, `\n` escapes, or a `base64:` value. */
        fun parseAnnounce(raw: String?): String? {
            val v = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (v.lowercase() in setOf("0", "off", "false", "no", "none")) return null
            val text = if (v.startsWith("base64:")) {
                runCatching { String(Base64.getDecoder().decode(v.removePrefix("base64:").trim()), Charsets.UTF_8) }.getOrNull()
            } else if ('\n' in v || '\r' in v) v
            else v.replace("\\n", "\n")
            return text?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}

/**
 * The VLESS subscription (/k/<token>/vless) in the format the client reads (issues #41, #59):
 *  - [Format.BASE64]: the vless:// links, one per line, base64. v2rayNG, Hiddify and everything
 *    else; Vision and XHTTP links of every location. Happ and v2RayTun get it too when
 *    VLESS_SUB_XRAY_JSON=0, with their own `routing` header ([happRouting], [v2rayTunRouting]).
 *  - [Format.XRAY_JSON]: an array of full Xray configs (XrayConfigs): Happ and v2RayTun, which
 *    take DNS and routing this way (and still get their `routing` header, consistent with the
 *    configs).
 *  - [Format.SINGBOX]: a sing-box (1.12+) profile: TUN, a selector with "✅ Самый быстрый" (urltest
 *    over every real location) first, then the locations and the two placeholder rows.
 *  - [Format.CLASH]: a Clash Meta (mihomo) profile with the same two groups.
 * sing-box has no XHTTP and no VLESS Encryption, and older mihomo builds refuse XHTTP, so
 * sing-box carries Reality Vision (TCP) links only. Clash Meta carries those plus VLESS
 * Encryption (TCP, `tls: false`, mihomo 1.19.14 and newer) and leaves out a transport that
 * sets `finalmask`: mihomo has no equivalent, so that proxy would not connect. XHTTP stays
 * in the base64 list and the Xray configs.
 * Every format but plain links gets the remote DNS and the QUIC block of [SubscriptionOptions].
 */
object VlessSubscription {
    enum class Format { BASE64, XRAY_JSON, SINGBOX, CLASH }

    /** The apps whose own subscription extensions we use. */
    enum class Client { HAPP, V2RAYTUN, OTHER }

    const val PROBE_URL = "https://www.gstatic.com/generate_204"
    /** The selector's name: the profile itself, not translated (a brand). */
    const val SELECT = "Boop VPN"

    /** Private and link-local networks: never through the tunnel. */
    val PRIVATE = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "127.0.0.0/8", "fc00::/7", "fe80::/10")

    /** Happ reads Xray JSON subscriptions from 1.63.1 on (the version Marzban serves them to). */
    private val HAPP_JSON_SINCE = listOf(1, 63, 1)
    private val HAPP = Regex("^happ/(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?")

    fun client(userAgent: String?): Client {
        val ua = userAgent?.trim()?.lowercase().orEmpty()
        return when {
            ua.startsWith("happ/") || ua == "happ" -> Client.HAPP
            "v2raytun" in ua -> Client.V2RAYTUN
            else -> Client.OTHER
        }
    }

    /** True for a Happ new enough for Xray JSON subscriptions; a Happ without a version is taken as new. */
    private fun happReadsJson(userAgent: String): Boolean {
        val m = HAPP.find(userAgent.trim().lowercase()) ?: return true
        val v = (1..3).map { m.groupValues[it].toIntOrNull() ?: 0 }
        for (i in 0..2) if (v[i] != HAPP_JSON_SINCE[i]) return v[i] > HAPP_JSON_SINCE[i]
        return true
    }

    /**
     * ?format= wins (json, xray, singbox, sing-box, clash, mihomo, base64, v2ray); else the
     * User-Agent: Happ (1.63.1 and newer) and v2RayTun get Xray configs while VLESS_SUB_XRAY_JSON
     * is on, or when VLESS_SUB_REGIONAL_DIRECT is on (so each entry carries the regional rules);
     * the official sing-box apps (SFA, SFI, SFM, SFT, sing-box) the sing-box profile; Clash
     * Meta clients (clash, mihomo, FlClash, Clash Verge, ClashMetaForAndroid) the Clash profile.
     * Hiddify names sing-box and Clash in its User-Agent but builds its own "auto" group from plain
     * links and also reads XHTTP, so it gets the base64 list, as do v2rayNG and anything unknown.
     */
    fun format(query: String?, userAgent: String?, options: SubscriptionOptions = SubscriptionOptions()): Format {
        when (query?.trim()?.lowercase()) {
            "json", "xray", "xray-json", "v2ray-json" -> return Format.XRAY_JSON
            "singbox", "sing-box" -> return Format.SINGBOX
            "clash", "clashmeta", "clash-meta", "mihomo" -> return Format.CLASH
            "base64", "v2ray", "links" -> return Format.BASE64
        }
        val ua = userAgent?.lowercase().orEmpty()
        if ("hiddify" in ua) return Format.BASE64
        when (client(userAgent)) {
            Client.HAPP -> return if ((options.xrayJson || options.regionalDirect) && happReadsJson(ua)) Format.XRAY_JSON else Format.BASE64
            Client.V2RAYTUN -> return if (options.xrayJson || options.regionalDirect) Format.XRAY_JSON else Format.BASE64
            Client.OTHER -> {}
        }
        if (Regex("^(sfa|sfi|sfm|sft)/").containsMatchIn(ua) || "sing-box" in ua || "singbox" in ua) return Format.SINGBOX
        if ("clash" in ua || "mihomo" in ua) return Format.CLASH
        return Format.BASE64
    }

    fun base64(links: List<String>): String = Base64.getEncoder().encodeToString(links.joinToString("\n").toByteArray())

    /**
     * The Vision (TCP) variants of every location with their names, as the profiles use them.
     * [keep] drops variants a profile cannot express (sing-box: encryption other than "none")
     * before names are made unique, so a dropped row does not leave a " 2" on the one that stays.
     */
    internal fun tcp(
        locations: List<VlessLocation>,
        lang: Lang,
        keep: (Vless.Variant) -> Boolean = { true },
    ): List<Triple<String, String, Vless.Variant>> {
        val list = locations.flatMap { l ->
            l.named(lang).filter { it.first.transport == Vless.TCP && keep(it.first) }
                .map { Triple(l.params.uuid, it.second, it.first) }
        }
        return list.zip(VlessLocations.unique(list.map { it.second })) { t, n -> t.copy(second = n) }
    }

    /**
     * The members of the Xray configs' leastPing group: every variant (any transport, XHTTP
     * included) of the balancing entries; without an entry, the Vision (TCP) variants of every
     * location, as before.
     */
    internal fun balanced(locations: List<VlessLocation>, lang: Lang): List<Triple<String, String, Vless.Variant>> {
        val entries = locations.filter { it.entry }
        if (entries.isEmpty()) return tcp(locations, lang)
        val list = entries.flatMap { l -> l.named(lang).map { Triple(l.params.uuid, it.second, it.first) } }
        return list.zip(VlessLocations.unique(list.map { it.second })) { t, n -> t.copy(second = n) }
    }

    /**
     * sing-box cannot express VLESS Encryption (`encryption` other than "none"). False when every
     * TCP link is one of those: the profile would have no real outbound, and the base64 list is sent.
     */
    fun hasSingBoxGroups(locations: List<VlessLocation>): Boolean =
        locations.any { l -> l.params.variants.any { it.transport == Vless.TCP && it.encryption == "none" } }

    /**
     * mihomo has no Xray `finalmask`. False when every TCP link sets one: the profile would have
     * no real outbound, and the base64 list is sent.
     */
    fun hasClashGroups(locations: List<VlessLocation>): Boolean =
        locations.any { l -> l.params.variants.any { it.transport == Vless.TCP && it.finalmask == null } }

    /** The urltest/selector group: a leading check mark, then the translated "Fastest". */
    fun autoName(lang: Lang) = SubscriptionLayout.autoName(lang)

    private val pretty = Json { prettyPrint = true }
    private val compact = Json

    /** The sing-box profile's remote DNS before issue #59, kept when VLESS_SUB_DNS is off. */
    private val SINGBOX_FALLBACK_DNS = DohServer.parse(SubscriptionOptions.DEFAULT_DNS.first())

    /** A sing-box profile (sing-box 1.12 and newer). */
    fun singBox(locations: List<VlessLocation>, lang: Lang = Lang.DEFAULT, options: SubscriptionOptions = SubscriptionOptions()): String {
        val auto = autoName(lang)
        val singBoxTcp: (Vless.Variant) -> Boolean = { it.encryption == "none" }
        val entryTcp = tcp(locations.filter { it.entry }, lang, singBoxTcp)
        val restTcp = tcp(locations.filter { !it.entry }, lang, singBoxTcp)
        val named = (entryTcp + restTcp).let { list ->
            val uniq = VlessLocations.unique(list.map { it.second })
            list.zip(uniq) { t, n -> t.copy(second = n) }
        }
        val entryNames = named.take(entryTcp.size).map { it.second }
        val restNames = named.drop(entryTcp.size).map { it.second }
        val selectNames = entryNames + SubscriptionLayout.PLACEHOLDERS + restNames
        val testNames = entryNames + restNames
        // sing-box asks one server (the route's final); the first of VLESS_SUB_DNS.
        val doh = options.dns.firstOrNull() ?: SINGBOX_FALLBACK_DNS
        val doc = buildJsonObject {
            putJsonObject("log") { put("level", "warn") }
            putJsonObject("dns") {
                putJsonArray("servers") {
                    addJsonObject {
                        put("type", "https"); put("tag", "dns-remote"); put("server", doh.host)
                        if (doh.port != 443) put("server_port", doh.port)
                        if (doh.path != "/dns-query") put("path", doh.path)
                        if (!doh.isIp) put("domain_resolver", "dns-local")
                        put("detour", SELECT)
                    }
                    addJsonObject { put("type", "local"); put("tag", "dns-local") }
                }
                put("final", "dns-remote")
                put("strategy", "ipv4_only")
            }
            putJsonArray("inbounds") {
                addJsonObject {
                    put("type", "tun"); put("tag", "tun-in")
                    putJsonArray("address") { add("172.19.0.1/30") }
                    put("auto_route", true); put("strict_route", true); put("stack", "mixed")
                }
            }
            putJsonArray("outbounds") {
                addJsonObject {
                    put("type", "selector"); put("tag", SELECT)
                    putJsonArray("outbounds") { add(auto); selectNames.forEach { add(it) } }
                    put("default", auto)
                }
                addJsonObject {
                    put("type", "urltest"); put("tag", auto)
                    putJsonArray("outbounds") { testNames.forEach { add(it) } }
                    put("url", PROBE_URL); put("interval", "3m"); put("tolerance", 50)
                }
                for ((uuid, name, v) in named) addJsonObject {
                    put("type", "vless"); put("tag", name)
                    put("server", v.host); put("server_port", v.port); put("uuid", uuid)
                    if (v.flow.isNotEmpty()) put("flow", v.flow)
                    putJsonObject("tls") {
                        put("enabled", true); put("server_name", v.sni)
                        putJsonObject("utls") { put("enabled", true); put("fingerprint", v.fp) }
                        putJsonObject("reality") { put("enabled", true); put("public_key", v.pbk); put("short_id", v.sid) }
                    }
                }
                for (name in SubscriptionLayout.PLACEHOLDERS) addJsonObject {
                    put("type", "vless"); put("tag", name)
                    put("server", SubscriptionLayout.DUMMY_HOST); put("server_port", SubscriptionLayout.DUMMY_PORT)
                    put("uuid", SubscriptionLayout.DUMMY_UUID)
                }
                addJsonObject { put("type", "direct"); put("tag", "direct") }
            }
            putJsonObject("route") {
                putJsonArray("rules") {
                    addJsonObject { put("action", "sniff") }
                    addJsonObject { put("protocol", "dns"); put("action", "hijack-dns") }
                    // QUIC: refused at once, so the apps fall back to TCP (issue #59).
                    if (options.blockQuic) addJsonObject { put("network", "udp"); put("port", 443); put("action", "reject") }
                    addJsonObject { put("ip_is_private", true); put("outbound", "direct") }
                    // Regional direct routing (VLESS_SUB_REGIONAL_DIRECT): forced sites first. No geoip rule: sing-box needs a downloaded rule set for it.
                    if (RegionalRouting.active(options)) {
                        if (RegionalRouting.proxied(options).isNotEmpty()) addJsonObject { putJsonArray("domain_suffix") { RegionalRouting.proxied(options).forEach { add(it) } }; put("outbound", SELECT) }
                        if (RegionalRouting.direct(options).isNotEmpty()) addJsonObject { putJsonArray("domain_suffix") { RegionalRouting.direct(options).forEach { add(it) } }; put("outbound", "direct") }
                    }
                }
                put("final", SELECT)
                put("auto_detect_interface", true)
                putJsonObject("default_domain_resolver") { put("server", "dns-local") }
            }
        }
        return pretty.encodeToString(JsonElement.serializer(), doc) + "\n"
    }

    /** A Clash Meta (mihomo) profile. Strings are written JSON-quoted, which YAML reads as they are. */
    fun clash(locations: List<VlessLocation>, lang: Lang = Lang.DEFAULT, options: SubscriptionOptions = SubscriptionOptions()): String {
        val auto = autoName(lang)
        // mihomo has no finalmask, so a transport that sets one is left out (it would not connect).
        val clashTcp: (Vless.Variant) -> Boolean = { it.finalmask == null }
        val entryTcp = tcp(locations.filter { it.entry }, lang, clashTcp)
        val restTcp = tcp(locations.filter { !it.entry }, lang, clashTcp)
        val proxies = (entryTcp + restTcp).let { list ->
            val uniq = VlessLocations.unique(list.map { it.second })
            list.zip(uniq) { t, n -> t.copy(second = n) }
        }
        val entryNames = proxies.take(entryTcp.size).map { it.second }
        val restNames = proxies.drop(entryTcp.size).map { it.second }
        val selectNames = entryNames + SubscriptionLayout.PLACEHOLDERS + restNames
        val testNames = entryNames + restNames
        fun q(s: String) = JsonPrimitive(s).toString()
        fun list(items: List<String>) = items.joinToString(", ", "[", "]") { q(it) }
        return buildString {
            appendLine("mixed-port: 7890")
            appendLine("allow-lan: false")
            appendLine("mode: rule")
            appendLine("log-level: warning")
            appendLine("ipv6: false")
            if (options.dns.isNotEmpty()) {
                // Remote DNS through the tunnel (respect-rules sends it by the rules, so MATCH),
                // real addresses (redir-host), no fake-ip; the proxies' own names resolve directly.
                val servers = list(options.dns.map { it.url })
                appendLine("dns:")
                appendLine("  enable: true")
                appendLine("  ipv6: false")
                appendLine("  enhanced-mode: redir-host")
                appendLine("  respect-rules: true")
                appendLine("  nameserver: $servers")
                appendLine("  proxy-server-nameserver: $servers")
                if (options.dns.any { !it.isIp }) appendLine("  default-nameserver: ${list(listOf("1.1.1.1", "8.8.8.8"))}")
            }
            appendLine("proxies:")
            for ((uuid, name, v) in proxies) {
                appendLine("  - name: ${q(name)}")
                appendLine("    type: vless")
                appendLine("    server: ${q(v.host)}")
                appendLine("    port: ${v.port}")
                appendLine("    uuid: ${q(uuid)}")
                appendLine("    network: tcp")
                appendLine("    udp: true")
                // VLESS Encryption (mihomo 1.19.14+): no TLS, the client string in `encryption`.
                // Reality stays tls with reality-opts and no encryption line, as before.
                val plain = v.encryption != "none"
                appendLine("    tls: ${if (plain) "false" else "true"}")
                if (v.flow.isNotEmpty()) appendLine("    flow: ${q(v.flow)}")
                if (plain) {
                    appendLine("    encryption: ${q(v.encryption)}")
                } else {
                    appendLine("    servername: ${q(v.sni)}")
                    appendLine("    client-fingerprint: ${q(v.fp)}")
                    appendLine("    reality-opts:")
                    appendLine("      public-key: ${q(v.pbk)}")
                    appendLine("      short-id: ${q(v.sid)}")
                }
            }
            for (name in SubscriptionLayout.PLACEHOLDERS) {
                appendLine("  - name: ${q(name)}")
                appendLine("    type: vless")
                appendLine("    server: ${q(SubscriptionLayout.DUMMY_HOST)}")
                appendLine("    port: ${SubscriptionLayout.DUMMY_PORT}")
                appendLine("    uuid: ${q(SubscriptionLayout.DUMMY_UUID)}")
                appendLine("    network: tcp")
                appendLine("    udp: false")
                appendLine("    tls: false")
            }
            appendLine("proxy-groups:")
            appendLine("  - name: ${q(SELECT)}")
            appendLine("    type: select")
            appendLine("    proxies: ${list(listOf(auto) + selectNames)}")
            appendLine("  - name: ${q(auto)}")
            appendLine("    type: url-test")
            appendLine("    proxies: ${list(testNames)}")
            appendLine("    url: ${q(PROBE_URL)}")
            appendLine("    interval: 180")
            appendLine("    tolerance: 50")
            appendLine("rules:")
            if (options.blockQuic) appendLine("  - ${q("AND,((NETWORK,UDP),(DST-PORT,443)),REJECT")}")
            appendLine("  - ${q("IP-CIDR,10.0.0.0/8,DIRECT,no-resolve")}")
            appendLine("  - ${q("IP-CIDR,172.16.0.0/12,DIRECT,no-resolve")}")
            appendLine("  - ${q("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve")}")
            if (RegionalRouting.active(options)) {
                // Forced sites first: the first matching rule wins.
                RegionalRouting.proxied(options).forEach { appendLine("  - ${q("DOMAIN-SUFFIX,$it,$SELECT")}") }
                RegionalRouting.direct(options).forEach { appendLine("  - ${q("DOMAIN-SUFFIX,$it,DIRECT")}") }
                RegionalRouting.geoipCode(options)?.let { appendLine("  - ${q("GEOIP,$it,DIRECT,no-resolve")}") }
            }
            appendLine("  - ${q("MATCH,$SELECT")}")
        }
    }

    /** Happ's `announce` header value: `base64:` plus the UTF-8 text. */
    fun announceHeader(text: String): String =
        "base64:" + Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    /**
     * The `routing` header for Happ or v2RayTun; null for other clients or when that app has nothing to send.
     * [geo] is written into the Happ profile. v2RayTun's routing object has no place for it: that app
     * takes the same URLs as the `geoipurl` and `geositeurl` response headers, set by the subscription route.
     */
    fun routingHeader(userAgent: String?, options: SubscriptionOptions, geo: GeoMirror? = null): String? = when (client(userAgent)) {
        Client.HAPP -> happRouting(options, geo)
        Client.V2RAYTUN -> v2rayTunRouting(options)
        Client.OTHER -> null
    }

    /**
     * Happ's routing profile: the `routing` header with `happ://routing/onadd/<base64 JSON>`
     * (https://www.happ.su/main/dev-docs/routing). Sent with both the base64 list and the Xray
     * configs, and kept consistent with the regional rules in those configs. It sets the remote
     * DNS (DoH through the tunnel, the first of VLESS_SUB_DNS) and no fake DNS; a Happ profile
     * has domain and IP lists only, so the QUIC block lives in the Xray configs.
     * [geo], when set, adds `Geoipurl`, `Geositeurl` and `LastUpdated` (a unix time as text).
     * Null without DNS servers and without regional direct routing.
     */
    fun happRouting(options: SubscriptionOptions, geo: GeoMirror? = null): String? {
        val remote = options.dns.firstOrNull() ?: (if (options.regionalDirect) SINGBOX_FALLBACK_DNS else return null)
        val domestic = options.dns.getOrElse(1) { remote }
        val profile = buildJsonObject {
            put("Name", SELECT)
            put("GlobalProxy", "true")
            put("RemoteDNSType", "DoH")
            put("RemoteDNSDomain", remote.url)
            put("RemoteDNSIP", if (remote.isIp) remote.host else "")
            put("DomesticDNSType", "DoH")
            put("DomesticDNSDomain", domestic.url)
            put("DomesticDNSIP", if (domestic.isIp) domestic.host else "")
            if (geo != null) {
                put("Geoipurl", geo.geoipUrl)
                put("Geositeurl", geo.geositeUrl)
                put("LastUpdated", geo.lastUpdated.toString())
            }
            putJsonObject("DnsHosts") { XrayConfigs.dnsHosts(options).forEach { (name, ip) -> put(name, ip) } }
            putJsonArray("DirectSites") { if (RegionalRouting.active(options)) RegionalRouting.direct(options).forEach { add("domain:$it") } }
            putJsonArray("DirectIp") { PRIVATE.forEach { add(it) }; RegionalRouting.geoip(options)?.takeIf { RegionalRouting.active(options) }?.let { add(it) } }
            putJsonArray("ProxySites") { if (RegionalRouting.active(options)) RegionalRouting.proxied(options).forEach { add("domain:$it") } }
            putJsonArray("ProxyIp") {}
            putJsonArray("BlockSites") {}
            putJsonArray("BlockIp") {}
            put("DomainStrategy", if (RegionalRouting.active(options)) "IPIfNonMatch" else "AsIs")
            put("FakeDNS", "false")
        }
        return "happ://routing/onadd/" + Base64.getEncoder().encodeToString(compact.encodeToString(JsonElement.serializer(), profile).toByteArray())
    }

    /**
     * v2RayTun's routing: the `routing` header, base64 of an Xray `routing` object as the app
     * exports it (https://docs.v2raytun.com/overview/supported-headers). Sent with both the
     * base64 list and the Xray configs, and kept consistent with the regional rules in those
     * configs: UDP 443 to `block`, private networks direct, and the regional rules when the
     * flag is on. v2RayTun has no header for DNS. Geo file URLs are the `geoipurl` and
     * `geositeurl` response headers, not fields of this object. Null without the QUIC block
     * and without regional direct routing.
     */
    fun v2rayTunRouting(options: SubscriptionOptions): String? {
        if (!options.blockQuic && !options.regionalDirect) return null
        fun id(s: String) = UUID.nameUUIDFromBytes("boop-routing-$s".toByteArray()).toString().uppercase()
        val routing = buildJsonObject {
            put("name", SELECT)
            put("id", id("profile"))
            put("domainStrategy", if (RegionalRouting.active(options)) "IPIfNonMatch" else "AsIs")
            put("domainMatcher", "hybrid")
            putJsonArray("balancers") {}
            putJsonArray("rules") {
                if (options.blockQuic) addJsonObject {
                    put("id", id("quic")); put("__name__", "QUIC")
                    put("type", "field"); put("network", "udp"); put("port", "443"); put("outboundTag", "block")
                }
                addJsonObject {
                    put("id", id("private")); put("__name__", "LAN")
                    put("type", "field"); putJsonArray("ip") { PRIVATE.forEach { add(it) } }; put("outboundTag", "direct")
                }
                if (RegionalRouting.active(options)) {
                    if (RegionalRouting.proxied(options).isNotEmpty()) addJsonObject {
                        put("id", id("regional-proxy")); put("__name__", "Tunnel")
                        put("type", "field"); putJsonArray("domain") { RegionalRouting.proxied(options).forEach { add("domain:$it") } }; put("outboundTag", "proxy")
                    }
                    if (RegionalRouting.direct(options).isNotEmpty()) addJsonObject {
                        put("id", id("regional-direct")); put("__name__", "Regional")
                        put("type", "field"); putJsonArray("domain") { RegionalRouting.direct(options).forEach { add("domain:$it") } }; put("outboundTag", "direct")
                    }
                    RegionalRouting.geoip(options)?.let { geo ->
                        addJsonObject {
                            put("id", id("regional-geoip")); put("__name__", "Regional IP")
                            put("type", "field"); putJsonArray("ip") { add(geo) }; put("outboundTag", "direct")
                        }
                    }
                }
            }
        }
        return Base64.getEncoder().encodeToString(compact.encodeToString(JsonElement.serializer(), routing).toByteArray())
    }

    /** `subscription-userinfo`: bytes this month (upload, download), the monthly limit (0 = none) and the end of access (0 = none). */
    fun userInfo(upload: Long, download: Long, total: Long, expire: Long) = "upload=$upload; download=$download; total=$total; expire=$expire"
}
