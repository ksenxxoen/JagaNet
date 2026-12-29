package dev.jaganet.server.services

import dev.jaganet.api.AnalyticsUsersChartPoint
import dev.jaganet.api.AnalyticsUsersChartRes
import dev.jaganet.api.AnalyticsUsersChartSource
import dev.jaganet.server.Ctx
import dev.jaganet.server.db.Sql
import io.ktor.http.Parameters
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** Time series of the users analytics: one generate_series query per metric family, over the filtered user set. */
class AnalyticsUsersChart(private val ctx: Ctx, private val users: AnalyticsUsers) {
    suspend fun chart(params: Parameters): AnalyticsUsersChartRes = ctx.db.run { sql ->
        val q = users.parseQuery(params)
        val now = ctx.now()
        val filtered = filtered(sql, q, now)
        val ids = filtered.map { it.user.id }
        val (bucket, start, step) = buckets(sql, q.period, now)
        val filtersOn = users.filtersOn(q)
        val snapshotFrom = sql.one("SELECT min(day) AS d FROM analytics_segment_snapshots")?.let { row ->
            (row["d"] as? java.sql.Date)?.toLocalDate() ?: row.strOrNull("d")?.let { LocalDate.parse(it.take(10)) }
        }
        val points = if (ids.isEmpty()) emptyBuckets(sql, start, now, step) else aggregate(sql, ids, start, now, step, bucket, filtersOn)
        val sources = if (ids.isEmpty()) emptyList() else sourceTotals(sql, ids, start, now)
        AnalyticsUsersChartRes(
            period = q.period,
            bucket = bucket,
            points = points,
            sources = sources,
            snapshotFrom = snapshotFrom?.toString(),
            snapshotsFiltered = filtersOn,
            filteredUsers = ids.size,
        )
    }

    suspend fun captureSegmentSnapshot() = ctx.db.run { sql ->
        val now = ctx.now()
        val rows = users.loadRows(sql, Instant.EPOCH, now, null)
        val commercial = users.commercialSummary(rows, now, "all")
        val abuse = rows.count { "abuse" in it.commercial.segments }
        val day = now.atZone(ZoneOffset.UTC).toLocalDate()
        sql.exec(
            """INSERT INTO analytics_segment_snapshots (day, churn_risk, hot_leads, abuse, captured_at)
               VALUES (?, ?, ?, ?, ?)
               ON CONFLICT (day) DO UPDATE SET
                 churn_risk = EXCLUDED.churn_risk,
                 hot_leads = EXCLUDED.hot_leads,
                 abuse = EXCLUDED.abuse,
                 captured_at = EXCLUDED.captured_at""",
            day, commercial.churnRisk, commercial.hotLeads, abuse, now,
        )
    }

    private fun filtered(sql: Sql, q: AnalyticsUsersRules.Query, now: Instant): List<AnalyticsUsers.Loaded> {
        val since = users.periodStart(q.period, now)
        return users.loadRows(sql, since, now, q.node).filter { users.matches(it, q, now) }
    }

    private fun buckets(sql: Sql, period: String, now: Instant): Triple<String, Instant, String> = when (period) {
        "24h" -> Triple("hour", now.truncatedTo(ChronoUnit.HOURS).minus(23, ChronoUnit.HOURS), "1 hour")
        "7d" -> Triple("day", now.truncatedTo(ChronoUnit.DAYS).minus(6, ChronoUnit.DAYS), "1 day")
        "90d" -> Triple("day", now.truncatedTo(ChronoUnit.DAYS).minus(89, ChronoUnit.DAYS), "1 day")
        "all" -> {
            val first = sql.one("SELECT min(created_at) AS t FROM users WHERE role <> 'owner'")?.instantOrNull("t") ?: now
            Triple("week", first.truncatedTo(ChronoUnit.DAYS), "7 days")
        }
        else -> Triple("day", now.truncatedTo(ChronoUnit.DAYS).minus(29, ChronoUnit.DAYS), "1 day")
    }

    private fun emptyBuckets(sql: Sql, start: Instant, now: Instant, step: String): List<AnalyticsUsersChartPoint> =
        sql.query(
            "SELECT g AS ts FROM generate_series(?::timestamptz, ?::timestamptz, ?::interval) g",
            start, seriesEnd(start, now, step), step,
        ).map { AnalyticsUsersChartPoint(ts = it.instant("ts").toString()) }

    private fun seriesEnd(start: Instant, now: Instant, step: String): Instant = when (step) {
        "1 hour" -> now.truncatedTo(ChronoUnit.HOURS)
        "7 days" -> start.plus(Duration.ofDays(7 * (((ChronoUnit.DAYS.between(start, now) / 7).coerceAtLeast(0)))))
        else -> now.truncatedTo(ChronoUnit.DAYS)
    }

