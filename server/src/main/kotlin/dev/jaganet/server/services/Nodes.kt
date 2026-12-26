package dev.jaganet.server.services

import dev.jaganet.api.AdminNode
import dev.jaganet.api.InstallState
import dev.jaganet.api.NodeInstall
import dev.jaganet.api.NodeSshReq
import dev.jaganet.api.NodeInstallRes
import dev.jaganet.api.NodeReq
import dev.jaganet.api.NodeState
import dev.jaganet.api.NodeStatus
import dev.jaganet.api.NodeStatusReq
import dev.jaganet.api.Protocols
import dev.jaganet.api.Vless
import dev.jaganet.api.ErrorCode
import dev.jaganet.server.AppError
import dev.jaganet.server.Ctx
import dev.jaganet.server.Mode
import dev.jaganet.server.badRequest
import dev.jaganet.server.db.Jsonb
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import dev.jaganet.server.notFound
import dev.jaganet.server.protocols.AwgParams
import dev.jaganet.server.protocols.PeerCounters
import dev.jaganet.server.unauthorized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/** Longest note for the apps (a node's or everyone's); the apps show it in one banner. */
const val NOTICE_MAX = 200

/** A note as stored: one line, trimmed, null when empty. Too long is refused, not cut. */
fun cleanNotice(text: String?): String? {
    val t = text?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (t.length > NOTICE_MAX) throw AppError(400, ErrorCode.BAD_REQUEST, "The note is too long: {n} characters at most", mapOf("n" to NOTICE_MAX))
    return t
}

/** A node without a report for this long is offline: it gets no new devices and raises an alert. */
val NODE_OFFLINE: Duration = Duration.ofMinutes(3)

/** Wakes the agents' long polls when a node's peers change. */
class NodeHub {
    private val versions = ConcurrentHashMap<String, MutableStateFlow<Long>>()
    fun flow(serverId: String) = versions.getOrPut(serverId) { MutableStateFlow(0L) }
    fun changed(serverId: String) = flow(serverId).update { it + 1 }
}

/* What the node agent sends and gets (scripts/server/node/agent.py). */

/** [port] is the VPN port for AmneziaWG / WireGuard; a VLESS node's ports are in its settings. */
@Serializable
data class NodeRegisterReq(val publicIp: String, val port: Int = 0, val protocol: String)

@Serializable
data class NodeRegisterRes(
    val protocol: String,
    /** The node's identity: the same on every machine this node runs on. Empty for VLESS (its keys stay on the node). */
    val privateKey: String,
    val iface: String,
    /** The node's own tunnel address with prefix, e.g. 10.8.0.1/24. */
    val address: String,
    val subnet: String,
    val port: Int,
    /** AmneziaWG interface lines (Jc, S1, H1…); empty for WireGuard. */
    val obfuscation: Map<String, String> = emptyMap(),
)

/** A peer for the agent: [publicKey] is the WireGuard key, or the user's UUID on a VLESS node. */
@Serializable
data class NodePeer(val publicKey: String, val address: String)

/** A VLESS node's Xray inbound as the panel knows it: the agent adds users there with this flow. */
@Serializable
data class NodeInbound(val tag: String, val flow: String = "")

@Serializable
data class NodePeersRes(
    val version: String, val protocol: String, val iface: String, val peers: List<NodePeer>,
    /** Free plan speed limit for these addresses; null = no limit on this node. */
    val limit: NodeLimit? = null,
    /** VLESS only: the inbounds from the node's settings (agents prefer their own XRAY_INBOUNDS list). */
    val inbounds: List<NodeInbound> = emptyList(),
    /**
     * A balancing cascade entry only: the tag of its Xray balancer (XrayBalancer.BALANCER). An agent from
     * version 3 reports what the balancer selects (`xray api bi`); older agents ignore the field.
     */
    val balancer: String? = null,
    /** off / observe / enforce. Older agents ignore this and [ipBlocks]. */
    val ipLimitMode: String? = null,
    /** Source IPs to drop on this node's Xray ports when [ipLimitMode] is enforce. */
    val ipBlocks: List<String> = emptyList(),
    /**
     * Sticky per-user exit routing for a cascade entry. Older agents ignore this field.
     * Present only when sticky balancing is enabled and assignments exist.
     */
    val exitRouting: NodeExitRouting? = null,
)

@Serializable
data class NodeLimit(val mbps: Int, val addresses: List<String>)

@Serializable
data class NodePeerCounter(
    val publicKey: String,
    val rx: Long,
    val tx: Long,
    val lastHandshake: Long = 0,
    /** The BitTorrent part of rx and tx (traffic.py on the node). */
    val torrentRx: Long = 0,
    val torrentTx: Long = 0,
    /** Since issue #39, optional (older agents leave it out): the peer's endpoint IP (AmneziaWG / WireGuard). */
    val endpoint: String? = null,
    /** Since issue #39, optional: VLESS users' online IPs, ip -> last seen (epoch seconds), from Xray's online-IP stats. */
    val ips: Map<String, Long> = emptyMap(),
)

@Serializable
data class NodeSystem(
    val cpu: Double = 0.0,
    val memUsed: Long = 0,
    val memTotal: Long = 0,
    /** Cumulative bytes on the internet interface. */
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
    val uptime: Long = 0,
    /** Issue #115: the root disk, bytes; older agents leave it out (0). */
    val diskFree: Long = 0,
    val diskTotal: Long = 0,
    /** Traffic classes on the node: "ok", "off" (not installed), "stale" or an error. */
    val classes: String? = null,
    /** The agent's version (issue #39: "2" sends client addresses); older agents leave it out. */
    val agent: String? = null,
    /** CPU steal, 0..1; older agents leave it out. */
    val steal: Double? = null,
    /** Packet loss to the panel, percent; older agents leave it out. */
    val packetLoss: Double? = null,
    /** TCP retransmitted segments since the previous report; older agents leave it out. */
    val tcpRetrans: Long? = null,
    /** Round trip to the panel, milliseconds; older agents leave it out. */
    val pingMs: Double? = null,
)

/**
 * Agent version 3, a balancing cascade entry only: what its Xray balancer selects now
 * (`xray api bi`). [selected] are outbound tags (`boop-exit-<node id>`), [override] a target set by hand.
 */
