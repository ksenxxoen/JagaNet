package dev.jaganet.server.services

import dev.jaganet.server.db.Sql
import java.time.Duration
import java.time.Instant

/** SQL column for an allowlisted sort key. */
internal fun ctlUserSortColumn(key: String): String = when (key) {
    "email" -> "email_sort"
    "lastPaidAt" -> "last_paid_at"
    "totalPaid" -> "total_paid"
    "accessUntil" -> "access_until"
    "paidUntil" -> "paid_until"
    "state" -> "state_sort"
    "tariffName" -> "tariff_name"
    "devices" -> "devices"
    "devicesActive24h" -> "devices_active_24h"
    "ips24h" -> "ips_24h"
    "traffic30d" -> "traffic_30d"
    "lastSeenAt" -> "last_seen_at"
    else -> "created_at"
}

/**
 * Users with the values the admin list sorts and filters by. Bound parameters, in order:
 * now, now (active subscription), freeDays, freeDays, now (free period end),
 * now (access until), now (paid until), now-24h (devices), now-24h (ips), now-30d (traffic).
 */
internal const val CTL_USER_LIST_SQL = """
SELECT u.id,
       u.created_at,
       lower(u.email) AS email_sort,
       CASE WHEN u.blocked_at IS NOT NULL THEN 'blocked'
            WHEN u.role = 'owner' THEN 'owner'
            WHEN EXISTS (
              SELECT 1 FROM subscriptions s
               WHERE s.user_id = u.id AND s.status = 'active' AND s.started_at <= ? AND s.expires_at > ?
            ) THEN 'active'
            WHEN ? > 0 AND u.created_at + (? * interval '1 day') <= ? THEN 'free_ended'
            WHEN EXISTS (SELECT 1 FROM subscriptions s WHERE s.user_id = u.id) THEN 'expired'
            ELSE 'free'
       END AS state_sort,
       (SELECT CASE WHEN s.source = 'referral' THEN NULL ELSE coalesce(s.tariff_name, 'Pro') END
          FROM subscriptions s
         WHERE s.user_id = u.id AND s.status = 'active' AND s.started_at <= ? AND s.expires_at > ?
         ORDER BY (s.source = 'referral'), s.expires_at DESC LIMIT 1) AS tariff_name,
       (SELECT max(s.expires_at) FROM subscriptions s
         WHERE s.user_id = u.id AND s.status = 'active' AND s.expires_at > ?) AS access_until,
       (SELECT max(s.expires_at) FROM subscriptions s
         WHERE s.user_id = u.id AND s.status = 'active' AND s.source NOT IN ('referral','test') AND s.expires_at > ?) AS paid_until,
       (SELECT max(o.paid_at) FROM orders o WHERE o.user_id = u.id AND o.status = 'paid') AS last_paid_at,
       (SELECT coalesce(sum(o.amount_minor), 0)::bigint FROM orders o WHERE o.user_id = u.id AND o.status = 'paid') AS total_paid,
       (SELECT count(*)::int FROM devices d
         WHERE d.user_id = u.id AND d.removed_at IS NULL AND d.service IS NULL) AS devices,
       (SELECT count(*)::int FROM devices d LEFT JOIN tunnels t ON t.device_id = d.id
         WHERE d.user_id = u.id AND d.removed_at IS NULL AND d.service IS NULL AND t.last_seen_at > ?) AS devices_active_24h,
       (SELECT count(DISTINCT c.ip)::int FROM client_ips c JOIN devices d ON d.id = c.device_id
         WHERE d.user_id = u.id AND c.last_seen > ?) AS ips_24h,
       (SELECT coalesce(sum(ts.rx_bytes + ts.tx_bytes), 0)::bigint
          FROM traffic_samples ts JOIN devices d ON d.id = ts.device_id
         WHERE d.user_id = u.id AND ts.bucket >= ?) AS traffic_30d,
       (SELECT max(t.last_seen_at) FROM tunnels t JOIN devices d ON d.id = t.device_id
         WHERE d.user_id = u.id) AS last_seen_at
  FROM users u
"""

