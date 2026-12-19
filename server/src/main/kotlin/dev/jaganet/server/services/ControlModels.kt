package dev.jaganet.server.services

import dev.jaganet.api.MoneyAmount
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * The admin panel's user, payment and service control (issue #39): what /v1/admin/control/…,
 * /v1/admin/users… and /v1/admin/payments… send and take. Only the website's admin pages use
 * these, so they live with the server, not in the shared models of the apps.
 */

/** One user in the search list. [state]: owner, active, free, free_ended, expired; [blocked] on top of it. */
@Serializable
data class CtlUserRow(
    val id: String,
    val email: String,
    val telegramId: Long? = null,
    val telegramUsername: String? = null,
    val role: String,
    val createdAt: String,
    val state: String,
    val tariffName: String? = null,
    /** Access ends (any active subscription: paid, gift, invite reward, admin grant); null = no end. */
    val accessUntil: String? = null,
    /** Paid time ends (bought subscriptions only); null when nothing was bought or it is over. */
    val paidUntil: String? = null,
    val blocked: Boolean = false,
    val devices: Int = 0,
    val online: Boolean = false,
    /** Devices and keys seen in the last 24 hours. */
    val devicesActive24h: Int = 0,
    /** Different client addresses in the last 24 hours, over all devices and keys. */
    val ips24h: Int = 0,
    /**
     * Different client addresses of this user's devices that are online now.
     * 0 on rows that are not part of the dashboard's online list.
     */
    val ipsNow: Int = 0,
    /** More addresses than the sharing threshold: maybe the subscription is shared. */
    val sharing: Boolean = false,
    val note: String? = null,
    /** What the search matched: email, telegram, uuid, token, ip, id, note. */
    val matched: String? = null,
    /** Latest paid order time; null when the user has no paid order. */
    val lastPaidAt: String? = null,
    /** Sum of paid orders in minor units. */
    val totalPaid: Long = 0,
    /** Traffic in the last 30 days, bytes. */
    val traffic30d: Long = 0,
    /** Latest tunnel activity; null when the user has never connected. */
    val lastSeenAt: String? = null,
)

@Serializable
data class CtlUsersRes(
    val users: List<CtlUserRow>,
    val sharingThreshold: Int,
    val telegramUsernames: Boolean,
    /** How many users match the query (all pages). */
    val total: Int,
    /** 1-based page that [users] came from. */
    val page: Int,
    val pageSize: Int,
    /** 0-based index of the first row of this page. */
    val offset: Int,
    /** Calendar-day registration counts in [ADMIN_DAY_OFFSET], independent of the current filter. */
    val registeredToday: Int = 0,
    val registeredYesterday: Int = 0,
    val registered7d: Int = 0,
    val registered30d: Int = 0,
)

/** Allowlisted sort keys for GET /admin/users. */
val CTL_USER_SORT_KEYS = setOf(
    "createdAt", "email", "lastPaidAt", "totalPaid", "accessUntil", "paidUntil",
    "state", "tariffName", "devices", "devicesActive24h", "ips24h", "traffic30d", "lastSeenAt",
)

fun ctlUsersSort(sort: String?, dir: String?): Pair<String, Boolean> {
    val key = sort?.takeIf { it in CTL_USER_SORT_KEYS } ?: "createdAt"
    val desc = when (dir?.lowercase()) {
        "asc" -> false
        "desc" -> true
        else -> key == "createdAt"
    }
    return key to desc
}

const val CTL_USERS_PAGE_SIZE = 50
const val CTL_USERS_PAGE_SIZE_MAX = 100

/** page/offset/limit from the query string: offset wins over page; bad values fall back to page 1 of 50. */
fun ctlUsersPage(page: String?, offset: String?, limit: String?): Triple<Int, Int, Int> {
    val pageSize = limit?.toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(CTL_USERS_PAGE_SIZE_MAX) ?: CTL_USERS_PAGE_SIZE
    val off = offset?.toIntOrNull()?.takeIf { it >= 0 }
        ?: (((page?.toIntOrNull() ?: 1).coerceAtLeast(1) - 1) * pageSize)
    return Triple(off / pageSize + 1, pageSize, off)
}

@Serializable
data class CtlSubscription(
    val id: String,
    val source: String,
    /** order, admin, gift, test, referral, store (App Store / Google Play), other. */
    val kind: String,
    val tariffName: String? = null,
    val startedAt: String,
    val expiresAt: String,
    /** active, expired, cancelled, refunded, upcoming (starts later). */
    val status: String,
    val deviceLimit: Int? = null,
    val monthlyBytes: Long? = null,
    val renewal: Boolean = false,
    val amount: MoneyAmount? = null,
)

@Serializable
data class CtlPayment(
    val id: String,
    val createdAt: String,
    val paidAt: String? = null,
    val userId: String,
    val email: String,
    /** The tariff bought, as it was when ordered. */
    val product: String,
    val amount: MoneyAmount,
    /** web, telegram, app. */
    val channel: String,
    /** The payment service (test, …). */
    val provider: String,
    /** pending, paid, cancelled. */
    val status: String,
    val externalId: String? = null,
    /** The provider's own status (Platega: CONFIRMED, CANCELED, CHARGEBACKED, PARTIALLY_REFUNDED, DISPUTED, AMOUNT_MISMATCH, CREATE_FAILED). */
    val providerStatus: String? = null,
)

