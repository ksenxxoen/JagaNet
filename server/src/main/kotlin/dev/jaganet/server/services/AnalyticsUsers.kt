package dev.jaganet.server.services

import dev.jaganet.api.AnalyticsCommRow
import dev.jaganet.api.AnalyticsCommercialSummary
import dev.jaganet.api.AnalyticsDayPoint
import dev.jaganet.api.AnalyticsDevice
import dev.jaganet.api.AnalyticsFunnelStep
import dev.jaganet.api.AnalyticsNamedCount
import dev.jaganet.api.AnalyticsOrderRow
import dev.jaganet.api.AnalyticsTechnicalSummary
import dev.jaganet.api.AnalyticsUser
import dev.jaganet.api.AnalyticsUserCommercial
import dev.jaganet.api.AnalyticsUserDetailCommercial
import dev.jaganet.api.AnalyticsUserDetailTechnical
import dev.jaganet.api.AnalyticsUserEvent
import dev.jaganet.api.AnalyticsUserRes
import dev.jaganet.api.AnalyticsUserServer
import dev.jaganet.api.AnalyticsUserTechnical
import dev.jaganet.api.AnalyticsUsersRes
import dev.jaganet.api.TrafficPoint
import dev.jaganet.api.TrafficSplit
import dev.jaganet.server.Ctx
import dev.jaganet.server.badRequest
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import dev.jaganet.server.notFound
import io.ktor.http.Parameters
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Users analytics for the owner: commercial and technical lists, one user's card, and lightweight tracking. */
class AnalyticsUsers(private val ctx: Ctx, private val ent: Entitlements = Entitlements(ctx)) {
    private val onlineWindow: Duration = Duration.ofMinutes(3)

    suspend fun trackSubscriptionFetch(userId: String, userAgent: String?) = ctx.db.run { sql ->
        val (client, os) = AnalyticsUsersRules.parseClient(userAgent)
        val ua = userAgent?.trim()?.take(300)
        sql.exec(
            """INSERT INTO subscription_client_fetches (user_id, user_agent, client, os, last_fetched_at, fetch_count)
               VALUES (?::uuid, ?, ?, ?, ?, 1)
               ON CONFLICT (user_id) DO UPDATE SET
                 user_agent = EXCLUDED.user_agent,
                 client = COALESCE(EXCLUDED.client, subscription_client_fetches.client),
                 os = COALESCE(EXCLUDED.os, subscription_client_fetches.os),
                 last_fetched_at = EXCLUDED.last_fetched_at,
                 fetch_count = subscription_client_fetches.fetch_count + 1""",
            userId, ua, client, os, ctx.now(),
        )
    }

    suspend fun touchBot(telegramId: Long) = ctx.db.run { sql ->
        sql.exec("UPDATE users SET last_bot_active_at=? WHERE telegram_id=?", ctx.now(), telegramId)
    }

    suspend fun markBotBlocked(telegramId: Long) = ctx.db.run { sql ->
        sql.exec("UPDATE users SET tg_blocked_at=? WHERE telegram_id=? AND tg_blocked_at IS NULL", ctx.now(), telegramId)
    }

    suspend fun list(params: Parameters): AnalyticsUsersRes = ctx.db.run { sql ->
        val q = try {
            AnalyticsUsersRules.parse(
                params["period"], params["q"], params["mode"], params["plan"], params["online"], params["node"],
                params["sort"], params["segment"], params["subStatus"], params["payment"], params["source"],
                params["activity"], params["client"], params["protocol"], params["ipLimit"], params["torrent"],
                params["page"], params["pageSize"], params["limit"], params["offset"],
            )
        } catch (e: IllegalArgumentException) {
            throw badRequest(e.message ?: "Unknown period")
        }
        val now = ctx.now()
        val since = periodStart(q.period, now)
        val rows = loadRows(sql, since, now, q.node)
        val commercial = commercialSummary(rows, now, q.period)
        val technical = technicalSummary(rows)
        val filtered = rows.filter { matches(it, q, now) }.sortedWith(comparator(q))
        val total = filtered.size
        val pageSize = if (q.paged) q.pageSize else 500
        val page = if (q.paged) q.page else 1
        val slice = filtered.drop((page - 1) * pageSize).take(pageSize)
        AnalyticsUsersRes(
            period = q.period,
            users = slice.map { it.user },
            mode = q.mode,
            total = total,
            page = page,
            pageSize = pageSize,
            commercialSummary = commercial,
            technicalSummary = technical,
        )
    }

    suspend fun chart(params: Parameters) = AnalyticsUsersChart(ctx, this).chart(params)

    suspend fun captureSegmentSnapshot() = AnalyticsUsersChart(ctx, this).captureSegmentSnapshot()

    internal fun parseQuery(params: Parameters): AnalyticsUsersRules.Query = try {
        AnalyticsUsersRules.parse(
            params["period"], params["q"], params["mode"], params["plan"], params["online"], params["node"],
            params["sort"], params["segment"], params["subStatus"], params["payment"], params["source"],
            params["activity"], params["client"], params["protocol"], params["ipLimit"], params["torrent"],
            params["page"], params["pageSize"], params["limit"], params["offset"],
        )
    } catch (e: IllegalArgumentException) {
        throw badRequest(e.message ?: "Unknown period")
    }

