package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Vless
import dev.jaganet.server.services.GeoFiles
import dev.jaganet.server.services.HomeCidrs
import dev.jaganet.server.services.geoMirror
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.SubscriptionOptions
import dev.jaganet.server.services.VlessSubscription
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Geo file serving, the checksummed refresh, and which mirror a subscription names. */
class GeoFilesTest {
    private val home = "https://home.example/geo/"
    private val other = "https://other.example/geo/"
    private val v4 = "192.0.2.0/24"
    private val inside = "192.0.2.10"
    private val outside = "198.51.100.10"
    private val v6 = "2001:db8:1::/48"
    private val inside6 = "2001:db8:1::20"
    private val outside6 = "2001:db8:2::1"

    private fun tempDir() = kotlin.io.path.createTempDirectory("geo").toFile()
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun sumText(name: String, bytes: ByteArray) = "${sha(bytes)}  $name\n".toByteArray()

    private fun profile(header: String): JsonObject =
        Json.parseToJsonElement(String(Base64.getDecoder().decode(header.removePrefix("happ://routing/onadd/")))).jsonObject

    private fun withoutGeo(o: JsonObject) = JsonObject(o.filterKeys { it !in setOf("Geoipurl", "Geositeurl", "LastUpdated") })

    // ---- mirror choice and LastUpdated ----

    @Test fun `no mirror URLs leave the Happ profile and the v2RayTun routing unchanged`() {
        val baseline = VlessSubscription.happRouting(SubscriptionOptions())
        assertNotNullRouting(baseline)
        val empty = SubscriptionOptions.load(mapOf(
            "VLESS_SUB_GEO_URL_HOME" to "",
            "VLESS_SUB_GEO_URL_OTHER" to "  ",
            "GEO_FILES_DIR" to "",
            "GEO_FILES_SOURCE_URL" to "",
            "GEO_HOME_CIDRS_FILE" to "",
        ))
        assertNull(empty.geoUrlHome)
        assertNull(empty.geoUrlOther)
        assertNull(empty.geoFilesDir)
        assertNull(empty.geoMirror(true))
        assertNull(SubscriptionOptions().geoMirror(false))
        assertEquals(baseline, VlessSubscription.happRouting(empty))
        assertEquals(baseline, VlessSubscription.happRouting(SubscriptionOptions.load(emptyMap())))
        val keys = profile(baseline!!).keys
        assertFalse("Geoipurl" in keys || "Geositeurl" in keys || "LastUpdated" in keys)
        val tun = VlessSubscription.v2rayTunRouting(SubscriptionOptions())
        assertEquals(tun, VlessSubscription.routingHeader("v2RayTun/5.23.74", empty, empty.geoMirror(true)))
        assertEquals(tun, VlessSubscription.routingHeader("v2RayTun/5.23.74", SubscriptionOptions(), null))
    }

