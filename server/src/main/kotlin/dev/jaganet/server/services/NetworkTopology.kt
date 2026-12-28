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
    /** Profile ids behind a grouped balancer. Empty for clients and exits. */
    val serverIds: List<String> = emptyList(),
    /** Identifier the user list should filter by. Exit cards use the exit id so cascade users stay included. */
    val filterServerId: String? = null,
    /** Sticky assignment count on this exit, when sticky balancing is on. */
    val stickyAssigned: Int? = null,
    /** healthy, draining or dead, when sticky balancing is on. */
    val stickyHealth: String? = null,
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
    /** disabled, maintenance, waiting, stale or unused */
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
    /** Sticky assignment counts, exit health and recent drain or failover events. */
    val sticky: TopologySticky? = null,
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
    private val sticky: StickyBalancerService? = null,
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
        val samples = latencyWindow(now)
        val connected = ctx.db.run { sql -> ExitPresence.onlineUsersAnywhere(sql, now) }
        val byId = ov.servers.associateBy { it.id }
        val balancerOn = ctx.cfg.vlessBalancer
        val ipsById = list.associate { n ->
            val extra = sshHosts[n.id]?.let { host -> if (looksLikeIp(host)) listOf(host) else resolve(host) }.orEmpty()
            n.id to (ipsOf(n) + ipsFrom(protocols[n.id]) + extra).distinct()
        }
        val entryRows = list.filter { balancerOn && it.cascadeRole == CASCADE_ENTRY && it.active && !it.maintenance && it.status != NodeStatus.MAINTENANCE }
        val groups = entryRows.groupBy { hostOf(it) }.values.toList()
        val groupOf = groups.flatMap { g -> g.map { it.id to g } }.toMap()
        val liveTargets = liveExitTargets(samples, groupOf.keys)
        val selected = entryRows.flatMap { reports[it.id]?.balancer?.selected.orEmpty() }
        val routed = routedServerIds(list, liveTargets, ipsById) + list.filter { n -> selected.any { tokenMatches(it, n, ipsById[n.id].orEmpty()) } }.map { it.id }
        val inactive = list.mapNotNull { n ->
            val reason = inactiveReason(n, byId[n.id]) ?: return@mapNotNull null
            if (reason == "stale" && (n.id in routed || n.cascadeRole == CASCADE_ENTRY && groupOf[n.id]?.any { it.id in routed || inactiveReason(it, byId[it.id]) == null } == true)) null
            else TopologyInactive(n.id, n.displayName ?: n.name, reason)
        }
        val live = list.filter { n -> inactive.none { it.id == n.id } }
        val pings = pingAll(live)
        val groupsLive = groups.map { g -> g.filter { n -> live.any { it.id == n.id } } }.filter { it.isNotEmpty() }

        val nodesOut = mutableListOf<TopologyNode>()
        nodesOut += TopologyNode(id = CLIENTS, role = "clients", name = "Clients", health = "ok", online = connected)

        val balancerNodes = groupsLive.map { g -> balancerNode(g, byId, reports, samples, pings) }
        val nameCount = balancerNodes.groupingBy { it.name }.eachCount()
        val balancerOnline = ctx.db.run { sql ->
            groupsLive.associate { g -> g.first().id to ExitPresence.onlineUsersOn(sql, g.map { it.id }, now).size }
        }
        for ((g, node) in groupsLive.zip(balancerNodes)) {
            val label = if ((nameCount[node.name] ?: 0) > 1) "${node.name} (${firstLabel(hostOf(g.first()))})" else node.name
            nodesOut += node.copy(name = label, online = balancerOnline[g.first().id] ?: 0, filterServerId = node.id)
        }

        val exitNodes = linkedMapOf<String, TopologyNode>()
        val exitIps = mutableMapOf<String, List<String>>()
        for (target in liveTargets) {
            val matched = matchServer(target.target, list, ipsById)
            if (matched != null && inactiveReason(matched, byId[matched.id]) in setOf("disabled", "maintenance", "waiting", "off")) continue
            val ips = (matched?.let { ipsById[it.id] }.orEmpty() + listOfNotNull(dashedIp(target.target))).distinct()
            val host = ips.firstNotNullOfOrNull { hosting[it] }
            val id = matched?.id ?: "exit-${dashedIp(target.target) ?: target.target}"
            if (id in exitNodes) continue
            val ping = target.ms
            val base = if (matched != null) {
                nodeOf(matched, byId[matched.id], reports[matched.id], ping, role = "exit", healthyExits = null, hosting = host, block = blockOf(ips))
            } else {
                TopologyNode(id = id, role = "exit", name = exitTitle(host, target.target), health = "ok", pingMs = ping, hosting = host)
            }
            exitNodes[id] = base.copy(
                name = matched?.let { it.displayName ?: it.name } ?: exitTitle(host, target.target),
                location = host?.location?.takeIf { it.isNotBlank() } ?: matched?.city?.takeIf { it.isNotBlank() },
                pingMs = ping ?: base.pingMs,
                hosting = host ?: base.hosting,
            )
            exitIps[id] = ips
        }
        if (groupsLive.isEmpty()) {
            for (n in live.filter { it.cascadeRole != CASCADE_ENTRY || !balancerOn }) {
                if (n.cascadeRole == CASCADE_ENTRY) continue
                val ips = ipsById[n.id].orEmpty()
                val host = ips.firstNotNullOfOrNull { hosting[it] }
                val traffic = ((byId[n.id]?.rxBps ?: n.rxBps ?: 0) + (byId[n.id]?.txBps ?: n.txBps ?: 0)) > 0
                val users = (byId[n.id]?.online ?: n.online) > 0
                if (!traffic && !users && n.state != NodeState.ONLINE) continue
                exitNodes[n.id] = nodeOf(n, byId[n.id], reports[n.id], pings[n.id] ?: reports[n.id]?.system?.pingMs, "exit", null, host, blockOf(ips))
                    .copy(location = host?.location?.takeIf { it.isNotBlank() } ?: n.city.takeIf { it.isNotBlank() })
            }
        } else {
            for (n in live.filter { it.cascadeRole == CASCADE_EXIT || (it.cascadeRole != CASCADE_ENTRY && it.id !in exitNodes) }) {
                val targeted = n.id in routed
                val users = (byId[n.id]?.online ?: n.online) > 0
                val traffic = ((byId[n.id]?.rxBps ?: n.rxBps ?: 0) + (byId[n.id]?.txBps ?: n.txBps ?: 0)) > 0
                if (!targeted && !users && !traffic) continue
                if (n.id in exitNodes) continue
                val ips = ipsById[n.id].orEmpty()
                val host = ips.firstNotNullOfOrNull { hosting[it] }
                exitNodes[n.id] = nodeOf(n, byId[n.id], reports[n.id], null, "exit", null, host, blockOf(ips))
                    .copy(location = host?.location?.takeIf { it.isNotBlank() } ?: n.city.takeIf { it.isNotBlank() })
            }
        }
        nodesOut += exitNodes.values
        val traffic = ctx.db.run { sql -> loadHopTraffic(sql, now) }
        val edges = mutableListOf<TopologyEdge>()
        val first = nodesOut.filter { it.role == if (groupsLive.isNotEmpty()) "balancer" else "exit" }
        val firstSamples = first.associate { n -> n.id to clientSamples(n, samples) }
        val firstTotal = firstSamples.values.sum()
        for (n in first) {
            val share = if (firstTotal > 0) (firstSamples[n.id] ?: 0).toDouble() / firstTotal else if (first.isNotEmpty()) 1.0 / first.size else null
            edges += TopologyEdge(CLIENTS, n.id, pingMs = n.pingMs, trafficShare = share)
        }
        val byteMbps = mutableMapOf<String, Double>()
        for (b in nodesOut.filter { it.role == "balancer" }) {
            val routes = routesOf(b, samples, exitNodes, exitIps, list, ipsById, reports)
            val ids = b.serverIds.ifEmpty { listOf(b.id) }.toSet()
            val weights = hopWeights(routes, ids, traffic, exitNodes, exitIps, list, ipsById, reports)
            val total = weights.sum()
            routes.forEachIndexed { i, r ->
                val share = if (total > 0) weights[i].toDouble() / total else if (routes.isNotEmpty()) 1.0 / routes.size else null
                edges += TopologyEdge(b.id, r.exitId, pingMs = r.ms, trafficShare = share)
                val bytes = bytesForExit(r.exitId, ids, traffic, exitNodes, exitIps, list, ipsById)
                if (bytes > 0) {
                    val mbps = bytes.toDouble() * 8.0 / traffic.seconds.coerceAtLeast(1) / 1_000_000.0
                    byteMbps[r.exitId] = (byteMbps[r.exitId] ?: 0.0) + mbps
                }
            }
        }
        val unused = mutableListOf<TopologyInactive>()
        if (edges.any { it.from != CLIENTS }) {
            val linked = edges.filter { it.from != CLIENTS }.map { it.to }.toSet()
            val drop = nodesOut.filter { it.role == "exit" && it.id !in linked && (it.online ?: 0) == 0 }
            nodesOut.removeAll(drop.toSet())
            unused += drop.map { TopologyInactive(it.id, it.name, "unused") }
            val shown = nodesOut.map { it.id }.toSet()
            unused += live.filter { n ->
                n.cascadeRole != CASCADE_ENTRY && n.id !in shown && unused.none { it.id == n.id } && inactive.none { it.id == n.id }
            }.map { TopologyInactive(it.id, it.displayName ?: it.name, "unused") }
        }
        attributeExits(nodesOut, edges, byteMbps)
        ctx.db.run { sql ->
            val presence = ExitPresence.loadContext(sql, now)
            for (i in nodesOut.indices) {
                val node = nodesOut[i]
                if (node.role != "exit") continue
                val online = presence.onlineUserIds(node.id).size
                nodesOut[i] = node.copy(online = online, filterServerId = presence.resolveKey(node.id))
            }
        }
        val healthy = nodesOut.count { it.role == "exit" && it.health == "ok" }
        for (i in nodesOut.indices) {
            if (nodesOut[i].role == "balancer") nodesOut[i] = nodesOut[i].copy(healthyExits = healthy)
        }

        val stickyView = sticky?.topology(lang)
        if (stickyView != null && stickyView.enabled) {
            ctx.db.run { sql ->
                val presence = ExitPresence.loadContext(sql, now)
                for (i in nodesOut.indices) {
                    val node = nodesOut[i]
                    if (node.role != "exit") continue
                    val ref = presence.resolve(node.id)
                    val country = list.firstOrNull { it.id == node.id }?.countryCode
                    val rows = stickyView.exits.filter { row ->
                        stickyMatches(node, row, country) ||
                            row.outboundTag in ref.tags ||
                            (ref.serverId != null && row.exitId == ref.serverId) ||
                            presence.serverIdForTag(row.outboundTag) == node.id
                    }
                    if (rows.isEmpty()) continue
                    val health = when {
                        rows.any { it.health == "dead" } -> "dead"
                        rows.any { it.health == "draining" } -> "draining"
                        else -> "healthy"
                    }
                    nodesOut[i] = node.copy(stickyAssigned = rows.sumOf { it.assigned }, stickyHealth = health)
                }
            }
        }

        val incidentNodes = live + entryRows
        return TopologyRes(
            now = now.toString(),
            entry = TopologyEntry(connected),
            nodes = nodesOut,
            edges = edges,
            incidents = incidents(now, incidentNodes, edges).map { inc ->
                val grouped = inc.nodeId?.let { groupOf[it]?.let { g -> balancerId(g, byId) } }
                if (grouped != null) inc.copy(nodeId = grouped) else inc
            },
            hostkeyConfigured = hostkey.enabled,
            inactive = inactive + unused,
            sticky = stickyView,
        )
    }

    private data class SampleAgg(val nodeId: String, val leg: String, val target: String, val p50: Double?, val probe: Double?, val retrans: Double?, val samples: Int) {
        val ms: Double? get() = p50 ?: probe
    }

    private data class Route(val exitId: String, val ms: Double?, val samples: Int)

    private suspend fun latencyWindow(now: Instant): List<SampleAgg> = ctx.db.run { sql ->
        sql.query(
            """SELECT node_id, leg, target, avg(p50_ms) AS p50, avg(probe_rtt_ms) AS probe, avg(retrans_pct) AS retrans, coalesce(sum(sample_count),0)::int AS samples
               FROM node_latency_samples WHERE ts >= ? GROUP BY node_id, leg, target""",
            now.minus(Duration.ofMinutes(15)),
        ).map { r ->
            SampleAgg(
                r.str("node_id"), r.str("leg"), r.str("target"),
                (r["p50"] as Number?)?.toDouble(), (r["probe"] as Number?)?.toDouble(), (r["retrans"] as Number?)?.toDouble(),
                r.int("samples"),
            )
        }
    }

    private data class HopTraffic(
        val bytes: Map<Pair<String, String>, Long>,
        val assigned: Map<Pair<String, String>, Int>,
        val seconds: Long,
    )

    private fun loadHopTraffic(sql: dev.jaganet.server.db.Sql, now: Instant): HopTraffic {
        val since = now.minus(Duration.ofMinutes(15))
        val bytes = mutableMapOf<Pair<String, String>, Long>()
        val rows = sql.query(
            """SELECT DISTINCT ON (node_id, ts) node_id, meta_json -> 'host' -> 'balancerExits' AS balancer_exits
                 FROM node_latency_samples
                WHERE ts >= ? AND meta_json -> 'host' -> 'balancerExits' IS NOT NULL
                ORDER BY node_id, ts""",
            since,
        )
        for (r in rows) {
            val exits = r.jsonOrNull("balancer_exits") ?: continue
            for ((tag, el) in exits) {
                val n = (el as? JsonPrimitive)?.content?.toLongOrNull() ?: continue
                if (n <= 0L) continue
                val key = r.str("node_id") to tag
                bytes[key] = (bytes[key] ?: 0L) + n
            }
        }
        val assigned = sql.query(
            "SELECT entry_server_id, exit_outbound_tag, count(*)::int AS n FROM user_exit_assignments GROUP BY entry_server_id, exit_outbound_tag",
        ).associate { (it.str("entry_server_id") to it.str("exit_outbound_tag")) to it.int("n") }
        return HopTraffic(bytes, assigned, 15 * 60)
    }

    private fun hopWeights(
        routes: List<Route>,
        entryIds: Set<String>,
        traffic: HopTraffic,
        exits: Map<String, TopologyNode>,
        exitIps: Map<String, List<String>>,
        list: List<AdminNode>,
        ipsById: Map<String, List<String>>,
        reports: Map<String, StoredReport?>,
    ): List<Long> {
        val bytes = routes.map { bytesForExit(it.exitId, entryIds, traffic, exits, exitIps, list, ipsById) }
        if (bytes.sum() > 0L) return bytes
        val assigned = routes.map { assignedForExit(it.exitId, entryIds, traffic, exits, exitIps, list, ipsById) }
        if (assigned.sum() > 0L) return assigned
        val connections = routes.map { connectionsForExit(it.exitId, entryIds, reports, exits, exitIps, list, ipsById) }
        if (connections.sum() > 0L) return connections
        return routes.map { 1L }
    }

    private fun bytesForExit(
        exitId: String,
        entryIds: Set<String>,
        traffic: HopTraffic,
        exits: Map<String, TopologyNode>,
        exitIps: Map<String, List<String>>,
        list: List<AdminNode>,
        ipsById: Map<String, List<String>>,
    ): Long = traffic.bytes.entries.sumOf { (key, n) ->
        val (entryId, tag) = key
        if (entryId in entryIds && exitIdOf(tag, exits, exitIps, list, ipsById) == exitId) n else 0L
    }

    private fun assignedForExit(
        exitId: String,
        entryIds: Set<String>,
        traffic: HopTraffic,
        exits: Map<String, TopologyNode>,
        exitIps: Map<String, List<String>>,
        list: List<AdminNode>,
        ipsById: Map<String, List<String>>,
    ): Long = traffic.assigned.entries.sumOf { (key, n) ->
        val (entryId, tag) = key
        if (entryId in entryIds && exitIdOf(tag, exits, exitIps, list, ipsById) == exitId) n.toLong() else 0L
    }

    private fun connectionsForExit(
        exitId: String,
        entryIds: Set<String>,
        reports: Map<String, StoredReport?>,
        exits: Map<String, TopologyNode>,
        exitIps: Map<String, List<String>>,
        list: List<AdminNode>,
        ipsById: Map<String, List<String>>,
    ): Long {
        var total = 0L
        for (id in entryIds) {
            val conn = reports[id]?.balancer?.connections ?: continue
            for ((tag, el) in conn) {
                if (exitIdOf(tag, exits, exitIps, list, ipsById) != exitId) continue
                total += (el as? JsonPrimitive)?.content?.toLongOrNull() ?: 0L
            }
        }
        return total
    }

    private fun exitIdOf(
        tag: String,
        exits: Map<String, TopologyNode>,
        exitIps: Map<String, List<String>>,
        list: List<AdminNode>,
        ipsById: Map<String, List<String>>,
    ): String? {
        val server = matchServer(tag, list, ipsById)
        if (server != null && server.id in exits) return server.id
        val ip = dashedIp(tag)
        if (ip != null) {
            exits.entries.firstOrNull { (id, _) -> ip in exitIps[id].orEmpty() }?.key?.let { return it }
            val synthetic = "exit-$ip".replace('.', '-')
            if (synthetic in exits) return synthetic
            val dashed = "exit-${ip.replace('.', '-')}"
            if (dashed in exits) return dashed
        }
        if (tag in exits) return tag
        val named = "exit-${tag.removePrefix(XrayBalancer.PREFIX)}"
        if (named in exits) return named
        if ("exit-$tag" in exits) return "exit-$tag"
        return exits.keys.firstOrNull { stickyMatches(exits[it]!!, TopologyStickyExit("", it, tag, 0, "healthy")) }
    }

    private fun liveExitTargets(samples: List<SampleAgg>, entryIds: Set<String>): List<SampleAgg> {
        val live = samples.filter { it.leg == "entry_to_exit" && it.nodeId in entryIds && it.samples > 0 && it.ms != null }
        val real = live.filterNot { it.target.lowercase().endsWith("-cdn") }
        return if (real.isNotEmpty()) real else live.filter { it.samples >= 100 }
    }

    private fun routedServerIds(list: List<AdminNode>, targets: List<SampleAgg>, ipsById: Map<String, List<String>>): Set<String> =
        targets.mapNotNull { matchServer(it.target, list, ipsById)?.id }.toSet()

    private fun balancerNode(
        group: List<AdminNode>,
        byId: Map<String, OverviewServer>,
        reports: Map<String, StoredReport?>,
        samples: List<SampleAgg>,
        pings: Map<String, Double?>,
    ): TopologyNode {
        val metrics = group.maxBy { byId[it.id]?.lastReportAt ?: it.lastReportAt ?: "" }
        val rep = representative(group, byId)
        val ids = group.map { it.id }
        val client = samples.filter { it.nodeId in ids && it.leg == "client_to_entry" }
        val ping = client.mapNotNull { it.p50 }.averageOrNull() ?: pings[metrics.id] ?: reports[metrics.id]?.system?.pingMs
        val loss = client.mapNotNull { it.retrans }.averageOrNull() ?: reports[metrics.id]?.system?.packetLoss
        val online = group.sumOf { byId[it.id]?.online ?: it.online }
        val health = group.map { byId[it.id]?.health }.let { hs -> if (hs.any { it == "down" }) "danger" else if (hs.any { it == "warn" || it == "off" }) "warn" else "ok" }
        return nodeOf(metrics, byId[metrics.id], reports[metrics.id], ping, "balancer", null, null, null).copy(
            id = rep.id,
            name = rep.displayName ?: rep.name,
            online = online,
            pingMs = ping,
            packetLoss = loss,
            health = health,
            serverIds = ids,
        )
    }

    private fun attributeExits(
        nodes: MutableList<TopologyNode>,
        edges: List<TopologyEdge>,
        byteMbps: Map<String, Double>,
    ) {
        val balancers = nodes.filter { it.role == "balancer" }.associateBy { it.id }
        val hops = edges.filter { it.from in balancers && it.trafficShare != null }
        if (hops.isEmpty()) return
        for (i in nodes.indices) {
            val node = nodes[i]
            if (node.role != "exit") continue
            val incoming = hops.filter { it.to == node.id }
            if (incoming.isEmpty()) continue
            val ownRate = (node.rxMbps ?: 0.0) > 0.0 || (node.txMbps ?: 0.0) > 0.0
            val fromBytes = byteMbps[node.id]
            val rx = if (ownRate) node.rxMbps else if (fromBytes != null) 0.0 else node.rxMbps
            val tx = if (ownRate) node.txMbps else fromBytes ?: node.txMbps
            nodes[i] = node.copy(rxMbps = rx, txMbps = tx, filterServerId = node.id)
        }
    }

    private fun representative(group: List<AdminNode>, byId: Map<String, OverviewServer>): AdminNode {
        val visible = group.filter { it.inSubscription }
        val pool = visible.ifEmpty { group }
        return pool.sortedWith(compareByDescending<AdminNode> { byId[it.id]?.online ?: it.online }.thenBy { it.id }).first()
    }

    private fun balancerId(group: List<AdminNode>, byId: Map<String, OverviewServer>): String =
        representative(group, byId).id

    private fun clientSamples(node: TopologyNode, samples: List<SampleAgg>): Int {
        val ids = node.serverIds.ifEmpty { listOf(node.id) }.toSet()
        return samples.filter { it.nodeId in ids && it.leg == "client_to_entry" }.sumOf { it.samples }
    }

    private fun routesOf(
        balancer: TopologyNode,
        samples: List<SampleAgg>,
        exits: Map<String, TopologyNode>,
        exitIps: Map<String, List<String>>,
        list: List<AdminNode>,
        ipsById: Map<String, List<String>>,
        reports: Map<String, StoredReport?>,
    ): List<Route> {
        val ids = balancer.serverIds.ifEmpty { listOf(balancer.id) }.toSet()
        val rows = liveExitTargets(samples.filter { it.nodeId in ids }, ids)
        if (rows.isEmpty()) {
            val tokens = ids.flatMap { id -> reports[id]?.balancer?.selected.orEmpty() }
            return exits.keys.mapNotNull { exitId ->
                val server = list.firstOrNull { it.id == exitId } ?: return@mapNotNull null
                if (tokens.isEmpty() || tokens.any { tokenMatches(it, server, ipsById[server.id].orEmpty()) }) Route(exitId, null, 1) else null
            }
        }
        val grouped = rows.groupBy { row ->
            val server = matchServer(row.target, list, ipsById)
            server?.id ?: exits.entries.firstOrNull { (id, _) ->
                val ip = dashedIp(row.target)
                ip != null && ip in exitIps[id].orEmpty()
            }?.key ?: "exit-${dashedIp(row.target) ?: row.target}"
        }
        return grouped.mapNotNull { (exitId, part) ->
            if (exitId !in exits) return@mapNotNull null
            val weight = part.sumOf { it.samples }.coerceAtLeast(1)
            val ms = part.mapNotNull { it.ms }.let { vals -> if (vals.isEmpty()) null else vals.average() }
            Route(exitId, ms, weight)
        }
    }

    private fun matchServer(target: String, list: List<AdminNode>, ipsById: Map<String, List<String>>): AdminNode? {
        val raw = target.trim().lowercase()
        val bare = raw.removePrefix(XrayBalancer.PREFIX)
        val ip = dashedIp(target)
        return list.firstOrNull { n ->
            if (!n.active || n.maintenance || n.status == NodeStatus.MAINTENANCE) return@firstOrNull false
            val ips = ipsById[n.id].orEmpty()
            tokenMatches(target, n, ips) ||
                (ip != null && ip in ips) ||
                (n.id.length >= 3 && (bare.contains(n.id.lowercase()) || raw.contains(n.id.lowercase()))) ||
                suffixMatch(bare, n)
        }
    }

    private fun suffixMatch(bare: String, n: AdminNode): Boolean {
        val suffix = bare.substringAfterLast('-').substringAfterLast('.')
        if (suffix.length != 2) return false
        if (n.countryCode.equals(suffix, ignoreCase = true)) return true
        val host = hostOf(n)
        return host.startsWith("$suffix.") || host.startsWith(suffix)
    }

    private fun exitTitle(host: HostingInfo?, target: String): String {
        host?.hostname?.takeIf { it.isNotBlank() }?.let { return it }
        val short = target.substringAfterLast('-').take(12)
        val loc = host?.location?.takeIf { it.isNotBlank() }
        return if (loc != null) "$loc $short" else target.removePrefix(XrayBalancer.PREFIX)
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

        /** Split [total] by [shares] with largest-remainder rounding so the parts sum to [total]. */
        internal fun allocate(total: Int, shares: List<Double>): List<Int> {
            if (shares.isEmpty()) return emptyList()
            if (total <= 0) return List(shares.size) { 0 }
            val raw = shares.map { total * it.coerceAtLeast(0.0) }
            val parts = raw.map { kotlin.math.floor(it).toInt() }.toMutableList()
            var left = total - parts.sum()
            val order = raw.indices.sortedWith(compareByDescending<Int> { raw[it] - parts[it] }.thenBy { it })
            var i = 0
            while (left > 0) {
                parts[order[i % order.size]] += 1
                left--
                i++
            }
            return parts
        }
        internal fun dashedIp(target: String): String? = ExitPresence.canonicalIp(target)

        internal fun hostOf(n: AdminNode): String {
            val raw = n.vless?.host ?: n.hostname ?: n.endpoint?.substringBeforeLast(':') ?: n.publicIp ?: n.id
            return raw.substringBefore(':').removePrefix("[").removeSuffix("]").lowercase()
        }

        internal fun firstLabel(host: String) = host.substringBefore('.').ifBlank { host }

        private fun List<Double>.averageOrNull() = if (isEmpty()) null else average()

        internal fun hopPing(from: Double?, to: Double?): Double? = when {
            from != null && to != null -> (to - from).coerceAtLeast(0.0)
            else -> to ?: from
        }

        internal fun stickyMatches(node: TopologyNode, row: TopologyStickyExit, countryCode: String? = null): Boolean {
            if (node.id.equals(row.exitId, true) || node.id.equals(row.outboundTag, true)) return true
            if (!row.exitId.isBlank() && node.filterServerId.equals(row.exitId, true)) return true
            val tag = row.outboundTag.lowercase()
            val bare = tag.removePrefix(XrayBalancer.PREFIX)
            val nodeBare = node.id.lowercase().removePrefix("exit-").removePrefix(XrayBalancer.PREFIX)
            if (node.id.equals(bare, true) || node.id.equals("exit-$bare", true) || nodeBare == bare) return true
            val nodeIp = ExitPresence.canonicalIp(node.id)
            val rowIp = ExitPresence.canonicalIp(row.outboundTag) ?: ExitPresence.canonicalIp(row.exitId)
            if (nodeIp != null && rowIp != null && nodeIp == rowIp) return true
            val code = ExitPresence.shortCode(row.outboundTag)
            if (code != null && code.length == 2) {
                if (countryCode.equals(code, true)) return true
                if (node.location.equals(code, true)) return true
            }
            return node.name.equals(row.outboundTag, true)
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
