package dev.jaganet.server.services

import dev.jaganet.api.BillingSource
import dev.jaganet.api.Entitlement
import dev.jaganet.api.MeRes
import dev.jaganet.api.Payment
import dev.jaganet.api.PaymentStatus
import dev.jaganet.api.PlanId
import dev.jaganet.api.Usage
import dev.jaganet.server.Ctx
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

fun monthStart(t: Instant): Instant = t.atZone(ZoneOffset.UTC).withDayOfMonth(1).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC)

fun sourceOf(s: String) = BillingSource.valueOf(s.uppercase())

/** Devices the owner may connect (test phones, laptops…). */
private const val OWNER_DEVICES = 20

/** Counted devices: not removed, not a service row, not the VPN key. */
const val COUNTED_DEVICE = "d.removed_at IS NULL AND d.service IS NULL AND d.kind = 'device'"

/** What the user has right now. Built on [Entitlements.entitlement]. */
enum class AccessKind { PAID, FREE_PERIOD, NONE }

/**
 * Current access of one user: paid time, the free period, or none.
 * Cancelled, expired and refunded rows never count; they stay in history only.
 */
data class CurrentAccess(
    val kind: AccessKind,
    val planName: String?,
    val periodStart: Instant?,
    val accessUntil: Instant?,
    val daysLeft: Int?,
    val entitlement: Entitlement,
    val source: BillingSource? = null,
    val owner: Boolean = false,
    val hadSubscription: Boolean = false,
) {
    /** Admin list/card state: owner, active, free (free period), free_ended, expired. */
    fun adminState(): String = when {
        owner -> "owner"
        kind == AccessKind.PAID -> "active"
        kind == AccessKind.FREE_PERIOD -> "free"
        hadSubscription -> "expired"
        entitlement.freeEnded -> "free_ended"
        else -> "free_ended"
    }

    /** Analytics plan filter: pro, test (admin / gift time), free. */
    fun analyticsPlan(): String = when {
        kind == AccessKind.PAID && source == BillingSource.TEST -> "test"
        kind == AccessKind.PAID -> "pro"
        else -> "free"
    }
}

fun daysLeftUntil(until: Instant?, now: Instant): Int? {
    if (until == null) return null
    if (until <= now) return 0
    val hours = ChronoUnit.HOURS.between(now, until)
    return if (hours <= 0) 1 else ((hours + 23) / 24).toInt()
}

class Entitlements(private val ctx: Ctx) {
    fun entitlement(sql: Sql, userId: String): Entitlement {
        val p = ctx.live.plans
        // The owner always has Pro: no payment, no end date, no data limit.
        if (sql.one("SELECT role FROM users WHERE id=?::uuid", userId)?.str("role") == "owner") {
            return Entitlement(PlanId.PRO, deviceLimit = maxOf(p.proDeviceLimit, OWNER_DEVICES), monthlyDataLimitBytes = null)
        }
        // Paid subscriptions first; referral time stacks after paid time. Each purchase keeps
        // the terms it was bought with; older rows without them get the Pro defaults.
        val sub = sql.one(
            """SELECT * FROM subscriptions
                WHERE user_id=?::uuid AND status='active' AND started_at <= ? AND expires_at > ?
                ORDER BY (source='referral'), expires_at DESC LIMIT 1""",
            userId, ctx.now(), ctx.now(),
        ) ?: return free(sql, userId)
        val last = sql.one("SELECT max(expires_at) AS e FROM subscriptions WHERE user_id=?::uuid AND status='active'", userId)?.instantOrNull("e")
        val source = sourceOf(sub.str("source"))
        return Entitlement(
            plan = PlanId.PRO,
            tariffName = if (source == BillingSource.REFERRAL) null else sub.strOrNull("tariff_name") ?: "Pro",
            source = source,
            expiresAt = (last ?: sub.instant("expires_at")).toString(),
            autoRenew = false,
            deviceLimit = sub.longOrNull("device_limit")?.toInt() ?: p.proDeviceLimit,
            monthlyDataLimitBytes = sub.longOrNull("monthly_bytes"),
            paidUntil = paidUntil(sql, userId)?.toString(),
        )
    }

    /**
     * End of bought time that has not ended yet. Gifts (`test`), invite rewards and admin grants
     * do not count: a purchase starts now or after this instant, never after a gift.
     */
    fun paidUntil(sql: Sql, userId: String, now: Instant = ctx.now()): Instant? =
        sql.one(
            """SELECT max(expires_at) AS e FROM subscriptions
                WHERE user_id=?::uuid AND status='active' AND source NOT IN ('referral','test') AND expires_at > ?""",
            userId, now,
        )?.instantOrNull("e")

    /** Start and end of a purchase of [terms] if it were paid now. */
    fun nextPaidPeriod(sql: Sql, userId: String, terms: Terms, now: Instant = ctx.now()): Pair<Instant, Instant> {
        val start = maxOf(now, paidUntil(sql, userId, now) ?: now)
        return start to terms.end(start)
    }

