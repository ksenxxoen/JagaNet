package dev.jaganet.server.monitor

import dev.jaganet.api.Protocols
import dev.jaganet.server.Ctx
import dev.jaganet.server.LatencyConfig
import dev.jaganet.server.db.Jsonb
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import dev.jaganet.server.notFound
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max

/** Agent version 5: one minute of RTT aggregates and host health, optional on the node report. */
@Serializable
data class NodeLatencyReport(
    val legs: List<NodeLatencyLeg> = emptyList(),
    val host: NodeLatencyHost = NodeLatencyHost(),
    val uptime: Long? = null,
    val proxyUptime: Long? = null,
    val topPeer: NodeLatencyTopPeer? = null,
)

@Serializable
data class NodeLatencyLeg(
    val leg: String,
    val target: String = "",
    val p50Ms: Double? = null,
    val p90Ms: Double? = null,
    val p99Ms: Double? = null,
    val maxMs: Double? = null,
    val sampleCount: Int = 0,
    val highRttCount: Int = 0,
    val probeRttMs: Double? = null,
    val probeFailCount: Int = 0,
    val synSent: Int = 0,
)

@Serializable
data class NodeLatencyHost(
    val retransPct: Double? = null,
    val tcpTimeouts: Int = 0,
    val tcpLostRetransmit: Int = 0,
    val bpsRx: Long? = null,
    val bpsTx: Long? = null,
    val ifaceDrops: Long = 0,
    val ifaceErrors: Long = 0,
    val qdiscDrops: Long = 0,
    val qdiscBacklog: Long = 0,
    val qdiscOverlimits: Long = 0,
    val cpuStealPct: Double? = null,
    val cpuSoftirqPct: Double? = null,
    val cpuIowaitPct: Double? = null,
    val loadPerCore: Double? = null,
    val softnetDropped: Long = 0,
    val softnetSqueezed: Long = 0,
    val balancerExits: Map<String, Long> = emptyMap(),
)

@Serializable
data class NodeLatencyTopPeer(val id: String, val share: Double)

@Serializable
data class LatencyPoint(
    val ts: String,
    val clientP50Ms: Double? = null,
    val clientP99Ms: Double? = null,
    val entryP50Ms: Double? = null,
    val entryP99Ms: Double? = null,
    val internetP50Ms: Double? = null,
    val internetP99Ms: Double? = null,
    val retransPct: Double? = null,
    val cpuStealPct: Double? = null,
)