    internal fun filtersOn(q: AnalyticsUsersRules.Query): Boolean =
        q.q != null || q.segment != null || q.subStatus != null || q.payment != null || q.source != null ||
            q.activity != null || q.client != null || q.protocol != null || q.ipLimit != null || q.torrent != null ||
            q.plan != null || q.online != null || q.node != null


    suspend fun detail(
        id: String,
        periodKey: String?,
        base: AnalyticsUserRes,
    ): AnalyticsUserRes = ctx.db.run { sql ->
        if (runCatching { java.util.UUID.fromString(id) }.isFailure) throw notFound("User not found")
        val now = ctx.now()
        val period = periodKey ?: "7d"
        if (period !in setOf("24h", "7d", "30d", "90d", "all")) throw badRequest("Unknown period")
        val since = periodStart(period, now)
        val row = loadRows(sql, since, now, null, id).firstOrNull() ?: throw notFound("User not found")
        val orders = sql.query(
            """SELECT o.id, o.created_at, o.paid_at, o.status, o.amount_minor, o.currency, o.channel, o.product_id,
                      coalesce(o.terms->>'name', t.name, o.product_id) AS title
               FROM orders o LEFT JOIN tariffs t ON t.id = o.tariff_id
               WHERE o.user_id=?::uuid ORDER BY coalesce(o.paid_at, o.created_at) DESC LIMIT 20""",
            id,
        ).map {
            AnalyticsOrderRow(
                id = it.str("id"),
                at = (it.instantOrNull("paid_at") ?: it.instant("created_at")).toString(),
                label = it.str("title"),
                amountMinor = it.long("amount_minor"),
                currency = it.str("currency"),
                status = it.str("status"),
                channel = it.strOrNull("channel"),
            )
        }
        val comms = communications(sql, id)
        val supportTotal = sql.one(
            "SELECT count(*)::int AS n FROM support_messages WHERE user_id=?::uuid", id,
        )?.int("n") ?: 0
        val funnel = funnel(sql, id, row)
        val days = dayPoints(sql, id, period, now)
        val protocols = protocolBreakdown(sql, id, since)
        val ips = sql.query(
            """SELECT c.ip, count(*)::int AS n FROM client_ips c JOIN devices d ON d.id = c.device_id
               WHERE d.user_id=?::uuid GROUP BY c.ip ORDER BY max(c.last_seen) DESC LIMIT 8""",
            id,
            ).map { AnalyticsNamedCount(it.str("ip"), it.int("n").toLong()) }
        val events = events(sql, id)
        val exit = sql.one(
            """SELECT v.name, a.move_reason FROM user_exit_assignments a
               JOIN vless_keys k ON k.uuid = a.user_uuid
               JOIN servers v ON v.id = a.exit_server_id
               WHERE k.user_id=?::uuid ORDER BY a.last_moved_at DESC LIMIT 1""",
            id,
        )
        base.copy(
            user = row.user,
            commercial = AnalyticsUserDetailCommercial(
                funnel = funnel,
                funnelDone = funnel.count { it.done },
                funnelTotal = funnel.size,
                orders = orders,
                communications = comms,
                supportOpen = 0,
                supportTotal = supportTotal,
            ),
            technical = AnalyticsUserDetailTechnical(
                days = days,
                protocols = protocols,
                recentIps = ips,
                events = events,
                exitKind = exit?.strOrNull("move_reason"),
            ),
        )
    }

    internal data class Loaded(
        val user: AnalyticsUser,
        val email: String,
        val note: String?,
        val username: String?,
        val first: String?,
        val last: String?,
        val plan: String,
        val createdAt: Instant,
        val lastSeenAt: Instant?,
        val lastTrafficAt: Instant?,
        val nodeIds: Set<String>,
        val commercial: AnalyticsUserCommercial,
        val technical: AnalyticsUserTechnical,
    )

