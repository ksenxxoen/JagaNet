package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Vless
import dev.jaganet.api.Protocols
import dev.jaganet.api.TunnelProvisionReq
import dev.jaganet.api.WireGuard
import dev.jaganet.server.services.NetworkTopology
import dev.jaganet.server.services.NodeBalancerReport
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.NodeReportReq
import dev.jaganet.server.services.NodeSystem
import dev.jaganet.server.services.XrayBalancer
import dev.jaganet.server.services.TopologyRes
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NetworkTopologyTest {
    private suspend fun Harness.topology(token: String): TopologyRes {
        val res = b.createClient {}.get("/v1/admin/topology") { header("Authorization", "Bearer $token") }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        return Protocols.json.decodeFromString(TopologyRes.serializer(), res.bodyAsText())
    }

    @Test fun `only the owner sees the topology`() = harness {
        val user = signIn("someone@example.com")
        assertEquals(HttpStatusCode.Forbidden, b.createClient {}.get("/v1/admin/topology") { header("Authorization", "Bearer ${user.session.token}") }.status)
        assertEquals(HttpStatusCode.Unauthorized, b.createClient {}.get("/v1/admin/topology").status)
    }

    @Test fun `clients, nodes, edges and agent metrics are in the graph`() = harness {
        val owner = signIn("owner@test.dev")
        val created = services.nodes.create(NodeReq("Exit A", "City", "NL", maxPeers = 50))
        val token = created.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.40", 51821, "amneziawg"))
        services.nodes.report(
            token,
            NodeReportReq(
                "amneziawg", emptyList(),
                NodeSystem(cpu = 0.2, memUsed = 100, memTotal = 200, rxBytes = 1000, txBytes = 500, uptime = 90, steal = 0.03, packetLoss = 0.0, tcpRetrans = 2, pingMs = 18.0, agent = "4"),
            ),
        )
        val g = topology(owner.session.token)
        assertEquals("clients", g.nodes.first().role)
        assertTrue(g.nodes.any { it.id == created.node.id && it.role == "exit" })
        assertTrue(g.edges.any { it.from == "clients" })
        val exit = g.nodes.single { it.id == created.node.id }
        assertEquals(0.03, exit.steal)
        assertEquals(2L, exit.tcpRetrans)
        assertEquals(90L, exit.uptime)
        assertTrue(g.incidents.size >= 0)
        assertEquals(false, g.hostkeyConfigured)
        assertTrue(g.inactive.none { it.id == created.node.id })
    }

    @Test fun `disabled, maintenance and silent nodes stay off the live graph`() = harness {
        val owner = signIn("owner@test.dev")
        val off = services.nodes.create(NodeReq("Off node", "City", "NL", maxPeers = 50))
        services.nodes.update(off.node.id, NodeReq("Off node", "City", "NL", maxPeers = 50, active = false))
        val spare = services.nodes.create(NodeReq("Spare node", "City", "NL", maxPeers = 50))
        services.nodes.setMaintenance(spare.node.id, true)
        val silent = services.nodes.create(NodeReq("Silent node", "City", "NL", maxPeers = 50))
        val token = silent.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.42", 51821, "amneziawg"))
        ctx.db.run { it.exec("UPDATE servers SET last_report_at=? WHERE id=?", clock.minusSeconds(3600), silent.node.id) }
        val g = topology(owner.session.token)
        val ids = g.nodes.map { it.id }.toSet()
        assertTrue(off.node.id !in ids)
        assertTrue(spare.node.id !in ids)
        assertTrue(silent.node.id !in ids)
        assertEquals("disabled", g.inactive.single { it.id == off.node.id }.reason)
        assertEquals("maintenance", g.inactive.single { it.id == spare.node.id }.reason)
        assertEquals("stale", g.inactive.single { it.id == silent.node.id }.reason)
        assertTrue(g.edges.none { it.to in setOf(off.node.id, spare.node.id, silent.node.id) })
    }

    @Test fun `balancer tags that name an exit by address still draw the hop`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String): Pair<String, String> {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "4")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-a", "entry", "203.0.113.10")
        val (exit, _) = vless("exit-a", "exit", "203.0.113.40")
        services.nodes.report(
            entryToken,
            NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "4"), NodeBalancerReport(XrayBalancer.BALANCER, listOf("boop-exit-203-0-113-40"))),
        )
        ctx.db.run {
            it.exec(
                """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count)
                   VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", "boop-exit-203-0-113-40", 17.0, 4,
            )
        }
        val g = topology(owner.session.token)
        assertTrue(g.edges.any { it.from == entry && it.to == exit }, g.edges.joinToString { "${it.from}>${it.to}" })
        assertEquals(17.0, g.nodes.single { it.id == exit }.pingMs)
        assertEquals(17.0, g.edges.single { it.from == entry && it.to == exit }.pingMs)
    }

    @Test fun `a stale exit stays on the graph when a balancer still routes to it`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String): Pair<String, String> {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-b", "entry", "203.0.113.11")
        val (exit, exitToken) = vless("exit-b", "exit", "203.0.113.41")
        services.nodes.report(entryToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 20, agent = "4"), NodeBalancerReport(XrayBalancer.BALANCER, listOf(XrayBalancer.PREFIX + exit))))
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 20, agent = "4")))
        ctx.db.run { it.exec("UPDATE servers SET last_report_at=? WHERE id=?", clock.minusSeconds(3600), exit) }
        val g = topology(owner.session.token)
        assertTrue(g.nodes.any { it.id == exit && it.role == "exit" })
        assertTrue(g.inactive.none { it.id == exit })
        assertTrue(g.edges.any { it.from == entry && it.to == exit })
    }

    @Test fun `users list filters by the node they are on now`() = harness {
        val owner = signIn("owner@test.dev")
        val user = signIn("on-node@example.com")
        val created = services.nodes.create(NodeReq("Exit B", "City", "NL", maxPeers = 50))
        val token = created.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.41", 51821, "amneziawg"))
        user.api.provisionTunnel(TunnelProvisionReq(protocol = "amneziawg", serverId = created.node.id, clientParams = Protocols.encode(WireGuard.ClientParams(key(3)))))
        ctx.db.run { it.exec("UPDATE tunnels SET last_seen_at=? WHERE server_id=?", clock, created.node.id) }
        val filtered = Protocols.json.decodeFromString(
            dev.jaganet.server.services.CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=${created.node.id}") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertTrue(filtered.users.any { it.email == "on-node@example.com" }, filtered.users.joinToString { it.email })
        assertTrue(filtered.users.none { it.email == "owner@test.dev" })
    }
}