@Serializable
data class NodeBalancerReport(
    val tag: String = "",
    val selected: List<String> = emptyList(),
    val override: String? = null,
    /** Outbound tags currently in this entry's balancer pool. */
    val exits: List<String> = emptyList(),
    val selector: List<String> = emptyList(),
    /** Optional connection counters from Xray, preserved when the agent sends them. */
    val connections: kotlinx.serialization.json.JsonObject? = null,
)

@Serializable
data class NodeReportReq(
    val protocol: String,
    val peers: List<NodePeerCounter>,
    val system: NodeSystem = NodeSystem(),
    /** Since agent version 3, optional: the balancer's choice on a cascade entry. */
    val balancer: NodeBalancerReport? = null,
    /** Since agent version 5, optional: one minute of RTT aggregates and host health. */
    val latency: dev.jaganet.server.monitor.NodeLatencyReport? = null,
    /** Since agent version 6, optional: the sticky routing revision the agent last applied. */
    val routingRevision: String? = null,
)

/** What the agent last said about the machine, plus speeds worked out from the previous report. */
@Serializable
internal data class StoredReport(
    val at: Long,
    val system: NodeSystem,
    val rxBps: Long = 0,
    val txBps: Long = 0,
    val balancer: NodeBalancerReport? = null,
    val routingRevision: String? = null,
)

/** servers.report as stored by [Nodes.report]; null when there is none or it can't be read. */
internal fun storedReport(r: Row): StoredReport? = r.jsonOrNull("report")?.let { runCatching { Protocols.decode<StoredReport>(it) }.getOrNull() }

/** Peer counters for one node and protocol: reported by its agent, or read locally. */
suspend fun readCounters(ctx: Ctx, server: Row, protocol: String): List<PeerCounters> {
    if (server.strOrNull("agent_token_hash") == null) {
        val local = ctx.drivers[protocol]?.readCounters(server.node(protocol)) ?: return emptyList()
        val torrent = TrafficClasses.read(ctx.cfg.trafficClassesFile).peers
        return local.map { c -> torrent[c.peerKey]?.let { c.copy(torrentRx = it.first, torrentTx = it.second) } ?: c }
    }
    return ctx.db.run { sql ->
        sql.query("SELECT * FROM node_peer_counters WHERE server_id=? AND protocol=?", server.str("id"), protocol).map {
            PeerCounters(
                it.str("peer_key"), it.long("rx_bytes"), it.long("tx_bytes"), it.instantOrNull("last_handshake"), it.long("torrent_rx"), it.long("torrent_tx"),
                endpoint = it.strOrNull("endpoint"), ips = ClientIps.parseIps(it.jsonOrNull("ips")),
            )
        }
    }
}

private const val IFACE_AWG = "awg0"
private const val IFACE_WG = "wg0"
/** A VLESS node has no interface: "xray" stands in for it in the agent's peer list. */
private const val IFACE_XRAY = "xray"
/** Addresses for VLESS devices: no tunnel uses them, they only keep the tunnels table uniform. */
private const val VLESS_SUBNET = "10.9.0.0/16"
/** The "address" of a cascade entry's own user on an exit: the agent of a VLESS node ignores addresses. */
private const val CASCADE_ADDRESS = "0.0.0.0"
private val HOST = Regex("^(?=.{4,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$")
private val USER = Regex("^[a-z_][a-z0-9_.-]{0,31}$")
private const val LOG_LIMIT = 64 * 1024
/** PUT /admin/nodes/order: at most this many nodes, sort_order 0, 10, 20… (within the ±100 000 of the number field). */
private const val MAX_ORDER = 1000
private const val ORDER_STEP = 10
private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]")
private val IPV4 = Regex("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$")

/**
 * VPN nodes (locations) other than this machine. The owner adds one in the admin panel and
 * runs the shown command on the new server; it installs the VPN and an agent. The agent:
 *  - registers once with its token (public key, address) and gets the interface settings,
 *  - keeps a long poll open for the node's peer list and applies changes at once,
 *  - reports peer counters and machine health every minute.
 * The node needs no database and opens no port but the VPN one.
 */
