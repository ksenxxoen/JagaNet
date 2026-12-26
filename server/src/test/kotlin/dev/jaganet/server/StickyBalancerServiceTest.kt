package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Protocols
import dev.jaganet.api.Vless
import dev.jaganet.server.monitor.NodeLatencyHost
import dev.jaganet.server.monitor.NodeLatencyLeg
import dev.jaganet.server.monitor.NodeLatencyReport
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.NodeReportReq
import dev.jaganet.server.services.NodeSystem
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

    private suspend fun Harness.reportHealthy(token: String, cpu: Double = 0.2, exitTag: String? = null) {
        val legs = if (exitTag == null) emptyList() else listOf(
            NodeLatencyLeg("entry_to_exit", exitTag, p50Ms = 30.0, p90Ms = 40.0, p99Ms = 50.0, sampleCount = 8, probeFailCount = 0),
        )
        services.nodes.report(
            token,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = cpu, steal = 0.02, uptime = 100, agent = "6"),
                latency = NodeLatencyReport(legs = legs, host = NodeLatencyHost(retransPct = 0.1, bpsRx = 1_000_000, bpsTx = 500_000, cpuStealPct = 2.0)),
            ),
        )
    }

    @Test fun `peers stay backwards compatible and carry sticky routing after a tick`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val (entry, entryToken) = vless("entry-1", "entry.example.com", "entry")
        val (exitA, tokenA) = vless("exit-a", "exit-a.example.com", "exit")
        val (exitB, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        val user = signIn("sticky@example.com")
        services.vlessKeys.sync()
        reportHealthy(entryToken, exitTag = XrayBalancer.PREFIX + exitA)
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
        val (_, tokenB) = vless("exit-b", "exit-b.example.com", "exit")
        signIn("sticky2@example.com")
        services.vlessKeys.sync()
        reportHealthy(entryToken, exitTag = XrayBalancer.PREFIX + exitA)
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
        reportHealthy(entryToken)
        reportHealthy(tokenA)
        reportHealthy(tokenB)
        services.sticky.tick()
        val counts = ctx.db.run {
            it.query("SELECT exit_server_id, count(*)::int AS n FROM user_exit_assignments GROUP BY exit_server_id")
                .associate { r -> r.str("exit_server_id") to r.int("n") }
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
}
