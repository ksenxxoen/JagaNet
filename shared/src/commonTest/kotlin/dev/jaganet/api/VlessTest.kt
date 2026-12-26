package dev.jaganet.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VlessTest {
    private val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
    private val uuid = "6286d380-3d9c-4118-b62e-8b761a279e20"
    private val node = Vless.NodeSettings(
        host = "entry1.example.com", publicKey = pbk, shortIds = listOf("a1b2c3d4", ""), sni = "www.example.com",
        transports = listOf(Vless.Transport("tcp", 443), Vless.Transport("xhttp", 8443, path = "/s3cr3t/x")),
    )

    @Test fun paramsListTransportsInOrder() {
        val p = node.params(uuid)
        assertEquals(uuid, p.uuid)
        assertEquals(listOf("tcp", "xhttp"), p.variants.map { it.transport })
        val (vision, xhttp) = p.variants
        assertEquals(Vless.Variant("tcp", "entry1.example.com", 443, "xtls-rprx-vision", "reality", "www.example.com", pbk, "a1b2c3d4", "firefox"), vision)
        assertEquals("", xhttp.flow)
        assertEquals("/s3cr3t/x", xhttp.path)
        assertEquals("auto", xhttp.mode)
        assertEquals(listOf("vision", "xhttp"), node.transports.map { it.tag })
    }

    @Test fun visionLinkExactFormat() {
        val v = node.params(uuid).variants[0]
        assertEquals(
            "vless://6286d380-3d9c-4118-b62e-8b761a279e20@entry1.example.com:443?encryption=none&security=reality" +
                "&pbk=_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0&sid=a1b2c3d4&sni=www.example.com&fp=firefox" +
                "&type=tcp&flow=xtls-rprx-vision#Boop%20%D0%A4%D0%B8%D0%BD%D0%BB%D1%8F%D0%BD%D0%B4%D0%B8%D1%8F%20%231",
            Vless.link(uuid, v, "Boop Финляндия #1"),
        )
    }

    @Test fun xhttpLinkHasPathAndMode() {
        val v = node.params(uuid).variants[1]
        assertEquals(
            "vless://6286d380-3d9c-4118-b62e-8b761a279e20@entry1.example.com:8443?encryption=none&security=reality" +
                "&pbk=_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0&sid=a1b2c3d4&sni=www.example.com&fp=firefox" +
                "&type=xhttp&path=%2Fs3cr3t%2Fx&mode=auto#RU-FI",
            Vless.link(uuid, v, "RU-FI"),
        )
    }

    @Test fun linksNameTransportsAndBracketIpv6() {
        val p = node.copy(host = "2001:db8::1").params(uuid)
        val links = Vless.links(p, "Boop")
        assertEquals(2, links.size)
        assertEquals(true, links[0].startsWith("vless://$uuid@[2001:db8::1]:443?"))
        assertEquals(true, links[0].endsWith("#Boop%20TCP"))
        assertEquals(true, links[1].endsWith("#Boop%20XHTTP"))
    }

    @Test fun settingsAreChecked() {
        assertNull(node.problem())
        assertEquals("publicKey", node.copy(publicKey = "short").problem())
        assertEquals("shortIds", node.copy(shortIds = listOf("ABC")).problem())
        assertEquals("shortIds", node.copy(shortIds = emptyList()).problem())
        assertEquals("host", node.copy(host = "bad host").problem())
        assertEquals("transports", node.copy(transports = emptyList()).problem())
        assertEquals("transports.path", node.copy(transports = listOf(Vless.Transport("xhttp", 8443))).problem())
        assertEquals("transports.type", node.copy(transports = listOf(Vless.Transport("grpc", 443))).problem())
        assertEquals("transports.tag", node.copy(transports = listOf(Vless.Transport("tcp", 443), Vless.Transport("tcp", 444))).problem())
        assertEquals("transports.mode", node.copy(transports = listOf(Vless.Transport("xhttp", 8443, path = "/a", mode = "fast"))).problem())
    }

    @Test fun nodeSettingsFromJson() {
        val s = Protocols.json.decodeFromString(
            Vless.NodeSettings.serializer(),
            """{"host":"entry1.example.com","publicKey":"$pbk","shortIds":["a1"],"sni":"entry1.example.com",
               "transports":[{"type":"tcp","port":443},{"type":"xhttp","port":8443,"path":"/p","mode":"packet-up"}],
               "privateKey":"never-kept","endpoint":"entry1.example.com:443"}""",
        )
        assertEquals("firefox", s.fingerprint)
        assertEquals(Vless.Transport("tcp", 443, "vision", "xtls-rprx-vision"), s.transports[0])
        assertEquals("xhttp", s.transports[1].tag)
        assertEquals("reality", s.transports[0].security)
        assertEquals("none", s.transports[0].encryption)
        assertEquals(false, "never-kept" in Protocols.encode(s).toString())
    }

    @Test fun encryptionWithoutTlsOmitsRealityKeys() {
        val enc = "mlkem768x25519plus.native.0rtt.placeholder"
        val plain = Vless.NodeSettings(
            host = "enc.example.com", publicKey = "", shortIds = emptyList(), sni = "",
            transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = enc)),
        )
        assertNull(plain.problem())
        assertNull(plain.copy(transports = listOf(Vless.Transport("tcp", 1883, security = "none", encryption = "x25519.placeholder"))).problem())
        val v = plain.params(uuid).variants.single()
        assertEquals("none", v.security)
        assertEquals(enc, v.encryption)
        assertEquals("xtls-rprx-vision", v.flow)
        assertEquals("", v.pbk)
        assertEquals("", v.sid)
        assertEquals("", v.sni)
        assertEquals("", v.fp)
        assertEquals(
            "vless://$uuid@enc.example.com:443?encryption=$enc&security=none&type=tcp&flow=xtls-rprx-vision#Enc",
            Vless.link(uuid, v, "Enc"),
        )
    }

    @Test fun encryptionTransportIsChecked() {
        val enc = "mlkem768x25519plus.native.0rtt.placeholder"
        val plain = Vless.NodeSettings(
            host = "enc.example.com", publicKey = "", shortIds = emptyList(), sni = "",
            transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = enc)),
        )
        assertEquals("transports.encryption", plain.copy(transports = listOf(Vless.Transport("tcp", 443, security = "none"))).problem())
        assertEquals("transports.encryption", plain.copy(transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = "none"))).problem())
        assertEquals("transports.encryption", plain.copy(transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = "mlkem768x25519plus."))).problem())
        assertEquals("transports.type", plain.copy(transports = listOf(Vless.Transport("xhttp", 8443, path = "/p", security = "none", encryption = enc))).problem())
        assertEquals("transports.security", node.copy(transports = listOf(Vless.Transport("tcp", 443, security = "tls"))).problem())
        assertEquals("transports.encryption", node.copy(transports = listOf(Vless.Transport("tcp", 443, encryption = enc))).problem())
        assertEquals("publicKey", plain.copy(publicKey = "", transports = listOf(Vless.Transport("tcp", 443))).problem())
    }

    @Test fun finalmaskIsAJsonObjectAndOnlyWithoutTls() {
        val enc = "mlkem768x25519plus.native.0rtt.placeholder"
        val fm = Json.parseToJsonElement(
            """{"tcp":[{"type":"header-custom","settings":{"clients":[[{"delay":0,"type":"hex","packet":"101800044d51545404020000000c"},{"delay":0,"type":"array","rand":12,"randRange":"97-122"}]],"servers":[[{"delay":0,"type":"hex","packet":"20020000"}]]}}]}""",
        ).jsonObject
        val plain = Vless.NodeSettings(
            host = "enc.example.com", publicKey = "", shortIds = emptyList(), sni = "",
            transports = listOf(Vless.Transport("tcp", 443, security = "none", encryption = enc, finalmask = fm)),
        )
        assertNull(plain.problem())
        val v = plain.params(uuid).variants.single()
        assertEquals(fm, v.finalmask)
        assertEquals(
            "vless://$uuid@enc.example.com:443?encryption=$enc&security=none&type=tcp&flow=xtls-rprx-vision&fm=${Vless.encode(fm.toString())}#Enc",
            Vless.link(uuid, v, "Enc"),
        )
        assertTrue("fm=" !in Vless.link(uuid, v.copy(finalmask = null), "Enc"))
        // Stored as the object, not a string, and read back the same.
        assertEquals(fm, Protocols.decode<Vless.NodeSettings>(Protocols.encode(plain)).transports.single().finalmask)
        assertEquals("transports.finalmask", node.copy(transports = listOf(Vless.Transport("tcp", 443, finalmask = fm))).problem())
        val base = """{"host":"enc.example.com","publicKey":"","shortIds":[],"sni":"","transports":[{"type":"tcp","port":443,"security":"none","encryption":"$enc","finalmask":%s}]}"""
        assertFails { Protocols.json.decodeFromString(Vless.NodeSettings.serializer(), base.format("[]")) }
        assertFails { Protocols.json.decodeFromString(Vless.NodeSettings.serializer(), base.format("\"nope\"")) }
        assertFails { Protocols.json.decodeFromString(Vless.NodeSettings.serializer(), base.format("1")) }
    }
}
