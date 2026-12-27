package dev.jaganet.server.services

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Duration
import java.time.Instant
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Health of one exit as the sticky balancer sees it. Topology maps [DEGRADED] to `draining`. */
enum class ExitHealth { HEALTHY, DEGRADED, DEAD }

data class StickyBalancerConfig(
    val enabled: Boolean = true,
    val intervalSeconds: Int = 60,
    val drainCooldownSeconds: Int = 180,
    val drainFraction: Double = 0.20,
    val userCooldownSeconds: Int = 20 * 60,
    val degradeTicks: Int = 2,
    val recoverTicks: Int = 2,
    val cpuDegrade: Double = 0.80,
    val cpuRecover: Double = 0.65,
    /** CPU steal as a percentage, 0..100. 0.5 means 0.5 percent. */
    val stealDegrade: Double = 15.0,
    val stealRecover: Double = 8.0,
    val p90DegradeMs: Double = 250.0,
    val p90RecoverMs: Double = 150.0,
    val probeFailDegrade: Double = 0.25,
    val probeFailRecover: Double = 0.05,
    val retransDegradePct: Double = 2.0,
    val retransRecoverPct: Double = 0.5,
    val bandwidthDegradeBps: Long = 80_000_000L,
    val bandwidthRecoverBps: Long = 50_000_000L,
    val safeLoadCeiling: Double = 0.75,
    val offlineAfter: Duration = Duration.ofMinutes(3),
    /** Optional extra outbound tags, comma-separated in STICKY_BALANCER_EXITS. */
    val exitTags: List<String> = emptyList(),
) {
    companion object {
        fun load(env: Map<String, String>, vlessBalancer: Boolean): StickyBalancerConfig {
            fun flag(k: String, d: Boolean) = env[k]?.trim()?.lowercase()?.let { it !in setOf("0", "off", "false") } ?: d
            fun num(k: String, d: Int) = env[k]?.trim()?.toIntOrNull() ?: d
            fun dbl(k: String, d: Double) = env[k]?.trim()?.toDoubleOrNull() ?: d
            return StickyBalancerConfig(
                enabled = vlessBalancer && flag("STICKY_BALANCER_ENABLED", true),
                intervalSeconds = num("STICKY_BALANCER_INTERVAL_SECONDS", 60).coerceIn(15, 600),
                drainCooldownSeconds = num("STICKY_DRAIN_COOLDOWN_SECONDS", 180).coerceIn(60, 600),
                drainFraction = dbl("STICKY_DRAIN_FRACTION", 0.20).coerceIn(0.15, 0.25),
                userCooldownSeconds = num("STICKY_USER_COOLDOWN_SECONDS", 20 * 60).coerceIn(15 * 60, 30 * 60),
                exitTags = env["STICKY_BALANCER_EXITS"].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
            )
        }
    }
}

/** Live metrics of one candidate exit. Monthly traffic quota is never part of this snapshot. */
data class ExitSnapshot(
    val id: String,
    val outboundTag: String,
    val lastReportAt: Instant?,
    val maintenance: Boolean,
    val active: Boolean,
    val status: String,
    /** Matching servers.id when one exists; null when the exit is known only by outbound tag. */
    val serverId: String? = null,
    val cpu: Double? = null,
    val steal: Double? = null,
    val p90Ms: Double? = null,
    val probeFailRate: Double? = null,
    val sampleCount: Int = 0,
    val probeFailCount: Int = 0,
    val retransPct: Double? = null,
    val bandwidthBps: Long? = null,
    val assignedUsers: Int = 0,
    /** Timestamp of the latest entry_to_exit probe sample for this exit. */
    val probeAt: Instant? = null,
    val onlineUsers: Int = 0,
    val activeUsers: Int = 0,
)

data class ExitRuntime(
    val health: ExitHealth = ExitHealth.HEALTHY,
    val degradeTicks: Int = 0,
    val recoverTicks: Int = 0,
    val lastDrainAt: Instant? = null,
    val score: Double = 0.0,
    val deadTicks: Int = 0,
)