    @Test fun `home, other, a single URL, and IPv6`() {
        val both = SubscriptionOptions(geoUrlHome = home, geoUrlOther = other)
        assertEquals(home + "geoip.dat", both.geoMirror(true)!!.geoipUrl)
        assertEquals(home + "geosite.dat", both.geoMirror(true)!!.geositeUrl)
        assertEquals(other + "geoip.dat", both.geoMirror(false)!!.geoipUrl)
        assertNotEquals(both.geoMirror(true)!!.lastUpdated, both.geoMirror(false)!!.lastUpdated)

        val onlyHome = SubscriptionOptions(geoUrlHome = home)
        assertEquals(home + "geoip.dat", onlyHome.geoMirror(true)!!.geoipUrl)
        assertEquals(home + "geoip.dat", onlyHome.geoMirror(false)!!.geoipUrl)
        val onlyOther = SubscriptionOptions(geoUrlOther = "https://other.example/geo")
        assertEquals(other + "geosite.dat", onlyOther.geoMirror(true)!!.geositeUrl)
        assertEquals(other + "geosite.dat", onlyOther.geoMirror(false)!!.geositeUrl)

        val loaded = SubscriptionOptions.load(mapOf(
            "VLESS_SUB_GEO_URL_HOME" to "https://home.example/geo",
            "VLESS_SUB_GEO_URL_OTHER" to other,
        ))
        assertEquals(home, loaded.geoUrlHome)
        assertEquals(other, loaded.geoUrlOther)
        assertFailsWith<IllegalArgumentException> { SubscriptionOptions.load(mapOf("VLESS_SUB_GEO_URL_HOME" to "not a url")) }
        assertFailsWith<IllegalArgumentException> { SubscriptionOptions.load(mapOf("GEO_FILES_SOURCE_URL" to "ftp://files.example/geo/")) }

        val dir = tempDir()
        val list = File(dir, "cidrs.txt")
        list.writeText("# comment\n\n$v4\n$v6\n203.0.113.5\nnot-a-cidr\n")
        val cidrs = HomeCidrs(list)
        assertTrue(cidrs.matches(inside))
        assertTrue(cidrs.matches("::ffff:$inside"))
        assertTrue(cidrs.matches(inside6))
        assertFalse(cidrs.matches(outside))
        assertFalse(cidrs.matches(outside6))
        assertFalse(cidrs.matches("not-an-address"))
        assertFalse(cidrs.matches(null))
        assertFalse(HomeCidrs(null).matches(inside))
        assertTrue(cidrs.matches("192.0.2.11"))
        assertTrue(cidrs.matches("203.0.113.5"))
        assertFalse(cidrs.matches("203.0.113.6"))

        val opts = both.copy(geoHomeCidrsFile = list.path)
        assertEquals(home + "geoip.dat", opts.geoMirror(cidrs.matches(inside))!!.geoipUrl)
        assertEquals(other + "geoip.dat", opts.geoMirror(cidrs.matches(outside))!!.geoipUrl)
        assertEquals(home + "geoip.dat", opts.geoMirror(cidrs.matches(inside6))!!.geoipUrl)
        assertEquals(other + "geoip.dat", opts.geoMirror(cidrs.matches(outside6))!!.geoipUrl)

        // The file is read again when it changes.
        list.writeText("$outside/32\n")
        list.setLastModified(list.lastModified() + 5_000)
        assertFalse(cidrs.matches(inside))
        assertTrue(cidrs.matches(outside))

        val missing = File(dir, "later.txt")
        val later = HomeCidrs(missing)
        assertFalse(later.matches(inside))
        missing.writeText("$v4\n")
        assertTrue(later.matches(inside))
    }

    @Test fun `LastUpdated follows the served files and the chosen URLs`() {
        val dir = tempDir()
        val ip = File(dir, "geoip.dat")
        ip.writeBytes(byteArrayOf(1))
        ip.setLastModified(1_700_000_000_000)
        val site = File(dir, "geosite.dat")
        site.writeBytes(byteArrayOf(2))
        site.setLastModified(1_690_000_000_000)
        val opts = SubscriptionOptions(geoUrlHome = home, geoUrlOther = other, geoFilesDir = dir.path)
        val first = opts.geoMirror(true)!!
        assertEquals(first.lastUpdated, opts.geoMirror(true)!!.lastUpdated)
        assertTrue(first.lastUpdated >= 1_700_000_000L && first.lastUpdated < 1_700_000_000L + 1000)
        val otherStamp = opts.geoMirror(false)!!.lastUpdated
        assertNotEquals(first.lastUpdated, otherStamp)
        assertTrue(otherStamp >= 1_700_000_000L && otherStamp < 1_700_000_000L + 1000)

        val with = profile(VlessSubscription.happRouting(SubscriptionOptions(), first)!!)
        assertEquals(first.geoipUrl, with["Geoipurl"]!!.jsonPrimitive.content)
        assertEquals(first.geositeUrl, with["Geositeurl"]!!.jsonPrimitive.content)
        assertEquals(first.lastUpdated.toString(), with["LastUpdated"]!!.jsonPrimitive.content)
        assertEquals(profile(VlessSubscription.happRouting(SubscriptionOptions())!!), withoutGeo(with))
        // v2RayTun's routing object does not gain those fields.
        val tun = VlessSubscription.routingHeader("v2RayTun/1", SubscriptionOptions(), first)!!
        assertFalse("Geoipurl" in String(Base64.getDecoder().decode(tun)) || "LastUpdated" in String(Base64.getDecoder().decode(tun)))

        ip.setLastModified(1_700_086_400_000)
        val grown = opts.geoMirror(true)!!.lastUpdated
        assertTrue(grown > first.lastUpdated)
        assertTrue(grown > otherStamp)
        // No files yet: a stable value derived from the URLs, still different per mirror.
        val bare = SubscriptionOptions(geoUrlHome = home, geoUrlOther = other)
        assertEquals(bare.geoMirror(true)!!.lastUpdated, bare.geoMirror(true)!!.lastUpdated)
        assertNotEquals(bare.geoMirror(true)!!.lastUpdated, bare.geoMirror(false)!!.lastUpdated)
        assertTrue(bare.geoMirror(true)!!.lastUpdated in 1_600_000_000L until 1_700_000_000L)
    }

