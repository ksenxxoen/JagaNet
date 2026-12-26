package dev.jaganet.server.services

import dev.jaganet.api.AdminNode
import dev.jaganet.api.NodeState
import dev.jaganet.api.NodeStatus
import dev.jaganet.server.Ctx
import dev.jaganet.server.Mode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration
import java.time.Instant

@Serializable
data class TopologyEntry(val connectedClients: Int)

@Serializable
data class TopologyBlocklist(val status: String, val listed: Boolean = false)

@Serializable
data class TopologyNode(
    val id: String,
    /** clients, balancer or exit */
    val role: String,
    val name: String,
    /** ok, warn or danger */
    val health: String,
    val location: String? = null,
    val online: Int? = null,
    val pingMs: Double? = null,
    val rxMbps: Double? = null,
    val txMbps: Double? = null,
    val cpu: Double? = null,
    val steal: Double? = null,
    val memUsed: Long? = null,
    val memTotal: Long? = null,
    val packetLoss: Double? = null,
    val tcpRetrans: Long? = null,
    val healthyExits: Int? = null,
    val blocklist: TopologyBlocklist? = null,
    val uptime: Long? = null,
    val hosting: HostingInfo? = null,
)

@Serializable
data class TopologyEdge(
    val from: String,
    val to: String,
    val pingMs: Double? = null,
    /** 0..1 share of traffic on this hop group */
    val trafficShare: Double? = null,
)

@Serializable
data class TopologyIncident(
    val id: String,
    val ts: String,
    val level: String,
    val kind: String,
    val message: String,
    val nodeId: String? = null,
    val edgeFrom: String? = null,
    val edgeTo: String? = null,
)

@Serializable
data class TopologyInactive(
    val id: String,
    val name: String,
    /** disabled, maintenance, waiting or stale */
    val reason: String,
)

@Serializable
data class TopologyRes(
    val now: String,
    val entry: TopologyEntry,
    val nodes: List<TopologyNode>,
    val edges: List<TopologyEdge>,
    val incidents: List<TopologyIncident>,
    val hostkeyConfigured: Boolean = false,
    val inactive: List<TopologyInactive> = emptyList(),
)

/**
 * Live graph for the admin topology view: clients, cascade entries (balancers) and exit nodes,
 * hop edges, hoster fields on matched exits, and the last 24 hours of incidents.
 */
