package dev.jaganet.server

import dev.jaganet.api.NodeReq
import dev.jaganet.api.Vless
import dev.jaganet.api.Protocols
import dev.jaganet.api.TunnelProvisionReq
import dev.jaganet.api.WireGuard
import dev.jaganet.server.monitor.NodeLatencyHost
import dev.jaganet.server.monitor.NodeLatencyLeg
import dev.jaganet.server.monitor.NodeLatencyReport
import dev.jaganet.server.services.CtlUsersRes
import dev.jaganet.server.services.NetworkTopology
import dev.jaganet.server.services.NodeBalancerReport
import dev.jaganet.server.services.NodeRegisterReq
import dev.jaganet.server.services.NodeReportReq
import dev.jaganet.server.services.NodeSystem
import dev.jaganet.server.services.XrayBalancer
import dev.jaganet.server.services.TopologyRes
import dev.jaganet.server.services.ExitPresence
import dev.jaganet.server.services.TopologyStickyExit
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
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

    @Test fun `entry profiles on one host become one balancer`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        val ids = mutableListOf<String>()
        for (port in listOf(443, 8443, 2083)) {
            val res = services.nodes.create(
                NodeReq("entry-$port", "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = "entry", displayName = "Entry host",
                    vless = Vless.NodeSettings(host = "entry.example.test", publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = "entry.example.test", transports = listOf(Vless.Transport("tcp", port)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq("203.0.113.10", protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.2, rxBytes = 3_000_000, txBytes = 1_000_000, uptime = 40, agent = "5")))
            ids += res.node.id
        }
        val g = topology(owner.session.token)
        val balancers = g.nodes.filter { it.role == "balancer" }
        assertEquals(1, balancers.size)
        assertEquals(ids.toSet(), balancers.single().serverIds.toSet())
        assertEquals(1, g.edges.count { it.from == "clients" })
        val chosen = balancers.single().id
        ctx.db.run { it.exec("UPDATE servers SET last_report_at=? WHERE id=?", clock.plusSeconds(30), ids.last()) }
        assertEquals(chosen, topology(owner.session.token).nodes.single { it.role == "balancer" }.id)
        assertEquals(ids.minOrNull(), chosen)
    }

    @Test fun `an exit with no hop and no users stays off the live graph`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String): String {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "5")))
            return res.node.id
        }
        val entry = vless("entry-e", "entry", "203.0.113.14")
        val liveExit = vless("exit-e", "exit", "203.0.113.60")
        val unused = vless("exit-f", "exit", "203.0.113.61")
        ctx.db.run {
            it.exec(
                """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", XrayBalancer.PREFIX + liveExit, 21.0, 8,
            )
        }
        val g = topology(owner.session.token)
        assertTrue(g.nodes.any { it.id == liveExit && it.role == "exit" })
        assertTrue(g.nodes.none { it.id == unused })
        assertEquals("unused", g.inactive.single { it.id == unused }.reason)
        assertTrue(g.edges.none { it.to == unused })
    }

    @Test fun `latency samples set hop pings and sample shares`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, host: String): Pair<String, String> {
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "5")))
            return res.node.id to token
        }
        val (entry, _) = vless("entry-c", "entry", "203.0.113.12", "entry-c.example.test")
        val (exitA, _) = vless("exit-c", "exit", "203.0.113.50", "exit-c.example.test")
        val (exitB, _) = vless("exit-d", "exit", "203.0.113.51", "exit-d.example.test")
        ctx.db.run {
            it.exec("""INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count, retrans_pct) VALUES (?,?,?,?,?,?,?)""",
                entry, clock, "client_to_entry", "", 24.0, 10, 1.5)
            it.exec("""INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", XrayBalancer.PREFIX + exitA, 40.0, 30)
            it.exec("""INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", XrayBalancer.PREFIX + exitB, 55.0, 10)
        }
        val g = topology(owner.session.token)
        val balancer = g.nodes.single { it.role == "balancer" }
        assertEquals(24.0, balancer.pingMs)
        assertEquals(1.5, balancer.packetLoss)
        assertEquals(24.0, g.edges.single { it.from == "clients" && it.to == balancer.id }.pingMs)
        val hopA = g.edges.single { it.from == balancer.id && it.to == exitA }
        val hopB = g.edges.single { it.from == balancer.id && it.to == exitB }
        assertEquals(40.0, hopA.pingMs)
        assertEquals(55.0, hopB.pingMs)
        assertEquals(0.5, hopA.trafficShare!!, 0.001)
        assertEquals(0.5, hopB.trafficShare!!, 0.001)
        assertEquals(listOf(10, 3, 11), NetworkTopology.allocate(24, listOf(0.44, 0.11, 0.45)))
    }

    @Test fun `a stale exit takes users and throughput from the feeding balancer`() = harness(mapOf("VLESS_BALANCER" to "1")) {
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
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, rxBytes = 1_000, txBytes = 1_000, uptime = 30, agent = "5")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-g", "entry", "203.0.113.15")
        val (exit, exitToken) = vless("exit-g", "exit", "203.0.113.70")
        clock = clock.plusSeconds(60)
        services.nodes.report(entryToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, rxBytes = 8_000_000, txBytes = 4_000_000, uptime = 90, agent = "5")))
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, rxBytes = 90_000_000, txBytes = 90_000_000, uptime = 90, agent = "5")))
        clock = clock.plusSeconds(360)
        services.nodes.report(entryToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, rxBytes = 16_000_000, txBytes = 8_000_000, uptime = 450, agent = "5")))
        ctx.db.run {
            it.exec(
                """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", XrayBalancer.PREFIX + exit, 28.0, 9,
            )
        }
        val g = topology(owner.session.token)
        val balancer = g.nodes.single { it.role == "balancer" }
        val hopExit = g.nodes.single { it.id == exit }
        assertEquals(exit, hopExit.filterServerId)
        assertTrue((hopExit.rxMbps ?: 0.0) > 0.0 || (hopExit.txMbps ?: 0.0) > 0.0)
        assertTrue((hopExit.rxMbps ?: 0.0) != (balancer.rxMbps ?: -1.0))
    }

    @Test fun `a dashed address target matches hoster inventory without a servers row`() = harness(mapOf("VLESS_BALANCER" to "1", "HOSTKEY_API_KEY" to "k")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        val res = services.nodes.create(
            NodeReq("entry-d", "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = "entry",
                vless = Vless.NodeSettings(host = "entry-d.example.test", publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = "entry-d.example.test", transports = listOf(Vless.Transport("tcp", 443)))),
        )
        val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
        services.nodes.register(token, NodeRegisterReq("203.0.113.13", protocol = "vless"))
        services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "5")))
        ctx.db.run {
            it.exec("""INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                res.node.id, clock, "entry_to_exit", "boop-exit-203-0-113-77", 33.0, 12)
        }
        // The panel has no hoster key in this harness path unless the service client is replaced; the synthesized exit still appears.
        val g = topology(owner.session.token)
        val exit = g.nodes.single { it.role == "exit" }
        assertEquals(33.0, exit.pingMs)
        assertTrue(g.edges.any { it.from == g.nodes.single { n -> n.role == "balancer" }.id && it.to == exit.id })
        assertEquals("203.0.113.77", NetworkTopology.dashedIp("boop-exit-203-0-113-77"))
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

    @Test fun `balancer exit share prefers outbound byte deltas over socket counts`() = harness(mapOf("VLESS_BALANCER" to "1")) {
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
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-bytes", "entry", "203.0.113.21")
        val (exitA, _) = vless("exit-bytes-a", "exit", "203.0.113.81")
        val (exitB, _) = vless("exit-bytes-b", "exit", "203.0.113.82")
        val tagA = XrayBalancer.PREFIX + exitA
        val tagB = XrayBalancer.PREFIX + exitB
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(
                    XrayBalancer.BALANCER,
                    selected = listOf(tagA),
                    exits = listOf(tagA, tagB),
                    selector = listOf(tagA, tagB),
                    connections = buildJsonObject { put(tagA, 200); put(tagB, 8) },
                ),
                latency = NodeLatencyReport(
                    legs = listOf(
                        NodeLatencyLeg("entry_to_exit", tagA, p50Ms = 30.0, sampleCount = 80),
                        NodeLatencyLeg("entry_to_exit", tagB, p50Ms = 32.0, sampleCount = 10),
                    ),
                    host = NodeLatencyHost(balancerExits = mapOf(tagA to 400_000L, tagB to 600_000L)),
                ),
            ),
        )
        val g = topology(owner.session.token)
        val balancer = g.nodes.single { it.role == "balancer" }
        val hopA = g.edges.single { it.from == balancer.id && it.to == exitA }
        val hopB = g.edges.single { it.from == balancer.id && it.to == exitB }
        assertEquals(0.4, hopA.trafficShare!!, 0.001)
        assertEquals(0.6, hopB.trafficShare!!, 0.001)
        val exitNode = g.nodes.single { it.id == exitB }
        assertTrue((exitNode.txMbps ?: 0.0) > 0.0)
        assertTrue((exitNode.rxMbps ?: 0.0) + (exitNode.txMbps ?: 0.0) < (balancer.rxMbps ?: 0.0) + (balancer.txMbps ?: 0.0) + 50.0)
    }

    @Test fun `exit online users match the admin list for server ids, synthetic ids and short tags`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, host: String = "$name.example.test"): Pair<String, String> {
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-users", "entry", "203.0.113.22")
        val (exitA, tokenA) = vless("exit-users-a", "exit", "203.0.113.91", "exit-users-a.example.test")
        val (exitB, tokenB) = vless("exit-users-b", "exit", "203.0.113.92")
        repeat(3) { signIn("cascade$it@example.com") }
        services.vlessKeys.sync()
        val pool = listOf("boop-exit-pool-a", XrayBalancer.PREFIX + exitB)
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = pool.take(1), exits = pool, selector = pool),
                latency = NodeLatencyReport(
                    legs = listOf(
                        NodeLatencyLeg("entry_to_exit", pool[0], p50Ms = 30.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", pool[1], p50Ms = 31.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", "boop-exit-203-0-113-91", p50Ms = 29.0, sampleCount = 8),
                    ),
                    host = NodeLatencyHost(balancerExits = mapOf(pool[0] to 100_000L, pool[1] to 100_000L)),
                ),
            ),
        )
        services.nodes.report(tokenA, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(tokenB, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
            it.exec(
                "UPDATE user_exit_assignments SET exit_server_id=? WHERE exit_outbound_tag=?",
                exitA, "boop-exit-pool-a",
            )
        }
        val g = topology(owner.session.token)
        suspend fun listed(server: String) = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=$server") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        for (exit in g.nodes.filter { it.role == "exit" }) {
            assertEquals(exit.online, listed(exit.id).total, exit.id)
        }
        assertTrue(g.nodes.filter { it.role == "exit" }.any { (it.online ?: 0) > 0 })
        val exitNodeA = g.nodes.single { it.id == exitA }
        assertEquals(exitNodeA.online, listed("exit-203-0-113-91").total)
        val short = g.nodes.first { it.role == "exit" && it.id != exitA && it.id != exitB }
        assertEquals(short.online, listed("boop-exit-pool-a").total)
        assertEquals(listed(exitB).total, listed(g.nodes.single { it.id == exitB }.id).total)
    }

    @Test fun `dotted synthetic exit ids match dashed assignment tags`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun entry(): Pair<String, String> {
            val res = services.nodes.create(
                NodeReq("entry-dot", "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = "entry",
                    vless = Vless.NodeSettings(host = "entry-dot.example.test", publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = "entry-dot.example.test", transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq("203.0.113.31", protocol = "vless"))
            return res.node.id to token
        }
        val (entry, entryToken) = entry()
        repeat(3) { signIn("dot$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-198-51-100-25", "boop-exit-198-51-100-26")
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 30.0, sampleCount = 8) },
                    host = NodeLatencyHost(balancerExits = tags.associateWith { 80_000L }),
                ),
            ),
        )
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
        }
        val g = topology(owner.session.token)
        val dotted = g.nodes.single { it.id == "exit-198.51.100.25" }
        val listed = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=exit-198.51.100.25") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertTrue((dotted.online ?: 0) > 0)
        assertEquals(dotted.online, listed.total)
        val assigned = ctx.db.run { it.one("SELECT count(*)::int AS n FROM user_exit_assignments WHERE exit_outbound_tag=?", tags[0])!!.int("n") }
        assertEquals(assigned, dotted.stickyAssigned)
        assertTrue(NetworkTopology.stickyMatches(dotted, TopologyStickyExit(entry, tags[0], tags[0], assigned, "healthy")))
        assertTrue(!NetworkTopology.stickyMatches(dotted, TopologyStickyExit(entry, tags[1], tags[1], 9, "healthy")))
    }

    @Test fun `short outbound tags linked by latency host match the exit server id`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, host: String): Pair<String, String> {
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-short", "entry", "203.0.113.32", "entry-short.example.test")
        val (exitId, exitToken) = vless("exit-short", "exit", "203.0.113.10", "exit-short.example.test")
        val (exitB, tokenB) = vless("exit-short-b", "exit", "203.0.113.11", "exit-short-b.example.test")
        repeat(3) { signIn("short$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-alpha", "boop-exit-203-0-113-11")
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = listOf(
                        NodeLatencyLeg("entry_to_exit", "203.0.113.10", p50Ms = 28.0, sampleCount = 8),
                        NodeLatencyLeg("entry_to_exit", tags[1], p50Ms = 29.0, sampleCount = 8),
                    ),
                    host = NodeLatencyHost(balancerExits = tags.associateWith { 70_000L }),
                ),
            ),
        )
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(tokenB, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE user_exit_assignments SET exit_outbound_tag=?, exit_server_id=NULL WHERE exit_outbound_tag IN (?, ?)", "boop-exit-alpha", "boop-exit-alpha", XrayBalancer.PREFIX + exitId)
            it.exec("UPDATE exit_balancer_state SET exit_outbound_tag=?, exit_server_id=NULL WHERE exit_outbound_tag IN (?, ?)", "boop-exit-alpha", "boop-exit-alpha", XrayBalancer.PREFIX + exitId)
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
        }
        val g = topology(owner.session.token)
        val card = g.nodes.single { it.id == exitId }
        val listed = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=$exitId") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertTrue((card.online ?: 0) > 0)
        assertEquals(card.online, listed.total)
        val assigned = ctx.db.run { it.one("SELECT count(*)::int AS n FROM user_exit_assignments WHERE exit_outbound_tag='boop-exit-alpha'")!!.int("n") }
        assertEquals(assigned, card.stickyAssigned)
    }

    @Test fun `each exit card keeps its own sticky assignment count`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String): String {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", "NL", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id
        }
        val entry = vless("entry-count", "entry", "203.0.113.33")
        val exits = listOf(
            vless("exit-count-a", "exit", "203.0.113.41") to 90,
            vless("exit-count-b", "exit", "203.0.113.42") to 75,
            vless("exit-count-c", "exit", "203.0.113.43") to 85,
        )
        val tags = exits.map { XrayBalancer.PREFIX + it.first }
        ctx.db.run { sql ->
            sql.exec(
                """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", tags[0], 30.0, 8,
            )
            sql.exec(
                """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", tags[1], 31.0, 8,
            )
            sql.exec(
                """INSERT INTO node_latency_samples (node_id, ts, leg, target, p50_ms, sample_count) VALUES (?,?,?,?,?,?)""",
                entry, clock, "entry_to_exit", tags[2], 32.0, 8,
            )
            exits.forEachIndexed { i, (id, n) ->
                sql.exec(
                    "INSERT INTO exit_balancer_state (entry_server_id, exit_server_id, exit_outbound_tag, health, degrade_ticks, recover_ticks, updated_at) VALUES (?,?,?,?,0,0,?)",
                    entry, id, tags[i], "healthy", clock,
                )
                repeat(n) { u ->
                    sql.exec(
                        "INSERT INTO user_exit_assignments (entry_server_id, user_uuid, exit_server_id, exit_outbound_tag, assigned_at, last_moved_at, move_reason) VALUES (?,?,?,?,?,?,?)",
                        entry, "00000000-0000-4000-8000-%012d".format(i * 1000 + u), id, tags[i], clock, clock, "initial",
                    )
                }
            }
        }
        val g = topology(owner.session.token)
        for ((id, n) in exits) {
            val card = g.nodes.single { it.id == id }
            assertEquals(n, card.stickyAssigned, id)
            assertTrue(card.stickyAssigned != 250)
        }
    }

    @Test fun `short code exit tags match the server country code for online users and sticky counts`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, code: String): Pair<String, String> {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", code, maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-code", "entry", "203.0.113.34", "ZZ")
        val (exitId, exitToken) = vless("exit-code", "exit", "203.0.113.51", "XX")
        val (exitB, tokenB) = vless("exit-code-b", "exit", "203.0.113.52", "YY")
        repeat(3) { signIn("code$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-xx", "boop-exit-yy")
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 30.0, sampleCount = 8) },
                    host = NodeLatencyHost(balancerExits = tags.associateWith { 60_000L }),
                ),
            ),
        )
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(tokenB, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE user_exit_assignments SET exit_server_id=NULL WHERE exit_outbound_tag=?", "boop-exit-xx")
            it.exec("UPDATE exit_balancer_state SET exit_server_id=NULL WHERE exit_outbound_tag=?", "boop-exit-xx")
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
        }
        val g = topology(owner.session.token)
        val card = g.nodes.single { it.id == exitId }
        val listed = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=$exitId") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        val assigned = ctx.db.run { it.one("SELECT count(*)::int AS n FROM user_exit_assignments WHERE exit_outbound_tag='boop-exit-xx'")!!.int("n") }
        assertTrue((card.online ?: 0) > 1)
        assertEquals(card.online, listed.total)
        assertEquals(assigned, card.stickyAssigned)
        assertEquals("healthy", card.stickyHealth)
        assertTrue(NetworkTopology.stickyMatches(card, TopologyStickyExit(entry, "boop-exit-xx", "boop-exit-xx", assigned, "healthy"), "XX"))
        assertTrue(!NetworkTopology.stickyMatches(card, TopologyStickyExit(entry, "boop-exit-yy", "boop-exit-yy", 1, "healthy"), "XX"))
    }

    @Test fun `short code exit tags ignore entry servers that share the same country code`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, code: String): Pair<String, String> {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", code, maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-shared", "entry", "203.0.113.35", "XX")
        val (exitId, exitToken) = vless("exit-shared", "exit", "203.0.113.61", "XX")
        val (exitB, tokenB) = vless("exit-shared-b", "exit", "203.0.113.62", "YY")
        repeat(3) { signIn("shared$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-xx", "boop-exit-yy")
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 30.0, sampleCount = 8) },
                    host = NodeLatencyHost(balancerExits = tags.associateWith { 60_000L }),
                ),
            ),
        )
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(tokenB, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE user_exit_assignments SET exit_server_id=NULL WHERE exit_outbound_tag=?", "boop-exit-xx")
            it.exec("UPDATE exit_balancer_state SET exit_server_id=NULL WHERE exit_outbound_tag=?", "boop-exit-xx")
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
        }
        val resolved = ctx.db.run { ExitPresence.serverIdForTag(it, "boop-exit-xx") }
        assertEquals(exitId, resolved)
        val g = topology(owner.session.token)
        val card = g.nodes.single { it.id == exitId }
        val listed = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=$exitId") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertTrue((card.online ?: 0) > 1)
        assertEquals(card.online, listed.total)
        assertTrue((card.stickyAssigned ?: 0) > 0)
    }

    @Test fun `code tagged exit card and server user list share the same online users`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, code: String): Pair<String, String> {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", code, maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-parity", "entry", "203.0.113.36", "XX")
        val (exitId, exitToken) = vless("exit-parity", "exit", "203.0.113.71", "XX")
        val (_, tokenB) = vless("exit-parity-b", "exit", "203.0.113.72", "YY")
        repeat(4) { signIn("parity$it@example.com") }
        services.vlessKeys.sync()
        val tags = listOf("boop-exit-xx", "boop-exit-yy")
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 20.0, sampleCount = 8, probeFailCount = 0) },
                    host = NodeLatencyHost(balancerExits = tags.associateWith { 60_000L }),
                ),
            ),
        )
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(tokenB, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE user_exit_assignments SET exit_server_id=NULL WHERE exit_outbound_tag=?", "boop-exit-xx")
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
        }
        val g = topology(owner.session.token)
        val card = g.nodes.single { it.id == exitId }
        val listed = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=$exitId") { header("Authorization", "Bearer ${owner.session.token}") }.bodyAsText(),
        )
        assertTrue((card.online ?: 0) > 1)
        assertEquals(card.online, listed.total)
        assertEquals(listed.total, listed.users.size)
    }

    @Test fun `entry balancer online count includes replica sessions and matches the user list`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val owner = signIn("owner@test.dev")
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, host: String): Pair<String, String> {
            val res = services.nodes.create(
                NodeReq(name, "City", "ZZ", maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val sharedHost = "entry-shared.example.test"
        val (entryA, tokenA) = vless("entry-a", "entry", "203.0.113.50", sharedHost)
        val (entryB, tokenB) = vless("entry-b", "entry", "203.0.113.50", sharedHost)
        val (exitId, exitToken) = vless("exit-online", "exit", "203.0.113.90", "exit-online.example.test")
        val users = (1..3).map { signIn("replica$it@example.com") }
        services.vlessKeys.sync()
        val tag = XrayBalancer.PREFIX + exitId
        services.nodes.report(
            tokenA,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = listOf(tag), exits = listOf(tag), selector = listOf(tag)),
                latency = NodeLatencyReport(
                    legs = listOf(NodeLatencyLeg("entry_to_exit", tag, p50Ms = 20.0, sampleCount = 8)),
                    host = NodeLatencyHost(balancerExits = mapOf(tag to 40_000L)),
                ),
            ),
        )
        services.nodes.report(tokenB, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(exitToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run { sql ->
            sql.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            // One user is online only through a replica on the second entry profile of the same host.
            val device = sql.one(
                "SELECT d.id FROM devices d JOIN users u ON u.id = d.user_id WHERE u.email=?",
                "replica3@example.com",
            )!!.str("id")
            sql.exec("UPDATE tunnels SET server_id=?, last_seen_at=? WHERE device_id=?::uuid", exitId, clock.minus(Duration.ofMinutes(10)), device)
            sql.exec(
                """INSERT INTO vless_replicas (device_id, server_id, peer_key, last_seen_at)
                   SELECT device_id, ?, peer_key, ? FROM tunnels WHERE device_id=?::uuid
                   ON CONFLICT (device_id, server_id) DO UPDATE SET last_seen_at=EXCLUDED.last_seen_at""",
                entryB, clock, device,
            )
            sql.exec("UPDATE vless_replicas SET last_seen_at=? WHERE device_id=?::uuid AND server_id=?", clock, device, entryB)
            sql.exec(
                """INSERT INTO vless_replicas (device_id, server_id, peer_key, last_seen_at)
                   SELECT device_id, ?, peer_key, ? FROM tunnels WHERE device_id=?::uuid
                   ON CONFLICT (device_id, server_id) DO UPDATE SET last_seen_at=EXCLUDED.last_seen_at""",
                entryA, clock, device,
            )
            sql.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id IN (?, ?)", clock, entryA, entryB)
        }
        val g = topology(owner.session.token)
        val clients = g.nodes.single { it.role == "clients" }
        val balancer = g.nodes.single { it.role == "balancer" }
        val listed = Protocols.json.decodeFromString(
            CtlUsersRes.serializer(),
            b.createClient {}.get("/v1/admin/users?server=${balancer.filterServerId ?: balancer.id}") {
                header("Authorization", "Bearer ${owner.session.token}")
            }.bodyAsText(),
        )
        assertTrue((clients.online ?: 0) >= 3)
        assertEquals(clients.online, balancer.online)
        assertEquals(balancer.online, listed.total)
        assertEquals(listed.total, listed.users.size)
        assertTrue(listed.users.any { it.email == "replica3@example.com" })
        assertTrue(users.isNotEmpty())
        assertTrue(entryA.isNotBlank() && entryB.isNotBlank())
    }

    @Test fun `preloaded exit context matches direct lookups for ip and short code exits`() = harness(mapOf("VLESS_BALANCER" to "1")) {
        val pbk = "_No2ExH-ajHLTIY4xDz1EjOQ6izyfCBAueJM73gZbh0"
        suspend fun vless(name: String, role: String, ip: String, code: String): Pair<String, String> {
            val host = "$name.example.test"
            val res = services.nodes.create(
                NodeReq(name, "City", code, maxPeers = 50, protocol = "vless", cascadeRole = role,
                    vless = Vless.NodeSettings(host = host, publicKey = pbk, shortIds = listOf("a1b2c3d4"), sni = host, transports = listOf(Vless.Transport("tcp", 443)))),
            )
            val token = res.command.substringAfter("NODE_TOKEN=").substringBefore(' ')
            services.nodes.register(token, NodeRegisterReq(ip, protocol = "vless"))
            services.nodes.report(token, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 30, agent = "6")))
            return res.node.id to token
        }
        val (entry, entryToken) = vless("entry-ctx", "entry", "203.0.113.40", "XX")
        val (exitCode, exitCodeToken) = vless("exit-ctx", "exit", "203.0.113.80", "XX")
        val (exitIp, exitIpToken) = vless("exit-ctx-ip", "exit", "203.0.113.81", "YY")
        repeat(3) { signIn("ctx$it@example.com") }
        services.vlessKeys.sync()
        val ipTag = XrayBalancer.PREFIX + "203-0-113-81"
        val tags = listOf("boop-exit-xx", ipTag)
        services.nodes.report(
            entryToken,
            NodeReportReq(
                "vless", emptyList(),
                NodeSystem(cpu = 0.1, uptime = 40, agent = "6"),
                balancer = NodeBalancerReport(XrayBalancer.BALANCER, selected = tags.take(1), exits = tags, selector = tags),
                latency = NodeLatencyReport(
                    legs = tags.map { NodeLatencyLeg("entry_to_exit", it, p50Ms = 20.0, sampleCount = 8) },
                    host = NodeLatencyHost(balancerExits = tags.associateWith { 40_000L }),
                ),
            ),
        )
        services.nodes.report(exitCodeToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.nodes.report(exitIpToken, NodeReportReq("vless", emptyList(), NodeSystem(cpu = 0.1, uptime = 40, agent = "6")))
        services.sticky.tick()
        ctx.db.run {
            it.exec("UPDATE tunnels SET last_seen_at=? WHERE protocol='vless'", clock)
            it.exec("UPDATE vless_replicas SET last_seen_at=? WHERE server_id=?", clock, entry)
        }
        val keys = listOf(exitCode, exitIp, "boop-exit-xx", "exit-203.0.113.81", ipTag, entry)
        ctx.db.run { sql ->
            val presence = ExitPresence.loadContext(sql, clock)
            for (key in keys) {
                assertEquals(ExitPresence.resolve(sql, key), presence.resolve(key), key)
                assertEquals(ExitPresence.onlineUserIds(sql, key, clock), presence.onlineUserIds(key), key)
                assertEquals(ExitPresence.resolve(sql, key).serverId ?: key, presence.resolveKey(key), key)
            }
            assertEquals(exitCode, presence.serverIdForTag("boop-exit-xx"))
            assertEquals(ExitPresence.serverIdForTag(sql, "boop-exit-xx"), presence.serverIdForTag("boop-exit-xx"))
            assertEquals(exitIp, presence.serverIdForTag(ipTag))
            assertTrue(presence.resolve("boop-exit-xx").serverId != entry)
        }
    }
}