    // ---- refresh ----

    @Test fun `refresh replaces both files only after both checksums match`() = runBlocking {
        val dir = tempDir()
        File(dir, "geoip.dat").writeBytes("old-ip".toByteArray())
        File(dir, "geosite.dat").writeBytes("old-site".toByteArray())
        val ip = "new-ip-bytes".toByteArray()
        val site = "new-site-bytes".toByteArray()
        val good = mapOf(
            "geoip.dat" to ip,
            "geoip.dat.sha256sum" to sumText("geoip.dat", ip),
            "geosite.dat" to site,
            "geosite.dat.sha256sum" to sumText("geosite.dat", site),
        )
        var sawOldDuringDownload = false
        val refresher = GeoFiles(dir, "https://mirror.example/data") { url, dest ->
            val name = url.substringAfterLast('/')
            if (name == "geoip.dat") {
                assertEquals("old-ip", File(dir, "geoip.dat").readText())
                sawOldDuringDownload = true
            }
            Files.write(dest, good.getValue(name))
        }
        assertTrue(refresher.refresh())
        assertTrue(sawOldDuringDownload)
        assertContentEquals(ip, File(dir, "geoip.dat").readBytes())
        assertContentEquals(site, File(dir, "geosite.dat").readBytes())
        assertTrue(dir.list()!!.none { it.startsWith(".") })
        assertEquals(7L * 24 * 60 * 60 * 1000, GeoFiles.delayAfter(true))
        assertTrue(GeoFiles.delayAfter(false) < GeoFiles.delayAfter(true))

        // A bad checksum on one file keeps both previous files and drops the temps.
        val bad = GeoFiles(dir, "https://mirror.example/data/") { url, dest ->
            val name = url.substringAfterLast('/')
            val body = if (name == "geosite.dat.sha256sum") "0000000000000000000000000000000000000000000000000000000000000000  geosite.dat\n".toByteArray()
            else good.getValue(name)
            Files.write(dest, body)
        }
        assertFalse(bad.refresh())
        assertContentEquals(ip, File(dir, "geoip.dat").readBytes())
        assertContentEquals(site, File(dir, "geosite.dat").readBytes())
        assertTrue(dir.list()!!.none { it.startsWith(".") })

        // A failed download does the same.
        val down = GeoFiles(dir, "https://mirror.example/data/") { url, dest ->
            if (url.endsWith("geosite.dat")) error("HTTP 500")
            Files.write(dest, good.getValue(url.substringAfterLast('/')))
        }
        assertFalse(down.refresh())
        assertContentEquals(ip, File(dir, "geoip.dat").readBytes())
        assertContentEquals(site, File(dir, "geosite.dat").readBytes())
        assertTrue(dir.list()!!.none { it.startsWith(".") })

        assertFalse(GeoFiles(null, "https://mirror.example/data/").refresh())
        assertFalse(GeoFiles(dir, null).refresh())
    }

