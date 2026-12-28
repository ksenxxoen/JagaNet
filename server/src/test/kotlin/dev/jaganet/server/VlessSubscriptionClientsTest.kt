package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Vless
import dev.jaganet.server.services.DohServer
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.SubscriptionLayout
import dev.jaganet.server.services.SubscriptionOptions
import dev.jaganet.server.services.VlessLocation
import dev.jaganet.server.services.VlessLocations
import dev.jaganet.server.services.VlessSubscription
import dev.jaganet.server.services.VlessSubscription.Format
import dev.jaganet.server.services.XrayBalancer
import dev.jaganet.server.services.XrayConfigs
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Issue #59: DNS and the QUIC block in every client's subscription; the UDP 443 block in the entry's fragment. */
class VlessSubscriptionClientsTest {
    private val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"

    private fun settings(host: String) = Vless.NodeSettings(
        host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host,
        transports = listOf(Vless.Transport("tcp", 443), Vless.Transport("xhttp", 8443, path = "/p")),
    )

    private suspend fun Harness.node(cc: String, host: String, sortOrder: Int) {
        val res = services.nodes.create(NodeReq("VLESS $cc", "City", cc, maxPeers = 100, protocol = "vless", vless = settings(host), sortOrder = sortOrder))
        val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.${(10..250).random()}", protocol = "vless"))
    }

    /** Two locations (Vision and XHTTP each) and a user with a VLESS key; returns the key's token and UUID. */
    private suspend fun Harness.twoLocations(): Pair<String, String> {
        node("FI", "fi.example.com", 1)
        node("NL", "nl.example.com", 2)
        val u = signIn("u@example.com")
        services.vlessKeys.sync()
        return ctx.db.run { it.one("SELECT link_token, uuid FROM vless_keys WHERE user_id=?::uuid", u.session.user.id)!! }.let { it.str("link_token") to it.str("uuid") }
    }

    private suspend fun Harness.sub(token: String, query: String = "", ua: String? = null): HttpResponse =
        b.createClient {}.get("/k/$token/vless$query") { ua?.let { header("User-Agent", it) } }

    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun JsonObject.arr(k: String) = this[k]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.strs(k: String) = this[k]!!.jsonArray.map { it.jsonPrimitive.content }