data class UserOnEntry(
    val uuid: String,
    val lastActivityAt: Instant? = null,
)

data class StickyAssignment(
    val userUuid: String,
    val exitId: String,
    val outboundTag: String,
    val assignedAt: Instant,
    val lastMovedAt: Instant,
    val moveReason: String,
    val serverId: String? = null,
)

data class BalancerTickEvent(
    val kind: String,
    val exitId: String?,
    val userCount: Int,
    val detail: String,
)

data class StickyTickInput(
    val now: Instant,
    val users: List<UserOnEntry>,
    val exits: List<ExitSnapshot>,
    val assignments: Map<String, StickyAssignment>,
    val runtime: Map<String, ExitRuntime>,
)

data class StickyTickResult(
    val assignments: Map<String, StickyAssignment>,
    val runtime: Map<String, ExitRuntime>,
    val events: List<BalancerTickEvent>,
    val moved: Int,
    val removed: Int,
)

/**
 * Pure assignment engine: health with hysteresis, even placement, dead failover, step drain,
 * and per-user move cooldown. Scoring uses live CPU, bandwidth, hop latency and assigned users.
 */
object StickyBalancer {
    const val INITIAL = "initial"
    const val FAILOVER = "failover"
    const val DRAIN = "drain"
    const val REBALANCE = "rebalance"
    const val MANUAL = "manual"