    @Test fun `the downloader writes a successful body and drops a failed one`() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/geoip.dat") { exchange ->
            val body = "from-http".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/missing.dat") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        server.start()
        try {
            val port = server.address.port
            val dest = kotlin.io.path.createTempFile("geo-http")
            GeoFiles.httpDownload("http://127.0.0.1:$port/geoip.dat", dest)
            assertEquals("from-http", dest.toFile().readText())
            val bad = kotlin.io.path.createTempFile("geo-http-bad")
            assertFailsWith<IllegalStateException> { GeoFiles.httpDownload("http://127.0.0.1:$port/missing.dat", bad) }
            assertFalse(bad.toFile().exists())
        } finally {
            server.stop(0)
        }
    }

    @Test fun `checksum text and an atomic rename`() {
        val bytes = "payload".toByteArray()
        val hex = sha(bytes)
        assertEquals(hex, GeoFiles.parseSha256Sum("$hex  geoip.dat\n", "geoip.dat"))
        assertEquals(hex, GeoFiles.parseSha256Sum("$hex geoip.dat\n", "geoip.dat"))
        assertEquals(hex, GeoFiles.parseSha256Sum("${hex.uppercase()} *geoip.dat\n", "geoip.dat"))
        assertEquals(hex, GeoFiles.parseSha256Sum("# note\n$hex\n", "geoip.dat"))
        assertNull(GeoFiles.parseSha256Sum("$hex  other.dat\n", "geoip.dat"))
        assertNull(GeoFiles.parseSha256Sum("not-a-hash  geoip.dat\n", "geoip.dat"))

        val dir = tempDir()
        val dest = File(dir, "geoip.dat")
        dest.writeBytes("old".toByteArray())
        val tmp = File(dir, ".geoip.dat.part")
        tmp.writeBytes(bytes)
        GeoFiles.publish(tmp, dest)
        assertContentEquals(bytes, dest.readBytes())
        assertFalse(tmp.exists())
    }

    // ---- HTTP ----

    @Test fun `geo routes stream the files and 404 when a file or the directory is missing`() {
        val dir = tempDir()
        val ip = ByteArray(256 * 1024) { it.toByte() }
        val site = "site-bytes".toByteArray()
        File(dir, "geoip.dat").writeBytes(ip)
        val siteFile = File(dir, "geosite.dat")
        siteFile.writeBytes(site)
        val outside = File(dir.parentFile, "secret-${dir.name}.bin")
        outside.writeText("secret")
        harness(mapOf("GEO_FILES_DIR" to dir.path)) {
            val c = b.createClient {}
            val got = c.get("/geo/geoip.dat")
            assertEquals(HttpStatusCode.OK, got.status)
            assertContentEquals(ip, got.readRawBytes())
            assertEquals(ip.size.toString(), got.headers[HttpHeaders.ContentLength])
            assertTrue(got.headers[HttpHeaders.ContentType]!!.startsWith("application/octet-stream"))
            assertEquals(GeoFiles.etag(File(dir, "geoip.dat")), got.headers[HttpHeaders.ETag])
            assertEquals(GeoFiles.httpDate(File(dir, "geoip.dat").lastModified()), got.headers[HttpHeaders.LastModified])
            assertEquals(GeoFiles.CACHE_CONTROL, got.headers[HttpHeaders.CacheControl])
            val siteRes = c.get("/geo/geosite.dat")
            assertContentEquals(site, siteRes.readRawBytes())
            val etag = siteRes.headers[HttpHeaders.ETag]
            siteFile.writeBytes("changed".toByteArray())
            siteFile.setLastModified(siteFile.lastModified() + 10_000)
            assertNotEquals(etag, c.get("/geo/geosite.dat").headers[HttpHeaders.ETag])
            siteFile.delete()
            assertEquals(HttpStatusCode.NotFound, c.get("/geo/geosite.dat").status)
            assertEquals(HttpStatusCode.OK, c.get("/geo/geoip.dat").status)
            for (p in listOf("/geo/other.dat", "/geo/geoip.dat.bak", "/geo/")) {
                assertEquals(HttpStatusCode.NotFound, c.get(p).status, p)
            }
            File(dir, "geoip.dat").delete()
            Files.createSymbolicLink(File(dir, "geoip.dat").toPath(), outside.toPath())
            val linked = c.get("/geo/geoip.dat")
            assertEquals(HttpStatusCode.NotFound, linked.status)
            assertFalse(linked.bodyAsText().contains("secret"))
        }
        harness {
            val c = b.createClient {}
            assertEquals(HttpStatusCode.NotFound, c.get("/geo/geoip.dat").status)
            assertEquals(HttpStatusCode.NotFound, c.get("/geo/geosite.dat").status)
        }
        outside.delete()
    }

    private val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"

    private suspend fun Harness.node(cc: String, host: String) {
        val res = services.nodes.create(NodeReq("VLESS $cc", "City", cc, maxPeers = 100, protocol = "vless", vless = Vless.NodeSettings(
            host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host,
            transports = listOf(Vless.Transport("tcp", 443)),
        )))
        val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.20", protocol = "vless"))
    }

    private suspend fun Harness.token(): String {
        node("FI", "fi.example.com")
        val u = signIn("geo@example.com")
        services.vlessKeys.sync()
        return ctx.db.run { it.one("SELECT link_token FROM vless_keys WHERE user_id=?::uuid", u.session.user.id)!!.str("link_token") }
    }

    private suspend fun Harness.sub(token: String, ua: String, ip: String? = null): HttpResponse =
        b.createClient {}.get("/k/$token/vless") {
            header(HttpHeaders.UserAgent, ua)
            if (ip != null) header("X-Forwarded-For", ip)
        }

    @Test fun `the subscription picks a mirror from the client address`() {
        val dir = tempDir()
        val ipFile = File(dir, "geoip.dat")
        ipFile.writeBytes(byteArrayOf(1))
        assertTrue(ipFile.setLastModified(1_700_000_000_000))
        val siteFile = File(dir, "geosite.dat")
        siteFile.writeBytes(byteArrayOf(2))
        assertTrue(siteFile.setLastModified(1_690_000_000_000))
        val cidrs = File(dir, "home.cidrs")
        cidrs.writeText("$v4\n$v6\n")
        harness(mapOf(
            "PUBLIC_URL" to "https://boop.example",
            "VLESS_SUB_GEO_URL_HOME" to home,
            "VLESS_SUB_GEO_URL_OTHER" to other,
            "GEO_FILES_DIR" to dir.path,
            "GEO_HOME_CIDRS_FILE" to cidrs.path,
        )) {
            val token = token()
            suspend fun happ(ip: String?) = profile(sub(token, "Happ/3.7.0", ip).headers["routing"]!!)
            assertEquals(home + "geoip.dat", happ(inside)["Geoipurl"]!!.jsonPrimitive.content)
            assertEquals(home + "geosite.dat", happ(inside)["Geositeurl"]!!.jsonPrimitive.content)
            assertEquals(other + "geoip.dat", happ(outside)["Geoipurl"]!!.jsonPrimitive.content)
            assertEquals(home + "geoip.dat", happ(inside6)["Geoipurl"]!!.jsonPrimitive.content)
            assertEquals(other + "geoip.dat", happ(outside6)["Geoipurl"]!!.jsonPrimitive.content)
            // The first hop is the client; the test peer address is not in the list.
            assertEquals(other + "geoip.dat", happ("$outside, $inside")["Geoipurl"]!!.jsonPrimitive.content)
            assertEquals(other + "geoip.dat", happ(null)["Geoipurl"]!!.jsonPrimitive.content)
            val before = happ(inside)["LastUpdated"]!!.jsonPrimitive.content.toLong()
            assertTrue(ipFile.setLastModified(1_700_086_400_000))
            val after = happ(inside)["LastUpdated"]!!.jsonPrimitive.content.toLong()
            assertTrue(after > before)

            val tun = sub(token, "v2RayTun/5.26.83", inside)
            assertEquals(home + "geoip.dat", tun.headers["geoipurl"])
            assertEquals(home + "geosite.dat", tun.headers["geositeurl"])
            val routing = String(Base64.getDecoder().decode(tun.headers["routing"]!!))
            assertFalse("Geoipurl" in routing || "geoipurl" in routing || "LastUpdated" in routing)
            val tunOther = sub(token, "v2RayTun/5.26.83", outside)
            assertEquals(other + "geoip.dat", tunOther.headers["geoipurl"])
            assertNull(sub(token, "v2rayNG/1.10", inside).headers["geoipurl"])
            assertNull(sub(token, "v2rayNG/1.10", inside).headers["routing"])
        }
    }

    @Test fun `without the URL settings the subscription headers stay as they were`() = harness(mapOf("PUBLIC_URL" to "https://boop.example")) {
        val token = token()
        val happ = sub(token, "Happ/3.7.0", inside)
        val body = profile(happ.headers["routing"]!!)
        assertFalse("Geoipurl" in body || "Geositeurl" in body || "LastUpdated" in body)
        assertEquals(VlessSubscription.happRouting(cfg.vlessSub), happ.headers["routing"])
        val tun = sub(token, "v2RayTun/5.26.83", inside)
        assertNull(tun.headers["geoipurl"])
        assertNull(tun.headers["geositeurl"])
        assertEquals(VlessSubscription.v2rayTunRouting(cfg.vlessSub), tun.headers["routing"])
    }

    private fun assertNotNullRouting(value: String?) {
        kotlin.test.assertNotNull(value)
    }
}
