package dev.jaganet.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Typed shapes of the protocol-specific JSON objects. Adding a protocol =
 * an object here + a server driver + a device engine backend. Nothing else changes.
 */
object Protocols {
    const val AMNEZIAWG = "amneziawg"
    const val WIREGUARD = "wireguard"
    /** VLESS+Reality on Xray-core: see [Vless]. */
    const val VLESS = "vless"

    /**
     * Protocols an app gets in GET /servers only when it names them in `supportedProtocols`.
     * Apps from before VLESS don't send that parameter, so they never see a node they can't use.
     */
    val OPT_IN = setOf(VLESS)

    /** Ids are lower-case slugs so custom protocols ("jaga-stealth", …) fit in. */
    val ID = Regex("^[a-z][a-z0-9-]{1,31}$")

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    inline fun <reified T> encode(value: T): JsonObject = json.encodeToJsonElement(value).jsonObject
    inline fun <reified T> decode(obj: JsonObject): T = json.decodeFromJsonElement(obj)
}

object WireGuard {
    private val KEY = Regex("^[A-Za-z0-9+/]{43}=$")
    fun isKey(s: String) = KEY.matches(s)

    /** Sent by the device. The private key is generated and kept on the device. */
    @Serializable
    data class ClientParams(val publicKey: String) {
        init { require(isKey(publicKey)) { "invalid WireGuard public key" } }
    }

    /** Returned in TunnelConfig.params. */
    @Serializable
    data class ServerParams(
        val serverPublicKey: String,
        val endpoint: String,
        val allowedIps: List<String>,
        val persistentKeepalive: Int,
    )
}

/**
 * AmneziaWG (https://github.com/amnezia-vpn/amneziawg-go): WireGuard with traffic
 * protection — junk packets, padded messages, custom headers, signature packets
 * and (AWG 3+) header protection — for commercial VPN reliability and network
 * compatibility. Same keys and handshake as WireGuard, so the device sends the
 * same ClientParams.
 */
object AmneziaWG {
    /**
     * Obfuscation settings in awg-quick `[Interface]` key form, passed through
     * verbatim so new AWG versions need no app update.
     * Server-side keys (must equal the node's): S1–S4, H1–H4, HeaderProtectionKey.
     * Client-side keys (the node suggests values): Jc, Jmin, Jmax, I1–I5, timings, padding.
     */
    val SERVER_SIDE = setOf("S1", "S2", "S3", "S4", "H1", "H2", "H3", "H4", "HeaderProtectionKey")
    val CLIENT_SIDE = setOf(
        "Jc", "Jmin", "Jmax", "I1", "I2", "I3", "I4", "I5",
        "ContentPaddingAddition", "RekeyAfterTime", "RekeyTimeout", "RejectAfterTime",
        "KeepaliveTimeout", "MaxHandshakeAttempts", "RandomTrailers", "DisableCookies",
    )
    val KEYS = SERVER_SIDE + CLIENT_SIDE
    private val OPTIONAL_ZERO = setOf("S3", "S4")

    /** Returned in TunnelConfig.params. */
    @Serializable
    data class ServerParams(
        val serverPublicKey: String,
        val endpoint: String,
        val allowedIps: List<String>,
        val persistentKeepalive: Int,
        val obfuscation: Map<String, String>,
    ) {
        init {
            val unknown = obfuscation.keys - KEYS
            require(unknown.isEmpty()) { "unknown AmneziaWG keys: $unknown" }
            require(obfuscation.values.none { '\n' in it }) { "AmneziaWG values must be single-line" }
        }
    }