    fun tick(cfg: StickyBalancerConfig, input: StickyTickInput): StickyTickResult {
        val now = input.now
        val counts = input.exits.associate { it.id to 0 }.toMutableMap()
        val onlineCounts = input.exits.associate { it.id to 0 }.toMutableMap()
        val activeCounts = input.exits.associate { it.id to 0 }.toMutableMap()
        val liveUsers = input.users.associateBy { it.uuid }
        val kept = input.assignments.filterKeys { it in liveUsers }.toMutableMap()
        val removed = input.assignments.size - kept.size
        fun tierOf(uuid: String) = activityTier(liveUsers[uuid], now)
        fun recount() {
            counts.keys.forEach { counts[it] = 0; onlineCounts[it] = 0; activeCounts[it] = 0 }
            for (a in kept.values) {
                counts[a.exitId] = (counts[a.exitId] ?: 0) + 1
                val tier = tierOf(a.userUuid)
                if (tier >= ONLINE) onlineCounts[a.exitId] = (onlineCounts[a.exitId] ?: 0) + 1
                if (tier >= ACTIVE) activeCounts[a.exitId] = (activeCounts[a.exitId] ?: 0) + 1
            }
        }
        recount()

        val runtime = linkedMapOf<String, ExitRuntime>()
        for (exit in input.exits) {
            val prev = input.runtime[exit.id] ?: ExitRuntime()
            val scored = exit.copy(assignedUsers = counts[exit.id] ?: 0)
            runtime[exit.id] = nextHealth(cfg, scored, prev, now)
        }

        val events = mutableListOf<BalancerTickEvent>()
        var moved = 0
        val byId = input.exits.associateBy { it.id }

        fun scoreOf(id: String) = runtime[id]?.score ?: 1.0
        fun healthOf(id: String) = runtime[id]?.health ?: ExitHealth.DEAD
        fun refreshScore(id: String) {
            val exit = byId[id] ?: return
            val prev = runtime[id] ?: return
            val weighted = weightedLoad(counts[id] ?: 0, onlineCounts[id] ?: 0, activeCounts[id] ?: 0)
            runtime[id] = prev.copy(score = loadScore(cfg, exit.copy(assignedUsers = weighted), input.exits.size, max(1, liveUsers.size)))
        }
        input.exits.forEach { refreshScore(it.id) }

        fun targets(preferHealthy: Boolean, belowCeiling: Boolean): List<String> {
            val healthy = input.exits.filter { healthOf(it.id) == ExitHealth.HEALTHY }.map { it.id }
            val pool = when {
                preferHealthy && healthy.isNotEmpty() -> healthy
                else -> input.exits.filter { healthOf(it.id) != ExitHealth.DEAD }.map { it.id }.ifEmpty { input.exits.map { it.id } }
            }
            val capped = if (belowCeiling) pool.filter { scoreOf(it) < cfg.safeLoadCeiling } else pool
            return (if (capped.isNotEmpty()) capped else if (belowCeiling) emptyList() else pool)
                .sortedWith(compareBy<String> { scoreOf(it) }.thenBy { it })
        }

        fun place(uuid: String, exitId: String, reason: String, previous: StickyAssignment?) {
            val exit = byId[exitId]
            val tag = exit?.outboundTag ?: exitId
            val assignedAt = previous?.assignedAt ?: now
            kept[uuid] = StickyAssignment(uuid, exitId, tag, assignedAt, now, reason, exit?.serverId)
            recount()
            if (previous != null) refreshScore(previous.exitId)
            refreshScore(exitId)
        }

        // Dead or missing exits: move every assigned user, ignoring the per-user cooldown.
        val known = input.exits.map { it.id }.toSet()
        val deadIds = input.exits.filter { healthOf(it.id) == ExitHealth.DEAD }.map { it.id }.toSet() +
            kept.values.map { it.exitId }.filter { it !in known }
        for (exitId in deadIds.sorted()) {
            val victims = kept.values.filter { it.exitId == exitId }.map { it.userUuid }.sorted()
            if (victims.isEmpty()) continue
            var n = 0
            for (uuid in victims) {
                val dest = targets(preferHealthy = true, belowCeiling = false).firstOrNull { it != exitId } ?: continue
                place(uuid, dest, FAILOVER, kept[uuid])
                n++
                moved++
            }
            if (n > 0) events += BalancerTickEvent(FAILOVER, exitId, n, "moved $n users off a dead exit")
        }

        // New users: lowest load among healthy exits, updating the running count after each placement.
        val unassigned = liveUsers.keys.filter { it !in kept }.sorted()
        var placed = 0
        for (uuid in unassigned) {
            val dest = targets(preferHealthy = true, belowCeiling = false).firstOrNull() ?: continue
            place(uuid, dest, INITIAL, null)
            placed++
        }
        if (placed > 0) events += BalancerTickEvent(INITIAL, null, placed, "assigned $placed new users")

        // Degraded exits: step drain after the per-exit cooldown. Online users move first so the drain sheds real load.
        for (exit in input.exits.filter { healthOf(it.id) == ExitHealth.DEGRADED }) {
            val prev = runtime[exit.id] ?: continue
            val cooled = prev.lastDrainAt == null || Duration.between(prev.lastDrainAt, now).seconds >= cfg.drainCooldownSeconds
            if (!cooled) continue
            val assigned = kept.values.filter { it.exitId == exit.id }
            // Initial placement does not start the bounce cooldown; drain, rebalance and failover do.
            val movable = assigned.filter { a ->
                a.moveReason == INITIAL || Duration.between(a.lastMovedAt, now).seconds >= cfg.userCooldownSeconds
            }
            if (movable.isEmpty()) continue
            val batch = max(1, ceil(movable.size * cfg.drainFraction).toInt()).coerceAtMost(movable.size)
            val ordered = movable.sortedWith(
                compareByDescending<StickyAssignment> { tierOf(it.userUuid) }
                    .thenByDescending { liveUsers[it.userUuid]?.lastActivityAt ?: Instant.EPOCH }
                    .thenBy { it.userUuid },
            )
            var n = 0
            for (a in ordered) {
                if (n >= batch) break
                val dest = targets(preferHealthy = true, belowCeiling = true).firstOrNull { it != exit.id } ?: break
                place(a.userUuid, dest, DRAIN, a)
                n++
                moved++
            }
            if (n > 0) {
                runtime[exit.id] = (runtime[exit.id] ?: prev).copy(lastDrainAt = now)
                events += BalancerTickEvent(DRAIN, exit.id, n, "drained $n users from a degraded exit")
            }
        }

        rebalance(cfg, input, kept, counts, onlineCounts, activeCounts, runtime, events, now, liveUsers, ::place, ::healthOf, ::tierOf).also { moved += it }

        if (removed > 0) events += BalancerTickEvent("cleanup", null, removed, "removed $removed inactive users")
        return StickyTickResult(kept, runtime, events, moved, removed)
    }