internal data class CtlUserListFilter(
    val ids: List<String>?,
    val registeredFrom: Instant? = null,
    val registeredTo: Instant? = null,
    val state: String? = null,
    val expiringDays: Int? = null,
    val segment: String? = null,
)

internal fun Sql.listUserIds(
    now: Instant,
    freeDays: Int,
    filter: CtlUserListFilter,
    sortKey: String,
    desc: Boolean,
    limit: Int,
    offset: Int,
): Pair<Int, List<String>> {
    val args = mutableListOf<Any?>()
    val where = StringBuilder(" WHERE 1=1")
    if (filter.ids != null) {
        where.append(" AND listed.id = ANY(?)")
        args += c.createArrayOf("uuid", filter.ids.toTypedArray())
    }
    if (filter.registeredFrom != null) {
        where.append(" AND listed.created_at >= ?")
        args += filter.registeredFrom
    }
    if (filter.registeredTo != null) {
        where.append(" AND listed.created_at < ?")
        args += filter.registeredTo
    }
    when (filter.state) {
        "blocked" -> where.append(" AND listed.state_sort = 'blocked'")
        "active", "free", "expired" -> {
            where.append(" AND listed.state_sort = ?")
            args += filter.state
        }
    }
    if (filter.expiringDays != null) {
        where.append(" AND listed.access_until IS NOT NULL AND listed.access_until > ? AND listed.access_until <= ?")
        args += now
        args += now.plus(Duration.ofDays(filter.expiringDays.toLong()))
    }
    when (filter.segment) {
        "never_connected" -> where.append(" AND listed.last_seen_at IS NULL")
        "pending_order" -> where.append(
            " AND EXISTS (SELECT 1 FROM orders o WHERE o.user_id = listed.id AND o.status = 'pending')",
        )
    }
    val bound = listUserBound(now, freeDays)
    val from = " FROM ($CTL_USER_LIST_SQL) listed$where"
    val arrays = args.filterIsInstance<java.sql.Array>()
    try {
        val total = one("SELECT count(*)::int AS n$from", *(bound + args).toTypedArray())!!.int("n")
        val dir = if (desc) "DESC" else "ASC"
        val col = ctlUserSortColumn(sortKey)
        val ids = query(
            "SELECT listed.id::text AS id$from ORDER BY listed.$col $dir NULLS LAST, listed.id LIMIT ? OFFSET ?",
            *(bound + args + listOf(limit, offset)).toTypedArray(),
        ).map { it.str("id") }
        return total to ids
    } finally {
        arrays.forEach { it.free() }
    }
}

private fun listUserBound(now: Instant, freeDays: Int): List<Any?> = listOf(
    now, now,
    freeDays, freeDays, now,
    now, now,
    now, now,
    now.minus(Duration.ofDays(1)),
    now.minus(Duration.ofDays(1)),
    now.minus(Duration.ofDays(30)),
)

internal fun Sql.registrationCounts(days: AdminDays): IntArray {
    val row = one(
        """SELECT count(*) FILTER (WHERE created_at >= ? AND created_at < ?)::int AS today,
                  count(*) FILTER (WHERE created_at >= ? AND created_at < ?)::int AS yesterday,
                  count(*) FILTER (WHERE created_at >= ? AND created_at < ?)::int AS d7,
                  count(*) FILTER (WHERE created_at >= ? AND created_at < ?)::int AS d30
             FROM users""",
        days.todayStart, days.tomorrowStart,
        days.yesterdayStart, days.todayStart,
        days.days7Start, days.tomorrowStart,
        days.days30Start, days.tomorrowStart,
    )!!
    return intArrayOf(row.int("today"), row.int("yesterday"), row.int("d7"), row.int("d30"))
}
