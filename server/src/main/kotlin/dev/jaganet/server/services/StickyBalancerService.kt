package dev.jaganet.server.services

import dev.jaganet.api.NodeStatus
import dev.jaganet.api.Protocols
import dev.jaganet.server.Ctx
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

@Serializable
data class NodeExitRoute(
    val outboundTag: String,
    val backupTags: List<String> = emptyList(),
    val users: List<String> = emptyList(),
)

@Serializable
data class NodeExitRouting(
    val revision: String,
    val mode: String = "sticky",
    val exits: List<NodeExitRoute> = emptyList(),
    val defaultBalancerTag: String = XrayBalancer.BALANCER,
)

@Serializable
data class TopologyStickyExit(
    val entryId: String,
    val exitId: String,
    val outboundTag: String,
    val assigned: Int,
    /** healthy, draining or dead */
    val health: String,
)

@Serializable
data class TopologyStickyEvent(
    val ts: String,
    val kind: String,
    val entryId: String,
    val exitId: String? = null,
    val userCount: Int = 0,
    val message: String,
)

@Serializable
data class TopologyStickyRevision(
    val entryId: String,
    val latest: String,
    val applied: String? = null,
)

@Serializable
data class TopologySticky(
    val enabled: Boolean,
    val exits: List<TopologyStickyExit> = emptyList(),
    val recent: List<TopologyStickyEvent> = emptyList(),
    val revisions: List<TopologyStickyRevision> = emptyList(),
)

/**
 * Periodic sticky assignment of entry users to exit outbound tags.
 * Candidate exits come from the entry node's reported balancer pool, not from every cascade_role = exit row.
 */
class StickyBalancerService(private val ctx: Ctx) {
    private val log = LoggerFactory.getLogger("sticky-balancer")
    private val cfg get() = ctx.cfg.sticky
    val enabled get() = cfg.enabled

    suspend fun tick() {
        if (!enabled) return
        val entries = ctx.db.run { sql ->
            sql.query(
                "SELECT id FROM servers WHERE cascade_role = ? AND active AND (protocols -> 'vless') IS NOT NULL ORDER BY id",
                CASCADE_ENTRY,
            ).map { it.str("id") }
        }
        for (id in entries) {
            runCatching { tickEntry(id) }.onFailure { log.warn("sticky balancer tick failed for entry {}: {}", id, it.message) }
        }
    }

    suspend fun tickEntry(entryId: String): StickyTickResult? {
        if (!enabled) return null
        val now = ctx.now()
        val snapshot = ctx.db.run { sql -> load(sql, entryId, now) } ?: return null
        if (snapshot.exits.size < 2) return null
        val result = StickyBalancer.tick(cfg, snapshot.input)
        val changed = persist(entryId, now, snapshot, result)
        if (changed) ctx.nodeHub.changed(entryId)
        return result
    }

    suspend fun routingFor(sql: Sql, entryId: String): NodeExitRouting? {
        if (!enabled) return null
        val rev = sql.one("SELECT revision FROM sticky_routing_revisions WHERE entry_server_id=?", entryId)?.long("revision") ?: return null
        val rows = sql.query(
            "SELECT user_uuid, exit_outbound_tag FROM user_exit_assignments WHERE entry_server_id=? ORDER BY exit_outbound_tag, user_uuid",
            entryId,
        )
        if (rows.isEmpty()) return null
        val byTag = rows.groupBy { it.str("exit_outbound_tag") }
        val healthyTags = sql.query(
            """SELECT exit_outbound_tag FROM exit_balancer_state
               WHERE entry_server_id=? AND health = 'healthy'
               ORDER BY exit_outbound_tag""",
            entryId,
        ).map { it.str("exit_outbound_tag") }.ifEmpty { byTag.keys.sorted() }
        val exits = byTag.map { (tag, users) ->
            NodeExitRoute(
                outboundTag = tag,
                backupTags = healthyTags.filter { it != tag }.ifEmpty { byTag.keys.filter { it != tag }.sorted() },
                users = users.map { it.str("user_uuid") },
            )
        }
        return NodeExitRouting(revision = rev.toString(), exits = exits)
    }