class Nodes(private val ctx: Ctx) {
    /** Set after construction: the concurrent-IP cap, used in the peer list for VLESS agents. */
    var ipLimits: IpLimits? = null
    /** Set after construction: stores optional v5 latency samples and runs incident detection. */
    var latency: dev.jaganet.server.monitor.LatencyMonitor? = null
    /** Set after construction: sticky per-user exit assignments for cascade entries. */
    var sticky: StickyBalancerService? = null
    private val speedLimits = SpeedLimits(ctx)
    private val box by lazy { SecretBox("node-keys:${ctx.cfg.authSecret}") }
    /** How installs reach new machines: SSH, or a stand-in in the simulator and tests. */
    var runner: RemoteRunner = if (ctx.cfg.mode == Mode.SIMULATION) simulatedRunner() else SshRunner()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Installs in progress, by node id. */
    val installs = ConcurrentHashMap<String, Job>()
    private fun hash(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    /** For a VLESS node the installer only sets up the agent next to the Xray already running there. */
    fun installCommand(token: String, protocol: String? = null): String {
        val base = ctx.cfg.publicUrl.trimEnd('/')
        val extra = if (protocol == Protocols.VLESS) " PROTOCOL=vless" else ""
        return "curl -fsSL $base/node/install.sh | JAGANET_URL=$base NODE_TOKEN=$token$extra bash"
    }

    private fun protocolOf(r: Row): String? = r.json("protocols").keys.firstOrNull()

    suspend fun list(): List<AdminNode> = ctx.db.run { sql ->
        val now = ctx.now()
        sql.query(
            """SELECT s.*,
                 (SELECT count(*)::int FROM tunnels t WHERE t.server_id=s.id) AS peers,
                 (SELECT count(*)::int FROM tunnels t WHERE t.server_id=s.id AND t.last_seen_at > ?) AS online
               FROM servers s ORDER BY (s.agent_token_hash IS NOT NULL), s.created_at, s.id""",
            now.minus(NODE_OFFLINE),
        ).map { toAdmin(it, now) }
    }

    private fun toAdmin(r: Row, now: Instant): AdminNode {
        val remote = r.strOrNull("agent_token_hash") != null
        val last = r.instantOrNull("last_report_at")
        val rep = storedReport(r)
        val protocols = r.json("protocols")
        val state = when {
            !r.bool("active") -> NodeState.DISABLED
            !remote -> NodeState.ONLINE
            protocols.isEmpty() -> NodeState.WAITING
            last != null && Duration.between(last, now) < NODE_OFFLINE -> NodeState.ONLINE
            else -> NodeState.OFFLINE
        }
        fun field(k: String) = protocols.values.firstNotNullOfOrNull { ((it as? JsonObject)?.get(k) as? JsonPrimitive)?.content }
        val endpoint = field("endpoint")
        return AdminNode(
            id = r.str("id"), name = r.str("name"), city = r.str("city"), countryCode = r.str("country_code").trim(),
            remote = remote, state = state, active = r.bool("active"), maxPeers = r.int("max_peers"),
            peers = r.int("peers"), online = r.int("online"), endpoint = endpoint, hostname = r.strOrNull("endpoint_host"),
            publicIp = field("publicIp"), protocols = protocols.keys.toList(),
            lastReportAt = last?.toString(), cpu = rep?.system?.cpu, memUsed = rep?.system?.memUsed, memTotal = rep?.system?.memTotal,
            rxBps = rep?.rxBps, txBps = rep?.txBps, createdAt = r.instant("created_at").toString(),
            install = installOf(r)?.copy(log = ""),
            status = r.str("status"), notice = r.strOrNull("notice"),
            countryName = r.strOrNull("country_name"),
            vless = (protocols[Protocols.VLESS] as? JsonObject)?.let { runCatching { Protocols.decode<Vless.NodeSettings>(it) }.getOrNull() },
            displayName = r.strOrNull("display_name"), sortOrder = r.int("sort_order"), inSubscription = r.bool("in_subscription"),
            cascadeRole = r.strOrNull("cascade_role"), maintenance = r.bool("maintenance"),
        )
    }

    /** Issue #115: the node is expected to be silent. Off the "no contact" alert; the card says "off (maintenance)". */
    suspend fun setMaintenance(id: String, on: Boolean): AdminNode {
        ctx.db.tx { sql ->
            val was = sql.one("SELECT maintenance FROM servers WHERE id=?", id)?.bool("maintenance") ?: throw notFound("Node not found")
            if (was != on) {
                sql.exec("UPDATE servers SET maintenance=? WHERE id=?", on, id)
                event(sql, id, ctx.now(), if (on) "maintenance_on" else "maintenance_off")
            }
            Unit
        }
        return get(id)
    }

    /** One line of the node's event log (node card, issue #115). */
    internal fun event(sql: Sql, id: String, at: Instant, kind: String, args: Map<String, String> = emptyMap()) {
        sql.exec(
            "INSERT INTO node_events (server_id, ts, kind, args) VALUES (?,?,?,?)",
            id, at, kind, Jsonb(JsonObject(args.mapValues { JsonPrimitive(it.value) }).toString()),
        )
    }

    /**
     * Issue #124: the order of the locations (drag and drop in the admin panel). The listed nodes get
     * sort_order 0, 10, 20… in one transaction, so two quick moves never leave a half-saved order;
     * the gaps leave room for the number field. Nodes left out keep their sort_order.
     */
    suspend fun reorder(ids: List<String>): List<AdminNode> {
        val clean = ids.map { it.trim() }
        if (clean.isEmpty() || clean.size > MAX_ORDER || clean.any { it.isEmpty() } || clean.toSet().size != clean.size) {
            throw badRequest("Some values are out of range")
        }
        ctx.db.tx { sql ->
            clean.forEachIndexed { i, id ->
                if (sql.exec("UPDATE servers SET sort_order=? WHERE id=?", i * ORDER_STEP, id) == 0) throw notFound("Node not found")
            }
        }
        return list()
    }

    /**
     * The owner marks a node (ok, degraded, blocked, maintenance) and leaves a note for the
     * people using it. Only the apps act on it: the node keeps working and keeps its devices.
     */
    suspend fun setStatus(id: String, req: NodeStatusReq): AdminNode {
        val status = req.status.trim().lowercase()
        if (status !in NodeStatus.ALL) throw badRequest("Some values are out of range")
        val notice = cleanNotice(req.notice)
        val n = ctx.db.run { it.exec("UPDATE servers SET status=?, notice=? WHERE id=?", status, notice, id) }
        if (n == 0) throw notFound("Node not found")
        return get(id)
    }

    private fun check(req: NodeReq): NodeReq {
        val name = req.name.trim(); val city = req.city.trim(); val cc = req.countryCode.trim().uppercase()
        if (name.isEmpty() || name.length > 60 || city.isEmpty() || city.length > 60) throw badRequest("Name must be 1 to 60 characters")
        if (!Regex("^[A-Z]{2}$").matches(cc)) throw badRequest("The country is a two-letter code, like DE")
        if (req.maxPeers !in 1..65_000) throw badRequest("Some values are out of range")
        val host = req.hostname?.trim()?.lowercase()?.trimEnd('.')?.takeIf { it.isNotEmpty() }
        if (host != null && !HOST.matches(host)) throw badRequest("Enter a host name like de1.vpn.example.com")
        val countryName = req.countryName?.trim()?.takeIf { it.isNotEmpty() }
        if (countryName != null && countryName.length > 60) throw badRequest("Name must be 1 to 60 characters")
        val protocol = req.protocol?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (protocol != null && protocol !in setOf(Protocols.AMNEZIAWG, Protocols.VLESS)) throw badRequest("Unknown protocol")
        val vless = req.vless?.let(::cleanVless)
        // Issue #41: null = unchanged; "" clears the display name and the cascade role.
        val displayName = req.displayName?.trim()
        if (displayName != null && displayName.length > 60) throw badRequest("Name must be 1 to 60 characters")
        if (req.sortOrder != null && req.sortOrder !in -100_000..100_000) throw badRequest("Some values are out of range")
        val role = req.cascadeRole?.trim()?.lowercase()
        if (role != null && role !in setOf("", CASCADE_ENTRY, CASCADE_EXIT)) throw badRequest("Some values are out of range")
        return req.copy(name = name, city = city, countryCode = cc, hostname = host, countryName = countryName, protocol = protocol, vless = vless,
            displayName = displayName, cascadeRole = role)
    }

    /** A VLESS node's settings as stored: trimmed, checked, and never anything secret (the type has no place for it). */
    private fun cleanVless(v: Vless.NodeSettings): Vless.NodeSettings {
        val c = v.copy(
            host = v.host.trim().lowercase().trimEnd('.'), sni = v.sni.trim().lowercase().trimEnd('.'),
            publicKey = v.publicKey.trim(), shortIds = v.shortIds.map { it.trim().lowercase() }.distinct(),
            fingerprint = v.fingerprint.trim().lowercase(),
            transports = v.transports.map { t ->
                t.copy(
                    tag = t.tag.trim(), path = t.path?.trim(), mode = t.mode?.trim()?.ifEmpty { null },
                    host = t.host?.trim()?.lowercase()?.ifEmpty { null },
                    security = t.security.trim().lowercase().ifEmpty { "reality" },
                    encryption = t.encryption.trim().ifEmpty { "none" },
                )
            },
        )
        c.problem()?.let { throw AppError(400, ErrorCode.BAD_REQUEST, "Check the VLESS setting {field}", mapOf("field" to it)) }
        return c
    }

    /** servers.protocols.vless: the settings plus "endpoint" (the first transport) for the lists, and the machine's address if known. */
    private fun vlessJson(v: Vless.NodeSettings, publicIp: String? = null): JsonObject {
        val first = v.transports.first()
        return JsonObject(Protocols.encode(v) + buildJsonObject {
            put("endpoint", "${first.host ?: v.host}:${first.port}")
            if (publicIp != null) put("publicIp", publicIp)
        })
    }

    /** A new location. It stays out of use until its agent registers (AmneziaWG) or reports (VLESS). */
    suspend fun create(req: NodeReq): NodeInstallRes {
        val r = check(req)
        val vless = r.protocol == Protocols.VLESS
        if (vless && r.vless == null) throw AppError(400, ErrorCode.BAD_REQUEST, "Check the VLESS setting {field}", mapOf("field" to "host"))
        val token = Crypto.newToken()
        val id = "node-" + Crypto.newToken().filter { it.isLetterOrDigit() }.lowercase().take(6)
        val (priv, pub) = Keys.newKeyPair()
        // A /24 per node; nodes don't share addresses (each one NATs its own clients), but a
        // larger node needs a larger subnet: /22 above 250 devices. VLESS uses no addresses.
        val subnet = if (vless) VLESS_SUBNET else if (r.maxPeers > 250) "10.8.0.0/22" else "10.8.0.0/24"
        val protocols = if (vless) JsonObject(mapOf(Protocols.VLESS to vlessJson(r.vless!!))).toString() else "{}"
        ctx.db.run { sql ->
            sql.exec(
                """INSERT INTO servers (id, name, city, country_code, subnet, protocols, max_peers, active, agent_token_hash, node_key_enc, endpoint_host, created_at, country_name)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                id, r.name, r.city, r.countryCode, subnet, Jsonb(protocols), r.maxPeers, r.active, hash(token), "$pub:" + box.encrypt(priv), r.hostname, ctx.now(), r.countryName,
            )
            setLocation(sql, id, r)
        }
        // Every VLESS user is on a new VLESS node from the start: its agent applies them once it runs.
        if (vless) ctx.db.tx { sql -> VlessLocations.syncReplicas(ctx, sql) }
        return NodeInstallRes(get(id), installCommand(token, if (vless) Protocols.VLESS else null))
    }

    suspend fun update(id: String, req: NodeReq): AdminNode {
        val r = check(req)
        val n = ctx.db.run { sql ->
            val current = sql.one("SELECT subnet, protocols FROM servers WHERE id=?", id) ?: throw notFound("Node not found")
            val capacity = 1 shl (32 - current.str("subnet").substringAfter('/').toInt())
            if (r.maxPeers > capacity - 3) throw AppError(400, ErrorCode.BAD_REQUEST, "This node has room for at most {n} devices", mapOf("n" to capacity - 3))
            r.vless?.let { v ->
                val old = current.json("protocols")[Protocols.VLESS] as? JsonObject ?: throw badRequest("This node does not run VLESS")
                val ip = (old["publicIp"] as? JsonPrimitive)?.content
                sql.exec("UPDATE servers SET protocols=? WHERE id=?", Jsonb(JsonObject(mapOf(Protocols.VLESS to vlessJson(v, ip))).toString()), id)
            }
            sql.exec(
                "UPDATE servers SET name=?, city=?, country_code=?, max_peers=?, active=?, endpoint_host=?, country_name=? WHERE id=?",
                r.name, r.city, r.countryCode, r.maxPeers, r.active, r.hostname, r.countryName, id,
            ).also { if (it > 0) { refreshEndpoint(sql, id); setLocation(sql, id, r) } }
        }
        if (n == 0) throw notFound("Node not found")
        // New inbound tags or flows reach the agent with its next peer list.
        if (r.vless != null) ctx.nodeHub.changed(id)
        // Switched on, off, shown or hidden: every VLESS user goes on or off this node now (issue #41).
        ctx.db.tx { sql ->
            VlessLocations.syncReplicas(ctx, sql)
            // An entry's own user on the exits follows the cascade marks.
            sql.query("SELECT id FROM servers WHERE cascade_role = ?", CASCADE_EXIT).forEach { ctx.nodeHub.changed(it.str("id")) }
        }
        return get(id)
    }

    /**
     * Issue #41: the location's display name, order, subscription flag and cascade role, each only
     * when given. An entry gets its own Xray user for the exits (servers.cascade_uuid), once.
     */
    private fun setLocation(sql: Sql, id: String, r: NodeReq) {
        r.displayName?.let { sql.exec("UPDATE servers SET display_name=? WHERE id=?", it.ifEmpty { null }, id) }
        r.sortOrder?.let { sql.exec("UPDATE servers SET sort_order=? WHERE id=?", it, id) }
        r.inSubscription?.let { sql.exec("UPDATE servers SET in_subscription=? WHERE id=?", it, id) }
        r.cascadeRole?.let { role ->
            if (role == CASCADE_ENTRY) {
                sql.exec("UPDATE servers SET cascade_role=?, cascade_uuid=coalesce(cascade_uuid, ?) WHERE id=?", role, java.util.UUID.randomUUID().toString(), id)
            } else {
                sql.exec("UPDATE servers SET cascade_role=?, cascade_uuid=NULL WHERE id=?", role.ifEmpty { null }, id)
            }
        }
    }

    /**
     * The Xray config fragment for a cascade entry (issue #41): outbounds to the active exits,
     * a leastPing balancer over them, the rule from the entry's inbounds and the observatory.
     * Only public parameters; how to apply it: docs/SERVER.md, "Cascade".
     */
    suspend fun balancer(id: String): JsonObject = ctx.db.run { sql ->
        if (!ctx.cfg.vlessBalancer) throw notFound("The balancer is off on this server (VLESS_BALANCER)")
        val s = sql.one("SELECT * FROM servers WHERE id=?", id) ?: throw notFound("Node not found")
        if (s.strOrNull("cascade_role") != CASCADE_ENTRY) throw badRequest("Mark this node as a cascade entry first")
        val entry = (s.json("protocols")[Protocols.VLESS] as? JsonObject)?.let { runCatching { Protocols.decode<Vless.NodeSettings>(it) }.getOrNull() }
            ?: throw badRequest("This node does not run VLESS")
        val exits = sql.query("SELECT * FROM servers WHERE cascade_role = ? AND active AND id <> ? ORDER BY sort_order, name, id", CASCADE_EXIT, id).mapNotNull { e ->
            (e.json("protocols")[Protocols.VLESS] as? JsonObject)?.let { runCatching { Protocols.decode<Vless.NodeSettings>(it) }.getOrNull() }
                ?.let { XrayBalancer.Exit(e.str("id"), it) }
        }
        if (exits.isEmpty()) throw badRequest("No active exit nodes: mark at least one VLESS node as an exit")
        XrayBalancer.fragment(entry.transports.map { it.tag }, s.str("cascade_uuid"), exits, ctx.cfg.entryBlockQuic, ctx.cfg.entryLink)
    }

    /** The VPN address devices get: the host name when set, else the machine's address. */
    private fun refreshEndpoint(sql: Sql, id: String) {
        val s = sql.one("SELECT * FROM servers WHERE id=?", id) ?: return
        val protocols = s.json("protocols")
        if (protocols.isEmpty()) return
        val updated = JsonObject(protocols.mapValues { (k, v) ->
            // A VLESS node's address is its own setting (the cascade's entry), not the host name.
            if (k == Protocols.VLESS) return@mapValues v
            val o = v as? JsonObject ?: return@mapValues v
            // The main server's row (written by its installer) may only hold "ip:port": take both
            // from there and keep them, so the name can be cleared again later.
            val current = (o["endpoint"] as? JsonPrimitive)?.content
            val ip = (o["publicIp"] as? JsonPrimitive)?.content
                ?: current?.substringBeforeLast(':')?.takeIf { IPV4.matches(it) } ?: return@mapValues v
            val port = (o["port"] as? JsonPrimitive)?.content ?: current?.substringAfterLast(':')?.takeIf { it.toIntOrNull() != null } ?: return@mapValues v
            JsonObject(o + mapOf(
                "endpoint" to JsonPrimitive("${s.strOrNull("endpoint_host") ?: ip}:$port"),
                "publicIp" to JsonPrimitive(ip),
                "port" to JsonPrimitive(port.toInt()),
            ))
        })
        sql.exec("UPDATE servers SET protocols=? WHERE id=?", Jsonb(updated.toString()), id)
    }

    /**
     * A fresh install command (the old token stops working). Also the way to move a node to
     * another machine: run it there, and the node comes back with the same identity.
     */
    suspend fun newToken(id: String): NodeInstallRes {
        val token = swapToken(id)
        val protocol = ctx.db.run { sql -> sql.one("SELECT protocols FROM servers WHERE id=?", id)?.let(::protocolOf) }
        return NodeInstallRes(get(id), installCommand(token, protocol))
    }

    private suspend fun swapToken(id: String): String {
        val token = Crypto.newToken()
        val n = ctx.db.run { it.exec("UPDATE servers SET agent_token_hash=? WHERE id=? AND agent_token_hash IS NOT NULL", hash(token), id) }
        if (n == 0) throw notFound("Node not found")
        return token
    }

    private fun installOf(r: Row): NodeInstall? = r.jsonOrNull("install")?.let { runCatching { Protocols.decode<NodeInstall>(it) }.getOrNull() }

    suspend fun install(id: String): NodeInstall =
        ctx.db.run { sql -> sql.one("SELECT install FROM servers WHERE id=? AND agent_token_hash IS NOT NULL", id) }?.let(::installOf)
            ?: throw notFound("Node not found")

    private suspend fun saveInstall(id: String, i: NodeInstall) {
        ctx.db.run { it.exec("UPDATE servers SET install=? WHERE id=?", Jsonb(Protocols.encode(i).toString()), id) }
    }

    /** Installs left "running" by a restart of this server can't finish anymore. */
    suspend fun failInterrupted() {
        ctx.db.run { sql ->
            for (r in sql.query("SELECT id, install FROM servers WHERE install->>'state' = 'running'")) {
                val i = installOf(r) ?: continue
                sql.exec(
                    "UPDATE servers SET install=? WHERE id=?",
                    Jsonb(Protocols.encode(i.copy(state = InstallState.FAILED, finishedAt = ctx.now().toString(), error = "Stopped: the main server restarted")).toString()),
                    r.str("id"),
                )
            }
        }
    }

    /**
     * Installs the node on a fresh machine over SSH, in the background: a new token (the old
     * machine, if any, stops serving the node), then install.sh as root. Progress and output
     * are in [install]. The SSH password or key is used for this run only and never stored.
     */
    suspend fun startInstall(id: String, req: NodeSshReq): NodeInstall {
        val host = req.host.trim().lowercase().trimEnd('.')
        if (host.isEmpty()) throw badRequest("Enter the server's address")
        if (!IPV4.matches(host) && !HOST.matches(host)) throw badRequest("Enter the server's address")
        if (req.port !in 1..65535) throw badRequest("Port must be 1 to 65535")
        val user = req.user.trim()
        if (!USER.matches(user)) throw badRequest("Enter the user name, usually root")
        if (req.password.isNullOrEmpty() && req.privateKey.isNullOrBlank()) throw badRequest("Enter the password or the private key")
        if (installs[id]?.isActive == true) throw badRequest("An install is already running on this node")
        val token = swapToken(id)
        val started = NodeInstall(InstallState.RUNNING, host, startedAt = ctx.now().toString(), step = "Connecting")
        saveInstall(id, started)
        val target = req.copy(host = host, user = user)
        installs[id] = scope.launch { runInstall(id, target, token, started) }
        return started
    }

    private suspend fun runInstall(id: String, target: NodeSshReq, token: String, started: NodeInstall) {
        val log = StringBuilder()
        val step = java.util.concurrent.atomic.AtomicReference(started.step)
        val dirty = java.util.concurrent.atomic.AtomicBoolean(false)
        fun line(raw: String) {
            val text = raw.replace(ANSI, "").trimEnd()
            synchronized(log) {
                log.append(text).append('\n')
                if (log.length > LOG_LIMIT) log.delete(0, log.length - LOG_LIMIT)
            }
            if (text.startsWith("==> ")) step.set(text.removePrefix("==> ").trim())
            dirty.set(true)
        }
        fun current() = started.copy(step = step.get(), log = synchronized(log) { log.toString() })
        val flusher = scope.launch {
            while (isActive) {
                delay(1_500)
                if (dirty.getAndSet(false)) runCatching { saveInstall(id, current()) }
            }
        }
        val script = javaClass.classLoader.getResource("node/install.sh")?.readText() ?: error("node/install.sh is missing")
        val env = linkedMapOf("JAGANET_URL" to ctx.cfg.publicUrl.trimEnd('/'), "NODE_TOKEN" to token)
        val protocol = ctx.db.run { sql -> sql.one("SELECT protocols FROM servers WHERE id=?", id)?.let(::protocolOf) }
        if (protocol == Protocols.VLESS) env["PROTOCOL"] = Protocols.VLESS
        val result = try {
            val code = runner.run(target, script, env, ::line)
            val registered = ctx.db.run { it.one("SELECT 1 FROM servers WHERE id=? AND registered_at >= ?::timestamptz", id, started.startedAt) } != null
            when {
                code == 0 && registered -> current().copy(state = InstallState.DONE, step = null)
                code == 0 -> current().copy(state = InstallState.FAILED, error = "The install finished, but the node didn't contact this server")
                else -> current().copy(state = InstallState.FAILED, error = "The install stopped with an error (code {code}). The log below shows where", errorArgs = mapOf("code" to code.toString()))
            }
        } catch (e: RemoteFailure) {
            current().copy(state = InstallState.FAILED, error = e.reason, errorArgs = e.args)
        } catch (e: Exception) {
            line("Error: ${e.message}")
            current().copy(state = InstallState.FAILED, error = "Something went wrong")
        }
        flusher.cancel()
        saveInstall(id, result.copy(finishedAt = ctx.now().toString()))
        installs.remove(id)
    }

    /** For the simulator: plays an install and registers the node as if a real machine did. */
    private fun simulatedRunner() = RemoteRunner { target, _, env, out ->
        if (target.password == "wrong") throw RemoteFailure("The server didn't accept the user name, password or key")
        out("Connected to ${target.host}, host key SHA256:simulated")
        val protocol = env["PROTOCOL"] ?: Protocols.AMNEZIAWG
        val steps = if (protocol == Protocols.VLESS) listOf("Checking Xray", "Registering with the main server", "Starting the node agent")
        else listOf("Installing system packages", "Installing the VPN (AmneziaWG)", "Registering with the main server", "Configuring the VPN interface", "Starting the node agent")
        for (s in steps) {
            out("==> $s"); delay(1_500); out("    done")
        }
        val ip = if (IPV4.matches(target.host)) target.host else "203.0.113.10"
        val token = env.getValue("NODE_TOKEN")
        register(token, NodeRegisterReq(ip, 51821, protocol))
        report(token, NodeReportReq(protocol, emptyList(), NodeSystem(cpu = 0.03, memUsed = 180_000_000, memTotal = 1_000_000_000)))
        out("Boop node is running.")
        0
    }

    private suspend fun get(id: String): AdminNode = list().firstOrNull { it.id == id } ?: throw notFound("Node not found")

    private fun bySql(sql: Sql, token: String?): Row =
        token?.takeIf { it.length in 20..100 }?.let { sql.one("SELECT * FROM servers WHERE agent_token_hash=?", hash(it)) } ?: throw unauthorized()

    /** First contact from the install script: store the node's key and address, hand out its interface settings. */
    suspend fun register(token: String?, req: NodeRegisterReq): NodeRegisterRes {
        if (req.protocol !in setOf(Protocols.AMNEZIAWG, Protocols.WIREGUARD, Protocols.VLESS)) throw badRequest("Unknown protocol")
        if (!IPV4.matches(req.publicIp)) throw badRequest("Invalid address")
        if (req.protocol == Protocols.VLESS) return registerVless(token, req)
        if (req.port !in 1..65535) throw badRequest("Port must be 1 to 65535")
        val (res, id) = ctx.db.tx { sql ->
            val s = bySql(sql, token)
            // A VLESS node stays one: an AmneziaWG install on its token would drop its settings.
            if (Protocols.VLESS in s.json("protocols")) throw badRequest("This node is set up for VLESS")
            val (pub, enc) = s.str("node_key_enc").split(':', limit = 2)
            val iface = if (req.protocol == Protocols.AMNEZIAWG) IFACE_AWG else IFACE_WG
            // Keep the obfuscation profile across re-installs (clients already have it), unless it
            // predates AmneziaWG 3.1: then a new one, and the clients' key links update with it.
            val old = s.json("protocols")[req.protocol] as? JsonObject
            val obfuscation: Map<String, String> = if (req.protocol != Protocols.AMNEZIAWG) emptyMap()
            else (old?.get("obfuscation") as? JsonObject)?.mapValues { (it.value as JsonPrimitive).content }
                ?.takeUnless { AwgParams.isLegacy(it) }
                ?: AwgParams.generate()
            // A node keeps its port on a new machine (key files and firewalls know it), unless the
            // profile is being replaced anyway: then the new machine's random port.
            val keptProfile = (old?.get("obfuscation") as? JsonObject)?.let { o -> !AwgParams.isLegacy(o.mapValues { (it.value as JsonPrimitive).content }) } == true
            val port = (old?.get("port") as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { keptProfile || req.protocol != Protocols.AMNEZIAWG } ?: req.port
            val node = buildJsonObject {
                put("endpoint", "${s.strOrNull("endpoint_host") ?: req.publicIp}:$port")
                put("publicKey", pub)
                put("interface", iface)
                put("publicIp", req.publicIp)
                put("port", port)
                if (obfuscation.isNotEmpty()) put("obfuscation", JsonObject(obfuscation.mapValues { JsonPrimitive(it.value) }))
            }
            // Counters start again from zero on the new machine.
            sql.exec("DELETE FROM node_peer_counters WHERE server_id=?", s.str("id"))
            sql.exec(
                "UPDATE servers SET protocols=?, registered_at=?, last_report_at=? WHERE id=?",
                Jsonb(JsonObject(mapOf(req.protocol to node)).toString()), ctx.now(), ctx.now(), s.str("id"),
            )
            val subnet = s.str("subnet")
            val prefix = subnet.substringAfter('/')
            val first = subnet.substringBefore('/').split('.').let { "${it[0]}.${it[1]}.${it[2]}.${it[3].toInt() + 1}" }
            NodeRegisterRes(req.protocol, box.decrypt(enc), iface, "$first/$prefix", subnet, port, obfuscation) to s.str("id")
        }
        ctx.nodeHub.changed(id)
        return res
    }

    /**
     * A VLESS node's installer: the settings come from the admin panel (Xray and its keys are on
     * the machine already), so this only records the machine's address. Nothing secret is sent back.
     */
    private suspend fun registerVless(token: String?, req: NodeRegisterReq): NodeRegisterRes {
        val (res, id) = ctx.db.tx { sql ->
            val s = bySql(sql, token)
            val old = s.json("protocols")[Protocols.VLESS] as? JsonObject ?: throw badRequest("Enter the node's VLESS settings in the admin panel first")
            val v = runCatching { Protocols.decode<Vless.NodeSettings>(old) }.getOrNull() ?: throw badRequest("Enter the node's VLESS settings in the admin panel first")
            sql.exec("DELETE FROM node_peer_counters WHERE server_id=?", s.str("id"))
            sql.exec(
                "UPDATE servers SET protocols=?, registered_at=?, last_report_at=? WHERE id=?",
                Jsonb(JsonObject(mapOf(Protocols.VLESS to vlessJson(v, req.publicIp))).toString()), ctx.now(), ctx.now(), s.str("id"),
            )
            NodeRegisterRes(Protocols.VLESS, "", IFACE_XRAY, "", s.str("subnet"), v.transports.first().port) to s.str("id")
        }
        ctx.nodeHub.changed(id)
        return res
    }

    private suspend fun serverIdOf(token: String?): String = ctx.db.run { bySql(it, token).str("id") }

    private suspend fun snapshot(serverId: String): NodePeersRes = ctx.db.run { sql ->
        val s = sql.one("SELECT * FROM servers WHERE id=?", serverId) ?: throw unauthorized()
        val protocol = s.json("protocols").keys.firstOrNull() ?: Protocols.AMNEZIAWG
        val vless = protocol == Protocols.VLESS
        // A VLESS node also carries the UUIDs of tunnels on other nodes (issue #41) and, as a cascade
        // exit, the entries' own users. Addresses mean nothing on a VLESS node.
        val peers = if (!vless) {
            // A blocked user's peers are left out (issue #39): the agent takes them off the node, the keys stay.
            sql.query(
                """SELECT t.peer_key, t.address FROM tunnels t JOIN devices d ON d.id = t.device_id JOIN users u ON u.id = d.user_id
                    WHERE t.server_id=? AND t.protocol=? AND u.blocked_at IS NULL ORDER BY t.peer_key""",
                serverId, protocol,
            ).map { NodePeer(it.str("peer_key"), it.str("address")) }
        } else {
            val users = sql.query(
                """SELECT DISTINCT ON (peer_key) peer_key, address FROM (
                     SELECT t.peer_key, t.address FROM tunnels t JOIN devices d ON d.id = t.device_id JOIN users u ON u.id = d.user_id
                       WHERE t.server_id=? AND t.protocol=? AND u.blocked_at IS NULL
                     UNION ALL
                     SELECT r.peer_key, t.address FROM vless_replicas r JOIN tunnels t ON t.device_id = r.device_id
                       JOIN devices d ON d.id = r.device_id JOIN users u ON u.id = d.user_id
                       WHERE r.server_id=? AND t.protocol=? AND u.blocked_at IS NULL
                   ) p ORDER BY peer_key, address""",
                serverId, protocol, serverId, protocol,
            ).map { NodePeer(it.str("peer_key"), it.str("address")) }
            val cascade = if (ctx.cfg.vlessBalancer && s.strOrNull("cascade_role") == CASCADE_EXIT) {
                sql.query("SELECT cascade_uuid FROM servers WHERE cascade_role = ? AND active AND cascade_uuid IS NOT NULL AND id <> ? ORDER BY cascade_uuid", CASCADE_ENTRY, serverId)
                    .map { NodePeer(it.str("cascade_uuid"), CASCADE_ADDRESS) }
            } else emptyList()
            (users + cascade).distinctBy { it.publicKey }.sortedBy { it.publicKey }
        }
        // The free plan's speed limit is applied by traffic.py on AmneziaWG nodes; a VLESS node has none.
        val limit = if (vless) null else speedLimits.limit(sql, serverId)
        val inbounds = if (!vless) emptyList()
        else (s.json("protocols")[protocol] as? JsonObject)?.let { runCatching { Protocols.decode<Vless.NodeSettings>(it) }.getOrNull() }
            ?.transports?.map { NodeInbound(it.tag, it.flow) }.orEmpty()
        val ipMode = loadControlSettings(sql).ipLimitMode
        val ipBlocks = if (vless) ipLimits?.blocksForAgents(sql).orEmpty() else emptyList()
        val version = MessageDigest.getInstance("SHA-256")
            .digest((peers.joinToString("\n") { "${it.publicKey} ${it.address}" } + "|" + limit?.let { "${it.mbps} ${it.addresses}" } +
                inbounds.joinToString("") { "|${it.tag}:${it.flow}" } + "|ip:$ipMode:" + ipBlocks.joinToString(",")).toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
        val iface = when (protocol) { Protocols.AMNEZIAWG -> IFACE_AWG; Protocols.VLESS -> IFACE_XRAY; else -> IFACE_WG }
        val balancer = if (vless && VlessLocations.isBalancingEntry(ctx, s)) XrayBalancer.BALANCER else null
        val exitRouting = if (vless && VlessLocations.isBalancingEntry(ctx, s)) sticky?.routingFor(sql, serverId) else null
        val versionWithRouting = if (exitRouting == null) version else MessageDigest.getInstance("SHA-256")
            .digest((version + "|sticky:" + exitRouting.revision).toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
        NodePeersRes(versionWithRouting, protocol, iface, peers, limit, inbounds, balancer, ipMode, ipBlocks, exitRouting)
    }

    /**
     * The node's peers. When the agent already has [known], waits up to [wait] for a change
     * (long poll), so a new device works on the node within a second.
     */
    suspend fun peers(token: String?, known: String?, wait: kotlin.time.Duration = 25.seconds): NodePeersRes {
        val id = serverIdOf(token)
        val flow = ctx.nodeHub.flow(id)
        val start = flow.value
        val now = snapshot(id)
        if (known == null || now.version != known) return now
        withTimeoutOrNull(wait) { flow.first { it != start } }
        return snapshot(id)
    }

    /** Counters and machine health, every minute. */
    suspend fun report(token: String?, req: NodeReportReq) {
        val id = ctx.db.tx { sql ->
            val s = bySql(sql, token)
            record(sql, s, req)
            s.str("id")
        }
        ingestLatency(id, req)
    }

    /** The simulator's stand-in agents report through here (no token). */
    suspend fun simulatedReport(id: String, req: NodeReportReq) {
        ctx.db.tx { sql -> record(sql, sql.one("SELECT * FROM servers WHERE id=?", id) ?: throw notFound("Node not found"), req) }
        ingestLatency(id, req)
    }

    private suspend fun ingestLatency(id: String, req: NodeReportReq) {
        val block = req.latency ?: return
        runCatching { latency?.ingest(id, block, req.system.uptime) }
    }

    private fun record(sql: Sql, s: Row, req: NodeReportReq) {
        val id = s.str("id")
        val now = ctx.now()
        for (p in req.peers.take(70_000)) {
            sql.exec(
                """INSERT INTO node_peer_counters (server_id, protocol, peer_key, rx_bytes, tx_bytes, last_handshake, torrent_rx, torrent_tx, endpoint, ips)
                   VALUES (?,?,?,?,?,?,?,?,?,?)
                   ON CONFLICT (server_id, protocol, peer_key) DO UPDATE SET rx_bytes=EXCLUDED.rx_bytes, tx_bytes=EXCLUDED.tx_bytes,
                     last_handshake=EXCLUDED.last_handshake, torrent_rx=EXCLUDED.torrent_rx, torrent_tx=EXCLUDED.torrent_tx,
                     endpoint=EXCLUDED.endpoint, ips=EXCLUDED.ips""",
                id, req.protocol, p.publicKey, p.rx, p.tx, if (p.lastHandshake > 0) Instant.ofEpochSecond(p.lastHandshake) else null,
                p.torrentRx, p.torrentTx, ClientIps.hostOf(p.endpoint), ClientIps.ipsJson(p.ips),
            )
        }
        // Peers the node no longer has (removed devices) don't need counters anymore.
        sql.exec(
            """DELETE FROM node_peer_counters WHERE server_id=? AND peer_key NOT IN (SELECT peer_key FROM tunnels WHERE server_id=?)
                 AND peer_key NOT IN (SELECT peer_key FROM vless_replicas WHERE server_id=?)""",
            id, id, id,
        )
        val prev = storedReport(s)
        val secs = prev?.let { (now.toEpochMilli() - it.at) / 1000.0 }?.takeIf { it > 0 }
        fun bps(a: Long, b: Long?) = if (secs == null || b == null || a < b) 0L else ((a - b) * 8 / secs).toLong()
        val balancer = req.balancer?.let { b ->
            b.copy(
                tag = b.tag.take(64),
                selected = b.selected.take(32).map { it.take(80) },
                override = b.override?.take(80)?.ifEmpty { null },
                exits = b.exits.take(32).map { it.take(80) },
                selector = b.selector.take(32).map { it.take(80) },
            )
        }
        // Event log: back after silence, a restart (uptime went down).
        val lastAt = s.instantOrNull("last_report_at")
        if (lastAt != null && Duration.between(lastAt, now) >= NODE_OFFLINE) {
            event(sql, id, now, "online", mapOf("downMinutes" to Duration.between(lastAt, now).toMinutes().toString()))
        }
        if (prev != null && prev.system.uptime > 0 && req.system.uptime in 1 until prev.system.uptime) event(sql, id, now, "restart")
        val stored = StoredReport(
            now.toEpochMilli(), req.system, bps(req.system.rxBytes, prev?.system?.rxBytes), bps(req.system.txBytes, prev?.system?.txBytes),
            balancer, req.routingRevision?.take(40),
        )
        sql.exec("UPDATE servers SET last_report_at=?, report=? WHERE id=?", now, Jsonb(Protocols.encode(stored).toString()), id)
        // One health sample per report for the status page's per-node charts (V24, kept 30 days).
        val online = sql.one("SELECT count(*)::int AS n FROM tunnels WHERE server_id=? AND last_seen_at > ?", id, now.minus(NODE_OFFLINE))!!.int("n")
        sql.exec(
            """INSERT INTO node_metrics (server_id, ts, cpu, mem_used, mem_total, rx_bps, tx_bps, online) VALUES (?,?,?,?,?,?,?,?)
               ON CONFLICT (server_id, ts) DO NOTHING""",
            id, now, req.system.cpu, req.system.memUsed, req.system.memTotal, stored.rxBps, stored.txBps, online,
        )
    }

    /** Node health samples are kept 30 days (hourly cleanup). */
    suspend fun pruneMetrics() {
        ctx.db.run {
            it.exec("DELETE FROM node_metrics WHERE ts < ?", ctx.now().minus(Duration.ofDays(30)))
            it.exec("DELETE FROM node_events WHERE ts < ?", ctx.now().minus(Duration.ofDays(30)))
        }
        latency?.prune()
        sticky?.prune()
    }
}

/** AES-GCM with a key derived from a secret string (AUTH_SECRET based). */
private class SecretBox(secret: String) {
    private val key = javax.crypto.spec.SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()), "AES")
    private val random = java.security.SecureRandom()
    fun encrypt(plain: String): String {
        val iv = ByteArray(12).also(random::nextBytes)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(javax.crypto.Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv)) }
        return java.util.Base64.getEncoder().encodeToString(iv + c.doFinal(plain.toByteArray()))
    }
    fun decrypt(enc: String): String {
        val all = java.util.Base64.getDecoder().decode(enc)
        val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, all, 0, 12)) }
        return String(c.doFinal(all, 12, all.size - 12))
    }
}
