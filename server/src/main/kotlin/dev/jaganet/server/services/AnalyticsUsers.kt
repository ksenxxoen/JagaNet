package dev.jaganet.server.services

import dev.jaganet.api.AnalyticsUser
import dev.jaganet.server.badRequest

/** Sort keys of GET /admin/analytics/users, matching the Users table columns and extra metrics. */
internal val ANALYTICS_USER_SORT_KEYS = setOf(
    "user", "email", "plan", "devices", "allDevices", "servers", "traffic", "down", "up", "torrents", "seen",
)

internal val ANALYTICS_USER_PLANS = setOf("pro", "test", "free")
internal val ANALYTICS_USER_ONLINE = setOf("online", "offline", "never")

internal const val ANALYTICS_USERS_DEFAULT_SORT = "-traffic"
internal const val ANALYTICS_USERS_LIMIT = 500

internal data class AnalyticsUsersQuery(
    val q: String? = null,
    val plan: String? = null,
    val online: String? = null,
    val node: String? = null,
    val sort: String = ANALYTICS_USERS_DEFAULT_SORT,
)

/** Empty, unknown values become 400. Blank strings are treated as unset. */
internal fun parseAnalyticsUsersQuery(
    q: String?,
    plan: String?,
    online: String?,
    node: String?,
    sort: String?,
): AnalyticsUsersQuery {
    val planKey = plan?.trim()?.takeIf { it.isNotEmpty() }
    if (planKey != null && planKey !in ANALYTICS_USER_PLANS) throw badRequest("Unknown plan")
    val onlineKey = online?.trim()?.takeIf { it.isNotEmpty() }
    if (onlineKey != null && onlineKey !in ANALYTICS_USER_ONLINE) throw badRequest("Unknown activity")
    val sortKey = sort?.trim()?.takeIf { it.isNotEmpty() } ?: ANALYTICS_USERS_DEFAULT_SORT
    parseAnalyticsUserSort(sortKey)
    return AnalyticsUsersQuery(
        q = q?.trim()?.takeIf { it.isNotEmpty() },
        plan = planKey,
        online = onlineKey,
        node = node?.trim()?.takeIf { it.isNotEmpty() },
        sort = sortKey,
    )
}

/** "traffic" or "-traffic" → key and descending. */
internal fun parseAnalyticsUserSort(sort: String): Pair<String, Boolean> {
    val desc = sort.startsWith("-")
    val key = if (desc) sort.drop(1) else sort
    if (key !in ANALYTICS_USER_SORT_KEYS) throw badRequest("Unknown sort")
    return key to desc
}

/** Display name used for sorting: note or e-mail, then Telegram username or names. */
internal fun analyticsUserSortName(u: AnalyticsUser): String {
    if (!(u.email.endsWith("@telegram.invalid") && u.name == u.email)) return u.name
    val at = u.telegramUsername?.trim().orEmpty()
    if (at.isNotEmpty()) return if (at.startsWith("@")) at else "@$at"
    val full = listOfNotNull(u.telegramFirstName, u.telegramLastName).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
    return full.ifEmpty { u.email }
}

private fun planRank(plan: String) = when (plan) {
    "pro" -> 2
    "test" -> 1
    else -> 0
}

private fun torrentShare(u: AnalyticsUser): Double? {
    val all = u.traffic.down + u.traffic.up
    return if (all == 0L) null else ((u.traffic.torrentDown + u.traffic.torrentUp).toDouble() / all) * 100.0
}

private fun serversKey(u: AnalyticsUser): String? =
    u.servers.map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString(", ").ifEmpty { null }

/** Empty values last in both directions; ties keep the original order. */
private fun <C : Comparable<C>> compareNullable(a: C?, b: C?, desc: Boolean): Int = when {
    a == null && b == null -> 0
    a == null -> 1
    b == null -> -1
    desc -> b.compareTo(a)
    else -> a.compareTo(b)
}

internal fun sortAnalyticsUsers(users: List<AnalyticsUser>, sort: String): List<AnalyticsUser> {
    val (key, desc) = parseAnalyticsUserSort(sort)
    val indexed = users.withIndex()
    val cmp = Comparator<IndexedValue<AnalyticsUser>> { x, y ->
        val a = x.value
        val b = y.value
        val c = when (key) {
            "user" -> compareNullable(analyticsUserSortName(a).lowercase(), analyticsUserSortName(b).lowercase(), desc)
            "email" -> compareNullable(a.email.lowercase().ifEmpty { null }, b.email.lowercase().ifEmpty { null }, desc)
            "plan" -> compareNullable(planRank(a.plan), planRank(b.plan), desc)
            "devices" -> compareNullable(a.activeDevices, b.activeDevices, desc)
            "allDevices" -> compareNullable(a.devices, b.devices, desc)
            "servers" -> compareNullable(serversKey(a)?.lowercase(), serversKey(b)?.lowercase(), desc)
            "traffic" -> compareNullable(a.traffic.down + a.traffic.up, b.traffic.down + b.traffic.up, desc)
            "down" -> compareNullable(a.traffic.down, b.traffic.down, desc)
            "up" -> compareNullable(a.traffic.up, b.traffic.up, desc)
            "torrents" -> compareNullable(torrentShare(a), torrentShare(b), desc)
            "seen" -> compareNullable(a.lastSeenAt, b.lastSeenAt, desc)
            else -> 0
        }
        if (c != 0) c else x.index.compareTo(y.index)
    }
    return indexed.sortedWith(cmp).map { it.value }
}