    /**
     * Current access for every surface that shows plan, status, until-date or days left.
     * Uses [entitlement]: a running active subscription, else the free period from
     * `COALESCE(free_period_started_at, created_at)`.
     */
    fun currentAccess(sql: Sql, userId: String): CurrentAccess {
        val now = ctx.now()
        val u = sql.one(
            "SELECT role, created_at, free_period_started_at FROM users WHERE id=?::uuid",
            userId,
        )
        val owner = u?.str("role") == "owner"
        val e = entitlement(sql, userId)
        val hadSub = sql.one("SELECT 1 AS one FROM subscriptions WHERE user_id=?::uuid", userId) != null
        if (owner) {
            return CurrentAccess(AccessKind.PAID, "Pro", null, null, null, e, owner = true, hadSubscription = hadSub)
        }
        if (e.plan == PlanId.PRO) {
            val until = e.expiresAt?.let { Instant.parse(it) }
            val name = e.tariffName ?: "Pro"
            return CurrentAccess(
                AccessKind.PAID, name, paidPeriodStart(sql, userId, now), until, daysLeftUntil(until, now),
                e, e.source, hadSubscription = hadSub,
            )
        }
        val freeStart = freePeriodStart(u)
        if (!e.freeEnded) {
            val until = e.expiresAt?.let { Instant.parse(it) }
            return CurrentAccess(
                AccessKind.FREE_PERIOD, null, freeStart, until, daysLeftUntil(until, now),
                e, hadSubscription = hadSub,
            )
        }
        val ended = e.expiresAt?.let { Instant.parse(it) }
        return CurrentAccess(AccessKind.NONE, null, null, ended, 0, e, hadSubscription = hadSub)
    }

    /** Free-period start: the dedicated column, else registration (rows from before V41). */
    fun freePeriodStart(sql: Sql, userId: String): Instant? =
        sql.one("SELECT created_at, free_period_started_at FROM users WHERE id=?::uuid", userId)?.let(::freePeriodStart)

    private fun freePeriodStart(u: Row?): Instant? =
        u?.instantOrNull("free_period_started_at") ?: u?.instantOrNull("created_at")

    /**
     * When the current paid access started: the start of the subscription running now,
     * followed back through subscriptions that ran into it without a gap.
     */
    fun paidPeriodStart(sql: Sql, userId: String, now: Instant = ctx.now()): Instant? {
        val subs = sql.query(
            "SELECT started_at, expires_at FROM subscriptions WHERE user_id=?::uuid AND status='active' ORDER BY started_at",
            userId,
        ).map { it.instant("started_at") to it.instant("expires_at") }
        var start = subs.filter { it.first <= now && it.second > now }.minOfOrNull { it.first } ?: return null
        while (true) {
            val earlier = subs.filter { it.first < start && it.second >= start }.minOfOrNull { it.first } ?: return start
            start = earlier
        }
    }

    /** Free: from [free_period_started_at] (else [created_at]) for [Plans.freeDays] days (0 = for ever). */
    private fun free(sql: Sql, userId: String): Entitlement {
        val p = ctx.live.plans
        val start = freePeriodStart(sql, userId)
        val ends = if (p.freeDays > 0) start?.plus(Duration.ofDays(p.freeDays.toLong())) else null
        return Entitlement(
            PlanId.FREE, expiresAt = ends?.toString(), deviceLimit = p.freeDeviceLimit,
            monthlyDataLimitBytes = p.freeMonthlyBytes.takeIf { it > 0 },
            speedLimitMbps = p.freeSpeedMbps.takeIf { it > 0 },
            freeEnded = ends != null && ends <= ctx.now(),
            paidUntil = paidUntil(sql, userId)?.toString(),
        )
    }

    fun monthlyUsageBytes(sql: Sql, userId: String): Long = sql.one(
        """SELECT coalesce(sum(t.rx_bytes + t.tx_bytes), 0)::bigint AS total
             FROM traffic_samples t JOIN devices d ON d.id = t.device_id
            WHERE d.user_id=?::uuid AND t.bucket >= ?""",
        userId, monthStart(ctx.now()),
    )!!.long("total")

    /** Devices with a tunnel that count against the plan: the VLESS key (kind vless_bonus, issue #33) does not. */
    fun activeTunnelCount(sql: Sql, userId: String, exceptDeviceId: String? = null): Int = sql.one(
        """SELECT count(*)::int AS n FROM tunnels t JOIN devices d ON d.id=t.device_id
            WHERE d.user_id=?::uuid AND d.removed_at IS NULL AND d.kind = 'device' AND (?::uuid IS NULL OR d.id <> ?::uuid)""",
        userId, exceptDeviceId, exceptDeviceId,
    )!!.int("n")

    suspend fun me(p: Principal): MeRes = ctx.db.run { sql ->
        MeRes(
            user = p.user,
            entitlement = entitlement(sql, p.user.id),
            usage = Usage(monthStart(ctx.now()).toString(), monthlyUsageBytes(sql, p.user.id), activeTunnelCount(sql, p.user.id)),
        )
    }

    suspend fun payments(p: Principal): List<Payment> = ctx.db.run { sql ->
        sql.query("SELECT * FROM subscriptions WHERE user_id=?::uuid ORDER BY started_at DESC LIMIT 50", p.user.id).map { r ->
            val status = PaymentStatus.valueOf(r.str("status").uppercase())
            Payment(
                id = r.str("id"),
                productId = r.str("product_id"),
                source = sourceOf(r.str("source")),
                startedAt = r.instant("started_at").toString(),
                expiresAt = r.instant("expires_at").toString(),
                status = if (status == PaymentStatus.ACTIVE && r.instant("expires_at") <= ctx.now()) PaymentStatus.EXPIRED else status,
                tariffName = r.strOrNull("tariff_name") ?: "Pro".takeIf { r.str("source") != "referral" },
            )
        }
    }
}