    suspend fun topology(lang: dev.jaganet.api.i18n.Lang): TopologySticky {
        if (!enabled) return TopologySticky(enabled = false)
        return ctx.db.run { sql ->
            val assigned = sql.query(
                "SELECT entry_server_id, exit_outbound_tag, count(*)::int AS n FROM user_exit_assignments GROUP BY entry_server_id, exit_outbound_tag",
            ).associate { (it.str("entry_server_id") to it.str("exit_outbound_tag")) to it.int("n") }
            val exits = sql.query(
                "SELECT entry_server_id, exit_server_id, exit_outbound_tag, health FROM exit_balancer_state ORDER BY entry_server_id, exit_outbound_tag",
            ).map { r ->
                val health = when (r.str("health")) {
                    "degraded" -> "draining"
                    "dead" -> "dead"
                    else -> "healthy"
                }
                val tag = r.str("exit_outbound_tag")
                TopologyStickyExit(
                    entryId = r.str("entry_server_id"),
                    exitId = r.strOrNull("exit_server_id") ?: tag,
                    outboundTag = tag,
                    assigned = assigned[r.str("entry_server_id") to tag] ?: 0,
                    health = health,
                )
            }
            val recent = sql.query(
                "SELECT ts, entry_server_id, exit_server_id, exit_outbound_tag, kind, user_count FROM balancer_events ORDER BY ts DESC LIMIT 20",
            ).map { r ->
                TopologyStickyEvent(
                    ts = r.instant("ts").toString(),
                    kind = r.str("kind"),
                    entryId = r.str("entry_server_id"),
                    exitId = r.strOrNull("exit_server_id") ?: r.strOrNull("exit_outbound_tag"),
                    userCount = r.int("user_count"),
                    message = eventMessage(
                        lang,
                        r.str("kind"),
                        r.int("user_count"),
                        r.str("entry_server_id"),
                        r.strOrNull("exit_server_id") ?: r.strOrNull("exit_outbound_tag"),
                    ),
                )
            }
            val revisions = sql.query(
                """SELECT r.entry_server_id, r.revision, s.report
                   FROM sticky_routing_revisions r JOIN servers s ON s.id = r.entry_server_id
                   ORDER BY r.entry_server_id""",
            ).map { r ->
                TopologyStickyRevision(
                    entryId = r.str("entry_server_id"),
                    latest = r.long("revision").toString(),
                    applied = storedReport(r)?.routingRevision,
                )
            }
            TopologySticky(enabled = true, exits = exits, recent = recent, revisions = revisions)
        }
    }

    suspend fun prune() {
        ctx.db.run { it.exec("DELETE FROM balancer_events WHERE ts < ?", ctx.now().minus(Duration.ofDays(30))) }
    }

    private data class Loaded(val input: StickyTickInput, val exits: List<ExitSnapshot>)

    private fun load(sql: Sql, entryId: String, now: Instant): Loaded? {
        val entry = sql.one("SELECT * FROM servers WHERE id=?", entryId) ?: return null
        if (entry.strOrNull("cascade_role") != CASCADE_ENTRY) return null
        val users = sql.query(
            """SELECT DISTINCT ON (peer_key) peer_key, seen FROM (
                 SELECT t.peer_key, t.last_seen_at AS seen FROM tunnels t
                   JOIN devices d ON d.id = t.device_id JOIN users u ON u.id = d.user_id
                   WHERE t.server_id=? AND t.protocol=? AND u.blocked_at IS NULL
                 UNION ALL
                 SELECT r.peer_key, r.last_seen_at FROM vless_replicas r
                   JOIN devices d ON d.id = r.device_id JOIN users u ON u.id = d.user_id
                   WHERE r.server_id=? AND u.blocked_at IS NULL
               ) p ORDER BY peer_key, seen DESC NULLS LAST""",
            entryId, Protocols.VLESS, entryId,
        ).map { UserOnEntry(it.str("peer_key"), it.instantOrNull("seen")) }
        val tags = discoverTags(sql, entry)
        if (tags.size < 2) return null
        val assignments = sql.query("SELECT * FROM user_exit_assignments WHERE entry_server_id=?", entryId).associate { r ->
            r.str("user_uuid") to StickyAssignment(
                r.str("user_uuid"), r.str("exit_outbound_tag"), r.str("exit_outbound_tag"),
                r.instant("assigned_at"), r.instant("last_moved_at"), r.str("move_reason"),
                r.strOrNull("exit_server_id"),
            )
        }
        val runtime = sql.query("SELECT * FROM exit_balancer_state WHERE entry_server_id=?", entryId).associate { r ->
            r.str("exit_outbound_tag") to ExitRuntime(
                health = when (r.str("health")) {
                    "degraded" -> ExitHealth.DEGRADED
                    "dead" -> ExitHealth.DEAD
                    else -> ExitHealth.HEALTHY
                },
                degradeTicks = r.int("degrade_ticks"),
                recoverTicks = r.int("recover_ticks"),
                lastDrainAt = r.instantOrNull("last_drain_at"),
                score = (r["last_score"] as Number?)?.toDouble() ?: 0.0,
            )
        }
        val counts = assignments.values.groupingBy { it.exitId }.eachCount()
        val servers = sql.query("SELECT * FROM servers WHERE id <> ?", entryId)
        val exits = tags.map { tag -> snapshotOf(sql, entry, tag, servers, now, counts[tag] ?: 0) }
        return Loaded(StickyTickInput(now, users, exits, assignments, runtime), exits)
    }