    private fun rebalance(
        cfg: StickyBalancerConfig,
        input: StickyTickInput,
        kept: MutableMap<String, StickyAssignment>,
        counts: MutableMap<String, Int>,
        onlineCounts: MutableMap<String, Int>,
        activeCounts: MutableMap<String, Int>,
        runtime: MutableMap<String, ExitRuntime>,
        events: MutableList<BalancerTickEvent>,
        now: Instant,
        liveUsers: Map<String, UserOnEntry>,
        place: (String, String, String, StickyAssignment?) -> Unit,
        healthOf: (String) -> ExitHealth,
        tierOf: (String) -> Int,
    ): Int {
        val healthy = input.exits.filter { healthOf(it.id) == ExitHealth.HEALTHY }
        if (healthy.size < 2 || kept.isEmpty()) return 0
        val totalOnline = onlineCounts.values.sum()
        val totalActive = activeCounts.values.sum()
        val activePlan = when {
            totalOnline >= 6 -> skewPlan(healthy, input.exits, onlineCounts, minDiff = 3)
            totalActive >= 6 -> skewPlan(healthy, input.exits, activeCounts, minDiff = 3)
            else -> null
        }
        val plan = activePlan ?: skewPlan(healthy, input.exits, counts, minDiff = 5, started = kept.values.any { it.moveReason == REBALANCE })
            ?: return 0
        val tierFloor = when {
            activePlan != null && totalOnline >= 6 -> ONLINE
            activePlan != null -> ACTIVE
            else -> IDLE
        }
        val sourceCounts = if (activePlan != null && totalOnline >= 6) onlineCounts else if (activePlan != null) activeCounts else counts
        val prev = runtime[plan.source] ?: ExitRuntime()
        val cooled = prev.lastDrainAt == null || Duration.between(prev.lastDrainAt, now).seconds >= cfg.drainCooldownSeconds
        if (!cooled) return 0
        val fair = healthy.sumOf { sourceCounts[it.id] ?: 0 }.toDouble() / healthy.size
        val overCount = sourceCounts[plan.source] ?: 0
        val underCount = sourceCounts[plan.under] ?: 0
        val excess = overCount - fair
        val room = fair - underCount
        val batchCap = max(1, ceil(excess * cfg.drainFraction).toInt())
        val limit = min(batchCap.toDouble(), min(overCount - fair, room)).toInt()
        if (limit <= 0) return 0
        val movable = kept.values.filter { it.exitId == plan.source }.filter { a ->
            tierOf(a.userUuid) >= tierFloor &&
                (a.moveReason == INITIAL || Duration.between(a.lastMovedAt, now).seconds >= cfg.userCooldownSeconds)
        }.sortedWith(
            compareByDescending<StickyAssignment> { tierOf(it.userUuid) }
                .thenByDescending { liveUsers[it.userUuid]?.lastActivityAt ?: Instant.EPOCH }
                .thenBy { it.userUuid },
        )
        var n = 0
        for (a in movable) {
            if (n >= limit) break
            if ((sourceCounts[plan.source] ?: 0) <= fair) break
            if ((sourceCounts[plan.under] ?: 0) >= fair) break
            place(a.userUuid, plan.under, REBALANCE, a)
            n++
        }
        if (n > 0) {
            runtime[plan.source] = (runtime[plan.source] ?: prev).copy(lastDrainAt = now)
            events += BalancerTickEvent(REBALANCE, plan.source, n, "rebalanced $n users onto a healthy exit")
        }
        return n
    }

    private data class SkewPlan(val source: String, val under: String)

