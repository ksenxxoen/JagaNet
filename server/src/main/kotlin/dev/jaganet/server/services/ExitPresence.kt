package dev.jaganet.server.services

import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Duration
import java.time.Instant

/** Resolves an exit identifier to outbound tags and counts users currently on that exit. */
object ExitPresence {
    private val ONLINE: Duration = Duration.ofMinutes(3)
    private val DASHED_IP = Regex("""(\d{1,3})-(\d{1,3})-(\d{1,3})-(\d{1,3})""")
    private val DOTTED_IP = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    data class Ref(val serverId: String?, val tags: Set<String>)

    /** One request snapshot: servers, assignments, latency targets and recent online sessions. */
    class Context internal constructor(
        private val index: Index,
        private val directOnline: Map<String, Set<String>>,
        private val devicesWithTunnel: Set<String>,
        private val onlineOnServer: Map<String, Set<String>>,
        private val assignmentUsers: List<AssignedUser>,
    ) {
        fun resolve(key: String): Ref {
            val raw = key.trim()
            if (raw.isEmpty()) return Ref(null, emptySet())
            val server = matchServerRow(raw, index.servers)
            val tags = linkedSetOf<String>()
            if (raw.startsWith(XrayBalancer.PREFIX)) tags += raw
            val keyIp = canonicalIp(raw)
            for (tag in index.tags) {
                val serverId = index.tagServers[tag]
                if (tag.equals(raw, true) || tagMatchesKey(tag, raw)) tags += tag
                if (server != null && serverId == server.str("id")) tags += tag
                if (keyIp != null && canonicalIp(tag) == keyIp) tags += tag
            }
            if (server != null) {
                tags += XrayBalancer.PREFIX + server.str("id")
                index.tagServers.filter { it.value == server.str("id") }.keys.forEach { tags += it }
            }
            if (raw.startsWith("exit-")) {
                index.tags.filter { tagMatchesKey(it, raw) }.forEach { tags += it }
            }
            return Ref(server?.str("id"), tags.filter { it.isNotBlank() }.toSet())
        }

        fun resolveKey(key: String): String = resolve(key).serverId ?: key.trim()

        fun serverIdForTag(tag: String): String? = index.tagServers[tag]
            ?: index.tagServers.entries.firstOrNull { it.key.equals(tag, true) }?.value
            ?: matchServerRow(tag, index.servers)?.str("id")

        fun onlineUserIds(key: String): Set<String> {
            val ref = resolve(key)
            val ids = linkedSetOf<String>()
            ref.serverId?.let { server -> ids += directOnline[server].orEmpty() }
            if (ref.tags.isNotEmpty()) {
                for (row in assignmentUsers) {
                    if (row.tag !in ref.tags) continue
                    if (row.userId in (onlineOnServer[row.entryId] ?: emptySet()) && row.deviceId in devicesWithTunnel) {
                        ids += row.userId
                    }
                }
            }
            return ids
        }
    }

    internal data class AssignedUser(val entryId: String, val tag: String, val userId: String, val deviceId: String)