    /**
     * Candidate exits come only from STICKY_BALANCER_EXITS or the entry's reported balancer pool.
     * Latency targets and host.balancerExits are telemetry lookups, never a source of new tags.
     */
    internal fun discoverTags(sql: Sql, entry: Row): List<String> {
        val configured = cfg.exitTags.map { it.trim() }.filter { it.isNotEmpty() }
        val reported = storedReport(entry)?.balancer?.let { b -> (b.exits + b.selector).map { it.trim() }.filter { it.isNotEmpty() } }.orEmpty()
        val source = if (configured.isNotEmpty()) configured else reported
        return source.distinct().filter { allowedExitTag(it, configured.isNotEmpty()) }
    }

    private fun snapshotOf(sql: Sql, entry: Row, tag: String, servers: List<Row>, now: Instant, assigned: Int): ExitSnapshot {
        val matched = matchServer(tag, servers) ?: ExitPresence.serverIdForTag(sql, tag)?.let { id -> servers.firstOrNull { it.str("id") == id } }
        val hop = latestHop(sql, entry.str("id"), tag)
        val serverReport = matched?.let { storedReport(it) }
        val metrics = matched?.let { sql.one("SELECT cpu, rx_bps, tx_bps FROM node_metrics WHERE server_id=? ORDER BY ts DESC LIMIT 1", it.str("id")) }
        val cpu = serverReport?.system?.cpu ?: (metrics?.get("cpu") as Number?)?.toDouble()
        // Health uses the exit node's own steal, retransmits and interface rate.
        // Entry hop samples carry the entry host metrics and must not mark every exit degraded.
        val steal = stealPercent(serverReport?.system?.steal, exitStealPct(sql, matched?.str("id")))
        val bwMetrics = listOfNotNull(
            (metrics?.get("rx_bps") as Number?)?.toLong(),
            (metrics?.get("tx_bps") as Number?)?.toLong(),
        ).maxOrNull()
        val bwHost = listOfNotNull(serverReport?.rxBps, serverReport?.txBps, bwMetrics).maxOrNull()
        val bwExit = hop?.exitBytes?.let { bytesToBps(it) }
        val bandwidth = listOfNotNull(bwHost, bwExit).maxOrNull()
        val failRate = hop?.let { s -> if (s.sampleCount > 0) s.probeFailCount.toDouble() / s.sampleCount.toDouble() else null }
        val last = matched?.instantOrNull("last_report_at") ?: hop?.at ?: entry.instantOrNull("last_report_at") ?: now
        return ExitSnapshot(
            id = tag,
            outboundTag = tag,
            lastReportAt = last,
            maintenance = matched?.bool("maintenance") ?: false,
            active = matched?.bool("active") ?: true,
            status = matched?.strOrNull("status") ?: NodeStatus.OK,
            cpu = cpu,
            steal = steal,
            p90Ms = hop?.p90,
            probeFailRate = failRate,
            sampleCount = hop?.sampleCount ?: 0,
            probeFailCount = hop?.probeFailCount ?: 0,
            retransPct = exitRetransPct(sql, matched?.str("id")),
            bandwidthBps = bandwidth,
            assignedUsers = assigned,
            serverId = matched?.str("id"),
        )
    }

    private data class Hop(
        val at: Instant?,
        val p90: Double?,
        val sampleCount: Int,
        val probeFailCount: Int,
        val retrans: Double?,
        val stealPct: Double?,
        val bpsRx: Long?,
        val bpsTx: Long?,
        val exitBytes: Long?,
    )