    /**
     * awg-quick config text for the device. Engines that take a config file
     * (amneziawg-android, amneziawg-apple) parse this directly.
     */
    fun quickConfig(privateKey: String, address: String, dns: List<String>, mtu: Int, p: ServerParams, extraInterfaceLines: List<String> = emptyList()): String =
        buildString {
            appendLine("[Interface]")
            appendLine("PrivateKey = $privateKey")
            appendLine("Address = $address")
            if (dns.isNotEmpty()) appendLine("DNS = ${dns.joinToString(", ")}")
            appendLine("MTU = $mtu")
            // Empty values and zero S3/S4 (the defaults) are left out: older AmneziaWG apps don't know those keys.
            KEYS.filter { k -> p.obfuscation[k].let { v -> !v.isNullOrBlank() && !(k in OPTIONAL_ZERO && v.trim() == "0") } }
                .forEach { appendLine("$it = ${p.obfuscation[it]}") }
            extraInterfaceLines.forEach { appendLine(it) }
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = ${p.serverPublicKey}")
            appendLine("Endpoint = ${p.endpoint}")
            appendLine("AllowedIPs = ${p.allowedIps.joinToString(", ")}")
            appendLine("PersistentKeepalive = ${p.persistentKeepalive}")
        }
}

/**
 * VLESS+Reality on [Xray-core](https://github.com/XTLS/Xray-core). Proxy traffic is encapsulated
 * inside standard HTTPS (Reality on TCP, or XHTTP) for commercial VPN reliability, network
 * compatibility and corporate tunnels. The device has no key of its own: the server makes a
 * UUID v4 per device (the Xray user id, and its `email` on the node), so `clientParams` is an
 * empty object. A node offers one or more transports (Vision on TCP 443, XHTTP on 8443, …);
 * the app tries [ServerParams.variants] in order and keeps the first that connects. The node's
 * Reality private key never leaves the node: the panel keeps only the public key and the short
 * ids. Format and examples: docs/ARCHITECTURE.md, "VLESS+Reality".
 *
 * `TunnelConfig.params` for `protocol = "vless"`:
 * ```json
 * {
 *   "uuid": "6f1c…",
 *   "variants": [
 *     {"transport": "tcp", "host": "entry1.example.com", "port": 443, "flow": "xtls-rprx-vision",
 *      "security": "reality", "sni": "entry1.example.com", "pbk": "<public key>", "sid": "a1b2c3d4", "fp": "firefox"},
 *     {"transport": "xhttp", "host": "entry1.example.com", "port": 8443, "flow": "",
 *      "security": "reality", "sni": "entry1.example.com", "pbk": "<public key>", "sid": "a1b2c3d4", "fp": "firefox",
 *      "path": "/secret", "mode": "auto"}
 *   ]
 * }
 * ```
 * Field names are those of the standard `vless://` share link ([link] makes one per variant).
 * TunnelConfig.address, mtu and dns mean nothing to VLESS; the apps ignore them.
 */
object Vless {
    const val FLOW_VISION = "xtls-rprx-vision"
    /** Transport ids, as in a share link's `type`. */
    const val TCP = "tcp"
    const val XHTTP = "xhttp"
    val TRANSPORTS = setOf(TCP, XHTTP)
    val FLOWS = setOf("", FLOW_VISION)
    val XHTTP_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")
    /** Stream security of a transport: Reality, or none (VLESS Encryption, no TLS). */
    val SECURITIES = setOf("reality", "none")