    fun loadContext(sql: Sql, now: Instant): Context {
        val index = index(sql, now)
        val since = now.minus(ONLINE)
        val tunnels = sql.query(
            """SELECT d.user_id AS user_id, d.id AS device_id, t.server_id AS server_id, t.last_seen_at AS seen
                 FROM devices d JOIN tunnels t ON t.device_id = d.id
                WHERE d.removed_at IS NULL""",
        )
        val replicas = sql.query(
            """SELECT d.user_id AS user_id, r.device_id AS device_id, r.server_id AS server_id
                 FROM vless_replicas r JOIN devices d ON d.id = r.device_id
                WHERE d.removed_at IS NULL AND r.last_seen_at > ?""",
            since,
        )
        val devicesWithTunnel = tunnels.map { it.str("device_id") }.toSet()
        val onlineOnServer = mutableMapOf<String, MutableSet<String>>()
        fun mark(server: String, user: String) {
            onlineOnServer.getOrPut(server) { linkedSetOf() }.add(user)
        }
        for (row in tunnels) {
            val seen = row.instantOrNull("seen") ?: continue
            if (seen.isAfter(since)) mark(row.str("server_id"), row.str("user_id"))
        }
        for (row in replicas) mark(row.str("server_id"), row.str("user_id"))
        val direct = mutableMapOf<String, MutableSet<String>>()
        for (row in tunnels) {
            val device = row.str("device_id")
            val user = row.str("user_id")
            val seen = row.instantOrNull("seen")
            if (seen != null && seen.isAfter(since)) {
                direct.getOrPut(row.str("server_id")) { linkedSetOf() }.add(user)
            }
            for (replica in replicas) {
                if (replica.str("device_id") == device) {
                    direct.getOrPut(replica.str("server_id")) { linkedSetOf() }.add(user)
                }
            }
        }
        val assigned = sql.query(
            """SELECT a.entry_server_id AS entry_id, a.exit_outbound_tag AS tag, d.user_id AS user_id, d.id AS device_id
                 FROM user_exit_assignments a
                 JOIN vless_keys k ON k.uuid = a.user_uuid
                 JOIN devices d ON d.id = k.device_id
                WHERE d.removed_at IS NULL""",
        ).map { AssignedUser(it.str("entry_id"), it.str("tag"), it.str("user_id"), it.str("device_id")) }
        return Context(index, direct, devicesWithTunnel, onlineOnServer, assigned)
    }

    /** Canonical filter key: a matched servers.id when one exists, otherwise the original identifier. */
    fun resolveKey(sql: Sql, key: String): String = loadContext(sql, Instant.EPOCH).resolveKey(key)

    fun resolve(sql: Sql, key: String): Ref = loadContext(sql, Instant.EPOCH).resolve(key)

    fun onlineUserIds(sql: Sql, key: String, now: Instant): Set<String> = loadContext(sql, now).onlineUserIds(key)