    private fun latestHop(sql: Sql, entryId: String, tag: String): Hop? {
        val r = sql.one(
            """SELECT ts, p90_ms, sample_count, probe_fail_count, retrans_pct, cpu_steal_pct, bps_rx, bps_tx, meta_json, target
               FROM node_latency_samples
               WHERE node_id=? AND leg='entry_to_exit' AND (target=? OR target LIKE ?)
               ORDER BY ts DESC LIMIT 1""",
            entryId, tag, "%$tag%",
        ) ?: return latestHostOnly(sql, entryId, tag)
        return hopOf(r, tag)
    }

    private fun latestHostOnly(sql: Sql, entryId: String, tag: String): Hop? {
        val r = sql.one(
            "SELECT ts, meta_json FROM node_latency_samples WHERE node_id=? ORDER BY ts DESC LIMIT 1",
            entryId,
        ) ?: return null
        return hopOf(r, tag).copy(p90 = null, sampleCount = 0, probeFailCount = 0, retrans = null, stealPct = null, bpsRx = null, bpsTx = null)
    }

    private fun exitStealPct(sql: Sql, serverId: String?): Double? {
        if (serverId == null) return null
        return sql.one(
            "SELECT cpu_steal_pct FROM node_latency_samples WHERE node_id=? AND cpu_steal_pct IS NOT NULL ORDER BY ts DESC LIMIT 1",
            serverId,
        )?.let { (it["cpu_steal_pct"] as Number?)?.toDouble() }
    }

    private fun exitRetransPct(sql: Sql, serverId: String?): Double? {
        if (serverId == null) return null
        return sql.one(
            "SELECT retrans_pct FROM node_latency_samples WHERE node_id=? AND retrans_pct IS NOT NULL ORDER BY ts DESC LIMIT 1",
            serverId,
        )?.let { (it["retrans_pct"] as Number?)?.toDouble() }
    }