    internal fun loadRows(sql: Sql, since: Instant, now: Instant, node: String?, userId: String? = null): List<Loaded> {
        val users = sql.query(
            """SELECT u.id, u.email, u.note, u.tg_username, u.tg_first_name, u.tg_last_name, u.created_at,
                      u.free_period_started_at, u.referred_by, u.telegram_id, u.tg_blocked_at, u.last_bot_active_at, u.tg_start_ref, u.tg_welcomed_at
               FROM users u
               WHERE (?::uuid IS NOT NULL OR u.role <> 'owner') AND (?::uuid IS NULL OR u.id = ?::uuid)
               ORDER BY u.created_at DESC""",
            userId, userId, userId,
        )
        if (users.isEmpty()) return emptyList()
        val ids = users.map { it.str("id") }
        val firstSub = sql.query(
            """SELECT user_id, min(started_at) AS t FROM subscriptions
               WHERE user_id::text = ANY (string_to_array(?, ',')) GROUP BY user_id""",
            idList(ids),
        ).associate { it.str("user_id") to it.instant("t") }
        val orders = sql.query(
            """SELECT user_id,
                      coalesce(sum(amount_minor) FILTER (WHERE status='paid'),0) AS ltv,
                      count(*) FILTER (WHERE status='paid')::int AS paid_orders,
                      min(paid_at) FILTER (WHERE status='paid') AS first_paid,
                      max(paid_at) FILTER (WHERE status='paid') AS last_paid,
                      count(*) FILTER (WHERE status <> 'paid')::int AS abandoned,
                      coalesce((ARRAY_AGG(amount_minor ORDER BY created_at DESC) FILTER (WHERE status <> 'paid'))[1], 0) AS abandoned_amount
               FROM orders WHERE user_id::text = ANY (string_to_array(?, ',')) GROUP BY user_id""",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val traffic = sql.query(
            """SELECT d.user_id,
                      coalesce(sum(s.rx_bytes),0) AS down, coalesce(sum(s.tx_bytes),0) AS up,
                      coalesce(sum(s.torrent_rx_bytes),0) AS tdown, coalesce(sum(s.torrent_tx_bytes),0) AS tup,
                      count(DISTINCT s.device_id) FILTER (WHERE d.kind = 'device' AND d.service IS NULL)::int AS active_devices,
                      count(DISTINCT date_trunc('day', s.bucket AT TIME ZONE 'UTC'))::int AS active_days,
                      max(s.bucket) AS last_traffic
               FROM traffic_samples s JOIN devices d ON d.id = s.device_id
               WHERE s.bucket >= ? AND d.user_id::text = ANY (string_to_array(?, ','))
               GROUP BY d.user_id""",
            since, idList(ids),
        ).associateBy { it.str("user_id") }
        val trafficAll = sql.query(
            """SELECT d.user_id,
                      coalesce(sum(s.rx_bytes),0) AS down, coalesce(sum(s.tx_bytes),0) AS up,
                      coalesce(sum(s.torrent_rx_bytes),0) AS tdown, coalesce(sum(s.torrent_tx_bytes),0) AS tup
               FROM traffic_samples s JOIN devices d ON d.id = s.device_id
               WHERE d.user_id::text = ANY (string_to_array(?, ',')) GROUP BY d.user_id""",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val devices = sql.query(
            """SELECT d.user_id,
                      count(*) FILTER (WHERE d.removed_at IS NULL AND d.service IS NULL AND d.kind = 'device')::int AS devices,
                      max(t.last_seen_at) FILTER (WHERE d.removed_at IS NULL AND d.service IS NULL) AS last_seen,
                      string_agg(DISTINCT t.server_id, '|') FILTER (WHERE d.removed_at IS NULL AND d.service IS NULL) AS server_ids,
                      string_agg(DISTINCT v.name, '|') FILTER (WHERE d.removed_at IS NULL AND d.service IS NULL) AS server_names,
                      string_agg(DISTINCT t.protocol, '|') FILTER (WHERE d.removed_at IS NULL AND d.service IS NULL) AS protocols
               FROM devices d
               LEFT JOIN tunnels t ON t.device_id = d.id
               LEFT JOIN servers v ON v.id = t.server_id
               WHERE d.user_id::text = ANY (string_to_array(?, ','))
               GROUP BY d.user_id""",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val refs = sql.query(
            """SELECT u.id,
                      r.email AS ref_email, r.note AS ref_note, r.tg_username AS ref_user, r.tg_first_name AS ref_first,
                      (SELECT count(*)::int FROM users x WHERE x.referred_by = u.id) AS invited,
                      (SELECT count(*)::int FROM referral_clicks c JOIN referral_links l ON l.id = c.link_id WHERE l.user_id = u.id) AS clicks,
                      (SELECT coalesce(sum(days),0)::int FROM referral_rewards w WHERE w.user_id = u.id AND w.status='granted') AS bonus
               FROM users u LEFT JOIN users r ON r.id = u.referred_by
               WHERE u.id::text = ANY (string_to_array(?, ','))""",
            idList(ids),
        ).associateBy { it.str("id") }
        val fetches = sql.query(
            "SELECT user_id, client, os, last_fetched_at, fetch_count FROM subscription_client_fetches WHERE user_id::text = ANY (string_to_array(?, ','))",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val ips = sql.query(
            """SELECT d.user_id, count(DISTINCT c.ip)::int AS n FROM client_ips c JOIN devices d ON d.id = c.device_id
               WHERE d.user_id::text = ANY (string_to_array(?, ',')) GROUP BY d.user_id""",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val rejects = sql.query(
            """SELECT d.user_id, count(*)::int AS n FROM ip_limit_rejects r JOIN devices d ON d.id = r.device_id
               WHERE d.user_id::text = ANY (string_to_array(?, ',')) AND r.last_seen >= ? GROUP BY d.user_id""",
            idList(ids), since,
        ).associateBy { it.str("user_id") }
        val kicks = sql.query(
            """SELECT d.user_id, count(*)::int AS n FROM ip_limit_kicks k JOIN devices d ON d.id = k.device_id
               WHERE d.user_id::text = ANY (string_to_array(?, ',')) AND k.kicked_at >= ? GROUP BY d.user_id""",
            idList(ids), since,
        ).associateBy { it.str("user_id") }
        val fingerprints = sql.query(
            """SELECT f.user_id, count(DISTINCT f2.user_id)::int AS n
               FROM user_fingerprints f
               JOIN user_fingerprints f2 ON f2.hash = f.hash AND f2.kind = f.kind AND f2.user_id <> f.user_id
               WHERE f.user_id::text = ANY (string_to_array(?, ','))
               GROUP BY f.user_id""",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val failures = sql.query(
            """SELECT user_id, count(*)::int AS n FROM connection_failures
               WHERE user_id::text = ANY (string_to_array(?, ',')) AND received_at >= ? GROUP BY user_id""",
            idList(ids), since,
        ).associateBy { it.str("user_id") }
        val diagnostics = sql.query(
            """SELECT DISTINCT ON (user_id) user_id, received_at, problem,
                      count(*) OVER (PARTITION BY user_id)::int AS n
               FROM diagnostics WHERE user_id::text = ANY (string_to_array(?, ','))
               ORDER BY user_id, received_at DESC""",
            idList(ids),
        ).associateBy { it.str("user_id") }
        val exits = sql.query(
            """SELECT k.user_id, v.name FROM user_exit_assignments a
               JOIN vless_keys k ON k.uuid = a.user_uuid
               JOIN servers v ON v.id = a.exit_server_id
               WHERE k.user_id::text = ANY (string_to_array(?, ','))""",
            idList(ids),
        ).associateBy { it.str("user_id") }

        val periodDays = periodDays(since, now)
        return users.map { u ->
            val id = u.str("id")
            val access = ent.currentAccess(sql, id)
            val ord = orders[id]
            val tr = traffic[id]
            val trAll = trafficAll[id]
            val dev = devices[id]
            val ref = refs[id]
            val fetch = fetches[id]
            val paidOrders = ord?.int("paid_orders") ?: 0
            val ltv = ord?.long("ltv") ?: 0
            val renewals = (paidOrders - 1).coerceAtLeast(0)
            val expires = access.accessUntil
            val status = AnalyticsUsersRules.subStatusOf(access, now, paidOrders)
            val lastSeen = dev?.instantOrNull("last_seen")
            val lastTraffic = tr?.instantOrNull("last_traffic")
            val split = split(tr)
            val splitAll = split(trAll)
            val torrentPct = torrentShare(split)
            val paidActive = access.kind == AccessKind.PAID && paidOrders > 0
            val created = u.instant("created_at")
            val firstPaid = ord?.instantOrNull("first_paid")
            val segs = AnalyticsUsersRules.segments(
                AnalyticsUsersRules.Facts(
                    createdAt = created, now = now, ltvMinor = ltv, paidOrders = paidOrders, renewals = renewals,
                    subStatus = status, paidActive = paidActive, expiresAt = expires, lastSeenAt = lastSeen,
                    lastTrafficAt = lastTraffic, torrentSharePct = torrentPct,
                    ipLimitRejects = rejects[id]?.int("n") ?: 0, ipLimitKicks = kicks[id]?.int("n") ?: 0,
                    fingerprintOverlap = fingerprints[id]?.int("n") ?: 0,
                    abandonedOrders = ord?.int("abandoned") ?: 0,
                    registeredDays = ChronoUnit.DAYS.between(created, now),
                    tenureDays = ChronoUnit.DAYS.between(created, now),
                ),
            )
            val acq = acquisition(u, ref)
            val botAt = u.instantOrNull("last_bot_active_at")
            val gotSub = firstSub[id] != null || access.kind != AccessKind.NONE || access.periodStart != null
            val commercial = AnalyticsUserCommercial(
                subStatus = status,
                planName = access.planName,
                expiresAt = expires?.toString(),
                daysLeft = access.daysLeft?.takeIf { expires != null && expires > now },
                daysSinceExpiry = expires?.takeIf { it <= now }?.let { ChronoUnit.DAYS.between(it, now).toInt() },
                ltvMinor = ltv,
                paidOrders = paidOrders,
                renewals = renewals,
                avgCheckMinor = if (paidOrders > 0) ltv / paidOrders else 0,
                firstPaidAt = firstPaid?.toString(),
                lastPaidAt = ord?.instantOrNull("last_paid")?.toString(),
                abandonedOrders = ord?.int("abandoned") ?: 0,
                abandonedAmountMinor = ord?.long("abandoned_amount") ?: 0,
                daysToFirstPay = firstPaid?.let { ChronoUnit.DAYS.between(created, it).toInt() },
                source = acq.first,
                referrerName = acq.second,
                referrerHandle = acq.third,
                referralClicks = ref?.int("clicks") ?: 0,
                invitedFriends = ref?.int("invited") ?: 0,
                bonusDays = ref?.int("bonus") ?: 0,
                funnelStage = AnalyticsUsersRules.funnelStage(
                    telegramLinked = u["telegram_id"] != null,
                    botActive = botAt != null,
                    hasSubscription = gotSub,
                    connected = lastSeen != null || lastTraffic != null,
                    paid = paidOrders > 0,
                    renewed = renewals > 0,
                ),
                lastBotActiveAt = botAt?.toString(),
                botBlocked = u["tg_blocked_at"] != null,
                segments = segs,
            )
            val technical = AnalyticsUserTechnical(
                online = lastSeen != null && lastSeen > now.minus(onlineWindow),
                lastSeenAt = lastSeen?.toString(),
                traffic = split,
                trafficAllTime = splitAll,
                torrentSharePct = torrentPct,
                activeDays = tr?.int("active_days") ?: 0,
                periodDays = periodDays,
                client = fetch?.strOrNull("client"),
                os = fetch?.strOrNull("os"),
                lastSubFetchAt = fetch?.instantOrNull("last_fetched_at")?.toString(),
                subFetchCount = fetch?.int("fetch_count") ?: 0,
                devices = dev?.int("devices") ?: 0,
                uniqueIps = ips[id]?.int("n") ?: 0,
                ipLimitRejects = rejects[id]?.int("n") ?: 0,
                ipLimitKicks = kicks[id]?.int("n") ?: 0,
                fingerprintOverlap = fingerprints[id]?.int("n") ?: 0,
                failures = failures[id]?.int("n") ?: 0,
                diagnostics = diagnostics[id]?.int("n") ?: 0,
                lastDiagnosticAt = diagnostics[id]?.instantOrNull("received_at")?.toString(),
                lastDiagnosticProblem = diagnostics[id]?.strOrNull("problem"),
                exitName = exits[id]?.strOrNull("name"),
                protocol = dev?.strOrNull("protocols")?.split('|')?.firstOrNull(),
            )
            val name = u.strOrNull("note")?.takeIf { it.isNotBlank() } ?: u.str("email")
            val plan = access.analyticsPlan()
            Loaded(
                user = AnalyticsUser(
                    id = id, name = name, email = u.str("email"), plan = plan,
                    devices = technical.devices, activeDevices = tr?.int("active_devices") ?: 0,
                    servers = dev?.strOrNull("server_names")?.split('|').orEmpty(),
                    traffic = split, lastSeenAt = lastSeen?.toString(),
                    telegramUsername = u.strOrNull("tg_username"),
                    telegramFirstName = u.strOrNull("tg_first_name"),
                    telegramLastName = u.strOrNull("tg_last_name"),
                    createdAt = created.toString(),
                    online = technical.online,
                    commercial = commercial,
                    technical = technical,
                ),
                email = u.str("email"),
                note = u.strOrNull("note"),
                username = u.strOrNull("tg_username"),
                first = u.strOrNull("tg_first_name"),
                last = u.strOrNull("tg_last_name"),
                plan = plan,
                createdAt = created,
                lastSeenAt = lastSeen,
                lastTrafficAt = lastTraffic,
                nodeIds = dev?.strOrNull("server_ids")?.split('|')?.filter { it.isNotBlank() }?.toSet().orEmpty(),
                commercial = commercial,
                technical = technical,
            )
        }.let { rows -> if (node == null) rows else rows.filter { node in it.nodeIds } }
    }

    internal fun matches(row: Loaded, q: AnalyticsUsersRules.Query, now: Instant): Boolean {
        if (q.q != null && !AnalyticsUsersRules.matchesSearch(q.q, row.user.id, row.email, row.note, row.username, row.first, row.last)) return false
        if (q.plan != null && row.plan != q.plan) return false
        if (q.online == "1" || q.online == "true" || q.online == "online") {
            if (!row.technical.online) return false
        }
        if (q.online == "0" || q.online == "false" || q.online == "offline") {
            if (row.lastSeenAt == null || row.technical.online) return false
        }
        if (q.online == "never") {
            if (row.lastSeenAt != null) return false
        }
        if (q.segment != null && q.segment !in row.commercial.segments) return false
        if (q.subStatus != null && row.commercial.subStatus != q.subStatus) return false
        when (q.payment) {
            "paid" -> if (row.commercial.paidOrders < 1) return false
            "unpaid" -> if (row.commercial.paidOrders > 0) return false
            "abandoned" -> if (row.commercial.abandonedOrders < 1) return false
            "renewed" -> if (row.commercial.renewals < 1) return false
        }
        if (q.source != null && row.commercial.source != q.source) return false
        when (q.activity) {
            "online" -> if (!row.technical.online) return false
            "recent" -> if (row.lastSeenAt == null || row.lastSeenAt < now.minus(Duration.ofDays(7))) return false
            "idle" -> if (row.lastSeenAt != null && row.lastSeenAt >= now.minus(Duration.ofDays(7))) return false
            "never" -> if (row.lastSeenAt != null) return false
        }
        if (q.client != null) {
            val c = (row.technical.client ?: "").lowercase().replace("-", "")
            val os = (row.technical.os ?: "").lowercase()
            val want = q.client
            val ok = when (want) {
                "unknown" -> row.technical.client == null && row.technical.os == null
                "ios", "android", "windows", "macos" -> os == want || (want == "macos" && os == "macos")
                else -> c.contains(want.replace("-", ""))
            }
            if (!ok) return false
        }
        if (q.protocol != null && row.technical.protocol?.lowercase() != q.protocol) return false
        when (q.ipLimit) {
            "ok" -> if (row.technical.ipLimitRejects > 0 || row.technical.ipLimitKicks > 0) return false
            "rejects" -> if (row.technical.ipLimitRejects < 1) return false
            "kicks" -> if (row.technical.ipLimitKicks < 1) return false
            "any" -> if (row.technical.ipLimitRejects < 1 && row.technical.ipLimitKicks < 1) return false
        }
        when (q.torrent) {
            "none" -> if ((row.technical.torrentSharePct ?: 0.0) > 0.0) return false
            "low" -> if ((row.technical.torrentSharePct ?: 0.0) <= 0.0 || (row.technical.torrentSharePct ?: 0.0) >= 20.0) return false
            "high" -> if ((row.technical.torrentSharePct ?: 0.0) < 20.0) return false
        }
        return true
    }

    private fun comparator(q: AnalyticsUsersRules.Query): Comparator<Loaded> {
        val dir = if (q.desc) -1 else 1
        val value: (Loaded) -> Comparable<*> = { r ->
            when (q.sort) {
                "payments" -> r.commercial.paidOrders
                "expires" -> r.commercial.expiresAt ?: ""
                "referrals" -> r.commercial.invitedFriends
                "traffic" -> r.technical.traffic.down + r.technical.traffic.up
                "activeDays" -> r.technical.activeDays
                "ips" -> r.technical.uniqueIps
                "failures" -> r.technical.failures
                "torrent" -> r.technical.torrentSharePct ?: -1.0
                "name", "user" -> r.user.name.lowercase()
                "email" -> r.email.lowercase()
                "plan" -> r.plan
                "devices" -> r.technical.devices
                "allDevices" -> r.user.devices
                "servers" -> r.user.servers.joinToString(",")
                "down" -> r.technical.traffic.down
                "up" -> r.technical.traffic.up
                "torrents" -> r.technical.torrentSharePct ?: -1.0
                "created" -> r.createdAt.toString()
                "lastSeen", "seen" -> r.lastSeenAt?.toString() ?: ""
                "renewals" -> r.commercial.renewals
                else -> r.commercial.ltvMinor
            }
        }
        return Comparator { a, b ->
            val c = compareValues(value(a), value(b))
            if (c != 0) c * dir else a.user.id.compareTo(b.user.id)
        }
    }

    internal fun commercialSummary(rows: List<Loaded>, now: Instant, period: String): AnalyticsCommercialSummary {
        val total = rows.size
        val newSince = when (period) {
            "24h" -> now.minus(Duration.ofHours(24))
            "7d" -> now.minus(Duration.ofDays(7))
            "90d" -> now.minus(Duration.ofDays(90))
            "all" -> Instant.EPOCH
            else -> now.minus(Duration.ofDays(30))
        }
        val paidActive = rows.count { it.commercial.subStatus in setOf("active", "expiring_soon") && it.commercial.paidOrders > 0 }
        val trial = rows.count { it.commercial.subStatus == "trial" }
        val ltv = rows.sumOf { it.commercial.ltvMinor }
        val paidOrders = rows.sumOf { it.commercial.paidOrders }
        return AnalyticsCommercialSummary(
            usersTotal = total,
            usersNew = rows.count { it.createdAt >= newSince },
            paidActive = paidActive,
            paidSharePct = if (total == 0) 0.0 else paidActive * 100.0 / total,
            trialActive = trial,
            ltvMinor = ltv,
            avgCheckMinor = if (paidOrders == 0) 0 else ltv / paidOrders,
            paidOrders = paidOrders,
            churnRisk = rows.count { "churn_risk" in it.commercial.segments },
            hotLeads = rows.count { "hot_lead" in it.commercial.segments },
        )
    }

    internal fun technicalSummary(rows: List<Loaded>): AnalyticsTechnicalSummary {
        val down = rows.sumOf { it.technical.traffic.down }
        val up = rows.sumOf { it.technical.traffic.up }
        val torrent = rows.sumOf { it.technical.traffic.torrentDown + it.technical.traffic.torrentUp }
        val all = down + up
        return AnalyticsTechnicalSummary(
            onlineNow = rows.count { it.technical.online },
            usersTotal = rows.size,
            traffic = TrafficSplit(down, up, rows.sumOf { it.technical.traffic.torrentDown }, rows.sumOf { it.technical.traffic.torrentUp }),
            torrentSharePct = if (all == 0L) 0.0 else torrent * 100.0 / all,
            torrentHeavyUsers = rows.count { (it.technical.torrentSharePct ?: 0.0) >= 20.0 },
            ipLimitUsers = rows.count { it.technical.ipLimitRejects > 0 || it.technical.ipLimitKicks > 0 },
        )
    }

    private fun funnel(sql: Sql, id: String, row: Loaded): List<AnalyticsFunnelStep> {
        val u = sql.one("SELECT created_at, free_period_started_at, last_bot_active_at FROM users WHERE id=?::uuid", id)!!
        val registered = u.instant("created_at")
        val firstSub = sql.one("SELECT min(started_at) AS t FROM subscriptions WHERE user_id=?::uuid", id)?.instantOrNull("t")
        val freeStart = u.instantOrNull("free_period_started_at") ?: registered
        val subAt = listOfNotNull(firstSub, freeStart.takeIf { ctx.live.plans.freeDays > 0 || firstSub == null }).minOrNull()
        val connAt = sql.one(
            """SELECT min(x.t) AS t FROM (
                 SELECT min(s.bucket) AS t FROM traffic_samples s JOIN devices d ON d.id = s.device_id WHERE d.user_id=?::uuid
                 UNION ALL
                 SELECT min(c.started_at) FROM connection_sessions c JOIN devices d ON d.id = c.device_id WHERE d.user_id=?::uuid
                 UNION ALL
                 SELECT min(t.last_seen_at) FROM tunnels t JOIN devices d ON d.id = t.device_id WHERE d.user_id=?::uuid
               ) x""",
            id, id, id,
        )?.instantOrNull("t")
        val firstPay = row.commercial.firstPaidAt
        val renewAt = sql.one(
            "SELECT paid_at FROM orders WHERE user_id=?::uuid AND status='paid' ORDER BY paid_at OFFSET 1 LIMIT 1",
            id,
        )?.instantOrNull("paid_at")
        val botAt = u.instantOrNull("last_bot_active_at")
        fun step(key: String, at: Instant?, done: Boolean) =
            AnalyticsFunnelStep(key, at?.let { notBefore(it, registered) }?.toString(), done && at != null)
        return listOf(
            AnalyticsFunnelStep("registered", registered.toString(), true),
            step("bot", botAt, botAt != null),
            step("subscription", subAt, subAt != null),
            step("connected", connAt, connAt != null),
            step("paid", firstPay?.let { Instant.parse(it) }, firstPay != null),
            step("renewed", renewAt, renewAt != null),
        )
    }

    /** A later step never shows a time before registration. */
    private fun notBefore(at: Instant, registered: Instant) = if (at < registered) registered else at

    private fun communications(sql: Sql, id: String): List<AnalyticsCommRow> {
        val auto = sql.query(
            """SELECT d.sent_at, d.status, r.name FROM auto_message_deliveries d
               JOIN auto_message_rules r ON r.id = d.rule_id
               WHERE d.user_id=?::uuid ORDER BY d.sent_at DESC LIMIT 8""",
            id,
        ).map { AnalyticsCommRow(it.instant("sent_at").toString(), "auto", it.str("name"), it.str("status")) }
        val notices = sql.query(
            "SELECT sent_at, kind FROM telegram_notices WHERE user_id=?::uuid ORDER BY sent_at DESC LIMIT 8",
            id,
        ).map { AnalyticsCommRow(it.instant("sent_at").toString(), "notice", it.str("kind"), "sent") }
        val support = sql.query(
            """SELECT created_at FROM telegram_support_messages WHERE user_id=?::uuid
               ORDER BY created_at DESC LIMIT 8""",
            id,
        ).map { AnalyticsCommRow(it.instant("created_at").toString(), "support", "support", "sent") }
        val web = sql.query(
            "SELECT created_at, subject FROM support_messages WHERE user_id=?::uuid ORDER BY created_at DESC LIMIT 8",
            id,
        ).map { AnalyticsCommRow(it.instant("created_at").toString(), "support", it.str("subject"), "sent") }
        return (auto + notices + support + web).sortedByDescending { it.at }.take(8)
    }

    private fun dayPoints(sql: Sql, id: String, period: String, now: Instant): List<AnalyticsDayPoint> {
        val days = when (period) {
            "24h" -> 1
            "7d" -> 7
            "90d" -> 90
            "all" -> 90
            else -> 30
        }
        val start = now.truncatedTo(ChronoUnit.DAYS).minus((days - 1).toLong(), ChronoUnit.DAYS)
        val rows = sql.query(
            """SELECT date_trunc('day', s.bucket AT TIME ZONE 'UTC') AS b,
                      coalesce(sum(s.rx_bytes),0) AS down, coalesce(sum(s.tx_bytes),0) AS up,
                      coalesce(sum(s.torrent_rx_bytes),0) + coalesce(sum(s.torrent_tx_bytes),0) AS torrent
               FROM traffic_samples s JOIN devices d ON d.id = s.device_id
               WHERE d.user_id=?::uuid AND s.bucket >= ? GROUP BY 1""",
            id, start,
        ).associateBy { (it["b"] as java.sql.Timestamp).toLocalDateTime().toInstant(java.time.ZoneOffset.UTC) }
        return (0 until days).map { i ->
            val ts = start.plus(i.toLong(), ChronoUnit.DAYS)
            val r = rows[ts]
            val down = r?.longOrNull("down") ?: 0
            val up = r?.longOrNull("up") ?: 0
            AnalyticsDayPoint(ts.toString(), down, up, r?.longOrNull("torrent") ?: 0, down + up > 0)
        }
    }

    private fun protocolBreakdown(sql: Sql, id: String, since: Instant): List<AnalyticsNamedCount> {
        val rows = sql.query(
            """SELECT coalesce(t.protocol, 'unknown') AS protocol,
                      coalesce(sum(s.rx_bytes + s.tx_bytes),0) AS bytes
               FROM traffic_samples s
               JOIN devices d ON d.id = s.device_id
               LEFT JOIN tunnels t ON t.device_id = d.id
               WHERE d.user_id=?::uuid AND s.bucket >= ?
               GROUP BY 1 ORDER BY 2 DESC""",
            id, since,
        )
        val total = rows.sumOf { it.long("bytes") }.coerceAtLeast(1)
        return rows.map { AnalyticsNamedCount(it.str("protocol"), it.long("bytes"), it.long("bytes") * 100.0 / total) }
    }

    private fun events(sql: Sql, id: String): List<AnalyticsUserEvent> {
        val fails = sql.query(
            """SELECT received_at, type, reason FROM connection_failures WHERE user_id=?::uuid
               ORDER BY received_at DESC LIMIT 6""",
            id,
        ).map { AnalyticsUserEvent(it.instant("received_at").toString(), "failure", it.strOrNull("reason") ?: it.str("type"), "fail") }
        val diags = sql.query(
            "SELECT received_at, problem, state FROM diagnostics WHERE user_id=?::uuid ORDER BY received_at DESC LIMIT 6",
            id,
        ).map { AnalyticsUserEvent(it.instant("received_at").toString(), "diagnostic", it.strOrNull("problem") ?: it.strOrNull("state") ?: "report", "done") }
        val moves = sql.query(
            """SELECT a.last_moved_at, a.move_reason, v.name FROM user_exit_assignments a
               JOIN vless_keys k ON k.uuid = a.user_uuid
               JOIN servers v ON v.id = a.exit_server_id
               WHERE k.user_id=?::uuid ORDER BY a.last_moved_at DESC LIMIT 6""",
            id,
        ).map { AnalyticsUserEvent(it.instant("last_moved_at").toString(), "balancer", it.str("name"), it.strOrNull("move_reason")) }
        return (fails + diags + moves).sortedByDescending { it.at }.take(8)
    }

    private fun acquisition(u: Row, ref: Row?): Triple<String, String?, String?> {
        if (u["referred_by"] != null) {
            val handle = ref?.strOrNull("ref_user")
            val name = ref?.strOrNull("ref_note")?.takeIf { it.isNotBlank() }
                ?: listOfNotNull(ref?.strOrNull("ref_first")).joinToString(" ").ifBlank { null }
                ?: ref?.strOrNull("ref_email")
            return Triple("referral", name, handle)
        }
        val start = u.strOrNull("tg_start_ref")
        if (start != null && start.isNotBlank() && !start.startsWith("ref_")) return Triple("ads", start, null)
        if (u["telegram_id"] != null) return Triple("telegram", null, null)
        return Triple("web", null, null)
    }

    internal fun idList(ids: List<String>) = ids.joinToString(",")

    private fun split(r: Row?) = if (r == null) TrafficSplit() else TrafficSplit(
        r.longOrNull("down") ?: 0, r.longOrNull("up") ?: 0, r.longOrNull("tdown") ?: 0, r.longOrNull("tup") ?: 0,
    )

    private fun torrentShare(s: TrafficSplit): Double? {
        val all = s.down + s.up
        return if (all == 0L) null else (s.torrentDown + s.torrentUp) * 100.0 / all
    }

    internal fun periodStart(period: String, now: Instant): Instant = when (period) {
        "24h" -> now.truncatedTo(ChronoUnit.HOURS).minus(23, ChronoUnit.HOURS)
        "7d" -> now.truncatedTo(ChronoUnit.DAYS).minus(6, ChronoUnit.DAYS)
        "30d" -> now.truncatedTo(ChronoUnit.DAYS).minus(29, ChronoUnit.DAYS)
        "90d" -> now.truncatedTo(ChronoUnit.DAYS).minus(89, ChronoUnit.DAYS)
        "all" -> Instant.EPOCH
        else -> throw badRequest("Unknown period")
    }

    private fun periodDays(since: Instant, now: Instant): Int =
        (ChronoUnit.DAYS.between(since.truncatedTo(ChronoUnit.DAYS), now.truncatedTo(ChronoUnit.DAYS)) + 1).toInt().coerceAtLeast(1)
}
