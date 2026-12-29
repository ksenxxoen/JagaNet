package dev.jaganet.server.services

import java.time.Duration
import java.time.Instant

/** Query, segments, filters and sorts of the users analytics. Pure, so tests cover them without the database. */
object AnalyticsUsersRules {
    val MODES = setOf("commercial", "technical")
    val SEGMENTS = setOf("vip", "loyal", "churn_risk", "hot_lead", "abuse", "new")
    val SUB_STATUSES = setOf("active", "trial", "expiring_soon", "expired", "free", "none")
    val PAYMENTS = setOf("paid", "unpaid", "abandoned", "renewed")
    val SOURCES = setOf("referral", "telegram", "web", "ads")
    val ACTIVITIES = setOf("online", "recent", "idle", "never")
    val CLIENTS = setOf("happ", "v2rayn", "v2rayng", "clash", "hiddify", "v2raytun", "singbox", "ios", "android", "windows", "macos", "unknown")
    val PROTOCOLS = setOf("vless", "amneziawg", "wireguard")
    val IP_LIMITS = setOf("ok", "rejects", "kicks", "any")
    val TORRENTS = setOf("none", "low", "high")
    val SORTS = setOf(
        "ltv", "payments", "expires", "referrals", "traffic", "activeDays", "ips", "failures", "torrent",
        "name", "created", "lastSeen", "renewals",
        "user", "email", "plan", "devices", "allDevices", "servers", "down", "up", "torrents", "seen",
    )
    val PLANS = setOf("pro", "test", "free")
    val ONLINE = setOf("online", "offline", "never")

    data class Query(
        val period: String,
        val q: String?,
        val mode: String,
        val plan: String?,
        val online: String?,
        val node: String?,
        val sort: String,
        val desc: Boolean,
        val segment: String?,
        val subStatus: String?,
        val payment: String?,
        val source: String?,
        val activity: String?,
        val client: String?,
        val protocol: String?,
        val ipLimit: String?,
        val torrent: String?,
        val page: Int,
        val pageSize: Int,
        val paged: Boolean,
    )

    data class Facts(
        val createdAt: Instant,
        val now: Instant,
        val ltvMinor: Long,
        val paidOrders: Int,
        val renewals: Int,
        val subStatus: String,
        val paidActive: Boolean,
        val expiresAt: Instant?,
        val lastSeenAt: Instant?,
        val lastTrafficAt: Instant?,
        val torrentSharePct: Double?,
        val ipLimitRejects: Int,
        val ipLimitKicks: Int,
        val fingerprintOverlap: Int,
        val abandonedOrders: Int,
        val registeredDays: Long,
        val tenureDays: Long,
    )

    fun parse(
        period: String?,
        q: String?,
        mode: String?,
        plan: String?,
        online: String?,
        node: String?,
        sort: String?,
        segment: String?,
        subStatus: String?,
        payment: String?,
        source: String?,
        activity: String?,
        client: String?,
        protocol: String?,
        ipLimit: String?,
        torrent: String?,
        page: String?,
        pageSize: String?,
        limit: String?,
        offset: String?,
    ): Query {
        val p = period ?: "7d"
        if (p !in setOf("24h", "7d", "30d", "90d", "all")) throw IllegalArgumentException("Unknown period")
        val m = mode?.lowercase()?.takeIf { it in MODES } ?: "commercial"
        val defaultSort = when {
            mode == null -> "traffic"
            m == "technical" -> "traffic"
            else -> "ltv"
        }
        val rawSort = sort?.trim().orEmpty()
        val desc = rawSort.isEmpty() || rawSort.startsWith("-")
        val sortKey = rawSort.removePrefix("-").ifEmpty { defaultSort }
        if (sortKey !in SORTS) throw IllegalArgumentException("Unknown sort")
        val planKey = plan?.trim()?.takeIf { it.isNotEmpty() && it != "all" }
        if (planKey != null && planKey !in PLANS) throw IllegalArgumentException("Unknown plan")
        val onlineKey = online?.trim()?.takeIf { it.isNotEmpty() && it != "all" }
        if (onlineKey != null && onlineKey !in ONLINE) throw IllegalArgumentException("Unknown activity")
        val size = (pageSize ?: limit)?.toIntOrNull()?.coerceIn(1, 500) ?: if (page == null && offset == null) 500 else 10
        val pg = when {
            page != null -> page.toIntOrNull()?.coerceAtLeast(1) ?: 1
            offset != null -> ((offset.toIntOrNull() ?: 0) / size) + 1
            else -> 1
        }
        return Query(
            period = p,
            q = q?.trim()?.takeIf { it.isNotEmpty() },
            mode = m,
            plan = planKey,
            online = onlineKey,
            node = node?.takeIf { it.isNotBlank() && it != "all" },
            sort = sortKey,
            desc = desc,
            segment = segment?.takeIf { it in SEGMENTS },
            subStatus = subStatus?.takeIf { it in SUB_STATUSES },
            payment = payment?.takeIf { it in PAYMENTS },
            source = source?.takeIf { it in SOURCES },
            activity = activity?.takeIf { it in ACTIVITIES },
            client = client?.lowercase()?.takeIf { it in CLIENTS },
            protocol = protocol?.lowercase()?.takeIf { it in PROTOCOLS },
            ipLimit = ipLimit?.takeIf { it in IP_LIMITS },
            torrent = torrent?.takeIf { it in TORRENTS },
            page = pg,
            pageSize = size,
            paged = page != null || pageSize != null || limit != null || offset != null,
        )
    }