@Serializable
data class CtlTotals(
    val revenueToday: List<MoneyAmount>,
    val revenueWeek: List<MoneyAmount>,
    val revenueMonth: List<MoneyAmount>,
    /** Over the filter's period. */
    val revenue: List<MoneyAmount>,
    val paidCount: Int,
    val pendingCount: Int,
    val cancelledCount: Int,
    /** Users whose first paid order is in the period. */
    val newPayers: Int,
)

@Serializable
data class CtlPaymentsRes(val payments: List<CtlPayment>, val totals: CtlTotals, val truncated: Boolean = false)

@Serializable
data class CtlIp(
    val ip: String,
    val lastSeen: String,
    val deviceId: String? = null,
    val serverId: String? = null,
    /** The node's name when [serverId] is known; null for an old row or a missing node. */
    val serverName: String? = null,
    /** True when this address was refused because the concurrent-IP cap was already full. */
    val rejected: Boolean = false,
    /** True when the admin reset this address and it is still being dropped. */
    val kicked: Boolean = false,
)

@Serializable
data class CtlDevice(
    val id: String,
    val name: String,
    /** device (a Boop app), key (a key for other apps), vless (the VLESS key outside the limit). */
    val kind: String,
    val platform: String,
    val createdAt: String,
    val protocol: String? = null,
    val serverId: String? = null,
    val serverName: String? = null,
    val address: String? = null,
    /** Last handshake (AmneziaWG) or the last time its counters moved (VLESS). */
    val lastSeenAt: String? = null,
    val online: Boolean = false,
    val lastIp: String? = null,
    val lastIpAt: String? = null,
    val ips24h: List<CtlIp> = emptyList(),
    /** Client addresses still inside the IP-cap activity window on this key (IP, node, last seen). */
    val activeConnections: List<CtlIp> = emptyList(),
    val traffic24h: Long = 0,
    val trafficTotal: Long = 0,
    /** The VLESS key's UUID (its credential on the nodes). */
    val uuid: String? = null,
    /** The start of the key link's token; the whole token is never shown. */
    val tokenHint: String? = null,
    val rekeyPending: Boolean = false,
    /** Off its node: the user is blocked or has no access. */
    val suspended: Boolean = false,
    /** Override for the concurrent-IP cap: null = the plan, 0 = no cap, 1..100 = that many. */
    val ipLimit: Int? = null,
    /** The cap that applies now; null means no cap. */
    val ipLimitEffective: Int? = null,
    /** The plan's cap used when [ipLimit] is null. */
    val ipLimitDefault: Int = 0,
    /** Addresses refused while the cap was full, still inside the activity window. */
    val rejectedConnections: List<CtlIp> = emptyList(),
)

@Serializable
data class CtlReferrer(val id: String, val email: String, val link: String? = null)