    /** Distinct users seen on any of [serverIds] through a primary tunnel or a replica. */
    fun onlineUsersOn(sql: Sql, serverIds: Collection<String>, now: Instant): Set<String> {
        val ids = serverIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.isEmpty()) return emptySet()
        val since = now.minus(ONLINE)
        val marks = ids.joinToString(",") { "?" }
        return sql.query(
            """SELECT DISTINCT d.user_id AS id FROM devices d
                WHERE d.removed_at IS NULL AND (
                  EXISTS (SELECT 1 FROM tunnels t WHERE t.device_id = d.id AND t.server_id IN ($marks) AND t.last_seen_at > ?)
                  OR EXISTS (SELECT 1 FROM vless_replicas r WHERE r.device_id = d.id AND r.server_id IN ($marks) AND r.last_seen_at > ?)
                )""",
            *(ids + since + ids + since).toTypedArray(),
        ).map { it.str("id") }.toSet()
    }

    /** Distinct users with a recent primary tunnel or replica on any node. */
    fun onlineUsersAnywhere(sql: Sql, now: Instant): Int {
        val since = now.minus(ONLINE)
        return sql.one(
            """SELECT count(DISTINCT d.user_id)::int AS n FROM devices d
                WHERE d.removed_at IS NULL AND (
                  EXISTS (SELECT 1 FROM tunnels t WHERE t.device_id = d.id AND t.last_seen_at > ?)
                  OR EXISTS (SELECT 1 FROM vless_replicas r WHERE r.device_id = d.id AND r.last_seen_at > ?)
                )""",
            since, since,
        )!!.int("n")
    }

    fun serverIdForTag(sql: Sql, tag: String): String? = loadContext(sql, Instant.EPOCH).serverIdForTag(tag)

    internal fun matchServerRow(key: String, servers: List<Row>): Row? {
        val exact = servers.filter { matchesServer(key, it) }
        if (exact.size == 1) return exact.single()
        if (exact.size > 1) return exact.first()
        val code = shortCode(key) ?: return null
        val hits = servers.filter { suffixMatches(code, it) && it.strOrNull("cascade_role") != CASCADE_ENTRY }
        return preferExit(hits)
    }

    private fun preferExit(hits: List<Row>): Row? {
        if (hits.isEmpty()) return null
        if (hits.size == 1) return hits.single()
        val enabled = hits.filter { row ->
            (row["active"] as? Boolean ?: true) && row.strOrNull("status") != "maintenance"
        }
        val pool = enabled.ifEmpty { hits }
        if (pool.size == 1) return pool.single()
        val exits = pool.filter { it.strOrNull("cascade_role") == CASCADE_EXIT }
        return exits.singleOrNull()
    }

    internal fun shortCode(key: String): String? {
        if (canonicalIp(key) != null) return null
        val bare = key.trim().lowercase().removePrefix(XrayBalancer.PREFIX).removePrefix("exit-")
        val suffix = bare.substringAfterLast('-').substringAfterLast('.')
        if (suffix.isEmpty() || suffix.any { !it.isLetterOrDigit() }) return null
        return suffix
    }

    internal fun suffixMatches(code: String, row: Row): Boolean {
        val suffix = code.trim().lowercase()
        if (suffix.isEmpty()) return false
        if (row.strOrNull("country_code")?.trim().equals(suffix, true)) return true
        if (row.strOrNull("city")?.trim().equals(suffix, true)) return true
        val tokens = listOfNotNull(
            row.strOrNull("id"),
            row.strOrNull("name"),
            row.strOrNull("display_name"),
            row.strOrNull("endpoint_host"),
            ((row.json("protocols")["vless"] as? JsonObject)?.get("host") as? JsonPrimitive)?.contentOrNull,
        ).flatMap { it.lowercase().split('.', '-', '_') }.filter { it.isNotBlank() }
        return tokens.any { it == suffix } ||
            row.strOrNull("endpoint_host")?.lowercase()?.startsWith("$suffix.") == true
    }

    internal fun canonicalIp(target: String): String? {
        val dotted = DOTTED_IP.find(target)
        if (dotted != null) {
            val parts = dotted.groupValues.drop(1).map { it.toInt() }
            if (parts.all { it in 0..255 }) return parts.joinToString(".")
        }
        val dashed = DASHED_IP.find(target) ?: return null
        val parts = dashed.groupValues.drop(1).map { it.toInt() }
        if (parts.any { it !in 0..255 }) return null
        return parts.joinToString(".")
    }

    internal data class Index(val servers: List<Row>, val tags: Set<String>, val tagServers: Map<String, String>)

    private fun index(sql: Sql, now: Instant): Index {
        val servers = sql.query("SELECT id, name, display_name, city, country_code, cascade_role, active, status, protocols, endpoint_host FROM servers")
        val tagServers = linkedMapOf<String, String>()
        fun remember(tag: String, serverId: String?) {
            if (tag.isBlank() || serverId.isNullOrBlank()) return
            tagServers.putIfAbsent(tag, serverId)
        }
        val assigned = sql.query("SELECT DISTINCT entry_server_id, exit_outbound_tag, exit_server_id FROM user_exit_assignments")
        val state = sql.query("SELECT DISTINCT entry_server_id, exit_outbound_tag, exit_server_id FROM exit_balancer_state")
        val since = if (now == Instant.EPOCH) now else now.minus(Duration.ofHours(24))
        val samples = sql.query(
            "SELECT DISTINCT node_id, target FROM node_latency_samples WHERE leg='entry_to_exit' AND ts >= ?",
            since,
        )
        val tags = linkedSetOf<String>()
        assigned.forEach { tags += it.str("exit_outbound_tag"); remember(it.str("exit_outbound_tag"), it.strOrNull("exit_server_id")) }
        state.forEach { tags += it.str("exit_outbound_tag"); remember(it.str("exit_outbound_tag"), it.strOrNull("exit_server_id")) }
        samples.forEach { tags += it.str("target") }
        for (tag in tags) {
            matchServerRow(tag, servers)?.let { remember(tag, it.str("id")) }
        }
        val targetsByEntry = samples.groupBy({ it.str("node_id") }, { it.str("target") })
        for ((entryId, targets) in targetsByEntry) {
            val orderedTargets = targets.distinct()
            val matchedServers = orderedTargets.mapNotNull { target -> matchServerRow(target, servers)?.str("id") }.distinct()
            val entryPool = (
                assigned.filter { it.str("entry_server_id") == entryId }.map { it.str("exit_outbound_tag") } +
                    state.filter { it.str("entry_server_id") == entryId }.map { it.str("exit_outbound_tag") } +
                    orderedTargets
                ).distinct()
            for (target in orderedTargets) {
                val serverId = matchServerRow(target, servers)?.str("id") ?: continue
                remember(target, serverId)
                entryPool.filter { tagMatchesKey(it, target) || it.equals(target, true) }.forEach { remember(it, serverId) }
            }
            val outboundTags = (
                assigned.filter { it.str("entry_server_id") == entryId }.map { it.str("exit_outbound_tag") } +
                    state.filter { it.str("entry_server_id") == entryId }.map { it.str("exit_outbound_tag") }
                ).toSet()
            val unmatchedTags = outboundTags.filter { tagServers[it] == null && canonicalIp(it) == null }.sorted()
            val mappedOutboundServers = tagServers.filter { it.key in outboundTags }.values.toSet()
            val unmatchedServers = matchedServers.filter { it !in mappedOutboundServers }.sorted()
            if (unmatchedTags.size == 1 && unmatchedServers.size == 1) {
                remember(unmatchedTags.single(), unmatchedServers.single())
            } else if (unmatchedTags.size == unmatchedServers.size && unmatchedTags.isNotEmpty()) {
                unmatchedTags.zip(unmatchedServers).forEach { (tag, sid) -> remember(tag, sid) }
            }
        }
        return Index(servers, tags, tagServers)
    }

    internal fun tagMatchesKey(tag: String, key: String): Boolean {
        val raw = key.trim().lowercase()
        val bare = raw.removePrefix("exit-").removePrefix(XrayBalancer.PREFIX)
        val tagBare = tag.lowercase().removePrefix(XrayBalancer.PREFIX)
        if (tag.equals(raw, true) || tagBare == bare || tag.lowercase() == "exit-$bare" || raw == "exit-$tagBare") return true
        val tagIp = canonicalIp(tag)
        val keyIp = canonicalIp(key)
        return tagIp != null && tagIp == keyIp
    }

    private fun matchesServer(key: String, row: Row): Boolean {
        val raw = key.trim().lowercase()
        val bare = raw.removePrefix(XrayBalancer.PREFIX).removePrefix("exit-")
        if (row.str("id").equals(raw, true) || row.str("id").equals(bare, true)) return true
        val protocols = row.json("protocols")
        val vless = protocols["vless"] as? JsonObject
        val host = (vless?.get("host") as? JsonPrimitive)?.contentOrNull?.lowercase()
        val ip = (vless?.get("publicIp") as? JsonPrimitive)?.contentOrNull?.lowercase()
        val endpoint = row.strOrNull("endpoint_host")?.lowercase()
        val keyIp = canonicalIp(raw)
        val names = listOfNotNull(row.strOrNull("display_name"), row.strOrNull("name")).map { it.trim().lowercase() }
        if (names.any { it.length >= 3 && (it == raw || it == bare) }) return true
        return listOfNotNull(host, ip, endpoint).any { h ->
            val hostIp = canonicalIp(h)
            h == raw || h == bare || h.substringBefore(':') == bare.substringBefore(':') ||
                (keyIp != null && (h == keyIp || hostIp == keyIp))
        }
    }
}