    @Test fun `client and format by User-Agent and parameter`() {
        val on = SubscriptionOptions()
        val off = on.copy(xrayJson = false)
        assertEquals(Format.XRAY_JSON, VlessSubscription.format(null, "Happ/3.7.0/Android/1730000000", on))
        assertEquals(Format.XRAY_JSON, VlessSubscription.format(null, "Happ/1.63.1", on))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "Happ/1.63.0", on))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "Happ/1.9", on))
        assertEquals(Format.XRAY_JSON, VlessSubscription.format(null, "v2RayTun/5.23.74 (Android 14)", on))
        assertEquals(Format.XRAY_JSON, VlessSubscription.format(null, "v2raytun/ios", on))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "Happ/3.7.0", off))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "v2RayTun/5", off))
        // Regional direct routing: Happ (1.63.1+) and v2RayTun get the Xray configs even if VLESS_SUB_XRAY_JSON=0.
        val regional = off.copy(regionalDirect = true)
        assertEquals(Format.XRAY_JSON, VlessSubscription.format(null, "Happ/3.7.0/Android/1730000000", regional))
        assertEquals(Format.XRAY_JSON, VlessSubscription.format(null, "v2RayTun/5", regional))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "Happ/1.63.0", regional))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "v2rayNG/1.10.5", regional))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "v2rayNG/1.10.5", on))
        assertEquals(Format.BASE64, VlessSubscription.format(null, "HiddifyNext/2.5.7 (android) like ClashMeta v2ray sing-box", on))
        assertEquals(Format.SINGBOX, VlessSubscription.format(null, "SFA/1.12.4", on))
        assertEquals(Format.CLASH, VlessSubscription.format(null, "mihomo/1.19", on))
        // ?format= wins, in both directions and with the JSON flag off.
        assertEquals(Format.XRAY_JSON, VlessSubscription.format("json", "v2rayNG/1.10.5", off))
        assertEquals(Format.XRAY_JSON, VlessSubscription.format("xray", null, on))
        assertEquals(Format.BASE64, VlessSubscription.format("base64", "Happ/3.7.0", on))
        assertEquals(VlessSubscription.Client.HAPP, VlessSubscription.client("Happ/3.7.0"))
        assertEquals(VlessSubscription.Client.V2RAYTUN, VlessSubscription.client("v2RayTun/5"))
        assertEquals(VlessSubscription.Client.OTHER, VlessSubscription.client("v2rayNG/1.10"))
        assertEquals(VlessSubscription.Client.OTHER, VlessSubscription.client(null))
    }

    @Test fun `env flags and DNS addresses`() {
        val d = Config.load(mapOf("JAGANET_MODE" to "simulation"))
        assertEquals(SubscriptionOptions.DEFAULT_DNS, d.vlessSub.dns.map { it.url })
        assertTrue(d.vlessSub.blockQuic && d.vlessSub.xrayJson && d.entryBlockQuic)
        val c = Config.load(
            mapOf(
                "JAGANET_MODE" to "simulation", "VLESS_SUB_DNS" to " https://dns.example.net/q , https://9.9.9.9:8443/dns-query",
                "VLESS_SUB_BLOCK_QUIC" to "0", "VLESS_SUB_XRAY_JSON" to "off", "VLESS_ENTRY_BLOCK_QUIC" to "0",
            ),
        )
        assertEquals(listOf(DohServer("https://dns.example.net/q", "dns.example.net", 443, "/q"), DohServer("https://9.9.9.9:8443/dns-query", "9.9.9.9", 8443, "/dns-query")), c.vlessSub.dns)
        assertFalse(c.vlessSub.dns[0].isIp)
        assertTrue(c.vlessSub.dns[1].isIp)
        assertFalse(c.vlessSub.blockQuic || c.vlessSub.xrayJson || c.entryBlockQuic)
        assertEquals(emptyList(), Config.load(mapOf("JAGANET_MODE" to "simulation", "VLESS_SUB_DNS" to "off")).vlessSub.dns)
        assertFailsWith<IllegalArgumentException> { Config.load(mapOf("JAGANET_MODE" to "simulation", "VLESS_SUB_DNS" to "8.8.8.8")) }
        assertFailsWith<IllegalArgumentException> { Config.load(mapOf("JAGANET_MODE" to "simulation", "VLESS_SUB_DNS" to "http://dns.example.net/q")) }
    }

    @Test fun `Happ and v2RayTun get Xray configs with remote DNS and the QUIC block`() = harness(mapOf("PUBLIC_URL" to "https://boop.example")) {
        val (token, uuid) = twoLocations()
        val happUa = "Happ/3.7.0/Android"
        val tunUa = "v2RayTun/5.23.74"
        val other = "?format=json" to "v2rayNG/1.10.5"
        for ((query, ua) in listOf("" to happUa, "" to tunUa, other)) {
            val res = sub(token, query, ua)
            assertEquals(HttpStatusCode.OK, res.status)
            assertTrue(res.headers["Content-Type"]!!.startsWith("application/json"))
            // The subscription's own headers stay; Happ and v2RayTun also get a routing header consistent with the configs.
            assertTrue(res.headers["subscription-userinfo"]!!.startsWith("upload=0; download=0;"))
            assertEquals("3", res.headers["profile-update-interval"])
            if (VlessSubscription.client(ua) == VlessSubscription.Client.OTHER) assertNull(res.headers["routing"])
            else assertNotNull(res.headers["routing"])
            val configs = Json.parseToJsonElement(res.bodyAsText()).jsonArray.map { it.jsonObject }
            val info = ctx.db.run { sql ->
                val userId = sql.one("SELECT user_id FROM vless_keys WHERE link_token=?", token)!!.str("user_id")
                SubscriptionLayout.placeholders(services.ent.entitlement(sql, userId), clock)
            }
            // "✅ Самый быстрый", then the listed locations, then the info rows.
            assertEquals(
                listOf("✅ Самый быстрый", "🇫🇮 Финляндия", "🇫🇮 Финляндия XHTTP", "🇳🇱 Нидерланды", "🇳🇱 Нидерланды XHTTP") + info,
                configs.map { it.str("remarks") },
            )
            assertTrue(configs.none { "Резервные" in it.str("remarks") })
            val real = configs.filter { it.str("remarks") !in info }
            for (c in real) {
                val dns = c["dns"]!!.jsonObject
                assertEquals(SubscriptionOptions.DEFAULT_DNS, dns.strs("servers"))
                assertEquals("UseIPv4", dns.str("queryStrategy"))
                assertEquals("1.1.1.1", dns["hosts"]!!.jsonObject.str("cloudflare-dns.com"))
                assertEquals("8.8.8.8", dns["hosts"]!!.jsonObject.str("dns.google"))
                assertEquals("1.1.1.1", dns["hosts"]!!.jsonObject.str("1.1.1.1"))
                assertEquals("8.8.8.8", dns["hosts"]!!.jsonObject.str("8.8.8.8"))
                assertFalse("fakedns" in c.toString().lowercase())
                val outbounds = c.arr("outbounds")
                assertEquals("proxy", outbounds.first().str("tag"))
                assertEquals(listOf("direct", "block", "dns-out"), outbounds.takeLast(3).map { it.str("tag") })
                val rules = c["routing"]!!.jsonObject.arr("rules")
                assertEquals(mapOf("type" to "field", "network" to "udp", "port" to "443", "outboundTag" to "block"), rules[0].mapValues { it.value.jsonPrimitive.content })
                assertEquals("dns-out", rules[1].str("outboundTag"))
                assertEquals("53", rules[1].str("port"))
                assertEquals("direct", rules[2].str("outboundTag"))
                assertEquals(listOf("127.0.0.1"), c.arr("inbounds").map { it.str("listen") }.distinct())
                for (o in outbounds.filter { it.str("protocol") == "vless" }) {
                    val user = o["settings"]!!.jsonObject.arr("vnext").single().arr("users").single()
                    assertEquals(uuid, user.str("id"))
                    assertEquals(pbk, o["streamSettings"]!!.jsonObject["realitySettings"]!!.jsonObject.str("publicKey"))
                }
            }
            // Auto: both Vision links behind a leastPing balancer with the observatory.
            val auto = configs.first()
            val vless = auto.arr("outbounds").filter { it.str("protocol") == "vless" }
            assertEquals(listOf("proxy", "proxy-2"), vless.map { it.str("tag") })
            assertEquals(listOf("fi.example.com", "nl.example.com"), vless.map { it["settings"]!!.jsonObject.arr("vnext").single().str("address") })
            assertTrue(vless.all { it["streamSettings"]!!.jsonObject.str("network") == "tcp" })
            val routing = auto["routing"]!!.jsonObject
            val balancer = routing.arr("balancers").single()
            assertEquals("leastPing", balancer["strategy"]!!.jsonObject.str("type"))
            assertEquals(listOf("proxy"), balancer.strs("selector"))
            assertEquals("auto", routing.arr("rules").last().str("balancerTag"))
            assertEquals(listOf("proxy"), auto["observatory"]!!.jsonObject.strs("subjectSelector"))
            // A backup is the XHTTP link (after the auto group and the location's Vision link).
            val backup = configs[2].arr("outbounds").first()
            assertEquals("xhttp", backup["streamSettings"]!!.jsonObject.str("network"))
            assertEquals("/p", backup["streamSettings"]!!.jsonObject["xhttpSettings"]!!.jsonObject.str("path"))
            assertEquals(8443, backup["settings"]!!.jsonObject.arr("vnext").single()["port"]!!.jsonPrimitive.content.toInt())
            assertFalse("balancers" in configs[2]["routing"]!!.jsonObject)
            // Placeholders never carry the user's UUID or Reality keys and are not in the auto balancer.
            for (c in configs.filter { it.str("remarks") in info }) {
                val vnext = c.arr("outbounds").first()["settings"]!!.jsonObject.arr("vnext").single()
                assertEquals(SubscriptionLayout.DUMMY_HOST, vnext.str("address"))
                assertEquals(SubscriptionLayout.DUMMY_PORT, vnext["port"]!!.jsonPrimitive.content.toInt())
                assertEquals(SubscriptionLayout.DUMMY_UUID, vnext.arr("users").single().str("id"))
                assertEquals("none", c.arr("outbounds").first()["streamSettings"]!!.jsonObject.str("security"))
                assertFalse("balancers" in c["routing"]!!.jsonObject)
                assertFalse("observatory" in c)
            }
        }
        // Everyone else keeps the plain links, without a routing header.
        val plain = sub(token, ua = "v2rayNG/1.10.5")
        assertTrue(plain.headers["Content-Type"]!!.startsWith("text/plain"))
        val plainInfo = ctx.db.run { sql ->
            val userId = sql.one("SELECT user_id FROM vless_keys WHERE link_token=?", token)!!.str("user_id")
            SubscriptionLayout.placeholders(services.ent.entitlement(sql, userId), clock)
        }
        assertEquals(4 + plainInfo.size, String(Base64.getDecoder().decode(plain.bodyAsText())).split("\n").size)
        assertNull(plain.headers["routing"])
    }

    @Test fun `flags off - no DNS, no QUIC block in the Xray configs`() = harness(mapOf("VLESS_SUB_DNS" to "off", "VLESS_SUB_BLOCK_QUIC" to "0")) {
        val (token, _) = twoLocations()
        val configs = Json.parseToJsonElement(sub(token, ua = "Happ/3.7.0").bodyAsText()).jsonArray.map { it.jsonObject }
        for (c in configs) {
            assertFalse("dns" in c)
            assertEquals(listOf("direct", "block"), c.arr("outbounds").filter { it.str("protocol") != "vless" }.map { it.str("tag") })
            assertTrue(c["routing"]!!.jsonObject.arr("rules").none { "port" in it })
        }
    }

    @Test fun `with VLESS_SUB_XRAY_JSON=0 Happ and v2RayTun get the links and their routing header`() = harness(mapOf("VLESS_SUB_XRAY_JSON" to "0")) {
        val (token, _) = twoLocations()
        // Happ: a routing profile with the remote DNS, no fake DNS.
        val happ = sub(token, ua = "Happ/3.7.0")
        assertTrue(happ.headers["Content-Type"]!!.startsWith("text/plain"))
        val happInfo = ctx.db.run { sql ->
            val userId = sql.one("SELECT user_id FROM vless_keys WHERE link_token=?", token)!!.str("user_id")
            SubscriptionLayout.placeholders(services.ent.entitlement(sql, userId), clock)
        }
        assertEquals(4 + happInfo.size, String(Base64.getDecoder().decode(happ.bodyAsText())).split("\n").size)
        val link = happ.headers["routing"]!!
        assertTrue(link.startsWith("happ://routing/onadd/"), link)
        val profile = Json.parseToJsonElement(String(Base64.getDecoder().decode(link.removePrefix("happ://routing/onadd/")))).jsonObject
        assertEquals("Boop VPN", profile.str("Name"))
        assertEquals("DoH", profile.str("RemoteDNSType"))
        assertEquals("https://1.1.1.1/dns-query", profile.str("RemoteDNSDomain"))
        assertEquals("1.1.1.1", profile.str("RemoteDNSIP"))
        assertEquals("https://8.8.8.8/dns-query", profile.str("DomesticDNSDomain"))
        assertEquals("false", profile.str("FakeDNS"))
        assertEquals("true", profile.str("GlobalProxy"))
        // v2RayTun: an Xray routing object with UDP 443 to block.
        val tun = sub(token, ua = "v2RayTun/5.23.74")
        assertTrue(tun.headers["Content-Type"]!!.startsWith("text/plain"))
        val routing = Json.parseToJsonElement(String(Base64.getDecoder().decode(tun.headers["routing"]!!))).jsonObject
        assertEquals("Boop VPN", routing.str("name"))
        val quic = routing.arr("rules").first()
        assertEquals(listOf("field", "udp", "443", "block"), listOf("type", "network", "port", "outboundTag").map { quic.str(it) })
        // Unknown clients: no routing header.
        assertNull(sub(token).headers["routing"])
        // Without DNS servers Happ gets no profile; without the QUIC block v2RayTun gets no routing.
        assertNull(VlessSubscription.happRouting(SubscriptionOptions(dns = emptyList())))
        assertNull(VlessSubscription.v2rayTunRouting(SubscriptionOptions(blockQuic = false)))
    }

    @Test fun `with regional direct Happ and v2RayTun get Xray configs even when VLESS_SUB_XRAY_JSON=0`() = harness(
        mapOf("VLESS_SUB_XRAY_JSON" to "0", "VLESS_SUB_REGIONAL_DIRECT" to "1"),
    ) {
        val (token, _) = twoLocations()
        for (ua in listOf("Happ/3.7.0/Android", "Happ/4.8.0/Android/1", "v2RayTun/5.23.74")) {
            val res = sub(token, ua = ua)
            assertEquals(HttpStatusCode.OK, res.status)
            assertTrue(res.headers["Content-Type"]!!.startsWith("application/json"), ua)
            assertNotNull(res.headers["routing"], ua)
            val configs = Json.parseToJsonElement(res.bodyAsText()).jsonArray.map { it.jsonObject }
            assertEquals("✅ Самый быстрый", configs.first().str("remarks"))
            for (c in configs) {
                val dns = c["dns"]!!.jsonObject
                assertEquals("UseIPv4", dns.str("queryStrategy"))
                assertEquals("1.1.1.1", dns["hosts"]!!.jsonObject.str("cloudflare-dns.com"))
                val servers = dns["servers"]!!.jsonArray
                assertEquals("https://8.8.8.8/dns-query", servers[0].jsonObject.str("address"))
                assertTrue("domain:ru" in servers[0].jsonObject.strs("domains"))
                assertFalse(servers[0].jsonObject.strs("domains").any { "4pda" in it })
                assertEquals("https://1.1.1.1/dns-query", servers[1].jsonPrimitive.content)
                val routing = c["routing"]!!.jsonObject
                assertEquals("IPIfNonMatch", routing.str("domainStrategy"))
                val domains = routing.arr("rules").map { it["domain"]?.jsonArray?.map { d -> d.jsonPrimitive.content } ?: emptyList() }
                val ips = routing.arr("rules").map { it["ip"]?.jsonArray?.map { d -> d.jsonPrimitive.content } ?: emptyList() }
                assertTrue(domains.any { "domain:4pda.ru" in it })
                assertTrue(routing.arr("rules").any { "domain:ru" in (it["domain"]?.jsonArray?.map { d -> d.jsonPrimitive.content } ?: emptyList()) && it.str("outboundTag") == "direct" })
                assertTrue(ips.any { "geoip:ru" in it })
                assertTrue(routing.arr("rules").any { "1.1.1.1" in (it["ip"]?.jsonArray?.map { d -> d.jsonPrimitive.content } ?: emptyList()) && it["port"]?.jsonPrimitive?.content == "443" })
                assertTrue(routing.arr("rules").any { "8.8.8.8" in (it["ip"]?.jsonArray?.map { d -> d.jsonPrimitive.content } ?: emptyList()) && it["port"]?.jsonPrimitive?.content == "443" && it.str("outboundTag") == "direct" })
            }
            if (VlessSubscription.client(ua) == VlessSubscription.Client.HAPP) {
                val profile = Json.parseToJsonElement(String(Base64.getDecoder().decode(res.headers["routing"]!!.removePrefix("happ://routing/onadd/")))).jsonObject
                assertEquals("IPIfNonMatch", profile.str("DomainStrategy"))
                assertTrue("domain:4pda.ru" in profile.strs("ProxySites"))
                assertTrue("domain:ru" in profile.strs("DirectSites"))
                assertTrue("geoip:ru" in profile.strs("DirectIp"))
                assertEquals("1.1.1.1", profile["DnsHosts"]!!.jsonObject.str("cloudflare-dns.com"))
            } else {
                val routing = Json.parseToJsonElement(String(Base64.getDecoder().decode(res.headers["routing"]!!))).jsonObject
                assertEquals("IPIfNonMatch", routing.str("domainStrategy"))
                assertTrue(routing.arr("rules").any { "domain:4pda.ru" in (it["domain"]?.jsonArray?.map { d -> d.jsonPrimitive.content } ?: emptyList()) })
            }
        }
        // An old Happ still gets the links, with the same regional rules in the header.
        val old = sub(token, ua = "Happ/1.62.0")
        assertTrue(old.headers["Content-Type"]!!.startsWith("text/plain"))
        val profile = Json.parseToJsonElement(String(Base64.getDecoder().decode(old.headers["routing"]!!.removePrefix("happ://routing/onadd/")))).jsonObject
        assertEquals("IPIfNonMatch", profile.str("DomainStrategy"))
        assertTrue("domain:ru" in profile.strs("DirectSites"))
    }

    @Test fun `sing-box and Clash profiles carry the remote DNS and the QUIC block`() = harness {
        val (token, _) = twoLocations()
        val box = Json.parseToJsonElement(sub(token, "?format=singbox").bodyAsText()).jsonObject
        val remote = box["dns"]!!.jsonObject.arr("servers").first()
        assertEquals(listOf("https", "dns-remote", "1.1.1.1", "Boop VPN"), listOf("type", "tag", "server", "detour").map { remote.str(it) })
        val rules = box["route"]!!.jsonObject.arr("rules")
        val quic = rules.single { "network" in it }
        assertEquals(listOf("udp", "443", "reject"), listOf("network", "port", "action").map { quic.str(it) })
        // After sniffing and the DNS hijack, before the private networks.
        assertEquals(2, rules.indexOf(quic))

        val y = sub(token, "?format=clash").bodyAsText()
        assertTrue("dns:\n  enable: true\n  ipv6: false\n  enhanced-mode: redir-host\n  respect-rules: true\n  nameserver: [\"https://1.1.1.1/dns-query\", \"https://8.8.8.8/dns-query\"]" in y, y)
        assertFalse("fake-ip" in y)
        assertTrue("rules:\n  - \"AND,((NETWORK,UDP),(DST-PORT,443)),REJECT\"\n" in y, y)

        // A DoH server by name: sing-box resolves it with the local DNS, mihomo with plain DNS.
        val named = SubscriptionOptions(dns = listOf(DohServer.parse("https://dns.example.net/q")), blockQuic = false)
        val locations = ctx.db.run { sql -> dev.jaganet.server.services.VlessLocations.of(ctx, sql, sql.one("SELECT device_id FROM vless_keys")!!.str("device_id")) }
        val box2 = Json.parseToJsonElement(VlessSubscription.singBox(locations, options = named)).jsonObject
        val r2 = box2["dns"]!!.jsonObject.arr("servers").first()
        assertEquals(listOf("dns.example.net", "/q", "dns-local"), listOf("server", "path", "domain_resolver").map { r2.str(it) })
        assertTrue(box2["route"]!!.jsonObject.arr("rules").none { "network" in it })
        val y2 = VlessSubscription.clash(locations, options = named)
        assertTrue("  default-nameserver: " in y2)
        assertFalse("REJECT" in y2)
        assertEquals(1 + 4 + SubscriptionLayout.STATIC_PLACEHOLDERS.size, XrayConfigs.configs(locations, options = named).size)
    }

    @Test fun `the entry fragment blocks UDP 443 unless VLESS_ENTRY_BLOCK_QUIC=0`() {
        val exit = XrayBalancer.Exit("x1", settings("x1.example.com"))
        val on = XrayBalancer.fragment(listOf("vision"), "11111111-2222-4333-8444-555555555555", listOf(exit))
        val rules = on["routing"]!!.jsonObject.arr("rules")
        assertEquals(listOf(XrayBalancer.BLOCK, null), rules.map { it["outboundTag"]?.jsonPrimitive?.content })
        assertEquals(XrayBalancer.BALANCER, rules[1].str("balancerTag"))
        assertTrue(on.arr("outbounds").any { it.str("tag") == XrayBalancer.BLOCK && it.str("protocol") == "blackhole" })
        // The balancer's selector never takes the blackhole.
        assertFalse(XrayBalancer.BLOCK.startsWith(XrayBalancer.PREFIX))
        val off = XrayBalancer.fragment(listOf("vision"), "11111111-2222-4333-8444-555555555555", listOf(exit), blockQuic = false)
        assertEquals(1, off["routing"]!!.jsonObject.arr("rules").size)
        assertTrue(off.arr("outbounds").none { it.str("tag") == XrayBalancer.BLOCK })
    }

    @Test fun `the entry never leaks to direct and links to the exits as configured`() {
        val uuid = "11111111-2222-4333-8444-555555555555"
        val exits = listOf(XrayBalancer.Exit("x1", settings("x1.example.com")), XrayBalancer.Exit("x2", settings("x2.example.com")))
        val f = XrayBalancer.fragment(listOf("vision"), uuid, exits)
        val balancer = f["routing"]!!.jsonObject.arr("balancers").first().jsonObject
        assertEquals(XrayBalancer.PREFIX + "x1", balancer.str("fallbackTag"))
        assertTrue(f.arr("outbounds").any { it.str("tag") == balancer.str("fallbackTag") })
        assertTrue(f.arr("outbounds").none { it.str("tag") == "direct" })
        // Defaults: Vision over TCP, no mux, probes every minute, one at a time.
        assertEquals(setOf("tcp"), f.arr("outbounds").mapNotNull { it["streamSettings"]?.jsonObject?.str("network") }.toSet())
        assertTrue(f.arr("outbounds").none { "mux" in it })
        val obs = f["observatory"]!!.jsonObject
        assertEquals("1m", obs.str("probeInterval"))
        assertEquals(false, obs["enableConcurrency"]!!.jsonPrimitive.content.toBoolean())
        // XHTTP + mux + a slower probe.
        val x = XrayBalancer.fragment(listOf("vision"), uuid, exits, options = XrayBalancer.Options("xhttp", mux = true, probeInterval = "5m"))
        val outs = x.arr("outbounds").filter { it.str("tag").startsWith(XrayBalancer.PREFIX) }.map { it.jsonObject }
        assertTrue(outs.all { it["streamSettings"]!!.jsonObject.str("network") == "xhttp" })
        assertTrue(outs.all { it["mux"]!!.jsonObject["enabled"]!!.jsonPrimitive.content == "true" })
        assertTrue(outs.all { "xmux" in it["streamSettings"]!!.jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject })
        assertTrue(outs.all { "flow" !in it["settings"].toString() })
        assertEquals("5m", x["observatory"]!!.jsonObject.str("probeInterval"))
        // Mux never goes on Vision.
        val v = XrayBalancer.fragment(listOf("vision"), uuid, exits, options = XrayBalancer.Options("tcp", mux = true))
        assertTrue(v.arr("outbounds").none { "mux" in it })
        // Env parsing, junk falls back to the defaults.
        assertEquals(XrayBalancer.Options("xhttp", true, "30s"), XrayBalancer.Options.load(mapOf("VLESS_ENTRY_TRANSPORT" to "XHTTP", "VLESS_ENTRY_MUX" to "on", "VLESS_ENTRY_PROBE_INTERVAL" to "30s")))
        assertEquals(XrayBalancer.Options(), XrayBalancer.Options.load(mapOf("VLESS_ENTRY_TRANSPORT" to "x", "VLESS_ENTRY_PROBE_INTERVAL" to "0s; rm")))
    }

    @Test fun `VLESS_ENTRY_BLOCK_QUIC=0 reaches the panel's fragment`() = harness(mapOf("VLESS_BALANCER" to "1", "VLESS_ENTRY_BLOCK_QUIC" to "0")) {
        val entry = services.nodes.create(NodeReq("VLESS RU", "City", "RU", maxPeers = 100, protocol = "vless", vless = settings("entry.example.com"), cascadeRole = "entry")).node
        services.nodes.create(NodeReq("VLESS FI", "City", "FI", maxPeers = 100, protocol = "vless", vless = settings("x1.example.com"), cascadeRole = "exit"))
        val f = services.nodes.balancer(entry.id)
        assertEquals(1, f["routing"]!!.jsonObject.arr("rules").size)
    }

    @Test fun `vless encryption without tls is in the link, the xray outbound and clash, and not in sing-box`() {
        val uuid = "6286d380-3d9c-4118-b62e-8b761a279e20"
        val enc = "mlkem768x25519plus.native.0rtt.placeholder"
        val plain = Vless.NodeSettings(
            host = "enc.example.com", publicKey = "", shortIds = emptyList(), sni = "",
            transports = listOf(
                Vless.Transport("xhttp", 8443, path = "/p"),
                Vless.Transport("tcp", 443, security = "none", encryption = enc),
            ),
        )
        // The XHTTP transport is still Reality, so the node keeps its Reality fields; the TCP one does not use them.
        val node = plain.copy(publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = "enc.example.com")
        assertNull(node.problem())
        val params = node.params(uuid)
        assertEquals(listOf("tcp", "xhttp"), VlessLocations.ordered(params.variants).map { it.transport })
        val v = params.variants.single { it.security == "none" }
        assertEquals(enc, v.encryption)
        assertEquals("", v.pbk)
        assertEquals("xtls-rprx-vision", v.flow)
        val link = Vless.link(uuid, v, "Enc")
        assertEquals("vless://$uuid@enc.example.com:443?encryption=$enc&security=none&type=tcp&flow=xtls-rprx-vision#Enc", link)
        assertFalse("pbk=" in link || "sid=" in link || "sni=" in link || "fp=" in link)

        val o = XrayConfigs.outbound("proxy", uuid, v)
        val user = o["settings"]!!.jsonObject.arr("vnext").single().arr("users").single()
        assertEquals(enc, user.str("encryption"))
        assertEquals("xtls-rprx-vision", user.str("flow"))
        val ss = o["streamSettings"]!!.jsonObject
        assertEquals("none", ss.str("security"))
        assertEquals("tcp", ss.str("network"))
        assertFalse("realitySettings" in ss)

        val reality = XrayConfigs.outbound("proxy", uuid, settings("nl.example.com").params(uuid).variants.first())
        val realityUser = reality["settings"]!!.jsonObject.arr("vnext").single().arr("users").single()
        assertEquals("none", realityUser.str("encryption"))
        assertEquals(pbk, reality["streamSettings"]!!.jsonObject["realitySettings"]!!.jsonObject.str("publicKey"))

        val encLoc = VlessLocation("e", "Encrypted", "FI", params)
        val nl = VlessLocation("n", "NL", "NL", settings("nl.example.com").params(uuid))
        val box = VlessSubscription.singBox(listOf(encLoc, nl))
        assertFalse(enc in box)
        assertFalse("enc.example.com" in box)
        assertTrue("nl.example.com" in box)
        assertFalse(VlessSubscription.hasSingBoxGroups(listOf(encLoc.copy(params = plain.copy(transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = enc))).params(uuid)))))

        val clash = VlessSubscription.clash(listOf(encLoc, nl))
        val encBlock = clash.substringAfter("server: \"enc.example.com\"").substringBefore("server: \"nl.example.com\"")
        assertTrue("tls: false" in encBlock, encBlock)
        assertTrue("encryption: \"$enc\"" in encBlock, encBlock)
        assertTrue("flow: \"xtls-rprx-vision\"" in encBlock, encBlock)
        assertFalse("reality-opts" in encBlock)
        assertFalse("servername" in encBlock)
        val nlBlock = clash.substringAfter("server: \"nl.example.com\"").substringBefore("proxy-groups:")
        assertTrue("tls: true" in nlBlock, nlBlock)
        assertTrue("reality-opts:" in nlBlock)
        assertFalse("encryption:" in nlBlock)

        val exit = XrayBalancer.fragment(
            listOf("vision"), uuid,
            listOf(XrayBalancer.Exit("e", node), XrayBalancer.Exit("n", settings("nl.example.com"))),
        )
        val outs = exit.arr("outbounds").dropLast(1)
        val encOut = outs.single { it.str("tag").endsWith("e") }
        assertEquals("none", encOut["streamSettings"]!!.jsonObject.str("security"))
        assertFalse("realitySettings" in encOut["streamSettings"]!!.jsonObject)
        assertEquals(enc, encOut["settings"]!!.jsonObject.arr("vnext").single().arr("users").single().str("encryption"))
        val nlOut = outs.single { it.str("tag").endsWith("n") }
        assertEquals("reality", nlOut["streamSettings"]!!.jsonObject.str("security"))
        assertEquals(pbk, nlOut["streamSettings"]!!.jsonObject["realitySettings"]!!.jsonObject.str("publicKey"))
    }

    @Test fun `finalmask is in the link and the xray outbound and left out of clash`() {
        val uuid = "6286d380-3d9c-4118-b62e-8b761a279e20"
        val enc = "mlkem768x25519plus.native.0rtt.placeholder"
        val fm = Json.parseToJsonElement(
            """{"tcp":[{"type":"header-custom","settings":{"clients":[[{"delay":0,"type":"hex","packet":"101800044d51545404020000000c"},{"delay":0,"type":"array","rand":12,"randRange":"97-122"}]],"servers":[[{"delay":0,"type":"hex","packet":"20020000"}]]}}]}""",
        ).jsonObject
        val masked = Vless.NodeSettings(
            host = "mask.example.com", publicKey = "", shortIds = emptyList(), sni = "",
            transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = enc, finalmask = fm)),
        )
        assertNull(masked.problem())
        val v = masked.params(uuid).variants.single()
        val link = Vless.link(uuid, v, "Mask")
        assertTrue(link.contains("fm=${Vless.encode(fm.toString())}"), link)
        assertFalse("pbk=" in link)

        val ss = XrayConfigs.outbound("proxy", uuid, v)["streamSettings"]!!.jsonObject
        assertEquals(fm, ss["finalmask"]!!.jsonObject)
        assertEquals("none", ss.str("security"))
        assertEquals("tcp", ss.str("network"))
        assertFalse("realitySettings" in ss)
        assertFalse("finalmask" in XrayConfigs.outbound("proxy", uuid, settings("nl.example.com").params(uuid).variants.first())["streamSettings"]!!.jsonObject)

        val maskLoc = VlessLocation("m", "Mask", "FI", masked.params(uuid))
        val nl = VlessLocation("n", "NL", "NL", settings("nl.example.com").params(uuid))
        val clash = VlessSubscription.clash(listOf(maskLoc, nl))
        assertFalse("mask.example.com" in clash, clash)
        assertTrue("nl.example.com" in clash)
        assertFalse("finalmask" in clash)
        assertFalse(VlessSubscription.hasClashGroups(listOf(maskLoc)))
        assertTrue(VlessSubscription.hasClashGroups(listOf(nl, maskLoc)))
        // sing-box already drops VLESS Encryption, so the masked transport is not there either.
        val box = VlessSubscription.singBox(listOf(maskLoc, nl))
        assertFalse("mask.example.com" in box)
        assertTrue("nl.example.com" in box)

        val frag = XrayBalancer.fragment(listOf("vision"), uuid, listOf(XrayBalancer.Exit("m", masked), XrayBalancer.Exit("n", settings("nl.example.com"))))
        val outs = frag.arr("outbounds").dropLast(1)
        assertEquals(fm, outs.single { it.str("tag").endsWith("m") }["streamSettings"]!!.jsonObject["finalmask"]!!.jsonObject)
        assertFalse("finalmask" in outs.single { it.str("tag").endsWith("n") }["streamSettings"]!!.jsonObject)
    }
}