@Serializable
data class LatencyIncident(
    val id: String,
    val nodeId: String,
    val nodeName: String? = null,
    val leg: String,
    val target: String = "",
    val status: String,
    val startedAt: String,
    val resolvedAt: String? = null,
    val peakP99Ms: Double? = null,
    val peakP90Ms: Double? = null,
    val baselineP50Ms: Double? = null,
    val causeCode: String? = null,
    val causeConfidence: String? = null,
    val causeSummary: String? = null,
    val evidence: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class LatencySeriesRes(
    val nodeId: String,
    val range: String,
    val points: List<LatencyPoint>,
    val incidents: List<LatencyIncident> = emptyList(),
)

@Serializable
data class LatencyIncidentsRes(val incidents: List<LatencyIncident>)

/** Deterministic classification of one spike. */
data class LatencyCause(
    val code: String,
    val confidence: String,
    val summary: String,
    val evidence: Map<String, String>,
)

data class LatencySignals(
    val leg: String,
    val target: String,
    val p50Ms: Double?,
    val p90Ms: Double?,
    val p99Ms: Double?,
    val probeFailCount: Int,
    val synSent: Int,
    val sampleCount: Int,
    val retransPct: Double?,
    val tcpTimeouts: Int,
    val tcpLostRetransmit: Int,
    val bpsRx: Long?,
    val bpsTx: Long?,
    val qdiscDrops: Long,
    val qdiscBacklog: Long,
    val cpuStealPct: Double?,
    val cpuSoftirqPct: Double?,
    val loadPerCore: Double?,
    val softnetDropped: Long,
    val clientP99Ms: Double?,
    val entryP99Ms: Double?,
    val internetP99Ms: Double?,
    val clientHealthy: Boolean,
    val entryHealthy: Boolean,
    val internetHealthy: Boolean,
    val hostHealthy: Boolean,
    val uptimeReset: Boolean,
    val proxyRestart: Boolean,
    val topPeerShare: Double?,
    val topPeerId: String?,
    val balancerZeroTraffic: Boolean,
)

object LatencyMath {
    fun median(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2.0
    }

    fun spikeThreshold(baseline: Double, cfg: LatencyConfig) = max(baseline * cfg.spikeMult, baseline + cfg.spikeAddMs)

    fun recoveryThreshold(baseline: Double, cfg: LatencyConfig) = max(baseline * cfg.recoverMult, baseline + cfg.recoverAddMs)

    fun peakMs(p90: Double?, p99: Double?) = max(p90 ?: 0.0, p99 ?: 0.0)

    fun isSpike(p90: Double?, p99: Double?, baseline: Double, cfg: LatencyConfig): Boolean {
        val peak = peakMs(p90, p99)
        if (peak < cfg.spikeMinMs) return false
        return peak >= spikeThreshold(baseline, cfg)
    }

    fun isRecovered(p90: Double?, p99: Double?, baseline: Double, cfg: LatencyConfig): Boolean {
        val peak = peakMs(p90, p99)
        return peak < cfg.spikeMinMs || peak < recoveryThreshold(baseline, cfg)
    }
}

object LatencyClassifier {
    fun classify(s: LatencySignals, cfg: LatencyConfig): LatencyCause {
        val evidence = linkedMapOf<String, String>()
        fun put(k: String, v: Any?) {
            if (v == null) return
            evidence[k] = if (k.endsWith("Pct") && v is Number) LatencyMonitor.pct(v.toDouble()) else v.toString()
        }
        put("leg", s.leg)
        put("target", s.target.ifEmpty { null })
        put("p50Ms", s.p50Ms)
        put("p90Ms", s.p90Ms)
        put("p99Ms", s.p99Ms)
        put("retransPct", s.retransPct)
        put("tcpTimeouts", s.tcpTimeouts.takeIf { it > 0 })
        put("cpuStealPct", s.cpuStealPct)
        put("cpuSoftirqPct", s.cpuSoftirqPct)
        put("loadPerCore", s.loadPerCore)
        put("qdiscBacklog", s.qdiscBacklog.takeIf { it > 0 })
        put("qdiscDrops", s.qdiscDrops.takeIf { it > 0 })
        put("bpsRx", s.bpsRx)
        put("bpsTx", s.bpsTx)
        put("synSent", s.synSent.takeIf { it > 0 })
        put("probeFailCount", s.probeFailCount.takeIf { it > 0 })
        put("topPeerShare", s.topPeerShare)
        put("topPeerId", s.topPeerId)
        put("clientP99Ms", s.clientP99Ms)
        put("entryP99Ms", s.entryP99Ms)
        put("internetP99Ms", s.internetP99Ms)

        if (s.uptimeReset || s.proxyRestart) {
            put("uptimeReset", s.uptimeReset)
            put("proxyRestart", s.proxyRestart)
            return LatencyCause("node_restart", "high", "Скачок совпал со сбросом аптайма узла или прокси", evidence)
        }
        val targetDown = s.synSent >= cfg.synSentMin || s.probeFailCount >= cfg.probeFailMin || s.balancerZeroTraffic
        if (s.leg == "entry_to_exit" && targetDown) {
            return LatencyCause("balancer_target_down", "high", "Целевой выход не отвечает, растут SYN SENT или ошибки проверки", evidence)
        }
        val cpuHot = (s.cpuStealPct ?: 0.0) >= cfg.stealPct ||
            (s.cpuSoftirqPct ?: 0.0) >= cfg.softirqPct ||
            (s.loadPerCore ?: 0.0) >= cfg.loadPerCore ||
            s.softnetDropped >= cfg.softnetDropMin
        if (cpuHot) {
            return LatencyCause("host_cpu_contention", "high", "На узле высокая доля steal, softirq, нагрузка на ядро или дропы softnet", evidence)
        }
        val throughput = max(s.bpsRx ?: 0L, s.bpsTx ?: 0L)
        val saturated = s.qdiscBacklog >= cfg.qdiscBacklogMin || s.qdiscDrops >= cfg.qdiscDropMin || throughput >= cfg.saturationBps
        if (saturated) {
            val peerNote = if ((s.topPeerShare ?: 0.0) >= cfg.topPeerShare) {
                " Один пир занимает большую долю трафика."
            } else ""
            return LatencyCause("bandwidth_saturation", if (s.qdiscBacklog >= cfg.qdiscBacklogMin) "high" else "medium",
                "Рост задержки совпал с высокой нагрузкой канала или очередью qdisc.$peerNote", evidence)
        }
        val loss = (s.retransPct ?: 0.0) >= cfg.retransPct || s.tcpTimeouts >= cfg.timeoutMin || s.tcpLostRetransmit >= 1
        if (s.leg == "entry_to_exit" && loss) {
            return LatencyCause("inter_node_loss", "high", "Участок вход → выход ухудшился вместе с ретрансмитами или таймаутами TCP", evidence)
        }
        if (s.leg == "client_to_entry" && s.entryHealthy && s.internetHealthy) {
            return LatencyCause("client_isp", "high", "Ухудшился только участок клиент → вход, остальные участки в норме", evidence)
        }
        if (s.leg == "exit_to_internet" && s.hostHealthy) {
            return LatencyCause("upstream_internet", "medium", "Проверка выход → интернет ухудшилась при спокойных локальных метриках узла", evidence)
        }
        if (s.leg == "entry_to_exit" && !cpuHot && !saturated && !loss) {
            return LatencyCause("inter_node_path", "medium", "Участок вход → выход ухудшился без признаков нагрузки узла и без роста ретрансмитов", evidence)
        }
        return LatencyCause("unknown", "low", "Скачок задержки есть, одного преобладающего сигнала нет", evidence)
    }
}

/**
 * Stores per-minute latency samples from agent version 5, opens and resolves incidents,
 * and sends alerts through the same sinks as the monitor.
 */
class LatencyMonitor(
    private val ctx: Ctx,
    private val sinks: () -> List<AlertSink>,
) {
    private val log = LoggerFactory.getLogger("latency")
    private val lastNotified = ConcurrentHashMap<String, Instant>()
    private val lastUptime = ConcurrentHashMap<String, Long>()
    private val lastProxyUptime = ConcurrentHashMap<String, Long>()
    private val cfg get() = ctx.cfg.latency

    suspend fun ingest(nodeId: String, report: NodeLatencyReport, hostUptime: Long) {
        val now = ctx.now()
        val uptimeReset = lastUptime[nodeId]?.let { prev -> hostUptime in 1 until prev } == true ||
            (report.uptime != null && lastUptime[nodeId]?.let { report.uptime < it } == true)
        val proxyRestart = report.proxyUptime?.let { cur -> lastProxyUptime[nodeId]?.let { cur < it } } == true
        if (hostUptime > 0) lastUptime[nodeId] = hostUptime
        report.uptime?.takeIf { it > 0 }?.let { lastUptime[nodeId] = it }
        report.proxyUptime?.takeIf { it > 0 }?.let { lastProxyUptime[nodeId] = it }

        val host = report.host
        val meta = Protocols.encode(report).toString()
        ctx.db.run { sql ->
            for (leg in report.legs.take(32)) {
                val name = leg.leg.take(40)
                if (name !in LEGS) continue
                sql.exec(
                    """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, p90_ms, p99_ms, max_ms,
                         sample_count, high_rtt_count, probe_rtt_ms, probe_fail_count, retrans_pct, bps_rx, bps_tx,
                         cpu_steal_pct, cpu_softirq_pct, qdisc_drops, qdisc_backlog, load_per_core, meta_json)
                       VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                       ON CONFLICT (node_id, ts, leg, target) DO UPDATE SET
                         p50_ms=EXCLUDED.p50_ms, p90_ms=EXCLUDED.p90_ms, p99_ms=EXCLUDED.p99_ms, max_ms=EXCLUDED.max_ms,
                         sample_count=EXCLUDED.sample_count, high_rtt_count=EXCLUDED.high_rtt_count,
                         probe_rtt_ms=EXCLUDED.probe_rtt_ms, probe_fail_count=EXCLUDED.probe_fail_count,
                         retrans_pct=EXCLUDED.retrans_pct, bps_rx=EXCLUDED.bps_rx, bps_tx=EXCLUDED.bps_tx,
                         cpu_steal_pct=EXCLUDED.cpu_steal_pct, cpu_softirq_pct=EXCLUDED.cpu_softirq_pct,
                         qdisc_drops=EXCLUDED.qdisc_drops, qdisc_backlog=EXCLUDED.qdisc_backlog,
                         load_per_core=EXCLUDED.load_per_core, meta_json=EXCLUDED.meta_json""",
                    nodeId, now, name, leg.target.take(120),
                    leg.p50Ms, leg.p90Ms, leg.p99Ms, leg.maxMs,
                    leg.sampleCount.coerceAtLeast(0), leg.highRttCount.coerceAtLeast(0),
                    leg.probeRttMs, leg.probeFailCount.coerceAtLeast(0),
                    host.retransPct, host.bpsRx, host.bpsTx, host.cpuStealPct, host.cpuSoftirqPct,
                    host.qdiscDrops, host.qdiscBacklog, host.loadPerCore, Jsonb(meta),
                )
            }
        }
        evaluate(nodeId, report, now, uptimeReset, proxyRestart)
    }

    private suspend fun evaluate(nodeId: String, report: NodeLatencyReport, now: Instant, uptimeReset: Boolean, proxyRestart: Boolean) {
        val host = report.host
        val byLeg = report.legs.groupBy { it.leg }
        fun worst(leg: String) = byLeg[leg]?.maxByOrNull { LatencyMath.peakMs(it.p90Ms, it.p99Ms) }
        val client = worst("client_to_entry")
        val entry = worst("entry_to_exit")
        val internet = worst("exit_to_internet")
        fun healthy(leg: NodeLatencyLeg?) = leg == null || LatencyMath.peakMs(leg.p90Ms, leg.p99Ms) < cfg.spikeMinMs
        val hostHealthy = (host.cpuStealPct ?: 0.0) < cfg.stealPct &&
            (host.cpuSoftirqPct ?: 0.0) < cfg.softirqPct &&
            (host.loadPerCore ?: 0.0) < cfg.loadPerCore &&
            host.softnetDropped < cfg.softnetDropMin &&
            host.qdiscBacklog < cfg.qdiscBacklogMin

        for (leg in report.legs.take(32)) {
            if (leg.leg !in LEGS) continue
            val history = recent(nodeId, leg.leg, leg.target, now, cfg.baselineMinutes)
            val baselineVals = history.dropLast(1).mapNotNull { it.p50 }
            if (baselineVals.size < cfg.baselineMinSamples) continue
            val baseline = LatencyMath.median(baselineVals) ?: continue
            val window = history.takeLast(max(cfg.openAfter, cfg.closeAfter) + 1)
            val open = openIncident(nodeId, leg.leg, leg.target)
            val spiked = window.takeLast(cfg.openAfter)
            val recovered = window.takeLast(cfg.closeAfter)
            if (open == null) {
                if (spiked.size >= cfg.openAfter && spiked.all { LatencyMath.isSpike(it.p90, it.p99, baseline, cfg) }) {
                    val signals = signals(leg, host, report, client, entry, internet, healthy(client), healthy(entry), healthy(internet), hostHealthy, uptimeReset, proxyRestart)
                    val cause = LatencyClassifier.classify(signals, cfg)
                    openIncidentRow(nodeId, leg, now, baseline, cause)
                    notifyOpen(nodeId, leg, cause, now)
                }
            } else {
                val peakP99 = max(open.peakP99 ?: 0.0, leg.p99Ms ?: 0.0)
                val peakP90 = max(open.peakP90 ?: 0.0, leg.p90Ms ?: 0.0)
                ctx.db.run {
                    it.exec("UPDATE latency_incidents SET peak_p99_ms=?, peak_p90_ms=? WHERE id=?::uuid", peakP99, peakP90, open.id)
                }
                if (recovered.size >= cfg.closeAfter && recovered.all { LatencyMath.isRecovered(it.p90, it.p99, baseline, cfg) }) {
                    resolveIncident(open, now)
                    notifyResolved(nodeId, open, now)
                }
            }
        }
    }

    private data class Hist(val p50: Double?, val p90: Double?, val p99: Double?)
    private data class OpenInc(val id: String, val startedAt: Instant, val peakP99: Double?, val peakP90: Double?, val causeSummary: String?, val leg: String, val target: String)

    private suspend fun recent(nodeId: String, leg: String, target: String, now: Instant, minutes: Int): List<Hist> =
        ctx.db.run { sql ->
            sql.query(
                """SELECT p50_ms, p90_ms, p99_ms FROM node_latency_samples
                     WHERE node_id=? AND leg=? AND target=? AND ts >= ? ORDER BY ts""",
                nodeId, leg, target, now.minus(Duration.ofMinutes(minutes.toLong())),
            ).map { Hist((it["p50_ms"] as Number?)?.toDouble(), (it["p90_ms"] as Number?)?.toDouble(), (it["p99_ms"] as Number?)?.toDouble()) }
        }

    private suspend fun openIncident(nodeId: String, leg: String, target: String): OpenInc? =
        ctx.db.run { sql ->
            sql.one(
                "SELECT id, started_at, peak_p99_ms, peak_p90_ms, cause_summary, leg, target FROM latency_incidents WHERE node_id=? AND leg=? AND target=? AND status='open'",
                nodeId, leg, target,
            )?.let {
                OpenInc(it.str("id"), it.instant("started_at"), (it["peak_p99_ms"] as Number?)?.toDouble(), (it["peak_p90_ms"] as Number?)?.toDouble(), it.strOrNull("cause_summary"), it.str("leg"), it.str("target"))
            }
        }

    private suspend fun openIncidentRow(nodeId: String, leg: NodeLatencyLeg, now: Instant, baseline: Double, cause: LatencyCause) {
        val evidence = buildJsonObject { cause.evidence.forEach { (k, v) -> put(k, v) } }
        ctx.db.run { sql ->
            sql.exec(
                """INSERT INTO latency_incidents (node_id, leg, target, status, started_at, peak_p99_ms, peak_p90_ms, baseline_p50_ms,
                     cause_code, cause_confidence, cause_summary, evidence_json)
                   VALUES (?,?,?,'open',?,?,?,?,?,?,?,?)""",
                nodeId, leg.leg, leg.target, now, leg.p99Ms, leg.p90Ms, baseline,
                cause.code, cause.confidence, cause.summary, Jsonb(evidence.toString()),
            )
            sql.exec(
                """INSERT INTO monitor_alerts (key, level, message, args, opened_at, last_notified_at)
                   VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING""",
                alertKey(nodeId, leg.leg, leg.target), "warning", cause.summary,
                Jsonb(buildJsonObject {
                    put("nodeId", nodeId); put("leg", leg.leg); put("target", leg.target)
                    put("cause", cause.code); put("p99", (leg.p99Ms ?: 0.0).toString())
                }.toString()),
                now, now,
            )
        }
    }

    private suspend fun resolveIncident(open: OpenInc, now: Instant) {
        ctx.db.run { sql ->
            sql.exec("UPDATE latency_incidents SET status='resolved', resolved_at=? WHERE id=?::uuid", now, open.id)
        }
    }

    private fun signals(
        leg: NodeLatencyLeg, host: NodeLatencyHost, report: NodeLatencyReport,
        client: NodeLatencyLeg?, entry: NodeLatencyLeg?, internet: NodeLatencyLeg?,
        clientHealthy: Boolean, entryHealthy: Boolean, internetHealthy: Boolean, hostHealthy: Boolean,
        uptimeReset: Boolean, proxyRestart: Boolean,
    ): LatencySignals {
        val zero = host.balancerExits.isNotEmpty() && leg.target.isNotEmpty() && (host.balancerExits[leg.target] ?: 0L) == 0L
        return LatencySignals(
            leg = leg.leg, target = leg.target, p50Ms = leg.p50Ms, p90Ms = leg.p90Ms, p99Ms = leg.p99Ms,
            probeFailCount = leg.probeFailCount, synSent = leg.synSent, sampleCount = leg.sampleCount,
            retransPct = host.retransPct, tcpTimeouts = host.tcpTimeouts, tcpLostRetransmit = host.tcpLostRetransmit,
            bpsRx = host.bpsRx, bpsTx = host.bpsTx, qdiscDrops = host.qdiscDrops, qdiscBacklog = host.qdiscBacklog,
            cpuStealPct = host.cpuStealPct, cpuSoftirqPct = host.cpuSoftirqPct, loadPerCore = host.loadPerCore,
            softnetDropped = host.softnetDropped,
            clientP99Ms = client?.p99Ms, entryP99Ms = entry?.p99Ms, internetP99Ms = internet?.p99Ms,
            clientHealthy = clientHealthy, entryHealthy = entryHealthy, internetHealthy = internetHealthy, hostHealthy = hostHealthy,
            uptimeReset = uptimeReset, proxyRestart = proxyRestart,
            topPeerShare = report.topPeer?.share, topPeerId = report.topPeer?.id,
            balancerZeroTraffic = zero,
        )
    }

    private suspend fun notifyOpen(nodeId: String, leg: NodeLatencyLeg, cause: LatencyCause, now: Instant) {
        val key = alertKey(nodeId, leg.leg, leg.target)
        val prev = lastNotified[key]
        if (prev != null && Duration.between(prev, now) < Duration.ofMinutes(cfg.alertCooldownMinutes.toLong())) return
        lastNotified[key] = now
        val name = nodeLabel(nodeId)
        val text = buildString {
            appendLine("Задержка на узле $name")
            appendLine("Участок: ${legLabel(leg.leg)}${if (leg.target.isNotEmpty()) " (${leg.target})" else ""}")
            appendLine("Пик p99 ${fmt(leg.p99Ms)} мс, p90 ${fmt(leg.p90Ms)} мс")
            appendLine("Причина: ${cause.summary}")
            append("Уверенность: ${confidenceRu(cause.confidence)}")
            cause.evidence["retransPct"]?.toDoubleOrNull()?.let { append("\nРетрансмиты ${pct(it)}%") }
            cause.evidence["cpuStealPct"]?.toDoubleOrNull()?.let { append("\nCPU steal ${pct(it)}%") }
        }
        notify("Задержка: $name", text)
        ctx.db.run { it.exec("UPDATE monitor_alerts SET last_notified_at=? WHERE key=? AND resolved_at IS NULL", now, key) }
    }

    private suspend fun notifyResolved(nodeId: String, open: OpenInc, now: Instant) {
        val key = alertKey(nodeId, open.leg, open.target)
        val name = nodeLabel(nodeId)
        val minutes = Duration.between(open.startedAt, now).toMinutes().coerceAtLeast(1)
        ctx.db.run { it.exec("UPDATE monitor_alerts SET resolved_at=? WHERE key=? AND resolved_at IS NULL", now, key) }
        notify("Задержка снята: $name", "Участок ${legLabel(open.leg)} снова в норме. Длительность $minutes мин.\n${open.causeSummary ?: ""}".trim())
    }

    private suspend fun notify(subject: String, text: String) {
        log.warn("latency alert: $subject")
        for (s in sinks()) runCatching { s.send(subject, text) }.onFailure { log.error("latency alert delivery failed", it) }
    }

    private suspend fun nodeLabel(id: String) = ctx.db.run { sql ->
        sql.one("SELECT name, display_name FROM servers WHERE id=?", id)?.let { it.strOrNull("display_name") ?: it.str("name") }
    } ?: id

    suspend fun series(nodeId: String, rangeKey: String?): LatencySeriesRes {
        ctx.db.run { it.one("SELECT id FROM servers WHERE id=?", nodeId) } ?: throw notFound("Node not found")
        val range = rangeKey?.takeIf { it in RANGES } ?: "24h"
        val span = RANGES.getValue(range)
        val now = ctx.now()
        val bucket = max(60L, span.seconds / 300)
        val points = ctx.db.run { sql -> history(sql, nodeId, now, span, bucket) }
        val incidents = incidents(nodeId, null, 50)
        return LatencySeriesRes(nodeId, range, points, incidents)
    }

    suspend fun incidents(nodeId: String?, status: String?, limit: Int = 100): List<LatencyIncident> = ctx.db.run { sql ->
        val lim = limit.coerceIn(1, 200)
        val rows = when {
            nodeId != null && status != null -> sql.query(
                """SELECT i.*, s.name, s.display_name FROM latency_incidents i JOIN servers s ON s.id = i.node_id
                     WHERE i.node_id=? AND i.status=? ORDER BY i.started_at DESC LIMIT ?""",
                nodeId, status, lim,
            )
            nodeId != null -> sql.query(
                """SELECT i.*, s.name, s.display_name FROM latency_incidents i JOIN servers s ON s.id = i.node_id
                     WHERE i.node_id=? ORDER BY (i.status='open') DESC, i.started_at DESC LIMIT ?""",
                nodeId, lim,
            )
            status != null -> sql.query(
                """SELECT i.*, s.name, s.display_name FROM latency_incidents i JOIN servers s ON s.id = i.node_id
                     WHERE i.status=? ORDER BY i.started_at DESC LIMIT ?""",
                status, lim,
            )
            else -> sql.query(
                """SELECT i.*, s.name, s.display_name FROM latency_incidents i JOIN servers s ON s.id = i.node_id
                     ORDER BY (i.status='open') DESC, i.started_at DESC LIMIT ?""",
                lim,
            )
        }
        rows.map { it.toIncident() }
    }

    fun history(sql: Sql, nodeId: String, now: Instant, span: Duration, bucket: Long): List<LatencyPoint> {
        val rows = sql.query(
            """SELECT to_timestamp(floor(extract(epoch FROM ts) / ?) * ?) AS t, leg,
                      avg(p50_ms) AS p50, avg(p99_ms) AS p99, avg(retrans_pct) AS retrans, avg(cpu_steal_pct) AS steal
                 FROM node_latency_samples WHERE node_id=? AND ts >= ? GROUP BY 1, 2 ORDER BY 1""",
            bucket, bucket, nodeId, now.minus(span),
        )
        data class Acc(var c50: Double? = null, var c99: Double? = null, var e50: Double? = null, var e99: Double? = null,
                       var i50: Double? = null, var i99: Double? = null, var retrans: Double? = null, var steal: Double? = null)
        val byTs = linkedMapOf<Instant, Acc>()
        for (r in rows) {
            val t = r.instant("t")
            val acc = byTs.getOrPut(t) { Acc() }
            val p50 = (r["p50"] as Number?)?.toDouble()
            val p99 = (r["p99"] as Number?)?.toDouble()
            when (r.str("leg")) {
                "client_to_entry" -> { acc.c50 = p50; acc.c99 = p99 }
                "entry_to_exit" -> { acc.e50 = max(acc.e50 ?: 0.0, p50 ?: 0.0).takeIf { p50 != null || acc.e50 != null }; acc.e99 = max(acc.e99 ?: 0.0, p99 ?: 0.0).takeIf { p99 != null || acc.e99 != null } }
                "exit_to_internet" -> { acc.i50 = p50; acc.i99 = p99 }
            }
            acc.retrans = (r["retrans"] as Number?)?.toDouble() ?: acc.retrans
            acc.steal = (r["steal"] as Number?)?.toDouble() ?: acc.steal
        }
        return byTs.map { (t, a) ->
            LatencyPoint(t.toString(), a.c50, a.c99, a.e50, a.e99, a.i50, a.i99, a.retrans, a.steal)
        }
    }

    suspend fun prune() {
        val cut = ctx.now().minus(Duration.ofDays(30))
        ctx.db.run {
            it.exec("DELETE FROM node_latency_samples WHERE ts < ?", cut)
            it.exec("DELETE FROM latency_incidents WHERE status='resolved' AND resolved_at < ?", cut)
        }
    }

    private fun Row.toIncident() = LatencyIncident(
        id = str("id"), nodeId = str("node_id"),
        nodeName = strOrNull("display_name") ?: strOrNull("name"),
        leg = str("leg"), target = str("target"), status = str("status"),
        startedAt = instant("started_at").toString(), resolvedAt = instantOrNull("resolved_at")?.toString(),
        peakP99Ms = (this["peak_p99_ms"] as Number?)?.toDouble(),
        peakP90Ms = (this["peak_p90_ms"] as Number?)?.toDouble(),
        baselineP50Ms = (this["baseline_p50_ms"] as Number?)?.toDouble(),
        causeCode = strOrNull("cause_code"), causeConfidence = strOrNull("cause_confidence"),
        causeSummary = strOrNull("cause_summary"),
        evidence = jsonOrNull("evidence_json") ?: JsonObject(emptyMap()),
    )

    companion object {
        val LEGS = setOf("client_to_entry", "entry_to_exit", "exit_to_internet")
        val RANGES = mapOf(
            "1h" to Duration.ofHours(1), "6h" to Duration.ofHours(6), "24h" to Duration.ofHours(24),
            "7d" to Duration.ofDays(7), "30d" to Duration.ofDays(30),
        )
        fun alertKey(nodeId: String, leg: String, target: String) = "latency:$nodeId:$leg:$target"
        fun legLabel(leg: String) = when (leg) {
            "client_to_entry" -> "клиент → вход"
            "entry_to_exit" -> "вход → выход"
            "exit_to_internet" -> "выход → интернет"
            else -> leg
        }
        fun confidenceRu(c: String) = when (c) { "high" -> "высокая"; "medium" -> "средняя"; else -> "низкая" }
        fun fmt(v: Double?) = if (v == null) "?" else if (v >= 10) "${Math.round(v)}" else "${Math.round(v * 10) / 10.0}"
        fun pct(v: Double) = "%.1f".format(java.util.Locale.US, v)
    }
}