    private fun skewPlan(
        healthy: List<ExitSnapshot>,
        exits: List<ExitSnapshot>,
        counts: Map<String, Int>,
        minDiff: Int,
        started: Boolean = true,
    ): SkewPlan? {
        if (healthy.isEmpty()) return null
        val fair = healthy.sumOf { counts[it.id] ?: 0 }.toDouble() / healthy.size
        if (fair <= 0.0) return null
        val over = exits.filter { (counts[it.id] ?: 0) > fair * 1.25 }.maxByOrNull { counts[it.id] ?: 0 }
        val underSevere = healthy.filter { (counts[it.id] ?: 0) < fair * 0.60 }.minByOrNull { counts[it.id] ?: 0 }
        val under = underSevere ?: healthy.filter { (counts[it.id] ?: 0) + 1 < fair }.minByOrNull { counts[it.id] ?: 0 }
        val source = over ?: exits.filter { (counts[it.id] ?: 0) > fair + 1 }.maxByOrNull { counts[it.id] ?: 0 }
        if (under == null || source == null || under.id == source.id) return null
        if ((counts[source.id] ?: 0) - (counts[under.id] ?: 0) < minDiff) return null
        if (!started && (underSevere == null || over == null)) return null
        return SkewPlan(source.id, under.id)
    }

    internal const val IDLE = 0
    internal const val ACTIVE = 1
    internal const val ONLINE = 2

    internal fun activityTier(user: UserOnEntry?, now: Instant): Int {
        val seen = user?.lastActivityAt ?: return IDLE
        if (seen.isAfter(now.minus(Duration.ofMinutes(10)))) return ONLINE
        if (seen.isAfter(now.minus(Duration.ofHours(24)))) return ACTIVE
        return IDLE
    }

    internal fun weightedLoad(total: Int, online: Int, active: Int): Int {
        val idle = (total - active).coerceAtLeast(0)
        val recent = (active - online).coerceAtLeast(0)
        return online * 4 + recent * 2 + idle
    }

    internal fun probesRecent(exit: ExitSnapshot, now: Instant): Boolean {
        val at = exit.probeAt ?: return false
        return !at.isBefore(now.minus(Duration.ofMinutes(5)))
    }

    internal fun probesSucceeded(exit: ExitSnapshot, now: Instant): Boolean {
        if (!probesRecent(exit, now) || exit.sampleCount <= 0) return false
        if (exit.probeFailCount >= exit.sampleCount) return false
        if ((exit.probeFailRate ?: 0.0) >= 1.0) return false
        return true
    }

    internal fun probesAllFailed(exit: ExitSnapshot, now: Instant): Boolean {
        if (!probesRecent(exit, now)) return false
        if (exit.probeFailCount > 0 && exit.sampleCount == 0) return true
        return exit.sampleCount > 0 && (exit.probeFailCount >= exit.sampleCount || (exit.probeFailRate ?: 0.0) >= 1.0)
    }

    internal fun instantDead(cfg: StickyBalancerConfig, exit: ExitSnapshot, now: Instant): Boolean {
        if (!exit.active || exit.maintenance) return true
        val status = exit.status.lowercase()
        if (status == "blocked" || status == "maintenance" || status == "disabled" || status == "inactive") return true
        if (probesSucceeded(exit, now)) return false
        if (probesAllFailed(exit, now)) return false
        val last = exit.lastReportAt
        if (exit.serverId != null && last == null) return true
        if (last != null && Duration.between(last, now) > cfg.offlineAfter) return true
        return false
    }

    internal fun instantBad(cfg: StickyBalancerConfig, exit: ExitSnapshot): Boolean {
        if ((exit.cpu ?: 0.0) >= cfg.cpuDegrade) return true
        if ((exit.steal ?: 0.0) >= cfg.stealDegrade) return true
        if ((exit.p90Ms ?: 0.0) >= cfg.p90DegradeMs) return true
        if ((exit.probeFailRate ?: 0.0) >= cfg.probeFailDegrade) return true
        if ((exit.retransPct ?: 0.0) >= cfg.retransDegradePct) return true
        if ((exit.bandwidthBps ?: 0L) >= cfg.bandwidthDegradeBps) return true
        return false
    }