    private fun aggregate(
        sql: Sql,
        ids: List<String>,
        start: Instant,
        now: Instant,
        step: String,
        bucket: String,
        filtersOn: Boolean,
    ): List<AnalyticsUsersChartPoint> {
        val idList = users.idList(ids)
        val end = seriesEnd(start, now, step)
        val rows = sql.query(
            """
            WITH ids AS (
              SELECT unnest(string_to_array(?, ','))::uuid AS id
            ),
            buckets AS (
              SELECT g AS ts,
                     lead(g) OVER (ORDER BY g) AS next_ts
              FROM generate_series(?::timestamptz, ?::timestamptz, ?::interval) g
            ),
            b AS (
              SELECT ts,
                     coalesce(next_ts, ?::timestamptz) AS ts_end,
                     least(coalesce(next_ts, ?::timestamptz), ?::timestamptz) AS at_end
              FROM buckets
            ),
            paid_at AS (
              SELECT o.user_id, o.paid_at, o.amount_minor,
                     row_number() OVER (PARTITION BY o.user_id ORDER BY o.paid_at, o.id) AS n
              FROM orders o JOIN ids i ON i.id = o.user_id
              WHERE o.status = 'paid' AND o.paid_at IS NOT NULL
            ),
            stock AS (
              SELECT b.ts,
                     count(*) FILTER (
                       WHERE EXISTS (
                         SELECT 1 FROM subscriptions s
                         WHERE s.user_id = i.id AND s.status = 'active'
                           AND s.started_at <= b.at_end AND s.expires_at > b.at_end
                       )
                       AND (SELECT count(*) FROM paid_at p WHERE p.user_id = i.id AND p.paid_at <= b.at_end) > 0
                     )::int AS paid_active,
                     count(*) FILTER (
                       WHERE ?::int > 0
                         AND NOT EXISTS (
                           SELECT 1 FROM subscriptions s
                           WHERE s.user_id = i.id AND s.status = 'active'
                             AND s.started_at <= b.at_end AND s.expires_at > b.at_end
                         )
                         AND coalesce(u.free_period_started_at, u.created_at) <= b.at_end
                         AND coalesce(u.free_period_started_at, u.created_at) + (?::int * interval '1 day') > b.at_end
                     )::int AS trial
              FROM b
              JOIN ids i ON true
              JOIN users u ON u.id = i.id
              GROUP BY b.ts
            )
            SELECT b.ts,
                   (SELECT count(*)::int FROM users u JOIN ids i ON i.id = u.id
                     WHERE u.created_at >= b.ts AND u.created_at < b.ts_end) AS new_users,
                   coalesce(st.paid_active, 0) AS paid_active,
                   coalesce(st.trial, 0) AS trial,
                   (SELECT coalesce(sum(p.amount_minor), 0) FROM paid_at p
                     WHERE p.paid_at >= b.ts AND p.paid_at < b.ts_end) AS pay_sum,
                   (SELECT count(*)::int FROM paid_at p
                     WHERE p.paid_at >= b.ts AND p.paid_at < b.ts_end) AS pay_count,
                   (SELECT count(*)::int FROM paid_at p
                     WHERE p.n = 1 AND p.paid_at >= b.ts AND p.paid_at < b.ts_end) AS first_pays,
                   (SELECT count(*)::int FROM paid_at p
                     WHERE p.n > 1 AND p.paid_at >= b.ts AND p.paid_at < b.ts_end) AS renewals,
                   (SELECT count(DISTINCT d.user_id)::int FROM traffic_samples s
                      JOIN devices d ON d.id = s.device_id JOIN ids i ON i.id = d.user_id
                     WHERE s.bucket >= b.ts AND s.bucket < b.ts_end) AS active_users,
                   (SELECT count(*)::int FROM devices d JOIN ids i ON i.id = d.user_id
                     WHERE d.created_at >= b.ts AND d.created_at < b.ts_end) AS new_devices,
                   (SELECT coalesce(sum(s.rx_bytes + s.tx_bytes), 0) FROM traffic_samples s
                      JOIN devices d ON d.id = s.device_id JOIN ids i ON i.id = d.user_id
                     WHERE s.bucket >= b.ts AND s.bucket < b.ts_end) AS traffic_bytes,
                   (SELECT count(DISTINCT d.user_id)::int FROM connection_sessions c
                      JOIN devices d ON d.id = c.device_id JOIN ids i ON i.id = d.user_id
                     WHERE c.started_at < b.ts_end AND (c.ended_at IS NULL OR c.ended_at >= b.ts)) AS online_peak,
                   snap.churn_risk, snap.hot_leads, snap.abuse
            FROM b
            LEFT JOIN stock st ON st.ts = b.ts
            LEFT JOIN analytics_segment_snapshots snap
              ON snap.day = (b.ts AT TIME ZONE 'UTC')::date
            ORDER BY b.ts
            """.trimIndent(),
            idList, start, end, step, now.plusMillis(1), now.plusMillis(1), now,
            ctx.live.plans.freeDays, ctx.live.plans.freeDays,
        )
        val newSplit = splitCounts(sql, idList, start, end, step, "new")
        val paySplit = splitPays(sql, idList, start, end, step)
        val paidSplit = splitPaid(sql, idList, start, end, step, now)
        val top = topReferrers(sql, idList, start, now)
        return rows.map { r ->
            val ts = r.instant("ts")
            val key = ts.toString()
            AnalyticsUsersChartPoint(
                ts = key,
                newUsers = r.int("new_users"),
                paidActive = r.int("paid_active"),
                trial = r.int("trial"),
                paySumMinor = r.long("pay_sum"),
                payCount = r.int("pay_count"),
                firstPays = r.int("first_pays"),
                renewals = r.int("renewals"),
                churnRisk = if (filtersOn) null else r.intOrNull("churn_risk"),
                hotLeads = if (filtersOn) null else r.intOrNull("hot_leads"),
                activeUsers = r.int("active_users"),
                newDevices = r.int("new_devices"),
                trafficBytes = r.long("traffic_bytes"),
                violations = if (filtersOn) null else r.intOrNull("abuse"),
                onlinePeak = r.int("online_peak"),
                newBySource = foldSources(newSplit[key].orEmpty(), top),
                payBySource = foldPays(paySplit[key].orEmpty(), top),
                paidBySource = foldSources(paidSplit[key].orEmpty(), top),
            )
        }
    }