@Serializable
data class CtlAudit(
    val id: Long,
    val at: String,
    val adminEmail: String,
    val userId: String? = null,
    val userEmail: String? = null,
    val action: String,
    val details: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class CtlTariff(val id: String, val name: String, val status: String)

@Serializable
data class CtlUserCard(
    val user: CtlUserRow,
    val lang: String? = null,
    /** When the current subscription (or run of back-to-back ones) started. */
    val startedAt: String? = null,
    val deviceLimit: Int,
    val monthlyBytes: Long? = null,
    val usageThisMonth: Long = 0,
    val blockedAt: String? = null,
    val blockedReason: String? = null,
    val subscriptions: List<CtlSubscription>,
    val payments: List<CtlPayment>,
    val devices: List<CtlDevice>,
    /** Addresses over all devices in 24 hours. */
    val ips24h: List<CtlIp>,
    /** Devices and keys seen in 24 hours. */
    val devicesActive24h: Int,
    val sharingThreshold: Int,
    val ipLimitMode: String = IP_LIMIT_MODE_OBSERVE,
    val ipLimitWindowSeconds: Int = DEFAULT_IP_LIMIT_WINDOW_SECONDS,
    /** Who invited them; null until invites are tied to users (issue #40) or when nobody did. */
    val referrer: CtlReferrer? = null,
    val referrals: Int = 0,
    val audit: List<CtlAudit>,
    /** Tariffs for "change plan" and "grant a period". */
    val tariffs: List<CtlTariff>,
)

@Serializable
data class CtlServer(
    val id: String,
    val name: String,
    val countryCode: String,
    val protocols: List<String>,
    /** online, offline, waiting, disabled (as on the Nodes tab). */
    val state: String,
    val remote: Boolean,
    val peers: Int,
    val maxPeers: Int,
    val online: Int,
    val traffic24h: Long,
    val lastReportAt: String? = null,
    /** The agent's version from its report; null for agents from before issue #39. */
    val agentVersion: String? = null,
    val cpu: Double? = null,
    val rxBps: Long? = null,
    val txBps: Long? = null,
)

@Serializable
data class CtlDashboard(
    val usersTotal: Int,
    /** With Pro access now (paid, gift, invite reward or admin grant); the owner not counted. */
    val usersActive: Int,
    /**
     * Different client addresses of devices online now (a tunnel seen within 3 minutes).
     * The owner, blocked users, node addresses and addresses older than 15 minutes are left out.
     */
    val uniqueIpsNow: Int,
    /** Online users counted in [uniqueIpsNow]: not the owner, not blocked. */
    val uniqueIpsUsers: Int,
    val usersBlocked: Int,
    val newUsers24h: Int,
    val newUsers7d: Int,
    /** Calendar-day registration counts in [ADMIN_DAY_OFFSET]. */
    val newUsersToday: Int = 0,
    val newUsersYesterday: Int = 0,
    val newUsers30d: Int = 0,
    val onlineDevices: Int,
    val onlineUsers: Int,
    val servers: List<CtlServer>,
    val revenueToday: List<MoneyAmount>,
    val revenueWeek: List<MoneyAmount>,
    val revenueMonth: List<MoneyAmount>,
    val paidOrdersMonth: Int,
    val newPayersMonth: Int,
    val sharingThreshold: Int,
    val ipLimitMode: String = IP_LIMIT_MODE_OBSERVE,
    val ipLimitWindowSeconds: Int = DEFAULT_IP_LIMIT_WINDOW_SECONDS,
    /** Users over the sharing threshold in the last 24 hours, most addresses first. */
    val sharing: List<CtlUserRow>,
    /** Online users (not the owner, not blocked), most client addresses now first. [CtlUserRow.ipsNow] is that count. */
    val onlineIps: List<CtlUserRow>,
)

@Serializable
data class CtlAuditRes(val entries: List<CtlAudit>)

@Serializable
data class CtlUserDay(val day: String, val registrations: Int, val firstPayments: Int)

@Serializable
data class CtlUserFunnel(
    val registered: Int,
    val connected: Int,
    val paid: Int,
    /** Median seconds from sign-up to the first paid order; null when nobody has paid. */
    val medianSecondsToPay: Long? = null,
    /** Average seconds from sign-up to the first paid order; null when nobody has paid. */
    val avgSecondsToPay: Long? = null,
)

@Serializable
data class CtlUserSources(val telegram: Int, val email: Int, val referral: Int)

@Serializable
data class CtlUserLinkPerf(
    val key: String,
    val name: String,
    val registrations: Int,
    val connected: Int,
    val paid: Int,
    val revenue: List<MoneyAmount> = emptyList(),
)

@Serializable
data class CtlUserAnalytics(
    val zone: String = ADMIN_DAY_OFFSET,
    val period: String = "30d",
    val registeredToday: Int,
    val registeredYesterday: Int,
    val registered7d: Int,
    val registered30d: Int,
    val registered90d: Int = 0,
    /** Sign-ups in the selected period. */
    val registeredPeriod: Int = 0,
    /** Sign-ups in the same-length window immediately before the selected period. */
    val registeredPrevious: Int = 0,
    /** Percent change of [registeredPeriod] against [registeredPrevious]; null when the previous window is empty. */
    val periodDeltaPct: Int? = null,
    /** Percent change of today against yesterday; null when yesterday is empty. */
    val todayDeltaPct: Int? = null,
    val days: List<CtlUserDay>,
    val funnel: CtlUserFunnel,
    val expiring1d: Int,
    val expiring3d: Int,
    val expiring7d: Int,
    /** Paid access ended in the last 30 days and was not renewed. */
    val churned30d: Int,
    val neverConnected: Int,
    val pendingOrders: Int,
    val sources: CtlUserSources,
    val links: List<CtlUserLinkPerf> = emptyList(),
)

@Serializable
data class CtlSettings(
    val sharingThreshold: Int = DEFAULT_SHARING_THRESHOLD,
    /** off (no tracking of refusals), observe (record only), enforce (drop new IPs on the nodes). Default observe. */
    val ipLimitMode: String = IP_LIMIT_MODE_OBSERVE,
    /** How long an IP stays "active" after it was last seen, in seconds. Default 120. */
    val ipLimitWindowSeconds: Int = DEFAULT_IP_LIMIT_WINDOW_SECONDS,
)

const val DEFAULT_SHARING_THRESHOLD = 5

/* Requests */

@Serializable data class CtlDaysReq(val days: Int, val tariffId: String? = null, val comment: String? = null)
@Serializable data class CtlPlanReq(val tariffId: String, val comment: String? = null)
@Serializable data class CtlBlockReq(val reason: String? = null)
@Serializable data class CtlNoteReq(val note: String? = null)
@Serializable data class CtlReissueRes(val mode: String, val uuid: String? = null)

@Serializable data class CtlIpLimitReq(val ipLimit: Int? = null)
@Serializable data class CtlIpResetReq(val ip: String)
