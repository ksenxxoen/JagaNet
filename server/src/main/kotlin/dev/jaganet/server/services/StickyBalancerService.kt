package dev.jaganet.server.services

import dev.jaganet.api.NodeStatus
import dev.jaganet.api.Protocols
import dev.jaganet.server.Ctx
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import kotlinx.serialization.Serializable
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
data class TopologySticky(
    val enabled: Boolean,
    val exits: List<TopologyStickyExit> = emptyList(),
    val recent: List<TopologyStickyEvent> = emptyList(),
)

/**
 * Periodic sticky assignment of entry users to exit nodes.
 * Health and load come from live reports, node metrics and entry_to_exit samples only.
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
            "SELECT user_uuid, exit_server_id, exit_outbound_tag FROM user_exit_assignments WHERE entry_server_id=? ORDER BY exit_outbound_tag, user_uuid",
            entryId,
        )
        if (rows.isEmpty()) return null
        val byTag = rows.groupBy { it.str("exit_outbound_tag") }
        val healthyTags = sql.query(
            """SELECT s.exit_outbound_tag FROM user_exit_assignments s
               JOIN exit_balancer_state st ON st.entry_server_id = s.entry_server_id AND st.exit_server_id = s.exit_server_id
               WHERE s.entry_server_id=? AND st.health = 'healthy'
               GROUP BY s.exit_outbound_tag ORDER BY s.exit_outbound_tag""",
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
            val exits = sql.query(
                """SELECT st.entry_server_id, st.exit_server_id, st.health,
                          coalesce((SELECT count(*) FROM user_exit_assignments a
                                    WHERE a.entry_server_id = st.entry_server_id AND a.exit_server_id = st.exit_server_id), 0)::int AS assigned
                   FROM exit_balancer_state st
                   ORDER BY st.entry_server_id, st.exit_server_id""",
            ).map { r ->
                val health = when (r.str("health")) {
                    "degraded" -> "draining"
                    "dead" -> "dead"
                    else -> "healthy"
                }
                TopologyStickyExit(
                    entryId = r.str("entry_server_id"),
                    exitId = r.str("exit_server_id"),
                    outboundTag = XrayBalancer.PREFIX + r.str("exit_server_id"),
                    assigned = r.int("assigned"),
                    health = health,
                )
            }
            val recent = sql.query(
                "SELECT ts, entry_server_id, exit_server_id, kind, user_count, detail FROM balancer_events ORDER BY ts DESC LIMIT 20",
            ).map { r ->
                TopologyStickyEvent(
                    ts = r.instant("ts").toString(),
                    kind = r.str("kind"),
                    entryId = r.str("entry_server_id"),
                    exitId = r.strOrNull("exit_server_id"),
                    userCount = r.int("user_count"),
                    message = eventMessage(lang, r.str("kind"), r.int("user_count")),
                )
            }
            TopologySticky(enabled = true, exits = exits, recent = recent)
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
        val exitRows = sql.query(
            "SELECT * FROM servers WHERE cascade_role = ? AND id <> ? ORDER BY sort_order, name, id",
            CASCADE_EXIT, entryId,
        )
        if (exitRows.size < 2) return null
        val assignments = sql.query("SELECT * FROM user_exit_assignments WHERE entry_server_id=?", entryId).associate { r ->
            r.str("user_uuid") to StickyAssignment(
                r.str("user_uuid"), r.str("exit_server_id"), r.str("exit_outbound_tag"),
                r.instant("assigned_at"), r.instant("last_moved_at"), r.str("move_reason"),
            )
        }
        val runtime = sql.query("SELECT * FROM exit_balancer_state WHERE entry_server_id=?", entryId).associate { r ->
            r.str("exit_server_id") to ExitRuntime(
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
        val exits = exitRows.map { row -> snapshotOf(sql, entryId, row, now, counts[row.str("id")] ?: 0) }
        return Loaded(StickyTickInput(now, users, exits, assignments, runtime), exits)
    }

    private fun snapshotOf(sql: Sql, entryId: String, row: Row, now: Instant, assigned: Int): ExitSnapshot {
        val id = row.str("id")
        val report = storedReport(row)
        val stealRaw = report?.system?.steal
        val metrics = sql.one("SELECT cpu, rx_bps, tx_bps FROM node_metrics WHERE server_id=? ORDER BY ts DESC LIMIT 1", id)
        val sample = latestHop(sql, entryId, id)
        val cpu = report?.system?.cpu ?: (metrics?.get("cpu") as Number?)?.toDouble()
        val steal = stealRaw ?: sample?.stealPct?.let { if (it > 1.0) it / 100.0 else it }
        val bwHost = listOfNotNull(report?.rxBps, report?.txBps, sample?.bpsRx, sample?.bpsTx).maxOrNull()
        val bwExit = sample?.exitBytes
        val bandwidth = listOfNotNull(bwHost, bwExit).maxOrNull()
        val failRate = sample?.let { s ->
            if (s.sampleCount > 0) s.probeFailCount.toDouble() / s.sampleCount.toDouble() else null
        }
        return ExitSnapshot(
            id = id,
            outboundTag = XrayBalancer.PREFIX + id,
            lastReportAt = row.instantOrNull("last_report_at"),
            maintenance = row.bool("maintenance"),
            active = row.bool("active"),
            status = row.strOrNull("status") ?: NodeStatus.OK,
            cpu = cpu,
            steal = steal,
            p90Ms = sample?.p90,
            probeFailRate = failRate,
            sampleCount = sample?.sampleCount ?: 0,
            probeFailCount = sample?.probeFailCount ?: 0,
            retransPct = sample?.retrans,
            bandwidthBps = bandwidth,
            assignedUsers = assigned,
        )
    }

    private data class Hop(
        val p90: Double?,
        val sampleCount: Int,
        val probeFailCount: Int,
        val retrans: Double?,
        val stealPct: Double?,
        val bpsRx: Long?,
        val bpsTx: Long?,
        val exitBytes: Long?,
    )

    private fun latestHop(sql: Sql, entryId: String, exitId: String): Hop? {
        val tag = XrayBalancer.PREFIX + exitId
        val r = sql.one(
            """SELECT p90_ms, sample_count, probe_fail_count, retrans_pct, cpu_steal_pct, bps_rx, bps_tx, meta_json
               FROM node_latency_samples
               WHERE node_id=? AND leg='entry_to_exit' AND (target=? OR target=? OR target LIKE ?)
               ORDER BY ts DESC LIMIT 1""",
            entryId, tag, exitId, "%$exitId%",
        ) ?: return null
        val meta = r.jsonOrNull("meta_json")
        val exits = meta?.get("host")?.let { host ->
            (host as? kotlinx.serialization.json.JsonObject)?.get("balancerExits") as? kotlinx.serialization.json.JsonObject
        }
        val bytes = exits?.get(tag)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() }
        return Hop(
            p90 = (r["p90_ms"] as Number?)?.toDouble(),
            sampleCount = r.int("sample_count"),
            probeFailCount = r.int("probe_fail_count"),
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
                "SELECT user_uuid, exit_server_id, move_reason FROM user_exit_assignments WHERE entry_server_id=?",
                entryId,
            ).associate { it.str("user_uuid") to (it.str("exit_server_id") to it.str("move_reason")) }
            val after = result.assignments.mapValues { it.value.exitId to it.value.moveReason }
            val healthBefore = sql.query(
                "SELECT exit_server_id, health FROM exit_balancer_state WHERE entry_server_id=?",
                entryId,
            ).associate { it.str("exit_server_id") to it.str("health") }
            val healthAfter = result.runtime.mapValues { it.value.health.name.lowercase() }
            val changed = before != after || healthBefore != healthAfter
            sql.exec("DELETE FROM user_exit_assignments WHERE entry_server_id=?", entryId)
            for (a in result.assignments.values) {
                sql.exec(
                    """INSERT INTO user_exit_assignments
                         (entry_server_id, user_uuid, exit_server_id, exit_outbound_tag, assigned_at, last_moved_at, move_reason)
                       VALUES (?,?,?,?,?,?,?)""",
                    entryId, a.userUuid, a.exitId, a.outboundTag, a.assignedAt, a.lastMovedAt, a.moveReason,
                )
            }
            for ((exitId, st) in result.runtime) {
                sql.exec(
                    """INSERT INTO exit_balancer_state
                         (entry_server_id, exit_server_id, health, degrade_ticks, recover_ticks, last_drain_at, last_score, updated_at)
                       VALUES (?,?,?,?,?,?,?,?)
                       ON CONFLICT (entry_server_id, exit_server_id) DO UPDATE SET
                         health=EXCLUDED.health, degrade_ticks=EXCLUDED.degrade_ticks, recover_ticks=EXCLUDED.recover_ticks,
                         last_drain_at=EXCLUDED.last_drain_at, last_score=EXCLUDED.last_score, updated_at=EXCLUDED.updated_at""",
                    entryId, exitId, st.health.name.lowercase(), st.degradeTicks, st.recoverTicks, st.lastDrainAt, st.score, now,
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
                sql.exec(
                    "INSERT INTO balancer_events (ts, entry_server_id, exit_server_id, kind, user_count, detail) VALUES (?,?,?,?,?,?)",
                    now, entryId, e.exitId, e.kind, e.userCount, e.detail,
                )
            }
            changed
        }
    }

    private fun eventMessage(lang: dev.jaganet.api.i18n.Lang, kind: String, n: Int): String = when (kind) {
        StickyBalancer.FAILOVER -> dev.jaganet.api.i18n.I18n.tr(lang, "Moved {n} users off a dead exit", "n" to n)
        StickyBalancer.DRAIN -> dev.jaganet.api.i18n.I18n.tr(lang, "Drained {n} users from a degraded exit", "n" to n)
        StickyBalancer.INITIAL -> dev.jaganet.api.i18n.I18n.tr(lang, "Assigned {n} new users", "n" to n)
        "cleanup" -> dev.jaganet.api.i18n.I18n.tr(lang, "Removed {n} inactive users", "n" to n)
        else -> dev.jaganet.api.i18n.I18n.tr(lang, "Balancer event {kind}", "kind" to kind)
    }
}