    private fun sourceTotals(sql: Sql, ids: List<String>, start: Instant, now: Instant): List<AnalyticsUsersChartSource> {
        val idList = users.idList(ids)
        val top = topReferrers(sql, idList, start, now)
        val newMap = sql.query(
            """SELECT coalesce(u.referred_by::text, 'organic') AS src, count(*)::int AS n
               FROM users u WHERE u.id::text = ANY (string_to_array(?, ',')) AND u.created_at >= ? AND u.created_at <= ?
               GROUP BY 1""",
            idList, start, now,
        ).associate { it.str("src") to it.int("n") }
        val payMap = sql.query(
            """SELECT coalesce(u.referred_by::text, 'organic') AS src, coalesce(sum(o.amount_minor), 0) AS n
               FROM orders o JOIN users u ON u.id = o.user_id
               WHERE o.user_id::text = ANY (string_to_array(?, ',')) AND o.status = 'paid' AND o.paid_at >= ? AND o.paid_at <= ?
               GROUP BY 1""",
            idList, start, now,
        ).associate { it.str("src") to it.long("n") }
        val paidMap = sql.query(
            """SELECT coalesce(u.referred_by::text, 'organic') AS src, count(*)::int AS n
               FROM users u
               WHERE u.id::text = ANY (string_to_array(?, ','))
                 AND EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id AND o.status = 'paid')
                 AND EXISTS (
                   SELECT 1 FROM subscriptions s
                   WHERE s.user_id = u.id AND s.status = 'active'
                     AND s.started_at <= ? AND s.expires_at > ?
                 )
               GROUP BY 1""",
            idList, now, now,
        ).associate { it.str("src") to it.int("n") }
        val handles = referrerMeta(sql, top)
        val keys = top + listOf("other", "organic")
        return keys.map { key ->
            val members = when (key) {
                "organic" -> listOf("organic")
                "other" -> (newMap.keys + payMap.keys + paidMap.keys).filter { it != "organic" && it !in top }
                else -> listOf(key)
            }
            AnalyticsUsersChartSource(
                key = key,
                handle = handles[key]?.first,
                name = handles[key]?.second,
                newUsers = members.sumOf { newMap[it] ?: 0 },
                paySumMinor = members.sumOf { payMap[it] ?: 0L },
                paidActive = members.sumOf { paidMap[it] ?: 0 },
            )
        }.filter { it.key == "organic" || it.key == "other" || it.newUsers + it.paidActive > 0 || it.paySumMinor > 0 || it.key in top }
    }

    private fun topReferrers(sql: Sql, idList: String, start: Instant, now: Instant): List<String> =
        sql.query(
            """SELECT u.referred_by::text AS src, count(*)::int AS n
               FROM users u
               WHERE u.id::text = ANY (string_to_array(?, ',')) AND u.referred_by IS NOT NULL
                 AND u.created_at >= ? AND u.created_at <= ?
               GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 5""",
            idList, start, now,
        ).map { it.str("src") }

