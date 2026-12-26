package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Protocols
import dev.jaganet.api.Vless
import dev.jaganet.server.monitor.NodeLatencyHost
import dev.jaganet.server.monitor.NodeLatencyLeg
import dev.jaganet.server.monitor.NodeLatencyReport
import dev.jaganet.server.services.NodeBalancerReport
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.NodeReportReq
import dev.jaganet.server.services.NodeSystem
import dev.jaganet.server.services.StickyBalancerService
import dev.jaganet.server.services.TopologyRes
import dev.jaganet.server.services.XrayBalancer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StickyBalancerServiceTest {
    private val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"

    private fun settings(host: String) = Vless.NodeSettings(
        host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host,
        transports = listOf(Vless.Transport("tcp", 443)),
    )

    private suspend fun Harness.vless(name: String, host: String, role: String): Pair<String, String> {
        val res = services.nodes.create(
            NodeReq(name, "City", "ZZ", maxPeers = 100, protocol = "vless", vless = settings(host), cascadeRole = role),
        )
        val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.10", protocol = "vless"))
        return res.node.id to token
    }

    private suspend fun Harness.reportHealthy(
        token: String,
        cpu: Double = 0.2,
        exitTag: String? = null,
        exits: List<String> = emptyList(),
        stealPct: Double = 0.5,
        revision: String? = null,
    ) {
        val tags = exits.ifEmpty { listOfNotNull(exitTag) }
        val legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 30.0, p90Ms = 40.0, p99Ms = 50.0, sampleCount = 8, probeFailCount = 0) }
        services.nodes.report(
            token,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = cpu, steal = 0.02, uptime = 100, agent = "6"),
                balancer = if (tags.isEmpty()) null else NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = legs,
                    host = NodeLatencyHost(
                        retransPct = 0.1, bpsRx = 1_000_000, bpsTx = 500_000, cpuStealPct = stealPct,
                        balancerExits = tags.associateWith { 120_000L },
                    ),
                ),
                routingRevision = revision,
            ),
        )
    }

    @Test fun `peers stay backwards compatible and carry sticky routing after a tick`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (entry, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (exitA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (exitB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        val user = signIn("sticky@example.com")
        services.vlessKeys.sync()
        reportHealthy(entryToken, exits = listOf(XrayBalancer.PREFIX + exitA, XrayBalancer.PREFIX + exitB))
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        val before = services.nodes.peers(entryToken, null)
        assertNull(before.exitRouting)
        services.sticky.tick()
        val after = services.nodes.peers(entryToken, null)
        val routing = assertNotNull(after.exitRouting)
        assertEquals("sticky", routing.mode)
        assertTrue(routing.exits.isNotEmpty())
        assertEquals(XrayBalancer.BALANCER, routing.defaultBalancerTag)
        assertTrue(after.version != before.version)
        assertEquals(XrayBalancer.BALANCER, after.balancer)
        assertTrue(after.peers.isNotEmpty())
        assertEquals(user.session.user.id.isNotEmpty(), true)
    }

    @Test fun `topology exposes sticky counts and health without dropping existing fields`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val (entry, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (exitA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (exitB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        signIn("sticky2@example.com")
        services.vlessKeys.sync()
        reportHealthy(entryToken, exits = listOf(XrayBalancer.PREFIX + exitA, XrayBalancer.PREFIX + exitB), revision = "1")
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        val res = b.createClient {}.get("/v1/admin/topology") { header("Authorization", "Bearer ${owner.session.token}") }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        val g = Protocols.json.decodeFromString(TopologyRes.serializer(), res.bodyAsText())
        assertTrue(g.nodes.any { it.role == "clients" })
        assertNotNull(g.sticky)
        assertTrue(g.sticky!!.enabled)
        assertTrue(g.sticky!!.exits.isNotEmpty())
        assertTrue(g.sticky!!.exits.all { it.health in setOf("healthy", "draining", "dead") })
        clock = clock.plus(Duration.ofMinutes(1))
    }

    @Test fun `quota columns are unused when scoring exits`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (exitA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (exitB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        ctx.db.run {
            it.exec("UPDATE servers SET monthly_traffic_limit_bytes=? WHERE id=?", 1L, exitA)
            it.exec("UPDATE servers SET monthly_traffic_limit_bytes=? WHERE id=?", 9_000_000_000_000L, exitB)
        }
        repeat(6) { i ->
            signIn("q$i@example.com")
        }
        services.vlessKeys.sync()
        reportHealthy(entryToken, exits = listOf(XrayBalancer.PREFIX + exitA, XrayBalancer.PREFIX + exitB))
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        val counts = ctx.db.run {
            it.query("SELECT exit_server_id, count(*)::int AS n FROM user_exit_assignments GROUP BY exit_server_id")
                .associate { r -> r.strOrNull("exit_server_id") to r.int("n") }
        }
        val a = counts[exitA] ?: 0
        val b = counts[exitB] ?: 0
        assertEquals(6, a + b)
        assertTrue(kotlin.math.abs(a - b) <= 1)
    }

    @Test fun `sticky routing stays off when the feature flag is off`() = harness(mapOf("VLESS_BALANCER" to "1", "STICKY_BALANCER_ENABLED" to "0")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        vless("exit-a", "exit-a.example.com", "exit")
        vless("exit-b", "exit-b.example.com", "exit")
        signIn("flag@example.com")
        services.vlessKeys.sync()
        services.sticky.tick()
        assertNull(services.nodes.peers(entryToken, null).exitRouting)
    }

    @Test fun `candidate exits come from reported balancer tags and ignore inactive cascade rows`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (liveA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (liveB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        val (legacy, _) = vless("exit-legacy", "exit-legacy.example.com", "exit")
        services.nodes.update(legacy, NodeReq("exit-legacy", "City", "ZZ", maxPeers = 100, protocol = "vless", vless = settings("exit-legacy.example.com"), cascadeRole = "exit", active = false))
        repeat(6) { signIn("disc$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-pool-a", "boop-exit-pool-b", "boop-exit-unlisted")
        reportHealthy(entryToken, exits = tags, stealPct = 0.5)
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        val assigned = ctx.db.run {
            it.query("SELECT exit_outbound_tag, exit_server_id FROM user_exit_assignments").map { it.str("exit_outbound_tag") to it.strOrNull("exit_server_id") }
        }
        val state = ctx.db.run {
            it.query("SELECT exit_outbound_tag, exit_server_id FROM exit_balancer_state").map { it.str("exit_outbound_tag") to it.strOrNull("exit_server_id") }
        }
        assertTrue(assigned.isNotEmpty())
        assertTrue(assigned.all { it.first in tags })
        assertTrue(assigned.none { it.first == XrayBalancer.PREFIX + liveA || it.first == XrayBalancer.PREFIX + legacy })
        assertTrue(state.any { it.first == "boop-exit-unlisted" && it.second == null })
        assertTrue(state.none { it.first == XrayBalancer.PREFIX + legacy })
        val routing = services.nodes.peers(entryToken, null).exitRouting
        assertNotNull(routing)
        assertTrue(routing!!.exits.all { it.outboundTag in tags })
    }

    @Test fun `steal of half a percent from latency samples does not degrade an exit`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (_, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (_, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        signIn("steal@example.com")
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-pool-a", "boop-exit-pool-b")
        repeat(3) {
            clock = clock.plusSeconds(60)
            reportHealthy(entryToken, exits = tags, stealPct = 0.5)
            reportHealthy(tokenA, stealPct = 0.5)
            reportHealthy(tokenB, stealPct = 0.5)
            services.sticky.tick()
        }
        val health = ctx.db.run { it.query("SELECT health FROM exit_balancer_state").map { it.str("health") } }
        assertTrue(health.isNotEmpty())
        assertTrue(health.all { it == "healthy" })
        assertEquals(0.5, StickyBalancerService.stealPercent(null, 0.5))
        assertEquals(2.0, StickyBalancerService.stealPercent(0.02, null))
    }

    @Test fun `topology stores the agent routing revision`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (exitA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (exitB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        signIn("rev@example.com")
        services.vlessKeys.sync()
        reportHealthy(entryToken, exits = listOf(XrayBalancer.PREFIX + exitA, XrayBalancer.PREFIX + exitB))
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        val latest = ctx.db.run { it.one("SELECT revision FROM sticky_routing_revisions")!!.long("revision").toString() }
        reportHealthy(entryToken, exits = listOf(XrayBalancer.PREFIX + exitA, XrayBalancer.PREFIX + exitB), revision = latest)
        val res = b.createClient {}.get("/v1/admin/topology") { header("Authorization", "Bearer ${owner.session.token}") }
        val g = Protocols.json.decodeFromString(TopologyRes.serializer(), res.bodyAsText())
        assertEquals(latest, g.sticky!!.revisions.single().latest)
        assertEquals(latest, g.sticky!!.revisions.single().applied)
    }

    @Test fun `balancerExits and latency targets never add direct block or unused tags`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (_, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (_, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        repeat(4) { signIn("pool$it@example.com") }
        services.vlessKeys.sync()
        val pool = listOf("boop-exit-pool-a", "boop-exit-pool-b")
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.2, steal = 0.02, uptime = 100, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = pool.take(1), exits = pool, selector = pool),
                latency = NodeLatencyReport(
                    legs = listOf(
                        NodeLatencyLeg("entry_to_exit", "direct", p90Ms = 10.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", "boop-block", p90Ms = 10.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", "boop-exit-legacy", p90Ms = 10.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", pool[0], p90Ms = 40.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", pool[1], p90Ms = 40.0, sampleCount = 8),
                    ),
                    host = NodeLatencyHost(
                        cpuStealPct = 0.5,
                        balancerExits = mapOf(
                            "direct" to 9_000_000L,
                            "block" to 1L,
                            "boop-block" to 1L,
                            "boop-exit-legacy" to 50L,
                            pool[0] to 120_000L,
                            pool[1] to 120_000L,
                        ),
                    ),
                ),
            ),
        )
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        val tags = ctx.db.run { it.query("SELECT DISTINCT exit_outbound_tag FROM user_exit_assignments").map { it.str("exit_outbound_tag") } }
        assertTrue(tags.isNotEmpty())
        assertTrue(tags.all { it in pool })
        assertTrue(tags.none { it in setOf("direct", "block", "boop-block", "boop-exit-legacy") })
    }

    @Test fun `entry host load does not mark healthy exits degraded`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (_, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (_, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        repeat(6) { signIn("base$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-pool-a", "boop-exit-pool-b")
        repeat(3) {
            clock = clock.plusSeconds(60)
            services.nodes.report(
                entryToken,
                NodeReportReq(
                    "vless", emptyList(),
                    NodeSystem(cpu = 0.2, steal = 0.02, uptime = 100, agent = "6"),
                    balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                    latency = NodeLatencyReport(
                        legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 30.0, p90Ms = 40.0, sampleCount = 8, probeFailCount = 0) },
                        host = NodeLatencyHost(
                            retransPct = 5.0, bpsRx = 90_000_000, bpsTx = 90_000_000, cpuStealPct = 0.5,
                            balancerExits = tags.associateWith { 120_000L },
                        ),
                    ),
                ),
            )
            reportHealthy(tokenA, stealPct = 0.5)
            reportHealthy(tokenB, stealPct = 0.5)
            services.sticky.tick()
        }
        val rows = ctx.db.run { it.query("SELECT health, last_score FROM exit_balancer_state") }
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.all { it.str("health") == "healthy" })
        assertTrue(rows.all { ((it["last_score"] as Number?)?.toDouble() ?: 0.0) < 0.75 })
        assertEquals(0, ctx.db.run { it.one("SELECT count(*)::int AS n FROM balancer_events WHERE kind='drain'")!!.int("n") })
    }

    @Test fun `stale exit report with healthy entry probes does not fail over`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (exitA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (exitB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        repeat(6) { signIn("live$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf(XrayBalancer.PREFIX + exitA, XrayBalancer.PREFIX + exitB)
        reportHealthy(entryToken, exits = tags)
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        ctx.db.run { it.exec("UPDATE servers SET last_report_at=? WHERE id=?", clock.minus(Duration.ofDays(5)), exitA) }
        clock = clock.plusSeconds(60)
        reportHealthy(entryToken, exits = tags)
        services.sticky.tick()
        val health = ctx.db.run { it.one("SELECT health FROM exit_balancer_state WHERE exit_outbound_tag=?", tags[0])!!.str("health") }
        assertEquals("healthy", health)
        val onA = ctx.db.run { it.one("SELECT count(*)::int AS n FROM user_exit_assignments WHERE exit_outbound_tag=?", tags[0])!!.int("n") }
        assertTrue(onA > 0)
        assertEquals(0, ctx.db.run { it.one("SELECT count(*)::int AS n FROM balancer_events WHERE kind='failover'")!!.int("n") })
    }

    @Test fun `an entry with no reported balancer pool creates no assignments`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (_, entryToken) = vless("entry-1", "entry.example.com", "entry")
        vless("exit-a", "exit-a.example.com", "exit")
        vless("exit-b", "exit-b.example.com", "exit")
        signIn("nopool@example.com")
        services.vlessKeys.sync()
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.2, steal = 0.02, uptime = 100, agent = "5"),
                latency = NodeLatencyReport(
                    legs = listOf(
                        NodeLatencyLeg("entry_to_exit", "direct", sampleCount = 4),
                        NodeLatencyLeg("entry_to_exit", "boop-block", sampleCount = 4),
                    ),
                    host = NodeLatencyHost(balancerExits = mapOf("direct" to 10L, "block" to 1L, "boop-block" to 1L)),
                ),
            ),
        )
        services.sticky.tick()
        val n = ctx.db.run { it.one("SELECT count(*)::int AS n FROM user_exit_assignments")!!.int("n") }
        assertEquals(0, n)
        assertNull(services.nodes.peers(entryToken, null).exitRouting)
    }
}