    internal fun instantRecovered(cfg: StickyBalancerConfig, exit: ExitSnapshot): Boolean {
        if ((exit.cpu ?: 0.0) > cfg.cpuRecover) return false
        if ((exit.steal ?: 0.0) > cfg.stealRecover) return false
        if ((exit.p90Ms ?: 0.0) > cfg.p90RecoverMs) return false
        if ((exit.probeFailRate ?: 0.0) > cfg.probeFailRecover) return false
        if ((exit.retransPct ?: 0.0) > cfg.retransRecoverPct) return false
        if ((exit.bandwidthBps ?: 0L) > cfg.bandwidthRecoverBps) return false
        return true
    }

    internal fun loadScore(cfg: StickyBalancerConfig, exit: ExitSnapshot, exitCount: Int, userCount: Int): Double {
        val cpu = (exit.cpu ?: 0.0).coerceIn(0.0, 1.0)
        val bw = min(1.0, (exit.bandwidthBps ?: 0L).toDouble() / cfg.bandwidthDegradeBps.coerceAtLeast(1).toDouble())
        val lat = min(1.0, (exit.p90Ms ?: 0.0) / 400.0)
        val fair = max(1.0, userCount.toDouble() / exitCount.coerceAtLeast(1))
        val users = min(1.5, exit.assignedUsers / fair)
        return 0.30 * cpu + 0.30 * bw + 0.20 * lat + 0.20 * users
    }

    private fun nextHealth(cfg: StickyBalancerConfig, exit: ExitSnapshot, prev: ExitRuntime, now: Instant): ExitRuntime {
        val score = loadScore(cfg, exit, 1, max(1, exit.assignedUsers))
        if (instantDead(cfg, exit, now)) {
            return prev.copy(health = ExitHealth.DEAD, degradeTicks = 0, recoverTicks = 0, deadTicks = 0, score = score)
        }
        if (probesAllFailed(exit, now)) {
            val ticks = prev.deadTicks + 1
            if (ticks >= cfg.degradeTicks) {
                return prev.copy(health = ExitHealth.DEAD, degradeTicks = 0, recoverTicks = 0, deadTicks = ticks, score = score)
            }
            return prev.copy(deadTicks = ticks, score = score)
        }
        // Composite score ranks placement only. Degraded starts from explicit bottleneck thresholds.
        val bad = instantBad(cfg, exit)
        val recovered = instantRecovered(cfg, exit)
        return when (prev.health) {
            ExitHealth.DEAD, ExitHealth.HEALTHY -> {
                val ticks = if (bad) prev.degradeTicks + 1 else 0
                if (ticks >= cfg.degradeTicks) prev.copy(health = ExitHealth.DEGRADED, degradeTicks = ticks, recoverTicks = 0, deadTicks = 0, score = score)
                else prev.copy(health = ExitHealth.HEALTHY, degradeTicks = ticks, recoverTicks = 0, deadTicks = 0, score = score)
            }
            ExitHealth.DEGRADED -> {
                val ticks = if (recovered) prev.recoverTicks + 1 else 0
                if (ticks >= cfg.recoverTicks) prev.copy(health = ExitHealth.HEALTHY, degradeTicks = 0, recoverTicks = ticks, deadTicks = 0, score = score)
                else prev.copy(health = ExitHealth.DEGRADED, degradeTicks = if (bad) prev.degradeTicks + 1 else prev.degradeTicks, recoverTicks = ticks, deadTicks = 0, score = score)
            }
        }
    }
}

/** Builds the Xray routing payload the entry agent applies with `xray api adrules` (replace mode). */
object XrayStickyRouting {
    const val PIN_PREFIX = "pin-"
    const val RULE_PREFIX = "sticky-"

    data class ExitRoute(val outboundTag: String, val backupTags: List<String>, val users: List<String>)

    fun pinTag(outboundTag: String) = PIN_PREFIX + outboundTag