    private fun referrerMeta(sql: Sql, ids: List<String>): Map<String, Pair<String?, String?>> {
        if (ids.isEmpty()) return emptyMap()
        return sql.query(
            "SELECT id::text AS id, tg_username, coalesce(nullif(note, ''), tg_first_name, email) AS name FROM users WHERE id::text = ANY (string_to_array(?, ','))",
            users.idList(ids),
        ).associate { it.str("id") to (it.strOrNull("tg_username") to it.strOrNull("name")) }
    }

    private fun splitCounts(sql: Sql, idList: String, start: Instant, end: Instant, step: String, kind: String): Map<String, Map<String, Int>> {
        val rows = sql.query(
            """
            WITH buckets AS (
              SELECT g AS ts, lead(g) OVER (ORDER BY g) AS next_ts
              FROM generate_series(?::timestamptz, ?::timestamptz, ?::interval) g
            )
            SELECT b.ts, coalesce(u.referred_by::text, 'organic') AS src, count(*)::int AS n
            FROM buckets b
            JOIN users u ON u.id::text = ANY (string_to_array(?, ','))
              AND u.created_at >= b.ts AND u.created_at < coalesce(b.next_ts, ?::timestamptz)
            GROUP BY 1, 2
            """.trimIndent(),
            start, end, step, idList, end.plus(stepDuration(step)),
        )
        return rows.groupBy { it.instant("ts").toString() }.mapValues { (_, list) -> list.associate { it.str("src") to it.int("n") } }
    }

    private fun splitPays(sql: Sql, idList: String, start: Instant, end: Instant, step: String): Map<String, Map<String, Long>> {
        val rows = sql.query(
            """
            WITH buckets AS (
              SELECT g AS ts, lead(g) OVER (ORDER BY g) AS next_ts
              FROM generate_series(?::timestamptz, ?::timestamptz, ?::interval) g
            )
            SELECT b.ts, coalesce(u.referred_by::text, 'organic') AS src, coalesce(sum(o.amount_minor), 0) AS n
            FROM buckets b
            JOIN orders o ON o.status = 'paid' AND o.paid_at >= b.ts AND o.paid_at < coalesce(b.next_ts, ?::timestamptz)
            JOIN users u ON u.id = o.user_id AND u.id::text = ANY (string_to_array(?, ','))
            GROUP BY 1, 2
            """.trimIndent(),
            start, end, step, end.plus(stepDuration(step)), idList,
        )
        return rows.groupBy { it.instant("ts").toString() }.mapValues { (_, list) -> list.associate { it.str("src") to it.long("n") } }
    }

    private fun splitPaid(sql: Sql, idList: String, start: Instant, end: Instant, step: String, now: Instant): Map<String, Map<String, Int>> {
        val rows = sql.query(
            """
            WITH buckets AS (
              SELECT g AS ts, lead(g) OVER (ORDER BY g) AS next_ts
              FROM generate_series(?::timestamptz, ?::timestamptz, ?::interval) g
            ),
            b AS (
              SELECT ts, least(coalesce(next_ts, ?::timestamptz), ?::timestamptz) AS at_end FROM buckets
            )
            SELECT b.ts, coalesce(u.referred_by::text, 'organic') AS src, count(*)::int AS n
            FROM b
            JOIN users u ON u.id::text = ANY (string_to_array(?, ','))
            WHERE EXISTS (SELECT 1 FROM orders o WHERE o.user_id = u.id AND o.status = 'paid' AND o.paid_at <= b.at_end)
              AND EXISTS (
                SELECT 1 FROM subscriptions s
                WHERE s.user_id = u.id AND s.status = 'active'
                  AND s.started_at <= b.at_end AND s.expires_at > b.at_end
              )
            GROUP BY 1, 2
            """.trimIndent(),
            start, end, step, now.plusMillis(1), now, idList,
        )
        return rows.groupBy { it.instant("ts").toString() }.mapValues { (_, list) -> list.associate { it.str("src") to it.int("n") } }
    }

    private fun foldSources(raw: Map<String, Int>, top: List<String>): Map<String, Int> {
        val out = mutableMapOf<String, Int>()
        raw.forEach { (src, n) ->
            val key = when {
                src == "organic" -> "organic"
                src in top -> src
                else -> "other"
            }
            out[key] = (out[key] ?: 0) + n
        }
        return out
    }

    private fun foldPays(raw: Map<String, Long>, top: List<String>): Map<String, Long> {
        val out = mutableMapOf<String, Long>()
        raw.forEach { (src, n) ->
            val key = when {
                src == "organic" -> "organic"
                src in top -> src
                else -> "other"
            }
            out[key] = (out[key] ?: 0L) + n
        }
        return out
    }

    private fun stepDuration(step: String): Duration = when (step) {
        "1 hour" -> Duration.ofHours(1)
        "7 days" -> Duration.ofDays(7)
        else -> Duration.ofDays(1)
    }
}

private fun dev.jaganet.server.db.Row.intOrNull(k: String): Int? = (this[k] as Number?)?.toInt()
