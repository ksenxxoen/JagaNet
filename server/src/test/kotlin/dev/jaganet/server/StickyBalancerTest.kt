package dev.jaganet.server

import dev.jaganet.server.services.ExitHealth
import dev.jaganet.server.services.ExitRuntime
import dev.jaganet.server.services.ExitSnapshot
import dev.jaganet.server.services.StickyAssignment
import dev.jaganet.server.services.StickyBalancer
import dev.jaganet.server.services.StickyBalancerConfig
import dev.jaganet.server.services.StickyTickInput
import dev.jaganet.server.services.StickyTickResult
import dev.jaganet.server.services.UserOnEntry
import dev.jaganet.server.services.XrayBalancer
import dev.jaganet.server.services.XrayStickyRouting
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StickyBalancerTest {
    private val cfg = StickyBalancerConfig()
    private val t0: Instant = Instant.parse("2026-10-15T12:00:00Z")

    private fun exit(
        id: String,
        now: Instant = t0,
        cpu: Double = 0.20,
        steal: Double = 2.0,
        p90: Double = 40.0,
        fail: Double = 0.0,
        samples: Int = 10,
        fails: Int = 0,
        retrans: Double = 0.1,
        bw: Long = 5_000_000L,
        active: Boolean = true,
        maintenance: Boolean = false,
        lastReportAt: Instant? = Instant.parse("2099-01-01T00:00:00Z"),
        status: String = "ok",
        probeAt: Instant? = now,
        serverId: String? = null,
    ) = ExitSnapshot(
        id = id,
        outboundTag = XrayBalancer.PREFIX + id,
        lastReportAt = lastReportAt,
        maintenance = maintenance,
        active = active,
        status = status,
        cpu = cpu,
        steal = steal,
        p90Ms = p90,
        probeFailRate = fail,
        sampleCount = samples,
        probeFailCount = fails,
        retransPct = retrans,
        bandwidthBps = bw,
        serverId = serverId,
        probeAt = probeAt,
    )

    private fun users(n: Int) = (1..n).map { UserOnEntry("00000000-0000-4000-8000-%012d".format(it)) }

    private fun tick(
        now: Instant,
        users: List<UserOnEntry>,
        exits: List<ExitSnapshot>,
        assignments: Map<String, StickyAssignment> = emptyMap(),
        runtime: Map<String, ExitRuntime> = emptyMap(),
    ) = StickyBalancer.tick(cfg, StickyTickInput(now, users, exits, assignments, runtime))

    private fun counts(assignments: Map<String, StickyAssignment>) =
        assignments.values.groupingBy { it.exitId }.eachCount()

    @Test fun `one hundred users spread evenly across three healthy exits`() {
        val exits = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val result = tick(t0, users(100), exits)
        val c = counts(result.assignments).values.sorted()
        assertEquals(listOf(33, 33, 34), c)
        assertEquals(100, result.assignments.size)
        assertTrue(result.assignments.values.all { it.moveReason == StickyBalancer.INITIAL })
    }

    @Test fun `healthy exits keep sticky assignments across later ticks`() {
        val exits = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val first = tick(t0, users(100), exits)
        val second = tick(t0.plus(Duration.ofMinutes(1)), users(100), exits, first.assignments, first.runtime)
        assertEquals(0, second.moved)
        assertEquals(first.assignments.mapValues { it.value.exitId }, second.assignments.mapValues { it.value.exitId })
    }

    @Test fun `a one tick spike does not start draining`() {
        val healthy = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val first = tick(t0, users(30), healthy)
        val spiked = listOf(exit("exit-a", cpu = 0.95), exit("exit-b"), exit("exit-c"))
        val second = tick(t0.plus(Duration.ofMinutes(1)), users(30), spiked, first.assignments, first.runtime)
        assertEquals(ExitHealth.HEALTHY, second.runtime["exit-a"]!!.health)
        assertEquals(0, second.moved)
        val recovered = tick(t0.plus(Duration.ofMinutes(2)), users(30), healthy, second.assignments, second.runtime)
        assertEquals(ExitHealth.HEALTHY, recovered.runtime["exit-a"]!!.health)
        assertEquals(0, recovered.moved)
    }

    @Test fun `sustained degradation drains twenty percent, stops on recovery, and skips overloaded exits`() {
        val users = users(50)
        val healthy = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        var state = tick(t0, users, healthy)
        val hot = listOf(exit("exit-a", cpu = 0.92), exit("exit-b"), exit("exit-c"))
        state = tick(t0.plus(Duration.ofMinutes(1)), users, hot, state.assignments, state.runtime)
        assertEquals(ExitHealth.HEALTHY, state.runtime["exit-a"]!!.health)
        val beforeDrain = counts(state.assignments)["exit-a"] ?: 0
        state = tick(t0.plus(Duration.ofMinutes(2)), users, hot, state.assignments, state.runtime)
        assertEquals(ExitHealth.DEGRADED, state.runtime["exit-a"]!!.health)
        val onA = counts(state.assignments)["exit-a"] ?: 0
        val expect = maxOf(1, kotlin.math.ceil(beforeDrain * cfg.drainFraction).toInt())
        assertEquals(beforeDrain - expect, onA)
        assertTrue(state.events.any { it.kind == StickyBalancer.DRAIN })

        val tooSoon = tick(t0.plus(Duration.ofMinutes(3)), users, hot, state.assignments, state.runtime)
        assertEquals(0, tooSoon.moved)

        val recoveredExits = listOf(exit("exit-a", now = t0.plus(Duration.ofMinutes(4)), cpu = 0.20), exit("exit-b"), exit("exit-c"))
        var recovering = tick(t0.plus(Duration.ofMinutes(4)), users, recoveredExits, tooSoon.assignments, tooSoon.runtime)
        recovering = tick(t0.plus(Duration.ofMinutes(5)), users, recoveredExits, recovering.assignments, recovering.runtime)
        assertEquals(ExitHealth.HEALTHY, recovering.runtime["exit-a"]!!.health)
        val stay = tick(t0.plus(Duration.ofMinutes(6)), users, recoveredExits, recovering.assignments, recovering.runtime)
        assertEquals(0, stay.moved)

        val overloaded = listOf(
            exit("exit-a", cpu = 0.92),
            exit("exit-b", cpu = 0.70, bw = 70_000_000L, p90 = 200.0),
            exit("exit-c", cpu = 0.70, bw = 70_000_000L, p90 = 200.0),
        )
        var load = tick(t0, users, healthy)
        load = tick(t0.plus(Duration.ofMinutes(1)), users, overloaded, load.assignments, load.runtime)
        val before = counts(load.assignments)["exit-a"]
        load = tick(t0.plus(Duration.ofMinutes(2)), users, overloaded, load.assignments, load.runtime)
        val destHot = load.runtime.filter { it.key != "exit-a" && it.value.health == ExitHealth.HEALTHY }
        if (destHot.values.all { it.score >= cfg.safeLoadCeiling } && destHot.isNotEmpty()) {
            assertEquals(before, counts(load.assignments)["exit-a"])
        }
    }

    @Test fun `a dead exit fails over every user evenly and ignores the user cooldown`() {
        val users = users(30)
        val healthy = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val first = tick(t0, users, healthy)
        val cooled = first.assignments.mapValues { (_, a) -> a.copy(lastMovedAt = t0, moveReason = StickyBalancer.DRAIN) }
        val dead = listOf(exit("exit-a", lastReportAt = t0.minus(Duration.ofMinutes(5)), samples = 0, probeAt = null), exit("exit-b"), exit("exit-c"))
        val failed = tick(t0.plus(Duration.ofMinutes(1)), users, dead, cooled, first.runtime)
        assertEquals(ExitHealth.DEAD, failed.runtime["exit-a"]!!.health)
        assertEquals(0, counts(failed.assignments)["exit-a"] ?: 0)
        val remaining = listOf(counts(failed.assignments)["exit-b"] ?: 0, counts(failed.assignments)["exit-c"] ?: 0).sorted()
        assertEquals(30, remaining.sum())
        assertTrue(remaining[1] - remaining[0] <= 1)
        assertTrue(failed.assignments.values.filter { it.moveReason == StickyBalancer.FAILOVER }.isNotEmpty())
    }

    @Test fun `user cooldown and health hysteresis prevent bouncing`() {
        val users = users(20)
        val healthy = listOf(exit("exit-a"), exit("exit-b"))
        var state = tick(t0, users, healthy)
        val hotA = listOf(exit("exit-a", cpu = 0.90), exit("exit-b"))
        state = tick(t0.plus(Duration.ofMinutes(1)), users, hotA, state.assignments, state.runtime)
        state = tick(t0.plus(Duration.ofMinutes(2)), users, hotA, state.assignments, state.runtime)
        val drainedUsers = state.assignments.filter { it.value.moveReason == StickyBalancer.DRAIN }.keys
        assertTrue(drainedUsers.isNotEmpty())

        val hotB = listOf(exit("exit-a", cpu = 0.70), exit("exit-b", cpu = 0.90))
        var bounce = tick(t0.plus(Duration.ofMinutes(3)), users, hotB, state.assignments, state.runtime)
        bounce = tick(t0.plus(Duration.ofMinutes(4)), users, hotB, bounce.assignments, bounce.runtime)
        bounce = tick(t0.plus(Duration.ofMinutes(5)), users, hotB, bounce.assignments, bounce.runtime)
        for (uuid in drainedUsers) {
            assertEquals(state.assignments[uuid]!!.exitId, bounce.assignments[uuid]!!.exitId)
        }

        val mid = listOf(exit("exit-a", cpu = 0.70), exit("exit-b"))
        var hold = tick(t0.plus(Duration.ofMinutes(6)), users, mid, bounce.assignments, bounce.runtime)
        hold = tick(t0.plus(Duration.ofMinutes(7)), users, mid, hold.assignments, hold.runtime)
        assertEquals(ExitHealth.DEGRADED, hold.runtime["exit-a"]!!.health)

        val cool = listOf(exit("exit-a", cpu = 0.20), exit("exit-b"))
        var back = tick(t0.plus(Duration.ofMinutes(8)), users, cool, hold.assignments, hold.runtime)
        assertEquals(ExitHealth.DEGRADED, back.runtime["exit-a"]!!.health)
        back = tick(t0.plus(Duration.ofMinutes(9)), users, cool, back.assignments, back.runtime)
        assertEquals(ExitHealth.HEALTHY, back.runtime["exit-a"]!!.health)
    }

    @Test fun `moderate baseline score does not mark healthy exits degraded`() {
        val users = users(22)
        fun pool(assigned: Map<String, Int> = emptyMap()) = listOf("exit-a", "exit-b", "exit-c").map { id ->
            exit(id, cpu = 0.45, steal = 0.5, p90 = 90.0, fail = 0.0, retrans = 0.2, bw = 24_000_000L)
                .copy(assignedUsers = assigned[id] ?: 0)
        }
        var state = tick(t0, users, pool())
        repeat(3) { i ->
            val assigned = counts(state.assignments)
            state = tick(t0.plus(Duration.ofMinutes((i + 1).toLong())), users, pool(assigned), state.assignments, state.runtime)
        }
        assertTrue(state.runtime.values.all { it.health == ExitHealth.HEALTHY })
        assertTrue(state.events.none { it.kind == StickyBalancer.DRAIN })
        val sample = pool(counts(state.assignments)).first().copy(assignedUsers = 8)
        val score = StickyBalancer.loadScore(cfg, sample, 3, 22)
        assertTrue(score in 0.40..0.65, "score $score")
        assertFalse(StickyBalancer.instantBad(cfg, sample))
    }

    @Test fun `stale server report with healthy probes stays alive and does not fail over`() {
        val users = users(12)
        val live = listOf(
            exit("exit-a", lastReportAt = t0.minus(Duration.ofDays(5)), serverId = "node-a", p90 = 20.0, fail = 0.0, samples = 8, fails = 0, probeAt = t0),
            exit("exit-b"),
            exit("exit-c"),
        )
        val first = tick(t0, users, live)
        val second = tick(t0.plus(Duration.ofMinutes(1)), users, live.map { it.copy(probeAt = t0.plus(Duration.ofMinutes(1))) }, first.assignments, first.runtime)
        assertEquals(ExitHealth.HEALTHY, second.runtime["exit-a"]!!.health)
        assertTrue(second.events.none { it.kind == StickyBalancer.FAILOVER })
        assertTrue((counts(second.assignments)["exit-a"] ?: 0) > 0)
    }

    @Test fun `a single failed probe interval does not mark an exit dead`() {
        val users = users(9)
        val healthy = listOf(exit("exit-a"), exit("exit-b"))
        val first = tick(t0, users, healthy)
        val failed = listOf(
            exit("exit-a", fail = 1.0, samples = 8, fails = 8, probeAt = t0.plus(Duration.ofMinutes(1))),
            exit("exit-b", probeAt = t0.plus(Duration.ofMinutes(1))),
        )
        val once = tick(t0.plus(Duration.ofMinutes(1)), users, failed, first.assignments, first.runtime)
        assertEquals(ExitHealth.HEALTHY, once.runtime["exit-a"]!!.health)
        assertTrue(once.events.none { it.kind == StickyBalancer.FAILOVER })
        val twiceSnaps = failed.map { it.copy(probeAt = t0.plus(Duration.ofMinutes(2))) }
        val twice = tick(t0.plus(Duration.ofMinutes(2)), users, twiceSnaps, once.assignments, once.runtime)
        assertEquals(ExitHealth.DEAD, twice.runtime["exit-a"]!!.health)
        assertEquals(0, counts(twice.assignments)["exit-a"] ?: 0)
    }

    @Test fun `zero successful probes with failed probes fail over after two ticks`() {
        val users = users(12)
        val healthy = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val first = tick(t0, users, healthy)
        fun unreachable(now: Instant) = listOf(
            exit("exit-a", now = now, samples = 0, fails = 3, fail = 1.0, probeAt = now).copy(p90Ms = null),
            exit("exit-b", now = now),
            exit("exit-c", now = now),
        )
        val once = tick(t0.plus(Duration.ofMinutes(1)), users, unreachable(t0.plus(Duration.ofMinutes(1))), first.assignments, first.runtime)
        assertEquals(ExitHealth.HEALTHY, once.runtime["exit-a"]!!.health)
        assertTrue(once.events.none { it.kind == StickyBalancer.FAILOVER })
        assertTrue(StickyBalancer.probesAllFailed(unreachable(t0.plus(Duration.ofMinutes(1))).first(), t0.plus(Duration.ofMinutes(1))))
        val twice = tick(t0.plus(Duration.ofMinutes(2)), users, unreachable(t0.plus(Duration.ofMinutes(2))), once.assignments, once.runtime)
        assertEquals(ExitHealth.DEAD, twice.runtime["exit-a"]!!.health)
        assertEquals(0, counts(twice.assignments)["exit-a"] ?: 0)
        assertEquals(12, twice.assignments.size)
        assertTrue(twice.events.any { it.kind == StickyBalancer.FAILOVER })
        assertTrue(twice.assignments.values.all { it.exitId != "exit-a" && it.moveReason == StickyBalancer.FAILOVER || first.assignments[it.userUuid]?.exitId != "exit-a" })
    }

    @Test fun `gentle rebalance returns users to recovered healthy exits`() {
        val users = users(250)
        val exits = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val packed = users.associate { u ->
            u.uuid to StickyAssignment(u.uuid, "exit-a", XrayBalancer.PREFIX + "exit-a", t0.minus(Duration.ofHours(1)), t0.minus(Duration.ofHours(1)), StickyBalancer.FAILOVER)
        }
        var state = StickyTickResult(packed, exits.associate { it.id to ExitRuntime(health = ExitHealth.HEALTHY) }, emptyList(), 0, 0)
        var now = t0
        repeat(12) {
            now = now.plus(Duration.ofMinutes(3))
            val snaps = exits.map { it.copy(probeAt = now, lastReportAt = now) }
            state = tick(now, users, snaps, state.assignments, state.runtime)
        }
        val c = counts(state.assignments)
        val vals = listOf(c["exit-a"] ?: 0, c["exit-b"] ?: 0, c["exit-c"] ?: 0)
        assertEquals(250, vals.sum())
        assertTrue(vals.all { n -> n in 70..100 }, vals.toString())
        assertTrue(state.assignments.values.any { it.moveReason == StickyBalancer.REBALANCE } || vals.all { it in 80..90 })
    }

    @Test fun `active user skew moves online users even when assignment totals look balanced`() {
        val exits = listOf(exit("exit-a"), exit("exit-b"), exit("exit-c"))
        val slots = buildList {
            repeat(81) { add("exit-a" to false) }
            repeat(42) { add("exit-b" to false) }
            repeat(43) { add("exit-b" to true) }
            repeat(82) { add("exit-c" to false) }
            repeat(2) { add("exit-c" to true) }
        }
        var live = slots.mapIndexed { index, (_, online) ->
            UserOnEntry(
                "00000000-0000-4000-8000-%012d".format(index + 1),
                if (online) t0 else t0.minus(Duration.ofDays(3)),
            )
        }
        var assignments = slots.mapIndexed { index, (exitId, _) ->
            val uuid = live[index].uuid
            uuid to StickyAssignment(uuid, exitId, XrayBalancer.PREFIX + exitId, t0.minus(Duration.ofHours(2)), t0.minus(Duration.ofHours(2)), StickyBalancer.FAILOVER)
        }.toMap()
        var runtime = exits.associate { it.id to ExitRuntime(health = ExitHealth.HEALTHY) }
        var now = t0
        var movedOnline = 0
        repeat(16) {
            now = now.plus(Duration.ofMinutes(3))
            live = live.map { u ->
                val seen = u.lastActivityAt
                if (seen != null && seen.isAfter(now.minus(Duration.ofMinutes(10)))) u.copy(lastActivityAt = now) else u
            }
            val snaps = exits.map { it.copy(probeAt = now, lastReportAt = now) }
            val state = tick(now, live, snaps, assignments, runtime)
            val moved = state.assignments.filter { (uuid, a) -> assignments[uuid]?.exitId != a.exitId }
            assertTrue(moved.values.all { a -> StickyBalancer.activityTier(live.first { it.uuid == a.userUuid }, now) == StickyBalancer.ONLINE } || moved.isEmpty())
            movedOnline += moved.size
            assignments = state.assignments
            runtime = state.runtime
        }
        fun onlineCounts(): List<Int> = listOf("exit-a", "exit-b", "exit-c").map { id ->
            assignments.values.count { it.exitId == id && StickyBalancer.activityTier(live.first { u -> u.uuid == it.userUuid }, now) == StickyBalancer.ONLINE }
        }
        val online = onlineCounts()
        assertTrue(movedOnline > 0)
        assertEquals(45, online.sum())
        assertTrue(online.all { it in 10..20 }, online.toString())
    }

    @Test fun `degraded drain moves online users before idle users`() {
        val idleA = (1..8).map { UserOnEntry("00000000-0000-4000-8000-%012d".format(it), t0.minus(Duration.ofDays(2))) }
        val onlineA = (9..16).map { UserOnEntry("00000000-0000-4000-8000-%012d".format(it), t0) }
        val idleB = (17..24).map { UserOnEntry("00000000-0000-4000-8000-%012d".format(it), t0.minus(Duration.ofDays(2))) }
        val onlineB = (25..32).map { UserOnEntry("00000000-0000-4000-8000-%012d".format(it), t0) }
        val users = idleA + onlineA + idleB + onlineB
        fun assign(list: List<UserOnEntry>, exitId: String) = list.associate { u ->
            u.uuid to StickyAssignment(u.uuid, exitId, XrayBalancer.PREFIX + exitId, t0.minus(Duration.ofHours(1)), t0.minus(Duration.ofHours(1)), StickyBalancer.INITIAL)
        }
        val packed = assign(idleA + onlineA, "exit-a") + assign(idleB + onlineB, "exit-b")
        val runtime = mapOf("exit-a" to ExitRuntime(health = ExitHealth.HEALTHY), "exit-b" to ExitRuntime(health = ExitHealth.HEALTHY))
        val hot = listOf(exit("exit-a", now = t0.plus(Duration.ofMinutes(1)), cpu = 0.95), exit("exit-b", now = t0.plus(Duration.ofMinutes(1))))
        var state = tick(t0.plus(Duration.ofMinutes(1)), users, hot, packed, runtime)
        state = tick(t0.plus(Duration.ofMinutes(2)), users, hot.map { it.copy(probeAt = t0.plus(Duration.ofMinutes(2))) }, state.assignments, state.runtime)
        assertEquals(ExitHealth.DEGRADED, state.runtime["exit-a"]!!.health)
        val drained = state.assignments.values.filter { it.moveReason == StickyBalancer.DRAIN }
        assertTrue(drained.isNotEmpty())
        assertTrue(drained.all { a -> onlineA.any { it.uuid == a.userUuid } }, drained.map { it.userUuid }.toString())
    }

    @Test fun `a low score exit with clean metrics recovers after two clean ticks`() {
        val users = users(8)
        val healthy = listOf(exit("exit-a"), exit("exit-b"))
        var state = tick(t0, users, healthy)
        val hot = listOf(exit("exit-a", cpu = 0.95), exit("exit-b"))
        state = tick(t0.plus(Duration.ofMinutes(1)), users, hot, state.assignments, state.runtime)
        state = tick(t0.plus(Duration.ofMinutes(2)), users, hot, state.assignments, state.runtime)
        assertEquals(ExitHealth.DEGRADED, state.runtime["exit-a"]!!.health)
        val clean = listOf(exit("exit-a", cpu = 0.20, steal = 0.5, p90 = 20.0, fail = 0.0, retrans = 0.1, bw = 4_000_000L), exit("exit-b"))
        state = tick(t0.plus(Duration.ofMinutes(3)), users, clean, state.assignments, state.runtime)
        assertEquals(ExitHealth.DEGRADED, state.runtime["exit-a"]!!.health)
        state = tick(t0.plus(Duration.ofMinutes(4)), users, clean, state.assignments, state.runtime)
        assertEquals(ExitHealth.HEALTHY, state.runtime["exit-a"]!!.health)
        assertTrue(state.runtime["exit-a"]!!.score < 0.40)
    }

    @Test fun `health and load scoring ignore traffic quota fields`() {
        val names = ExitSnapshot::class.java.declaredFields.map { it.name.lowercase() }
        assertTrue(names.none { "quota" in it || "billing" in it || "monthly" in it })
        val a = exit("exit-a", cpu = 0.3, bw = 8_000_000)
        val b = exit("exit-b", cpu = 0.3, bw = 8_000_000)
        val sa = StickyBalancer.loadScore(cfg, a.copy(assignedUsers = 10), 2, 20)
        val sb = StickyBalancer.loadScore(cfg, b.copy(assignedUsers = 10), 2, 20)
        assertEquals(sa, sb)
        val source = java.io.File("src/main/kotlin/dev/jaganet/server/services/StickyBalancerService.kt").readText()
        assertFalse(source.contains("monthly_traffic_limit"))
        assertFalse(source.contains("monthlyTraffic"))
        assertFalse(source.contains("traffic_limit"))
    }

    @Test fun `xray routing payload keeps static rules and pin fallbacks`() {
        val static = Json.parseToJsonElement(
            """
            {"routing":{
              "balancers":[{"tag":"boop-exits","selector":["boop-exit-"],"strategy":{"type":"leastPing"},"fallbackTag":"boop-exit-exit-a"}],
              "rules":[
                {"type":"field","ruleTag":"api","inboundTag":["api"],"outboundTag":"api"},
                {"type":"field","inboundTag":["vision","xhttp"],"network":"udp","port":"443","outboundTag":"boop-block"},
                {"type":"field","inboundTag":["vision","xhttp"],"balancerTag":"boop-exits"}
              ]
            }}
            """.trimIndent(),
        ).jsonObject
        val payload = XrayStickyRouting.build(
            static,
            listOf("vision", "xhttp"),
            listOf(
                XrayStickyRouting.ExitRoute("boop-exit-exit-a", listOf("boop-exit-exit-b"), listOf("00000000-0000-4000-8000-000000000001")),
                XrayStickyRouting.ExitRoute("boop-exit-exit-b", listOf("boop-exit-exit-a"), listOf("00000000-0000-4000-8000-000000000002")),
            ),
            "boop-exits",
        )
        assertTrue(XrayStickyRouting.validate(payload))
        val rules = payload["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals("api", rules.first()["ruleTag"]!!.jsonPrimitive.content)
        assertTrue(rules.any { it["outboundTag"]?.jsonPrimitive?.content == "boop-block" })
        assertTrue(rules.any { it["balancerTag"]?.jsonPrimitive?.content == "pin-boop-exit-exit-a" && it["user"] is JsonArray })
        val stickyAt = rules.indexOfFirst { it["balancerTag"]?.jsonPrimitive?.content == "pin-boop-exit-exit-a" }
        val catchAll = rules.indexOfFirst { it["balancerTag"]?.jsonPrimitive?.content == "boop-exits" && it["user"] == null }
        assertTrue(stickyAt >= 0 && catchAll > stickyAt)
        val pins = payload["routing"]!!.jsonObject["balancers"]!!.jsonArray.map { it.jsonObject }
            .filter { it["tag"]!!.jsonPrimitive.content.startsWith("pin-") }
        assertEquals(2, pins.size)
        assertEquals("boop-exit-exit-b", pins.first { it["tag"]!!.jsonPrimitive.content == "pin-boop-exit-exit-a" }["fallbackTag"]!!.jsonPrimitive.content)
        assertTrue(payload["routing"]!!.jsonObject["balancers"]!!.jsonArray.any { it.jsonObject["tag"]!!.jsonPrimitive.content == "boop-exits" })
    }

    @Test fun `steal of half a percent stays healthy while eighteen percent degrades`() {
        val mild = listOf(exit("exit-a", steal = 0.5), exit("exit-b", steal = 0.5))
        var state = tick(t0, users(6), mild)
        state = tick(t0.plus(Duration.ofMinutes(1)), users(6), mild, state.assignments, state.runtime)
        assertEquals(ExitHealth.HEALTHY, state.runtime["exit-a"]!!.health)
        assertFalse(StickyBalancer.instantBad(cfg, exit("exit-a", steal = 0.5)))

        val hot = listOf(exit("exit-a", steal = 18.0), exit("exit-b", steal = 2.0))
        state = tick(t0.plus(Duration.ofMinutes(2)), users(6), hot, state.assignments, state.runtime)
        assertEquals(ExitHealth.HEALTHY, state.runtime["exit-a"]!!.health)
        state = tick(t0.plus(Duration.ofMinutes(3)), users(6), hot, state.assignments, state.runtime)
        assertEquals(ExitHealth.DEGRADED, state.runtime["exit-a"]!!.health)
        assertTrue(StickyBalancer.instantBad(cfg, exit("exit-a", steal = 18.0)))
    }

    @Test fun `xray routing keeps other inbound rules and rejects a missing outbound`() {
        val static = Json.parseToJsonElement(
            """
            {"outbounds":[{"tag":"direct"},{"tag":"api"},{"tag":"boop-exit-a"},{"tag":"boop-exit-b"}],
             "routing":{
              "balancers":[{"tag":"boop-exits","selector":["boop-exit-"],"strategy":{"type":"leastPing"},"fallbackTag":"boop-exit-a"}],
              "rules":[
                {"type":"field","ruleTag":"api","inboundTag":["api"],"outboundTag":"api"},
                {"type":"field","inboundTag":["other-in"],"outboundTag":"direct"},
                {"type":"field","inboundTag":["vision"],"balancerTag":"boop-exits"}
              ]
            }}
            """.trimIndent(),
        ).jsonObject
        val payload = XrayStickyRouting.build(
            static, listOf("vision"),
            listOf(XrayStickyRouting.ExitRoute("boop-exit-a", listOf("boop-exit-b"), listOf("00000000-0000-4000-8000-000000000001"))),
            "boop-exits",
        )
        val rules = payload["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(rules.any { (it["inboundTag"] as? JsonArray)?.any { t -> t.jsonPrimitive.content == "other-in" } == true })
        val stickyAt = rules.indexOfFirst { it["ruleTag"]?.jsonPrimitive?.content?.startsWith("sticky-") == true }
        val catchAll = rules.indexOfFirst { it["balancerTag"]?.jsonPrimitive?.content == "boop-exits" && it["user"] == null }
        assertTrue(stickyAt in 0 until catchAll)
        assertTrue(XrayStickyRouting.validate(payload, XrayStickyRouting.outboundTags(static)))
        val bad = XrayStickyRouting.build(
            static, listOf("vision"),
            listOf(XrayStickyRouting.ExitRoute("boop-exit-missing", listOf("boop-exit-a"), listOf("00000000-0000-4000-8000-000000000001"))),
            "boop-exits",
        )
        assertFalse(XrayStickyRouting.validate(bad, XrayStickyRouting.outboundTags(static)))
    }
}