    private val HOST = Regex("^(?=.{1,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)*[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
    private val IPV6 = Regex("^[0-9A-Fa-f:.]{2,45}$")
    /** x25519 public key, base64url without padding: what `xray x25519` prints as the public key ("Password"). */
    private val PUBLIC_KEY = Regex("^[A-Za-z0-9_-]{43}$")
    /** Reality short id: 0 to 16 hex digits, an even number of them. */
    private val SHORT_ID = Regex("^([0-9a-f]{2}){0,8}$")
    private val TAG = Regex("^[A-Za-z0-9_.-]{1,32}$")
    private val FINGERPRINT = Regex("^[a-z0-9]{1,20}$")
    private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    fun isHost(s: String) = HOST.matches(s) || (':' in s && IPV6.matches(s))
    fun isUuid(s: String) = UUID.matches(s)

    /**
     * One Xray inbound of the node, in the order the apps try them.
     * [tag] is the inbound's tag in the node's Xray config: the agent adds users there.
     * [flow] defaults to Vision on TCP and to none on XHTTP. [host] overrides the node's host.
     */
    @Serializable
    data class Transport(
        val type: String,
        val port: Int,
        val tag: String = if (type == TCP) "vision" else type,
        val flow: String = if (type == TCP) FLOW_VISION else "",
        val path: String? = null,
        val mode: String? = null,
        val host: String? = null,
        /** XHTTP only: client-side tuning ([XhttpTuning]) the subscriptions carry; null = the clients' defaults, nothing added. */
        val xhttp: XhttpTuning? = null,
        /**
         * "reality" (the default) or "none". "none" is VLESS Encryption with no TLS and no Reality:
         * TCP only, and [encryption] is the client string (the server decryption stays on the node).
         */
        val security: String = "reality",
        /**
         * Client `encryption`. "none" with Reality. With [security] "none", the string from the node's
         * `xray vlessenc` (it starts with `mlkem768x25519plus.` or `x25519.`).
         */
        val encryption: String = "none",
        /**
         * Xray `finalmask`: the object stored under `streamSettings.finalmask` and sent as the share
         * link's `fm` (compact JSON). Kept as given. Only with [security] `"none"`; null when unset.
         */
        val finalmask: JsonObject? = null,
    )

    /** An xmux block of [XhttpTuning]; every part is a number or a `from-to` range, as Xray reads it. */
    @Serializable
    data class Xmux(
        val maxConnections: String? = null,
        val maxConcurrency: String? = null,
        val cMaxReuseTimes: String? = null,
        val hMaxRequestTimes: String? = null,
        val hMaxReusableSecs: String? = null,
    ) {
        internal fun problem(): String? = when {
            maxConnections != null && maxConcurrency != null -> "xhttp.xmux"
            !ok(maxConnections, 1, 256) -> "xhttp.xmux.maxConnections"
            !ok(maxConcurrency, 1, 1024) -> "xhttp.xmux.maxConcurrency"
            !ok(cMaxReuseTimes, 0, 1_000_000) -> "xhttp.xmux.cMaxReuseTimes"
            !ok(hMaxRequestTimes, 0, 1_000_000) -> "xhttp.xmux.hMaxRequestTimes"
            !ok(hMaxReusableSecs, 0, 86_400) -> "xhttp.xmux.hMaxReusableSecs"
            else -> null
        }

        internal fun orElse(base: Xmux?) = Xmux(
            maxConnections ?: base?.maxConnections.takeIf { maxConcurrency == null },
            maxConcurrency ?: base?.maxConcurrency.takeIf { maxConnections == null },
            cMaxReuseTimes ?: base?.cMaxReuseTimes, hMaxRequestTimes ?: base?.hMaxRequestTimes, hMaxReusableSecs ?: base?.hMaxReusableSecs,
        )

        internal fun toJson() = buildJsonObject {
            maxConnections?.let { put("maxConnections", it) }
            maxConcurrency?.let { put("maxConcurrency", it) }
            cMaxReuseTimes?.let { put("cMaxReuseTimes", it) }
            hMaxRequestTimes?.let { put("hMaxRequestTimes", it) }
            hMaxReusableSecs?.let { put("hMaxReusableSecs", it) }
        }

        internal val isEmpty get() = this == Xmux()
    }

    /**
     * Client-side XHTTP tuning of one transport (`xhttpSettings.extra` of Xray, `extra=` of a share
     * link). Nothing set = nothing sent: the clients keep their own defaults, as before.
     * [preset] `browser` fills what is not set with: padding 50-355 bytes, upload chunks of 150 KB
     * (`scMaxEachPostBytes`, the node's inbound accepts up to 1 MB by default), xmux over one
     * connection reused for about ten minutes (`hMaxReusableSecs` 580-666). Every field set here wins over the preset.
     * Values are numbers or `from-to` ranges in Xray's notation.
     */
    @Serializable
    data class XhttpTuning(
        val preset: String? = null,
        val xPaddingBytes: String? = null,
        val scMaxEachPostBytes: String? = null,
        val scMinPostsIntervalMs: String? = null,
        val xmux: Xmux? = null,
    ) {
        /** Null when valid, else the name of the first wrong field. */
        fun problem(): String? = when {
            preset != null && preset !in XHTTP_PRESETS -> "xhttp.preset"
            !ok(xPaddingBytes, 1, 4096) -> "xhttp.xPaddingBytes"
            !ok(scMaxEachPostBytes, 1, 10_000_000) -> "xhttp.scMaxEachPostBytes"
            !ok(scMinPostsIntervalMs, 0, 10_000) -> "xhttp.scMinPostsIntervalMs"
            else -> xmux?.problem()
        }

        /** The preset's values under this tuning's own: what the clients get. */
        fun resolved(): XhttpTuning {
            val base = if (preset == "browser") BROWSER else null
            return XhttpTuning(
                null,
                xPaddingBytes ?: base?.xPaddingBytes, scMaxEachPostBytes ?: base?.scMaxEachPostBytes,
                scMinPostsIntervalMs ?: base?.scMinPostsIntervalMs,
                (xmux ?: Xmux()).orElse(base?.xmux).takeIf { !it.isEmpty },
            )
        }

        /** The `extra` object Xray reads, in a fixed key order; empty when nothing is tuned. */
        fun extraJson(): JsonObject = buildJsonObject {
            val r = resolved()
            r.xPaddingBytes?.let { put("xPaddingBytes", it) }
            r.scMaxEachPostBytes?.let { put("scMaxEachPostBytes", it) }
            r.scMinPostsIntervalMs?.let { put("scMinPostsIntervalMs", it) }
            r.xmux?.let { put("xmux", it.toJson()) }
        }

        companion object {
            val BROWSER = XhttpTuning(
                xPaddingBytes = "50-355", scMaxEachPostBytes = "150000",
                xmux = Xmux(maxConnections = "1", cMaxReuseTimes = "0", hMaxRequestTimes = "0", hMaxReusableSecs = "580-666"),
            )
        }
    }

    /** A number or a `from-to` range inside [min]..[max] (null is fine: not set). */
    private fun ok(v: String?, min: Long, max: Long): Boolean {
        if (v == null) return true
        val m = RANGE.matchEntire(v) ?: return false
        val a = m.groupValues[1].toLongOrNull() ?: return false
        val b = m.groupValues[2].ifEmpty { m.groupValues[1] }.toLongOrNull() ?: return false
        return a in min..max && b in min..max && a <= b
    }

    private val RANGE = Regex("^(\\d{1,9})(?:-(\\d{1,9}))?$")
    val XHTTP_PRESETS = setOf("browser")

    /** A client encryption string: one of the two prefixes, then the key material, no whitespace. */
    private fun encryptionOk(s: String): Boolean {
        if (s.length > 8192 || s.any { it <= ' ' || it.code >= 0x7f }) return false
        val rest = when {
            s.startsWith("mlkem768x25519plus.") -> s.removePrefix("mlkem768x25519plus.")
            s.startsWith("x25519.") -> s.removePrefix("x25519.")
            else -> return false
        }
        return rest.isNotEmpty()
    }

    /**
     * A VLESS node's settings in the panel (`servers.protocols.vless`). The owner enters them.
     * [publicKey] is Reality's public key; a transport with `security=none` stores the client
     * encryption string instead. The Reality private key and the server decryption stay on the node.
     */
    @Serializable
    data class NodeSettings(
        /** The address the apps connect to (the cascade's entry), a host name or an IP. */
        val host: String,
        val publicKey: String,
        val shortIds: List<String>,
        /** Reality server name: one of the inbound's `serverNames`. */
        val sni: String,
        val fingerprint: String = "firefox",
        val transports: List<Transport>,
    ) {
        /** Null when valid, else the name of the first wrong field (for the owner's error message). */
        fun problem(): String? {
            // Reality keys are required only when a transport still uses Reality. An encryption-only
            // node (every transport security "none") leaves them empty; a filled one is still checked.
            val plain = transports.isNotEmpty() && transports.all { it.security == "none" }
            return when {
                !isHost(host) -> "host"
                !plain && !PUBLIC_KEY.matches(publicKey) -> "publicKey"
                plain && publicKey.isNotEmpty() && !PUBLIC_KEY.matches(publicKey) -> "publicKey"
                !plain && (shortIds.isEmpty() || shortIds.size > 16 || shortIds.any { !SHORT_ID.matches(it) }) -> "shortIds"
                plain && (shortIds.size > 16 || shortIds.any { !SHORT_ID.matches(it) }) -> "shortIds"
                !plain && !HOST.matches(sni) -> "sni"
                plain && sni.isNotEmpty() && !HOST.matches(sni) -> "sni"
                !(plain && fingerprint.isEmpty()) && !FINGERPRINT.matches(fingerprint) -> "fingerprint"
                transports.isEmpty() || transports.size > 8 -> "transports"
                transports.map { it.tag }.toSet().size != transports.size -> "transports.tag"
                else -> transports.firstNotNullOfOrNull { t -> t.problem() }
            }
        }

        private fun Transport.problem(): String? = when {
            type !in TRANSPORTS -> "transports.type"
            port !in 1..65535 -> "transports.port"
            !TAG.matches(tag) -> "transports.tag"
            flow !in FLOWS -> "transports.flow"
            security !in SECURITIES -> "transports.security"
            security == "none" && type != TCP -> "transports.type"
            security == "none" && !encryptionOk(encryption) -> "transports.encryption"
            security != "none" && encryption != "none" -> "transports.encryption"
            finalmask != null && security != "none" -> "transports.finalmask"
            host != null && !isHost(host) -> "transports.host"
            type == XHTTP && (path == null || !path.startsWith("/") || path.length > 200 || path.any { it.isWhitespace() || it == '#' || it == '?' }) -> "transports.path"
            type == XHTTP && mode != null && mode !in XHTTP_MODES -> "transports.mode"
            type == TCP && (path != null || mode != null) -> "transports.path"
            type == TCP && xhttp != null -> "transports.xhttp"
            xhttp != null -> xhttp.problem()?.let { "transports.$it" }
            else -> null
        }

        /** The short id the apps use: the first one (Reality also accepts an empty one if listed). */
        val shortId: String get() = shortIds.first()

        /** What the apps try, in order, as the user [uuid]. */
        fun params(uuid: String) = ServerParams(uuid, transports.map { t ->
            val plain = t.security == "none"
            Variant(
                transport = t.type, host = t.host ?: host, port = t.port, flow = t.flow,
                security = t.security,
                sni = if (plain) "" else sni, pbk = if (plain) "" else publicKey,
                sid = if (plain) "" else shortId, fp = if (plain) "" else fingerprint,
                path = t.path.takeIf { t.type == XHTTP }, mode = if (t.type == XHTTP) t.mode ?: "auto" else null,
                xhttp = t.xhttp?.resolved()?.takeIf { t.type == XHTTP && it.extraJson().isNotEmpty() },
                encryption = t.encryption,
                finalmask = t.finalmask,
            )
        })
    }

    /** One way to reach the node. Names follow the `vless://` link's query keys. */
    @Serializable
    data class Variant(
        /** "tcp" (RAW, with Vision) or "xhttp". */
        val transport: String,
        val host: String,
        val port: Int,
        /** "xtls-rprx-vision" or "" (none). */
        val flow: String = "",
        val security: String = "reality",
        val sni: String,
        /** Reality public key. */
        val pbk: String,
        /** Reality short id. */
        val sid: String,
        /** uTLS fingerprint, e.g. "firefox". */
        val fp: String,
        /** XHTTP only. */
        val path: String? = null,
        /** XHTTP only: auto, packet-up, stream-up or stream-one. */
        val mode: String? = null,
        /** XHTTP only, set only when the node tunes it: tells the clients that read it (Xray configs, `extra=` of the link). Older apps ignore it. */
        val xhttp: XhttpTuning? = null,
        /**
         * Client `encryption` of the share link. "none" with Reality. With [security] "none", the
         * VLESS Encryption client string; [pbk], [sid], [sni] and [fp] are then empty.
         */
        val encryption: String = "none",
        /** Xray `finalmask` when the transport sets one. Only with [security] `"none"`. */
        val finalmask: JsonObject? = null,
    )

    /** Returned in TunnelConfig.params. */
    @Serializable
    data class ServerParams(val uuid: String, val variants: List<Variant>)

    /**
     * The standard share link for one variant, which v2rayN, v2rayNG, Hiddify, Streisand,
     * NekoBox and others import:
     * `vless://<uuid>@<host>:<port>?encryption=none&security=reality&pbk=…&sid=…&sni=…&fp=…&type=tcp&flow=xtls-rprx-vision#<name>`
     * Keys in this order; flow, path and mode only when set. With `security=none` the Reality keys
     * (pbk, sid, sni, fp) are left out and `encryption` is the client string. `fm`, when the
     * transport sets [Variant.finalmask], is that object as compact JSON. Values and the name
     * are percent-encoded (UTF-8, everything but `A-Z a-z 0-9 - . _ ~`). An IPv6 host goes in brackets.
     */
    fun link(uuid: String, v: Variant, name: String): String = buildString {
        append("vless://").append(uuid).append('@')
        append(if (':' in v.host) "[${v.host}]" else v.host).append(':').append(v.port)
        val q = buildList {
            add("encryption" to v.encryption.ifEmpty { "none" })
            add("security" to v.security)
            if (v.security != "none") {
                add("pbk" to v.pbk)
                add("sid" to v.sid)
                add("sni" to v.sni)
                add("fp" to v.fp)
            }
            add("type" to v.transport)
            if (v.flow.isNotEmpty()) add("flow" to v.flow)
            v.path?.let { add("path" to it) }
            v.mode?.let { add("mode" to it) }
            // Tuned XHTTP: the share link's `extra` (Xray's XHTTP link format), compact JSON; absent unless the node tunes it.
            v.xhttp?.extraJson()?.takeIf { it.isNotEmpty() }?.let { add("extra" to it.toString()) }
            // Xray's `fm` (discussion #716): the finalmask object, compact JSON. Absent unless the transport sets one.
            v.finalmask?.let { add("fm" to it.toString()) }
        }
        append('?').append(q.joinToString("&") { (k, value) -> "$k=${encode(value)}" })
        append('#').append(encode(name))
    }

    /** One link per variant, in order; with several, the name gets the transport (" TCP", " XHTTP"). */
    fun links(p: ServerParams, name: String): List<String> =
        p.variants.map { link(p.uuid, it, if (p.variants.size > 1) "$name ${it.transport.uppercase()}" else name) }

    /** RFC 3986 percent-encoding of UTF-8 text; only unreserved characters stay as they are. */
    fun encode(s: String): String = buildString {
        val hex = "0123456789ABCDEF"
        for (b in s.encodeToByteArray()) {
            val c = b.toInt() and 0xff
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') append(ch)
            else append('%').append(hex[c shr 4]).append(hex[c and 15])
        }
    }
}
