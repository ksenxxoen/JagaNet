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

    data class Ref(val serverId: String?, val tags: Set<String>)

    fun resolve(sql: Sql, key: String): Ref {
        val raw = key.trim()
        if (raw.isEmpty()) return Ref(null, emptySet())
        val servers = sql.query("SELECT id, name, display_name, protocols, endpoint_host FROM servers")
        val assigned = sql.query("SELECT DISTINCT exit_outbound_tag, exit_server_id FROM user_exit_assignments")
        val state = sql.query("SELECT DISTINCT exit_outbound_tag, exit_server_id FROM exit_balancer_state")
        val sampled = sql.query("SELECT DISTINCT target FROM node_latency_samples WHERE leg='entry_to_exit'")
            .map { TagRow(it.str("target"), null) }
        val known = assigned.map { TagRow(it.str("exit_outbound_tag"), it.strOrNull("exit_server_id")) } +
            state.map { TagRow(it.str("exit_outbound_tag"), it.strOrNull("exit_server_id")) } +
            sampled
        val server = servers.firstOrNull { matchesServer(raw, it) }
        val tags = linkedSetOf<String>()
        if (raw.startsWith(XrayBalancer.PREFIX)) tags += raw
        if (raw.startsWith("exit-")) {
            known.firstOrNull { tagMatchesKey(it.tag, raw) }?.let { tags += it.tag }
            tags += raw.removePrefix("exit-")
        }
        val dashed = dashedIp(raw)
        for (row in known) {
            val tag = row.tag
            if (tag.equals(raw, true) || tagMatchesKey(tag, raw)) tags += tag
            if (server != null && (row.serverId == server.str("id") || matchesServer(tag, server))) tags += tag
            if (dashed != null && dashedIp(tag) == dashed) tags += tag
        }
        if (server != null) tags += XrayBalancer.PREFIX + server.str("id")
        return Ref(server?.str("id"), tags.filter { it.isNotBlank() }.toSet())
    }

    fun onlineUserIds(sql: Sql, key: String, now: Instant): Set<String> {
        val ref = resolve(sql, key)
        val since = now.minus(ONLINE)
        val ids = linkedSetOf<String>()
        ref.serverId?.let { server ->
            ids += sql.query(
                """SELECT DISTINCT d.user_id AS id FROM devices d
                     JOIN tunnels t ON t.device_id = d.id
                    WHERE d.removed_at IS NULL AND (
                      (t.server_id=? AND t.last_seen_at > ?)
                      OR EXISTS (SELECT 1 FROM vless_replicas r WHERE r.device_id = t.device_id AND r.server_id=? AND r.last_seen_at > ?)
                    )""",
                server, since, server, since,
            ).map { it.str("id") }
        }
        if (ref.tags.isNotEmpty()) {
            val marks = ref.tags.joinToString(",") { "?" }
            ids += sql.query(
                """SELECT DISTINCT d.user_id AS id
                     FROM user_exit_assignments a
                     JOIN vless_keys k ON k.uuid = a.user_uuid
                     JOIN devices d ON d.id = k.device_id
                     JOIN tunnels t ON t.device_id = d.id
                    WHERE d.removed_at IS NULL
                      AND a.exit_outbound_tag IN ($marks)
                      AND (
                        (t.server_id = a.entry_server_id AND t.last_seen_at > ?)
                        OR EXISTS (
                          SELECT 1 FROM vless_replicas r
                           WHERE r.device_id = t.device_id AND r.server_id = a.entry_server_id AND r.last_seen_at > ?
                        )
                      )""",
                *(ref.tags.toList() + since + since).toTypedArray(),
            ).map { it.str("id") }
        }
        return ids
    }

    private data class TagRow(val tag: String, val serverId: String?)

    private fun tagMatchesKey(tag: String, key: String): Boolean {
        val raw = key.trim().lowercase()
        val bare = raw.removePrefix("exit-").removePrefix(XrayBalancer.PREFIX)
        val tagBare = tag.lowercase().removePrefix(XrayBalancer.PREFIX)
        return tag.equals(raw, true) || tagBare == bare || tag.lowercase() == "exit-$bare" || raw == "exit-$tagBare"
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
        val dashed = dashedIp(raw)
        val names = listOfNotNull(row.strOrNull("display_name"), row.strOrNull("name")).map { it.trim().lowercase() }
        if (names.any { it.length >= 3 && (it == raw || it == bare) }) return true
        return listOfNotNull(host, ip, endpoint).any { h ->
            h == raw || h == bare || (dashed != null && h == dashed) ||
                bare.contains(h.replace('.', '-')) || raw.contains(h.replace('.', '-'))
        }
    }

    internal fun dashedIp(target: String): String? {
        val m = DASHED_IP.find(target) ?: return null
        val parts = m.groupValues.drop(1).map { it.toInt() }
        if (parts.any { it !in 0..255 }) return null
        return parts.joinToString(".")
    }
}