    fun parseClient(userAgent: String?): Pair<String?, String?> {
        val ua = userAgent?.trim().orEmpty()
        if (ua.isEmpty()) return null to null
        val low = ua.lowercase()
        val client = when {
            low.startsWith("happ/") || low == "happ" || "happ" in low -> "Happ"
            "v2rayng" in low -> "v2rayNG"
            "v2rayn" in low -> "v2rayN"
            "v2raytun" in low -> "v2RayTun"
            "hiddify" in low -> "Hiddify"
            "clash" in low || "mihomo" in low || "flclash" in low -> "Clash"
            "sing-box" in low || "sfa/" in low || "sfi/" in low || "sfm/" in low -> "sing-box"
            else -> null
        }
        val os = when {
            "android" in low -> "Android"
            "iphone" in low || "ipad" in low || "ios" in low -> "iOS"
            "mac os" in low || "macos" in low || "macintosh" in low -> "macOS"
            "windows" in low -> "Windows"
            "linux" in low -> "Linux"
            else -> null
        }
        return client to os
    }

    fun subStatus(
        now: Instant,
        expiresAt: Instant?,
        source: String?,
        paidOrders: Int,
        hadSubscription: Boolean,
    ): String {
        if (!hadSubscription && expiresAt == null) return "none"
        val exp = expiresAt
        val active = exp != null && exp > now
        val trialSource = source in setOf("test", "referral", "dev")
        return when {
            active && exp!! <= now.plus(Duration.ofDays(3)) -> "expiring_soon"
            active && (trialSource && paidOrders == 0) -> "trial"
            active && paidOrders == 0 && source != null && source !in setOf("web", "telegram", "app", "apple", "google") -> "trial"
            active -> "active"
            hadSubscription && paidOrders == 0 -> "free"
            hadSubscription -> "expired"
            else -> "none"
        }
    }

    /** Status from current access, not from a cancelled or expired subscription row. */
    fun subStatusOf(access: CurrentAccess, now: Instant, paidOrders: Int): String {
        val until = access.accessUntil
        return when (access.kind) {
            AccessKind.PAID -> when {
                until != null && until <= now.plus(Duration.ofDays(3)) -> "expiring_soon"
                else -> "active"
            }
            AccessKind.FREE_PERIOD -> if (until != null) "trial" else "free"
            AccessKind.NONE -> when {
                paidOrders > 0 -> "expired"
                access.hadSubscription -> "free"
                access.entitlement.freeEnded -> "free"
                else -> "none"
            }
        }
    }

    fun funnelStage(
        telegramLinked: Boolean,
        botActive: Boolean,
        hasSubscription: Boolean,
        connected: Boolean,
        paid: Boolean,
        renewed: Boolean,
    ): String = when {
        renewed -> "renewed"
        paid -> "paid"
        connected -> "connected"
        hasSubscription -> "subscription"
        botActive || telegramLinked -> "bot"
        else -> "registered"
    }

    fun segments(f: Facts): List<String> {
        val out = mutableListOf<String>()
        if (f.ltvMinor >= 150_000 || f.renewals >= 3) out += "vip"
        if (f.paidActive && (f.renewals >= 1 || f.tenureDays >= 90)) out += "loyal"
        val idle5 = f.lastTrafficAt == null || f.lastTrafficAt < f.now.minus(Duration.ofDays(5))
        val expiring = f.expiresAt != null && f.expiresAt > f.now && f.expiresAt <= f.now.plus(Duration.ofDays(3))
        if (f.paidActive && (idle5 || expiring)) out += "churn_risk"
        val recentUse = f.lastSeenAt != null && f.lastSeenAt > f.now.minus(Duration.ofDays(7))
        if (f.subStatus in setOf("expired", "trial", "none", "free", "expiring_soon") && (recentUse || f.abandonedOrders > 0) && !f.paidActive) {
            out += "hot_lead"
        }
        if ((f.torrentSharePct ?: 0.0) >= 20.0 || f.ipLimitRejects > 0 || f.ipLimitKicks > 0 || f.fingerprintOverlap > 0) out += "abuse"
        if (f.registeredDays <= 7) out += "new"
        return out
    }

    fun matchesSearch(q: String, id: String, email: String, note: String?, username: String?, first: String?, last: String?): Boolean {
        val n = q.lowercase().removePrefix("@")
        return id.lowercase().contains(n) ||
            email.lowercase().contains(n) ||
            (note?.lowercase()?.contains(n) == true) ||
            (username?.lowercase()?.contains(n) == true) ||
            (first?.lowercase()?.contains(n) == true) ||
            (last?.lowercase()?.contains(n) == true)
    }
}
