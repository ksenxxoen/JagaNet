package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Protocols
import dev.jaganet.server.monitor.AlertSink
import dev.jaganet.server.monitor.LatencyClassifier
import dev.jaganet.server.monitor.LatencyMonitor
import dev.jaganet.server.monitor.LatencySeriesRes
import dev.jaganet.server.monitor.LatencySignals
import dev.jaganet.server.monitor.NodeLatencyHost
import dev.jaganet.server.monitor.NodeLatencyLeg
import dev.jaganet.server.monitor.NodeLatencyReport
import dev.jaganet.server.monitor.NodeLatencyTopPeer
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.NodeReportReq
import dev.jaganet.server.services.NodeSystem
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LatencyTest {
    private val cfg = LatencyConfig()

    private fun signals(
        leg: String = "client_to_entry",
        p99: Double = 400.0,
        retrans: Double? = 0.1,
        steal: Double? = 0.2,
        softirq: Double? = 1.0,
        load: Double? = 0.3,
        qdiscBacklog: Long = 0,
        qdiscDrops: Long = 0,
        bps: Long = 1_000_000,
        synSent: Int = 0,
        probeFail: Int = 0,
        timeouts: Int = 0,
        lost: Int = 0,
        entryHealthy: Boolean = true,
        internetHealthy: Boolean = true,
        hostHealthy: Boolean = true,
        uptimeReset: Boolean = false,
        proxyRestart: Boolean = false,
        topShare: Double? = 0.2,
        zeroTraffic: Boolean = false,
        softnet: Long = 0,
    ) = LatencySignals(
        leg = leg, target = if (leg == "entry_to_exit") "exit-a" else "",
        p50Ms = 40.0, p90Ms = p99 - 20, p99Ms = p99,
        probeFailCount = probeFail, synSent = synSent, sampleCount = 12,
        retransPct = retrans, tcpTimeouts = timeouts, tcpLostRetransmit = lost,
        bpsRx = bps, bpsTx = bps / 2, qdiscDrops = qdiscDrops, qdiscBacklog = qdiscBacklog,
        cpuStealPct = steal, cpuSoftirqPct = softirq, loadPerCore = load, softnetDropped = softnet,
        clientP99Ms = if (leg == "client_to_entry") p99 else 40.0,
        entryP99Ms = if (leg == "entry_to_exit") p99 else 40.0,
        internetP99Ms = if (leg == "exit_to_internet") p99 else 30.0,
        clientHealthy = leg != "client_to_entry", entryHealthy = entryHealthy, internetHealthy = internetHealthy,
        hostHealthy = hostHealthy, uptimeReset = uptimeReset, proxyRestart = proxyRestart,
        topPeerShare = topShare, topPeerId = "peer-a", balancerZeroTraffic = zeroTraffic,
    )

    @Test fun `classifier names each root cause`() {
        assertEquals("node_restart", LatencyClassifier.classify(signals(uptimeReset = true), cfg).code)
        assertEquals("balancer_target_down", LatencyClassifier.classify(signals(leg = "entry_to_exit", synSent = 4), cfg).code)
        assertEquals("host_cpu_contention", LatencyClassifier.classify(signals(steal = 12.0), cfg).code)
        assertEquals("bandwidth_saturation", LatencyClassifier.classify(signals(qdiscBacklog = 20, topShare = 0.8), cfg).code)
        assertEquals("inter_node_loss", LatencyClassifier.classify(signals(leg = "entry_to_exit", retrans = 3.5, entryHealthy = false), cfg).code)
        assertEquals("client_isp", LatencyClassifier.classify(signals(leg = "client_to_entry"), cfg).code)
        assertEquals("upstream_internet", LatencyClassifier.classify(signals(leg = "exit_to_internet"), cfg).code)
        assertEquals("inter_node_path", LatencyClassifier.classify(signals(leg = "entry_to_exit", entryHealthy = false), cfg).code)
        val unknown = LatencyClassifier.classify(
            signals(leg = "client_to_entry", entryHealthy = false, internetHealthy = false),
            cfg,
        )
        assertEquals("unknown", unknown.code)
        assertTrue(unknown.evidence.containsKey("p99Ms"))
        assertEquals("high", LatencyClassifier.classify(signals(uptimeReset = true), cfg).confidence)
        assertTrue(LatencyClassifier.classify(signals(qdiscBacklog = 20, topShare = 0.8), cfg).summary.contains("пир"))
    }

    private suspend fun Harness.awgNode(name: String): Pair<String, String> {
        val res = services.nodes.create(NodeReq(name, "City", "NL", maxPeers = 50))
        val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.40", 51821, "amneziawg"))
        return res.node.id to token
    }

    private fun healthy(leg: String = "client_to_entry") = NodeLatencyReport(
        legs = listOf(
            NodeLatencyLeg(leg, p50Ms = 40.0, p90Ms = 50.0, p99Ms = 60.0, maxMs = 70.0, sampleCount = 20),
            NodeLatencyLeg("entry_to_exit", "exit-a", p50Ms = 30.0, p90Ms = 35.0, p99Ms = 40.0, sampleCount = 8, probeRttMs = 32.0),
            NodeLatencyLeg("exit_to_internet", p50Ms = 12.0, p90Ms = 14.0, p99Ms = 16.0, sampleCount = 6, probeRttMs = 12.0),
        ),
        host = NodeLatencyHost(retransPct = 0.1, cpuStealPct = 0.2, cpuSoftirqPct = 1.0, loadPerCore = 0.2, bpsRx = 1_000_000, bpsTx = 500_000),
        uptime = 10_000, proxyUptime = 9_000,
    )

    private fun spike(leg: String, host: NodeLatencyHost = NodeLatencyHost(retransPct = 0.1, cpuStealPct = 0.34975225881667155), uptime: Long = 10_000) =
        NodeLatencyReport(
            legs = listOf(
                NodeLatencyLeg("client_to_entry", p50Ms = 45.0, p90Ms = if (leg == "client_to_entry") 320.0 else 50.0, p99Ms = if (leg == "client_to_entry") 420.0 else 60.0, sampleCount = 20),
                NodeLatencyLeg("entry_to_exit", "exit-a", p50Ms = 30.0, p90Ms = if (leg == "entry_to_exit") 330.0 else 35.0, p99Ms = if (leg == "entry_to_exit") 430.0 else 40.0, sampleCount = 8, probeFailCount = if (leg == "entry_to_exit") 0 else 0, synSent = 0),
                NodeLatencyLeg("exit_to_internet", p50Ms = 12.0, p90Ms = if (leg == "exit_to_internet") 300.0 else 14.0, p99Ms = if (leg == "exit_to_internet") 410.0 else 16.0, sampleCount = 6),
            ),
            host = host, uptime = uptime, proxyUptime = 9_000, topPeer = NodeLatencyTopPeer("peer-a", 0.3),
        )

    private suspend fun Harness.minutes(token: String, n: Int, body: NodeLatencyReport, uptime: Long = 10_000) {
        repeat(n) {
            clock = clock.plus(Duration.ofMinutes(1))
            services.nodes.report(token, NodeReportReq("amneziawg", emptyList(), NodeSystem(cpu = 0.1, uptime = uptime, agent = "5"), latency = body))
        }
    }

    @Test fun `v4 reports without a latency block still succeed`() = harness {
        val (_, token) = awgNode("Old")
        val res = b.createClient {}.post("/v1/node/report") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"protocol":"amneziawg","peers":[],"system":{"cpu":0.1,"agent":"4"}}""")
        }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        val n = ctx.db.run { it.one("SELECT count(*)::int AS n FROM node_latency_samples")!!.int("n") }
        assertEquals(0, n)
    }

    @Test fun `v5 samples are stored and a spike opens then resolves an incident`() = harness {
        val sent = mutableListOf<Pair<String, String>>()
        val mon = LatencyMonitor(ctx, sinks = { listOf(AlertSink { s, t -> sent += s to t }) })
        services.nodes.latency = mon
        val (id, token) = awgNode("Edge")
        minutes(token, 12, healthy())
        assertEquals(0, ctx.db.run { it.one("SELECT count(*)::int AS n FROM latency_incidents")!!.int("n") })
        minutes(token, 2, spike("client_to_entry"))
        val open = mon.incidents(id, "open")
        assertEquals(1, open.size)
        assertEquals("client_to_entry", open.single().leg)
        assertEquals("client_isp", open.single().causeCode)
        assertEquals("open", open.single().status)
        assertTrue(open.single().peakP99Ms!! >= 400.0)
        assertTrue(sent.any { it.first.contains("Задержка") && it.second.contains("клиент → вход") })
        assertTrue(sent.none { it.first.contains("[Boop VPN]") || it.first.contains("BoopVPN") }, sent.joinToString { it.first })
        assertTrue(sent.any { "CPU steal 0.3%" in it.second }, sent.joinToString { it.second })
        assertTrue(sent.none { "0.34975" in it.second })
        val alerts = ctx.db.run { it.query("SELECT key, resolved_at FROM monitor_alerts WHERE key LIKE 'latency:%'") }
        assertEquals(1, alerts.size)
        assertNull(alerts.single()["resolved_at"])

        minutes(token, 2, healthy())
        val resolved = mon.incidents(id, "resolved")
        assertEquals(1, resolved.size)
        assertNotNull(resolved.single().resolvedAt)
        assertTrue(sent.any { it.first.contains("снята") && it.second.contains("Длительность") })
        val closed = ctx.db.run { it.one("SELECT resolved_at FROM monitor_alerts WHERE key LIKE 'latency:%'") }
        assertNotNull(closed!!["resolved_at"])
    }

    @Test fun `alert cooldown suppresses a second open notice`() = harness {
        val sent = mutableListOf<String>()
        val mon = LatencyMonitor(ctx, sinks = { listOf(AlertSink { s, _ -> sent += s }) })
        services.nodes.latency = mon
        val (_, token) = awgNode("Edge")
        minutes(token, 12, healthy())
        minutes(token, 2, spike("client_to_entry"))
        val first = sent.count { it.contains("Задержка:") }
        minutes(token, 2, healthy())
        minutes(token, 12, healthy())
        minutes(token, 2, spike("client_to_entry"))
        val second = sent.count { it.contains("Задержка:") }
        assertEquals(first, second, "cooldown keeps the second open from notifying again")
    }

    @Test fun `admin latency endpoints and overview card`() = harness {
        val owner = signIn("owner@test.dev")
        val (id, token) = awgNode("Edge")
        minutes(token, 3, healthy())
        val series = Protocols.json.decodeFromString(
            LatencySeriesRes.serializer(),
            b.createClient {}.get("/v1/admin/nodes/$id/latency?range=6h") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertEquals("6h", series.range)
        assertTrue(series.points.isNotEmpty())
        assertEquals(HttpStatusCode.Forbidden, b.createClient {}.get("/v1/admin/nodes/$id/latency") {
            header("Authorization", "Bearer ${signIn("user@example.com").session.token}")
        }.status)
        val incidents = b.createClient {}.get("/v1/admin/latency/incidents?nodeId=$id") {
            header("Authorization", "Bearer ${owner.session.token}")
        }
        assertEquals(HttpStatusCode.OK, incidents.status)
        val overview = b.createClient {}.get("/v1/admin/servers/overview?range=1h&open=$id") {
            header("Authorization", "Bearer ${owner.session.token}")
        }
        assertEquals(HttpStatusCode.OK, overview.status)
        assertTrue(overview.bodyAsText().contains("latencyHistory"))
    }

    @Test fun `http v5 report with latency is accepted`() = harness {
        val (_, token) = awgNode("Edge")
        val body = """{"protocol":"amneziawg","peers":[],"system":{"cpu":0.2,"uptime":50,"agent":"5"},
            "latency":{"legs":[{"leg":"client_to_entry","p50Ms":20.0,"p90Ms":25.0,"p99Ms":30.0,"sampleCount":4}],
            "host":{"retransPct":0.2,"cpuStealPct":0.1}}}"""
        val res = b.createClient {}.post("/v1/node/report") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        assertEquals(1, ctx.db.run { it.one("SELECT count(*)::int AS n FROM node_latency_samples")!!.int("n") })
    }
}