    private fun hopOf(r: Row, tag: String): Hop {
        val meta = r.jsonOrNull("meta_json")
        val exits = (meta?.get("host") as? JsonObject)?.get("balancerExits") as? JsonObject
        val bytes = exits?.get(tag)?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() }
            ?: exits?.entries?.firstOrNull { it.key.equals(tag, true) }?.value?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() }
        return Hop(
            at = r.instantOrNull("ts"),
            p90 = (r["p90_ms"] as Number?)?.toDouble(),
            sampleCount = (r["sample_count"] as Number?)?.toInt() ?: 0,
            probeFailCount = (r["probe_fail_count"] as Number?)?.toInt() ?: 0,
            retrans = (r["retrans_pct"] as Number?)?.toDouble(),
            stealPct = (r["cpu_steal_pct"] as Number?)?.toDouble(),
            bpsRx = r.longOrNull("bps_rx"),
            bpsTx = r.longOrNull("bps_tx"),
            exitBytes = bytes,
        )
    }

    private suspend fun persist(entryId: String, now: Instant, loaded: Loaded, result: StickyTickResult): Boolean {
        return ctx.db.tx { sql ->
            val before = sql.query(
                "SELECT user_uuid, exit_outbound_tag, move_reason FROM user_exit_assignments WHERE entry_server_id=?",
                entryId,
            ).associate { it.str("user_uuid") to (it.str("exit_outbound_tag") to it.str("move_reason")) }
            val after = result.assignments.mapValues { it.value.outboundTag to it.value.moveReason }
            val healthBefore = sql.query(
                "SELECT exit_outbound_tag, health FROM exit_balancer_state WHERE entry_server_id=?",
                entryId,
            ).associate { it.str("exit_outbound_tag") to it.str("health") }
            val healthAfter = result.runtime.mapValues { it.value.health.name.lowercase() }
            val changed = before != after || healthBefore != healthAfter
            sql.exec("DELETE FROM user_exit_assignments WHERE entry_server_id=?", entryId)
            for (a in result.assignments.values) {
                sql.exec(
                    """INSERT INTO user_exit_assignments
                         (entry_server_id, user_uuid, exit_server_id, exit_outbound_tag, assigned_at, last_moved_at, move_reason)
                       VALUES (?,?,?,?,?,?,?)""",
                    entryId, a.userUuid, a.serverId, a.outboundTag, a.assignedAt, a.lastMovedAt, a.moveReason,
                )
            }
            sql.exec("DELETE FROM exit_balancer_state WHERE entry_server_id=?", entryId)
            for ((tag, st) in result.runtime) {
                val serverId = loaded.exits.firstOrNull { it.outboundTag == tag }?.serverId
                sql.exec(
                    """INSERT INTO exit_balancer_state
                         (entry_server_id, exit_server_id, exit_outbound_tag, health, degrade_ticks, recover_ticks, last_drain_at, last_score, updated_at)
                       VALUES (?,?,?,?,?,?,?,?,?)""",
                    entryId, serverId, tag, st.health.name.lowercase(), st.degradeTicks, st.recoverTicks, st.lastDrainAt, st.score, now,
                )
            }
            if (changed || sql.one("SELECT 1 AS one FROM sticky_routing_revisions WHERE entry_server_id=?", entryId) == null) {
                sql.exec(
                    """INSERT INTO sticky_routing_revisions (entry_server_id, revision, updated_at) VALUES (?,1,?)
                       ON CONFLICT (entry_server_id) DO UPDATE SET revision = sticky_routing_revisions.revision + 1, updated_at=EXCLUDED.updated_at""",
                    entryId, now,
                )
            }
            for (e in result.events) {
                val serverId = e.exitId?.let { id -> loaded.exits.firstOrNull { it.outboundTag == id || it.serverId == id }?.serverId }
                sql.exec(
                    "INSERT INTO balancer_events (ts, entry_server_id, exit_server_id, exit_outbound_tag, kind, user_count, detail) VALUES (?,?,?,?,?,?,?)",
                    now, entryId, serverId, e.exitId, e.kind, e.userCount, e.detail,
                )
            }
            changed
        }
    }

    private fun eventMessage(lang: dev.jaganet.api.i18n.Lang, kind: String, n: Int, entryId: String, exitId: String?): String {
        val base = when (kind) {
            StickyBalancer.FAILOVER -> dev.jaganet.api.i18n.I18n.tr(lang, "Moved {n} users off a dead exit", "n" to n)
            StickyBalancer.DRAIN -> dev.jaganet.api.i18n.I18n.tr(lang, "Drained {n} users from a degraded exit", "n" to n)
            StickyBalancer.INITIAL -> dev.jaganet.api.i18n.I18n.tr(lang, "Assigned {n} new users", "n" to n)
            "cleanup" -> dev.jaganet.api.i18n.I18n.tr(lang, "Removed {n} inactive users", "n" to n)
            else -> dev.jaganet.api.i18n.I18n.tr(lang, "Balancer event {kind}", "kind" to kind)
        }
        val where = listOfNotNull(entryId.takeIf { it.isNotBlank() }, exitId?.takeIf { it.isNotBlank() }).joinToString(", ")
        return if (where.isEmpty()) base else "$base ($where)"
    }

    companion object {
        private val RESERVED_TAGS = setOf("direct", "block", "boop-block", "api")

        fun allowedExitTag(tag: String, explicit: Boolean): Boolean {
            val t = tag.trim()
            if (t.isEmpty() || t.lowercase() in RESERVED_TAGS) return false
            return explicit || t.startsWith(XrayBalancer.PREFIX)
        }

        /** NodeSystem.steal is a 0..1 fraction; latency cpuStealPct is already 0..100. */
        fun stealPercent(systemSteal: Double?, samplePct: Double?): Double? {
            if (samplePct != null) return samplePct
            if (systemSteal == null) return null
            return if (systemSteal <= 1.0) systemSteal * 100.0 else systemSteal
        }

        fun bytesToBps(bytes: Long, seconds: Long = 60): Long = if (seconds <= 0) 0 else bytes * 8 / seconds

        fun matchServer(tag: String, servers: List<Row>): Row? {
            val raw = tag.trim().lowercase()
            val bare = raw.removePrefix(XrayBalancer.PREFIX)
            return servers.firstOrNull { row ->
                if (!row.bool("active")) return@firstOrNull false
                val id = row.str("id").lowercase()
                if (bare == id || raw == id) return@firstOrNull true
                val protocols = row.json("protocols")
                val vless = protocols["vless"] as? JsonObject
                val host = (vless?.get("host") as? JsonPrimitive)?.contentOrNull?.lowercase()
                val endpointHost = row.strOrNull("endpoint_host")?.lowercase()
                val publicIp = (vless?.get("publicIp") as? JsonPrimitive)?.contentOrNull?.lowercase()
                val tagIp = ExitPresence.canonicalIp(tag)
                listOfNotNull(host, endpointHost, publicIp).any { h ->
                    h.isNotEmpty() && (
                        bare == h || raw.contains(h) || bare.contains(h.replace('.', '-')) ||
                            (tagIp != null && ExitPresence.canonicalIp(h) == tagIp)
                        )
                }
            }
        }
    }
}