class NetworkTopology(
    private val ctx: Ctx,
    private val nodes: Nodes,
    private val overview: ServersOverview,
    private val hostkey: HostkeyClient,
    private val blocklists: Blocklists,
    private val ping: suspend (String, Int) -> Double? = { host, port -> tcpPing(ctx.cfg.mode, host, port) },
) {
    suspend fun get(lang: dev.jaganet.api.i18n.Lang): TopologyRes {
        val now = ctx.now()
        val ov = overview.get("24h", emptySet(), lang)
        val list = nodes.list()
        val hosting = hostkey.byIp()
        val reports = ctx.db.run { sql -> sql.query("SELECT id, report FROM servers").associate { it.str("id") to storedReport(it) } }
        val protocols = ctx.db.run { sql -> sql.query("SELECT id, protocols FROM servers").associate { it.str("id") to it.json("protocols") } }
        val sshHosts = sshHosts()
        val hops = latestExitHops(now)
        val connected = ctx.db.run { sql ->
            sql.one(
                "SELECT count(DISTINCT d.user_id)::int AS n FROM devices d JOIN tunnels t ON t.device_id = d.id WHERE t.last_seen_at > ?",
                now.minus(Duration.ofMinutes(3)),
            )!!.int("n")
        }
        val byId = ov.servers.associateBy { it.id }
        val balancerOn = ctx.cfg.vlessBalancer
        val ipsById = list.associate { n ->
            val extra = sshHosts[n.id]?.let { host -> if (looksLikeIp(host)) listOf(host) else resolve(host) }.orEmpty()
            n.id to (ipsOf(n) + ipsFrom(protocols[n.id]) + extra).distinct()
        }
        val routed = routedExitIds(list, reports, hops, ipsById, balancerOn)
        val inactive = list.mapNotNull { n ->
            val reason = inactiveReason(n, byId[n.id]) ?: return@mapNotNull null
            if (reason == "stale" && n.id in routed) null
            else TopologyInactive(n.id, n.displayName ?: n.name, reason)
        }
        val live = list.filter { n -> inactive.none { it.id == n.id } }
        val pings = pingAll(live)
        val balancers = live.filter { balancerOn && it.cascadeRole == CASCADE_ENTRY }
        val exits = live.filter { n -> balancers.none { it.id == n.id } }
        val healthyExitIds = exits.filter { byId[it.id]?.health == "ok" }.map { it.id }.toSet()

        val nodesOut = mutableListOf<TopologyNode>()
        nodesOut += TopologyNode(id = CLIENTS, role = "clients", name = "Clients", health = "ok", online = connected)

        for (n in balancers) {
            val s = byId[n.id]
            val rep = reports[n.id]
            nodesOut += nodeOf(n, s, rep, pings[n.id], role = "balancer", healthyExits = healthyExitIds.size, hosting = null, block = null)
        }
        for (n in exits) {
            val s = byId[n.id]
            val rep = reports[n.id]
            val ips = ipsById[n.id].orEmpty()
            val host = ips.firstNotNullOfOrNull { hosting[it] }
            val block = blockOf(ips)
            val hop = hopPingTo(n, hops, ips)
            nodesOut += nodeOf(n, s, rep, hop ?: pings[n.id] ?: rep?.system?.pingMs, role = "exit", healthyExits = null, hosting = host, block = block)
                .copy(location = host?.location?.takeIf { it.isNotBlank() } ?: n.city.takeIf { it.isNotBlank() })
        }

        val traffic = nodesOut.associate { it.id to ((it.rxMbps ?: 0.0) + (it.txMbps ?: 0.0)) }
        val edges = mutableListOf<TopologyEdge>()
        val firstHop = if (balancers.isNotEmpty()) balancers.map { it.id } else exits.map { it.id }
        val firstTotal = firstHop.sumOf { traffic[it] ?: 0.0 }
        for (id in firstHop) {
            val share = if (firstTotal > 0) (traffic[id] ?: 0.0) / firstTotal else if (firstHop.isNotEmpty()) 1.0 / firstHop.size else null
            edges += TopologyEdge(CLIENTS, id, pingMs = nodesOut.first { it.id == id }.pingMs, trafficShare = share)
        }
        if (balancers.isNotEmpty()) {
            val exitTotal = exits.sumOf { traffic[it.id] ?: 0.0 }
            for (b in balancers) {
                val tokens = selectedTokens(b.id, reports[b.id], byId[b.id], hops)
                val matched = if (tokens.isEmpty()) exits else exits.filter { x -> tokens.any { tokenMatches(it, x, ipsById[x.id].orEmpty()) } }
                val targets = matched.ifEmpty { exits }
                for (x in targets) {
                    val hop = hops.firstOrNull { it.nodeId == b.id && tokenMatches(it.target, x, ipsById[x.id].orEmpty()) }?.ms
                        ?: hopPing(nodesOut.first { it.id == b.id }.pingMs, nodesOut.first { it.id == x.id }.pingMs)
                    val share = if (exitTotal > 0) (traffic[x.id] ?: 0.0) / exitTotal else if (targets.isNotEmpty()) 1.0 / targets.size else null
                    edges += TopologyEdge(b.id, x.id, pingMs = hop, trafficShare = share)
                }
            }
        }

        return TopologyRes(
            now = now.toString(),
            entry = TopologyEntry(connected),
            nodes = nodesOut,
            edges = edges,
            incidents = incidents(now, live, edges),
            hostkeyConfigured = hostkey.enabled,
            inactive = inactive,
        )
    }

    private suspend fun sshHosts(): Map<String, String> = ctx.db.run { sql ->
        val has = sql.one(
            "SELECT 1 AS ok FROM information_schema.columns WHERE table_name = 'servers' AND column_name = 'ssh_host'",
        ) != null
        if (!has) emptyMap()
        else sql.query("SELECT id, ssh_host FROM servers WHERE ssh_host IS NOT NULL AND ssh_host <> ''")
            .associate { it.str("id") to it.str("ssh_host") }
    }

    private data class ExitHop(val nodeId: String, val target: String, val ms: Double)

    private suspend fun latestExitHops(now: Instant): List<ExitHop> = ctx.db.run { sql ->
        sql.query(
            """SELECT DISTINCT ON (node_id, target) node_id, target, p50_ms, probe_rtt_ms
               FROM node_latency_samples
               WHERE leg = 'entry_to_exit' AND ts >= ?
               ORDER BY node_id, target, ts DESC""",
            now.minus(Duration.ofMinutes(15)),
        ).mapNotNull { r ->
            val ms = (r["p50_ms"] as Number?)?.toDouble() ?: (r["probe_rtt_ms"] as Number?)?.toDouble() ?: return@mapNotNull null
            ExitHop(r.str("node_id"), r.str("target"), ms)
        }
    }

    private fun routedExitIds(
        list: List<AdminNode>,
        reports: Map<String, StoredReport?>,
        hops: List<ExitHop>,
        ipsById: Map<String, List<String>>,
        balancerOn: Boolean,
    ): Set<String> {
        if (!balancerOn) return emptySet()
        val entries = list.filter { it.active && it.cascadeRole == CASCADE_ENTRY }
        val exits = list.filter { it.cascadeRole == CASCADE_EXIT || entries.none { e -> e.id == it.id } }
        val tokens = entries.flatMap { e ->
            (reports[e.id]?.balancer?.selected.orEmpty()) + hops.filter { it.nodeId == e.id }.map { it.target }
        }
        val cascadeExits = exits.filter { it.active && !it.maintenance && it.cascadeRole == CASCADE_EXIT }
        if (tokens.isEmpty()) return cascadeExits.map { it.id }.toSet()
        val matched = exits.filter { x -> tokens.any { tokenMatches(it, x, ipsById[x.id].orEmpty()) } }.map { it.id }.toSet()
        return matched.ifEmpty { cascadeExits.map { it.id }.toSet() }
    }

    private fun selectedTokens(id: String, rep: StoredReport?, s: OverviewServer?, hops: List<ExitHop>): List<String> {
        val raw = rep?.balancer?.selected.orEmpty()
        val stripped = s?.balancer?.selected.orEmpty()
        val probed = hops.filter { it.nodeId == id }.map { it.target }
        return (raw + stripped + probed).distinct()
    }

    private fun hopPingTo(exit: AdminNode, hops: List<ExitHop>, ips: List<String>): Double? =
        hops.filter { tokenMatches(it.target, exit, ips) }.minOfOrNull { it.ms }

    /** Why a server stays off the live graph. Null means it is drawn. */
    internal fun inactiveReason(n: AdminNode, s: OverviewServer?): String? = when {
        !n.active || n.state == NodeState.DISABLED -> "disabled"
        n.maintenance || n.status == NodeStatus.MAINTENANCE -> "maintenance"
        n.state == NodeState.WAITING -> "waiting"
        s?.health == "off" -> "off"
        n.remote && (n.state == NodeState.OFFLINE || s?.health == "down") -> "stale"
        else -> null
    }

    private fun nodeOf(
        n: AdminNode,
        s: OverviewServer?,
        rep: StoredReport?,
        pingMs: Double?,
        role: String,
        healthyExits: Int?,
        hosting: HostingInfo?,
        block: TopologyBlocklist?,
    ): TopologyNode {
        val health = when (s?.health) {
            "down" -> "danger"
            "warn", "off" -> "warn"
            else -> "ok"
        }
        val rx = s?.rxBps ?: n.rxBps
        val tx = s?.txBps ?: n.txBps
        return TopologyNode(
            id = n.id,
            role = role,
            name = n.displayName ?: n.name,
            health = health,
            online = s?.online ?: n.online,
            pingMs = pingMs ?: rep?.system?.pingMs,
            rxMbps = rx?.let { it / 1_000_000.0 },
            txMbps = tx?.let { it / 1_000_000.0 },
            cpu = s?.cpu ?: n.cpu,
            steal = rep?.system?.steal,
            memUsed = s?.memUsed ?: n.memUsed,
            memTotal = s?.memTotal ?: n.memTotal,
            packetLoss = rep?.system?.packetLoss,
            tcpRetrans = rep?.system?.tcpRetrans,
            healthyExits = healthyExits,
            blocklist = block,
            uptime = s?.uptime ?: rep?.system?.uptime?.takeIf { it > 0 },
            hosting = hosting,
        )
    }

    private suspend fun pingAll(list: List<AdminNode>): Map<String, Double?> = coroutineScope {
        list.map { n ->
            async {
                val (host, port) = targetOf(n) ?: return@async n.id to null
                n.id to ping(host, port)
            }
        }.awaitAll().toMap()
    }

    private suspend fun blockOf(ips: List<String>): TopologyBlocklist {
        if (ips.isEmpty()) return TopologyBlocklist("unknown")
        val hits = ips.map { blocklists.check(it) }
        return when {
            hits.any { it.rknExact.isNotEmpty() } -> TopologyBlocklist("listed", listed = true)
            hits.any { it.rknSubnetOnly } -> TopologyBlocklist("subnet", listed = true)
            hits.any { it.providers.isNotEmpty() } -> TopologyBlocklist("throttled", listed = true)
            else -> TopologyBlocklist("ok")
        }
    }

    private suspend fun incidents(now: Instant, list: List<AdminNode>, edges: List<TopologyEdge>): List<TopologyIncident> {
        val since = now.minus(Duration.ofHours(24))
        val names = list.associate { it.id to (it.displayName ?: it.name) }
        return ctx.db.run { sql ->
            val events = sql.query(
                "SELECT id, server_id, ts, kind, args FROM node_events WHERE ts >= ? ORDER BY ts DESC, id DESC LIMIT 200",
                since,
            ).map { r ->
                val node = r.str("server_id")
                val kind = r.str("kind")
                val edge = edges.firstOrNull { it.to == node || it.from == node }
                TopologyIncident(
                    id = "event-${r.long("id")}",
                    ts = r.instant("ts").toString(),
                    level = if (kind == "offline") "danger" else "warn",
                    kind = kind,
                    message = names[node] ?: node,
                    nodeId = node,
                    edgeFrom = edge?.from,
                    edgeTo = edge?.to,
                )
            }
            val alerts = sql.query(
                "SELECT id, key, level, message, args, opened_at FROM monitor_alerts WHERE opened_at >= ? ORDER BY opened_at DESC LIMIT 100",
                since,
            ).map { r ->
                val args = r.json("args").mapValues { (it.value as? kotlinx.serialization.json.JsonPrimitive)?.content ?: "" }
                val node = list.firstOrNull { n ->
                    val label = names[n.id] ?: n.id
                    args.values.any { it.contains(n.id) || it.contains(label) } || r.str("message").contains(n.id)
                }?.id
                val edge = node?.let { id -> edges.firstOrNull { it.to == id || it.from == id } }
                TopologyIncident(
                    id = "alert-${r.str("id")}",
                    ts = r.instant("opened_at").toString(),
                    level = if (r.str("level") == "critical") "danger" else "warn",
                    kind = r.str("key"),
                    message = r.str("message"),
                    nodeId = node,
                    edgeFrom = edge?.from,
                    edgeTo = edge?.to,
                )
            }
            (events + alerts).sortedByDescending { it.ts }
        }
    }

    companion object {
        const val CLIENTS = "clients"

        internal fun hopPing(from: Double?, to: Double?): Double? = when {
            from != null && to != null -> (to - from).coerceAtLeast(0.0)
            else -> to ?: from
        }

        internal fun tokenMatches(token: String, exit: AdminNode, ips: Collection<String>): Boolean {
            val raw = token.trim().lowercase()
            if (raw.isEmpty()) return false
            val bare = raw.removePrefix(XrayBalancer.PREFIX)
            if (bare == exit.id.lowercase() || raw == exit.id.lowercase()) return true
            val labels = listOfNotNull(exit.displayName, exit.name).map { it.trim().lowercase() }.filter { it.length >= 3 }
            if (labels.any { bare == it || raw == it }) return true
            for (ip in ips) {
                val dotted = ip.lowercase()
                val dashed = dotted.replace('.', '-').replace(':', '-')
                if (bare == dotted || bare == dashed || raw.contains(dotted) || (dashed.length >= 7 && raw.contains(dashed))) return true
                if (bare.substringBefore(':') == dotted) return true
            }
            val host = bare.substringBefore(':')
            return exit.vless?.host?.lowercase() == host || exit.hostname?.lowercase() == host
        }

        internal fun ipsFrom(protocols: JsonObject?): List<String> {
            if (protocols == null) return emptyList()
            val out = linkedSetOf<String>()
            fun walk(el: JsonElement?) {
                when (el) {
                    is JsonPrimitive -> el.contentOrNull?.let { text ->
                        val host = text.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                        if (looksLikeIp(text)) out += text
                        else if (looksLikeIp(host)) out += host
                        else if (host.isNotBlank() && host.any { it == '.' }) resolve(host).forEach { out += it }
                    }
                    is JsonObject -> {
                        for (key in listOf("publicIp", "endpoint", "host", "ip", "ssh_host")) el[key]?.let(::walk)
                        el.values.forEach(::walk)
                    }
                    is JsonArray -> el.forEach(::walk)
                    else -> {}
                }
            }
            walk(protocols)
            return out.toList()
        }

        internal fun ipsOf(n: AdminNode): List<String> {
            val out = linkedSetOf<String>()
            n.publicIp?.let { if (looksLikeIp(it)) out += it }
            n.endpoint?.substringBeforeLast(':')?.removePrefix("[")?.removeSuffix("]")?.let { host ->
                if (looksLikeIp(host)) out += host
                else resolve(host).forEach { out += it }
            }
            n.hostname?.let { host ->
                if (looksLikeIp(host)) out += host else resolve(host).forEach { out += it }
            }
            n.vless?.host?.let { host ->
                if (looksLikeIp(host)) out += host else resolve(host).forEach { out += it }
            }
            return out.toList()
        }

        internal fun targetOf(n: AdminNode): Pair<String, Int>? {
            val ep = n.endpoint
            if (!ep.isNullOrBlank()) {
                val host = ep.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                val port = ep.substringAfterLast(':').toIntOrNull() ?: 443
                if (host.isNotBlank()) return host to port
            }
            n.vless?.host?.let { return it to (n.vless?.transports?.firstOrNull()?.port ?: 443) }
            n.hostname?.let { return it to 443 }
            n.publicIp?.let { return it to 443 }
            return null
        }

        private fun looksLikeIp(s: String) = s.any { it == '.' || it == ':' } && s.none { it.isLetter() && it !in 'a'..'f' && it !in 'A'..'F' }

        private fun resolve(host: String): List<String> =
            runCatching { InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }.getOrDefault(emptyList())

        suspend fun tcpPing(mode: Mode, host: String, port: Int): Double? {
            if (mode == Mode.TEST) return null
            return withContext(Dispatchers.IO) {
                val t0 = System.nanoTime()
                runCatching {
                    Socket().use { s -> s.connect(InetSocketAddress(host, port), 800) }
                    (System.nanoTime() - t0) / 1_000_000.0
                }.getOrNull()
            }
        }
    }
}