    fun outboundTags(config: JsonObject): Set<String> =
        (config["outbounds"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.get("tag")?.jsonPrimitive?.contentOrNull }?.toSet().orEmpty()

    fun build(
        staticConfig: JsonObject,
        inboundTags: List<String>,
        exits: List<ExitRoute>,
        defaultBalancerTag: String,
    ): JsonObject {
        val routing = staticConfig["routing"] as? JsonObject ?: JsonObject(emptyMap())
        val managed = inboundTags.toSet()
        val kept = (routing["rules"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            .filter { rule ->
                val tag = rule["ruleTag"]?.jsonPrimitive?.contentOrNull.orEmpty()
                tag.isEmpty() || !tag.startsWith(RULE_PREFIX)
            }
        val catchAllIndex = kept.indexOfFirst { rule -> isCatchAll(rule, defaultBalancerTag, managed) }
        val stickyRules = buildList {
            for (e in exits) {
                if (e.users.isEmpty()) continue
                add(buildJsonObject {
                    put("type", "field")
                    put("ruleTag", RULE_PREFIX + e.outboundTag)
                    putJsonArray("inboundTag") { inboundTags.forEach { add(it) } }
                    putJsonArray("user") { e.users.forEach { add(it) } }
                    put("balancerTag", pinTag(e.outboundTag))
                })
            }
        }
        val rules = kept.toMutableList()
        if (catchAllIndex >= 0) {
            rules.addAll(catchAllIndex, stickyRules)
        } else {
            rules.addAll(stickyRules)
            rules.add(buildJsonObject {
                put("type", "field")
                put("ruleTag", RULE_PREFIX + "fallback")
                putJsonArray("inboundTag") { inboundTags.forEach { add(it) } }
                put("balancerTag", defaultBalancerTag)
            })
        }
        val staticBalancers = (routing["balancers"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
            .filter { it["tag"]?.jsonPrimitive?.contentOrNull?.startsWith(PIN_PREFIX) != true }
        return buildJsonObject {
            putJsonObject("routing") {
                putJsonArray("balancers") {
                    staticBalancers.forEach { add(it) }
                    for (e in exits) addJsonObject {
                        put("tag", pinTag(e.outboundTag))
                        putJsonArray("selector") { add(e.outboundTag) }
                        putJsonObject("strategy") { put("type", "random") }
                        val fallback = e.backupTags.firstOrNull { it != e.outboundTag } ?: e.outboundTag
                        put("fallbackTag", fallback)
                    }
                }
                putJsonArray("rules") { rules.forEach { add(it) } }
            }
        }
    }

    fun validate(payload: JsonObject, outboundTags: Set<String> = emptySet()): Boolean {
        val routing = payload["routing"] as? JsonObject ?: return false
        val rules = routing["rules"] as? JsonArray ?: return false
        val balancers = routing["balancers"] as? JsonArray ?: return false
        if (rules.isEmpty()) return false
        val balancerTags = balancers.mapNotNull { (it as? JsonObject)?.get("tag")?.jsonPrimitive?.contentOrNull }.toSet()
        for (b in balancers) {
            val o = b as? JsonObject ?: return false
            val tag = o["tag"]?.jsonPrimitive?.contentOrNull ?: continue
            if (!tag.startsWith(PIN_PREFIX)) continue
            val selector = (o["selector"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
            val fallback = o["fallbackTag"]?.jsonPrimitive?.contentOrNull
            if (outboundTags.isNotEmpty()) {
                if (selector.any { it !in outboundTags }) return false
                if (fallback != null && fallback !in outboundTags) return false
            }
        }
        for (rule in rules) {
            val o = rule as? JsonObject ?: return false
            if (o["type"]?.jsonPrimitive?.contentOrNull != "field") return false
            val balancer = o["balancerTag"]?.jsonPrimitive?.contentOrNull
            val outbound = o["outboundTag"]?.jsonPrimitive?.contentOrNull
            if (balancer == null && outbound == null) return false
            if (balancer != null && balancer !in balancerTags) return false
            if (outbound != null && outboundTags.isNotEmpty() && outbound !in outboundTags) return false
        }
        return true
    }

    private fun isCatchAll(rule: JsonObject, defaultBalancerTag: String, managed: Set<String>): Boolean {
        if (rule["user"] != null) return false
        if (rule["balancerTag"]?.jsonPrimitive?.contentOrNull != defaultBalancerTag) return false
        val tags = (rule["inboundTag"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        return tags.isEmpty() || tags.any { it in managed }
    }
}
