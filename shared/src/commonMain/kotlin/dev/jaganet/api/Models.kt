package dev.jaganet.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * The Boop VPN API contract, shared by the server and the apps.
 * Times are ISO-8601 strings; byte counts are Long; rates are bits per second.
 */

@Serializable
enum class Platform { @SerialName("ios") IOS, @SerialName("android") ANDROID, @SerialName("desktop") DESKTOP, @SerialName("other") OTHER }

@Serializable
enum class PlanId { @SerialName("free") FREE, @SerialName("pro") PRO }

@Serializable
enum class BillingSource {
    @SerialName("apple") APPLE, @SerialName("google") GOOGLE, @SerialName("referral") REFERRAL, @SerialName("dev") DEV,
    /** Paid on the website, through the Telegram bot or from the app (all through our checkout). */
    @SerialName("web") WEB, @SerialName("telegram") TELEGRAM, @SerialName("app") APP,
    /** Free test access given by the owner. */
    @SerialName("test") TEST,
}

@Serializable
data class DeviceInfo(val name: String, val platform: Platform)

/* ---------- auth ---------- */

@Serializable
data class EmailStartReq(val email: String, val referralCode: String? = null)

@Serializable
data class EmailStartRes(val ok: Boolean = true, /** Simulation mode only. */ val devCode: String? = null)

@Serializable
data class EmailVerifyReq(val email: String, val code: String, val device: DeviceInfo)

@Serializable
data class PairRedeemReq(val code: String, val device: DeviceInfo)

/** Signing an app in from the website, where the person is already signed in. */
@Serializable
data class AppLoginStartReq(val device: DeviceInfo)

@Serializable
data class AppLoginStartRes(
    val id: String,
    /** Only the app knows it: it takes the session with it. */
    val secret: String,
    /** Shown in the app and on the website, so the person can see it's the same request. */
    val code: String,
    /** Page to open in the browser. */
    val url: String,
    val expiresAt: String,
)

@Serializable
data class AppLoginPollReq(val id: String, val secret: String)

/** session is null until the request is allowed on the website. */
@Serializable
data class AppLoginPollRes(val session: SessionRes? = null)

@Serializable
data class AppLoginInfo(val deviceName: String, val platform: Platform, val code: String, val expiresAt: String)

@Serializable
enum class Role { @SerialName("user") USER, @SerialName("owner") OWNER }

@Serializable
data class User(val id: String, val email: String, val role: Role, val createdAt: String)

@Serializable
data class SessionRes(val token: String, val user: User, val deviceId: String)

/* ---------- account ---------- */

@Serializable
data class Entitlement(
    val plan: PlanId,
    /** The bought tariff's name, as it was when bought; null for the free plan, invite rewards and the owner. */
    val tariffName: String? = null,
    val source: BillingSource? = null,
    val expiresAt: String? = null,
    val autoRenew: Boolean = false,
    val deviceLimit: Int,
    /** null = unlimited */
    val monthlyDataLimitBytes: Long? = null,
    /** Free plan: per-device speed limit, null = none. */
    val speedLimitMbps: Int? = null,
    /** Free plan: its days are over (expiresAt passed), the VPN needs a paid plan. */
    val freeEnded: Boolean = false,
    /**
     * End of bought time still running (not gifts, invite rewards or admin grants).
     * A new purchase starts at this instant, or now when it is null.
     */
    val paidUntil: String? = null,
)

@Serializable
data class Usage(val periodStart: String, val bytesUsed: Long, val devicesUsed: Int)

@Serializable
data class MeRes(val user: User, val entitlement: Entitlement, val usage: Usage)

@Serializable
enum class PaymentStatus { @SerialName("active") ACTIVE, @SerialName("expired") EXPIRED, @SerialName("cancelled") CANCELLED, @SerialName("refunded") REFUNDED }

@Serializable
data class Payment(
    val id: String,
    /** "referral" for invite rewards, else the tariff id. */
    val productId: String,
    val source: BillingSource,
    val startedAt: String,
    val expiresAt: String,
    val status: PaymentStatus,
    val tariffName: String? = null,
)

@Serializable
data class PaymentsRes(val payments: List<Payment>)

/* ---------- servers & tunnel ---------- */

@Serializable
data class ServerLocation(
    val id: String,
    val name: String,
    val city: String,
    val countryCode: String,
    val load: Double,
    /** Protocols the node terminates, in the server's order of preference. */
    val protocols: List<String>,
    /** The VPN host, for measuring ping before connecting. */
    val host: String? = null,
    /** One of [NodeStatus]; set by the owner. Apps that don't know a value treat it as "ok". */
    val status: String = NodeStatus.OK,
    /** A short note from the owner about this node for the people using it, e.g. planned work. */
    val notice: String? = null,
    /** The country's name in Russian (e.g. "Финляндия"), for the list; [countryCode] is ISO 3166-1 alpha-2. */
    val countryName: String? = null,
    /** Where to measure the ping before connecting. Null from older servers: ping [host] the old way. */
    val ping: PingTarget? = null,
)

/**
 * How an app measures a node's ping. [method] "tcp": the time to open a TCP connection to
 * host:port (VLESS nodes). "icmp": the existing way, an ICMP echo to [host] (AmneziaWG and
 * WireGuard nodes, whose [port] is UDP and only informative). An unknown method: use "icmp".
 */
@Serializable
data class PingTarget(val host: String, val port: Int? = null, val method: String) {
    companion object {
        const val TCP = "tcp"
        const val ICMP = "icmp"
    }
}

/**
 * What the owner says about a node. A plain string on the wire (not an enum), so an app that
 * meets a value added later still reads the list.
 */
object NodeStatus {
    /** Works normally. */
    const val OK = "ok"
    /** Works, but slower or with drops for some people: the apps pick it last. */
    const val DEGRADED = "degraded"
    /** Blocked by some networks: the apps don't pick it for "fastest". */
    const val BLOCKED = "blocked"
    /** Planned work: the apps don't pick it. */
    const val MAINTENANCE = "maintenance"
    val ALL = listOf(OK, DEGRADED, BLOCKED, MAINTENANCE)
    /** The apps leave these out when they pick a node themselves. */
    fun avoided(status: String) = status == BLOCKED || status == MAINTENANCE
}

@Serializable
data class ServersRes(
    val servers: List<ServerLocation>,
    /** A note from the owner for everyone (the whole service), if any. */
    val notice: String? = null,
)

/**
 * The core API is protocol-agnostic: everything protocol-specific travels in
 * `clientParams` / `params` JSON objects whose shape each protocol defines (see Protocols.kt).
 */
@Serializable
data class TunnelProvisionReq(
    val protocol: String,
    val serverId: String? = null,
    /** Non-secret data from the device, e.g. a public key. */
    val clientParams: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class TunnelConfig(
    val protocol: String,
    val serverId: String,
    val location: String,
    /** Tunnel address of the device, e.g. 10.8.0.2/32 */
    val address: String,
    val dns: List<String>,
    val mtu: Int,
    /** Read only by the engine for [protocol]. */
    val params: JsonObject,
    /** The node's note from the owner ([ServerLocation.notice]), if any. Not part of [TunnelState.version]. */
    val notice: String? = null,
)

/** GET /tunnel: the device's tunnel as the server has it now. */
@Serializable
data class TunnelState(
    val config: TunnelConfig? = null,
    /** Changes with anything the app must apply; the app swaps the config in place, staying connected. */
    val version: String = "",
    /** The app should make a new key pair and provision again (POST /tunnel) on the same server. */
    val rekey: Boolean = false,
    val countryCode: String? = null,
    /** The node's note from the owner, if any (also in [config]). Changing it does not change [version]. */
    val notice: String? = null,
)

@Serializable
data class MoveDeviceReq(val to: String)

/**
 * POST /tunnel/events. `connected` / `disconnected` open and close a connection session.
 * `handshake_failed` (the node never answered) and `no_rx` (a working tunnel went quiet) are
 * failure reports from the Boop apps: stored for the admin panel, sessions stay as they are.
 */
@Serializable
enum class ConnectionEventType {
    @SerialName("connected") CONNECTED,
    @SerialName("disconnected") DISCONNECTED,
    @SerialName("handshake_failed") HANDSHAKE_FAILED,
    @SerialName("no_rx") NO_RX,
    ;

    val failure get() = this == HANDSHAKE_FAILED || this == NO_RX
}

/** Every field after [peakDownBps] is optional: older apps send only type and time. */
@Serializable
data class ConnectionEventReq(
    val type: ConnectionEventType,
    val at: String,
    val peakDownBps: Long? = null,
    /** The node's address:port the app was knocking on (never the user's address). */
    val endpoint: String? = null,
    val serverId: String? = null,
    /** The app's own problem code, e.g. no_handshake, blocked, offline, stale_handshake. */
    val reason: String? = null,
    /** wifi, ethernet, mobile or unknown. */
    val network: String? = null,
    val appVersion: String? = null,
    val platform: String? = null,
)

/** One failure report, as the admin panel shows it. */
@Serializable
data class ConnectionFailure(
    val at: String,
    val type: ConnectionEventType,
    val userId: String? = null,
    val email: String? = null,
    val deviceId: String,
    val deviceName: String? = null,
    val serverId: String? = null,
    val serverName: String? = null,
    val reason: String? = null,
    val endpoint: String? = null,
    val network: String? = null,
    val appVersion: String? = null,
    val platform: String? = null,
)

/** Failures a node had in the last 15 minutes (every active node, zero included). */
@Serializable
data class NodeFailureCount(val serverId: String, val name: String, val last15m: Int)

/** GET /admin/connection-failures?server=&user= */
@Serializable
data class ConnectionFailuresRes(val failures: List<ConnectionFailure>, val nodes: List<NodeFailureCount>)

/* ---------- problem reports ("Сообщить о проблеме" in the Boop apps) ---------- */

/**
 * POST /diagnostics from a signed-in device. [text] is the whole report as the person could read
 * it (the app cuts out keys, tokens, configs and key links before sending); every other field is
 * optional and only fills the admin panel's list. At most 256 KB per request, 5 per device per hour,
 * kept 30 days.
 */
@Serializable
data class DiagnosticsReq(
    val text: String,
    /** What the person wrote, if anything. */
    val comment: String? = null,
    val appVersion: String? = null,
    val platform: String? = null,
    /** e.g. "Windows 11 (10.0.22631)". */
    val osVersion: String? = null,
    /** The connection as the app shows it: off, connecting, reconnecting, on or problem. */
    val state: String? = null,
    /** The app's problem code: no_handshake, dead, blocked, offline, plan, key_removed, auth. */
    val problem: String? = null,
    val serverId: String? = null,
    /** The chosen country (two letters) or "auto". */
    val country: String? = null,
    /** The node's host name and the addresses it resolves to now. */
    val host: String? = null,
    val resolved: List<String> = emptyList(),
    /** Seconds since the last handshake; null when there was none. */
    val handshakeAgeSec: Long? = null,
    val rxBytes: Long? = null,
    val txBytes: Long? = null,
    /** The last network check outside the tunnel, e.g. "blocked (panel no, web yes, 1.2 s)". */
    val probe: String? = null,
)

@Serializable
data class DiagnosticsRes(val id: String)

/** One report in the admin panel's list. */
@Serializable
data class DiagnosticsSummary(
    val id: String,
    val at: String,
    val userId: String? = null,
    val email: String? = null,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val appVersion: String? = null,
    val platform: String? = null,
    val osVersion: String? = null,
    val state: String? = null,
    val problem: String? = null,
    val serverId: String? = null,
    val serverName: String? = null,
    val country: String? = null,
    val hasComment: Boolean = false,
)

/** GET /admin/diagnostics?user= : the latest 200. */
@Serializable
data class DiagnosticsListRes(val reports: List<DiagnosticsSummary>)

/** GET /admin/diagnostics/{id}: one report with its text. */
@Serializable
data class DiagnosticsReport(
    val report: DiagnosticsSummary,
    val comment: String? = null,
    val host: String? = null,
    val resolved: List<String> = emptyList(),
    val handshakeAgeSec: Long? = null,
    val rxBytes: Long? = null,
    val txBytes: Long? = null,
    val probe: String? = null,
    val text: String,
)

/* ---------- devices ---------- */

@Serializable
data class Device(
    val id: String,
    val name: String,
    val platform: Platform,
    val protocol: String? = null,
    val tunnelAddress: String? = null,
    val lastSeenAt: String? = null,
    val online: Boolean,
    val isCurrent: Boolean,
    val createdAt: String,
    /**
     * The user's VLESS key, given to everyone with access on top of the plan's devices: not
     * counted in the device limit and not deletable. Only listed for apps that ask with
     * `?supportedProtocols=…,vless`.
     */
    val outsideLimit: Boolean = false,
)

@Serializable
data class DevicesRes(val devices: List<Device>, val limit: Int)

@Serializable
data class RenameDeviceReq(val name: String)

@Serializable
data class PairingCodeRes(val code: String, val expiresAt: String)

/* ---------- stats ---------- */

@Serializable
enum class StatsPeriod { @SerialName("day") DAY, @SerialName("week") WEEK, @SerialName("month") MONTH }

@Serializable
data class StatsBucket(val start: String, val rxBytes: Long, val txBytes: Long)

@Serializable
data class DeviceTraffic(val deviceId: String, val name: String, val bytes: Long)

@Serializable
data class StatsRes(
    val period: StatsPeriod,
    val buckets: List<StatsBucket>,
    val totalRxBytes: Long,
    val totalTxBytes: Long,
    val protectedSeconds: Long,
    val sessions: Int,
    val avgDownBps: Long? = null,
    val peakDownBps: Long? = null,
    val byDevice: List<DeviceTraffic>,
)

/* ---------- billing ---------- */

@Serializable
enum class DurationUnit { @SerialName("days") DAYS, @SerialName("months") MONTHS }

/** A tariff on sale, priced in the reader's currency (rubles for Russian, euros otherwise). */
@Serializable
data class Tariff(
    val id: String,
    val name: String,
    val durationValue: Int,
    val durationUnit: DurationUnit,
    /** Minor units (kopecks, cents). */
    val priceMinor: Long,
    val currency: String,
    val deviceLimit: Int,
    /** Per calendar month; null = unlimited. */
    val monthlyDataLimitBytes: Long? = null,
    val badge: String? = null,
)

@Serializable
data class FreePlan(
    /** null = no limit. */
    val monthlyDataLimitBytes: Long?,
    val deviceLimit: Int,
    val speedMbps: Int? = null,
    val days: Int? = null,
)

@Serializable
data class PlansRes(
    val tariffs: List<Tariff>,
    val free: FreePlan,
    /** Buying works right now (a payment service is connected). */
    val paymentsEnabled: Boolean = false,
)

/* ---------- referrals ---------- */

/**
 * The app's invite summary. [rewardDays]: what the inviter gets per friend (0 = rewards off);
 * [daysEarned]: reward days received so far; [shareUrl] the website link, [telegramUrl] the bot link.
 */
@Serializable
data class ReferralRes(
    val code: String,
    val invited: Int,
    val subscribed: Int,
    val rewardDays: Int,
    val daysEarned: Int,
    val shareUrl: String,
    val telegramUrl: String? = null,
    /** "first_payment" or "signup": when the reward is given. */
    val rewardCondition: String = "first_payment",
)

/* ---------- "Invite a friend, get +14 days" (issue #40) ---------- */

/** A user's own invite links, what an invite earns and what it earned. */
@Serializable
data class InviteRes(
    /** Rewards are on (rewardDays > 0). */
    val enabled: Boolean,
    val code: String,
    /** Website link: counts the visit and opens the site with ?ref=<code>. */
    val webUrl: String,
    /** t.me/<bot>?start=ref_<code>, when the bot is on. */
    val telegramUrl: String? = null,
    val rewardDays: Int,
    /** "first_payment" or "signup". */
    val condition: String,
    /** Bonus days for the invited person too (0 = none). */
    val inviteeDays: Int = 0,
    /** People who signed up with the user's links. */
    val invited: Int,
    /** Of them, people who paid at least once. */
    val paid: Int,
    /** Reward days received (cancelled ones not counted). */
    val daysEarned: Int,
    val rewards: List<InviteReward> = emptyList(),
)

@Serializable
data class InviteReward(
    val at: String,
    /** The invited person, masked ("al***@gmail.com" or "Telegram"). */
    val who: String,
    val days: Int,
    /** "granted", "capped" (over the monthly limit) or "cancelled". */
    val status: String,
    /** "referrer" (for inviting) or "invitee" (the welcome bonus). */
    val kind: String = "referrer",
)

/** The rules of the invite rewards, editable in the admin panel. */
@Serializable
data class ReferralRewardSettings(
    /** Days for the inviter; 0 turns the rewards off. */
    val days: Int,
    /** "first_payment" or "signup". */
    val condition: String,
    /** Days for the invited person; 0 = none. */
    val inviteeDays: Int,
    /** Rewards per inviter per calendar month; 0 = no limit. */
    val monthlyCap: Int,
)

@Serializable
data class AdminReward(
    val id: String,
    val createdAt: String,
    /** Who got the days. */
    val userId: String,
    val userEmail: String,
    val referrerEmail: String,
    val inviteeId: String,
    val inviteeEmail: String,
    /** "referrer" or "invitee". */
    val kind: String,
    /** "first_payment" or "signup". */
    val reason: String,
    val days: Int,
    /** "granted", "capped" or "cancelled". */
    val status: String,
    /** "same_ip" or "same_device": the invited person signed in from the inviter's network or browser. */
    val suspicion: String? = null,
    /** "telegram", "email", "none"; null = not yet. */
    val notifiedVia: String? = null,
    val cancelledAt: String? = null,
)

@Serializable
data class RewardTopReferrer(val userId: String, val email: String, val invited: Int, val paid: Int, val rewards: Int, val days: Int, val suspicious: Int)

/** Owner view of the invite rewards. */
@Serializable
data class AdminReferralRewardsRes(
    val settings: ReferralRewardSettings,
    val granted: Int,
    val daysGranted: Int,
    val capped: Int,
    val cancelled: Int,
    val suspicious: Int,
    val top: List<RewardTopReferrer>,
    val rewards: List<AdminReward>,
)

/* ---------- referral program: links and statistics ---------- */

@Serializable
enum class ReferralPeriod { @SerialName("7d") D7, @SerialName("30d") D30, @SerialName("90d") D90, @SerialName("all") ALL }

@Serializable
data class MoneyAmount(val minor: Long, val currency: String)

/** The funnel for a link, a user or the whole program, within a period. */
@Serializable
data class Funnel(
    /** Link opened (website visit or Telegram /start). */
    val clicks: Int = 0,
    /** Distinct visitors among the clicks. */
    val visitors: Int = 0,
    /** New accounts that came through the link. */
    val signups: Int = 0,
    /** Of those, people who paid for the first time in the period. */
    val paidUsers: Int = 0,
    /** All paid purchases by referred people in the period, renewals included. */
    val purchases: Int = 0,
    /** Website and Telegram payments by referred people, per currency. Store purchases have no amount here. */
    val revenue: List<MoneyAmount> = emptyList(),
)

@Serializable
data class ReferralLink(
    val id: String,
    /** "Main link" for the automatic one (translate it), else the user's own name. */
    val name: String,
    val code: String,
    val main: Boolean,
    val webUrl: String,
    /** Opens the Telegram bot with this code, when the bot is on. */
    val telegramUrl: String? = null,
    val createdAt: String,
    val funnel: Funnel,
)

@Serializable
data class ReferralDay(val day: String, val clicks: Int, val signups: Int, val paid: Int)

@Serializable
data class CountBy(val key: String, val count: Int)

@Serializable
enum class ReferredStatus {
    /** Signed up, never paid. */
    @SerialName("registered") REGISTERED,
    /** Has Pro now. */
    @SerialName("active") ACTIVE,
    /** Paid before, Pro has ended. */
    @SerialName("lapsed") LAPSED,
}

@Serializable
data class ReferredUser(
    /** Masked: "al***@gmail.com", or "Telegram". */
    val who: String,
    val linkName: String,
    val joinedAt: String,
    /** "website", "app" or "telegram". */
    val channel: String,
    val status: ReferredStatus,
    val purchases: Int,
)

@Serializable
data class ReferralStatsRes(
    val period: ReferralPeriod,
    val totals: Funnel,
    val days: List<ReferralDay>,
    val links: List<ReferralLink>,
    /** Where clicks came from: utm_source or referring site; "direct" when unknown, "telegram" for the bot. */
    val sources: List<CountBy>,
    /** Sign-ups by where they signed up: "website", "app", "telegram". */
    val channels: List<CountBy>,
    val recent: List<ReferredUser>,
    val rewardDays: Int,
    val daysEarned: Int,
)

@Serializable
data class CreateReferralLinkReq(val name: String, /** Optional custom code, 3 to 32 letters, digits or "-". */ val code: String? = null)

@Serializable
data class RenameReferralLinkReq(val name: String)

@Serializable
data class TopReferrer(val email: String, val links: Int, val funnel: Funnel)

/** Owner view of the whole program. */
@Serializable
data class AdminReferralsRes(
    val period: ReferralPeriod,
    val totals: Funnel,
    val days: List<ReferralDay>,
    val sources: List<CountBy>,
    val channels: List<CountBy>,
    val topReferrers: List<TopReferrer>,
)

/* ---------- owner dashboard ---------- */

@Serializable
data class DayCount(val day: String, val count: Int)

@Serializable
data class Revenue(
    /** Monthly recurring revenue in minor units, from configured list prices. */
    val mrrMinor: Long,
    val currency: String,
    val paying: Int,
    val free: Int,
    val conversion: Double,
    val newSubsThisWeek: Int,
    val cancelledThisMonth: Int,
    val yearly: Int,
    val monthly: Int,
    val fromReferrals: Int,
    val newPayingLast7Days: List<DayCount>,
)

@Serializable
data class ServerHealth(
    val id: String,
    val name: String,
    val connectedNow: Int,
    val maxPeers: Int,
    val cpu: Double,
    val memUsedBytes: Long,
    val memTotalBytes: Long,
    val trafficThisMonthBytes: Long,
    val trafficLimitBytes: Long? = null,
    val uptimeSeconds: Long,
    val paidThrough: String? = null,
    val warnings: List<String>,
)

@Serializable
data class AdminOverviewRes(val revenue: Revenue, val server: ServerHealth)

/* ---------- errors ---------- */

@Serializable
enum class ErrorCode {
    BAD_REQUEST, UNAUTHORIZED, FORBIDDEN, NOT_FOUND, INVALID_CODE, TOO_MANY_ATTEMPTS,
    DEVICE_LIMIT, DATA_LIMIT,
    /** The free period is over: a paid plan is needed. */
    FREE_ENDED,
    SERVER_FULL, UNSUPPORTED_PROTOCOL, NOT_IMPLEMENTED, INTERNAL,
    /** A feature that isn't set up on this server (e-mail, payments, store purchases). */
    SERVICE_UNAVAILABLE,
}

@Serializable
data class ErrorBody(val code: ErrorCode, val message: String)

@Serializable
data class ErrorRes(val error: ErrorBody)

@Serializable
data class OkRes(val ok: Boolean = true)

/* ---------- VPN keys (website / Telegram purchases) ---------- */

/**
 * A server-generated VPN config for apps other than Boop VPN (AmneziaVPN, AmneziaWG, WireGuard).
 * The link URLs carry a secret token: whoever has one can use the key.
 */
@Serializable
data class AccessKey(
    val id: String,
    val name: String,
    val protocol: String,
    val location: String,
    /** Page with the QR code, download and setup steps. */
    val pageUrl: String,
    /** The .conf file. */
    val configUrl: String,
    /** QR code (PNG) of the .conf text. */
    val qrUrl: String,
    val createdAt: String,
    /** Last handshake on its node: a key seen in the last minutes is in use somewhere. */
    val lastSeenAt: String? = null,
    val countryCode: String? = null,
)

/**
 * The user's VLESS key (one per user, outside the device limit, issue #33): standard
 * `vless://` links (Vision first, then XHTTP) for Happ, v2RayTun, Hiddify, v2rayNG and others,
 * and a subscription URL those apps refresh (base64 of the links, one per line).
 */
@Serializable
data class VlessKey(
    val id: String,
    /** What people see: the country with its flag, e.g. "🇫🇮 Финляндия". */
    val name: String,
    val countryCode: String? = null,
    /** False while access has ended: the links are kept but the node does not accept them. */
    val active: Boolean,
    val links: List<String> = emptyList(),
    val subscriptionUrl: String,
    /** Page with the links, QR codes and copy buttons. */
    val pageUrl: String,
    /** QR code (PNG) of the first link. */
    val qrUrl: String,
)

@Serializable
data class KeysRes(
    val keys: List<AccessKey>,
    /** Only for callers that ask with `?supportedProtocols=…,vless` (the website does). */
    val vless: VlessKey? = null,
)

/** GET /keys/{id}/tunnel: a key's settings for the Boop desktop app, which can use a key instead of its own. */
@Serializable
data class KeyTunnel(
    val config: TunnelConfig,
    val privateKey: String,
    /** Changes with anything the app must apply, like [TunnelState.version]. */
    val version: String,
    val countryCode: String? = null,
)

/* ---------- orders (website / Telegram) ---------- */

@Serializable
enum class OrderStatus { @SerialName("pending") PENDING, @SerialName("paid") PAID, @SerialName("cancelled") CANCELLED }

@Serializable
data class CreateOrderReq(val tariffId: String, /** "web" (default), "app" or "telegram" (the Telegram mini app). */ val channel: String? = null)

@Serializable
data class OrderRes(
    val id: String,
    val tariffName: String,
    val status: OrderStatus,
    /** Formatted, e.g. "$4.99". */
    val amount: String,
    /** Where to send the buyer to pay; null once paid. */
    val checkoutUrl: String?,
)

/** Public settings the website needs. */
@Serializable
data class SiteInfo(
    val androidAppUrl: String?,
    val iosAppUrl: String?,
    val telegramBotUrl: String?,
    /** Payments go through the built-in test checkout (no real money). */
    val testPayments: Boolean,
    val paymentsEnabled: Boolean,
    /** Sign-in by e-mail works (e-mail is set up, or codes are shown in test mode). */
    val emailSignIn: Boolean = true,
    /** Sign-in codes are shown on screen (test mode). */
    val testCodes: Boolean = false,
    /** Everyone sees the referral program; false = only admins (owners). */
    val referralsPublic: Boolean = false,
    /** "Invite a friend": days an inviter gets per friend; 0 = the invite program is off (issue #40). */
    val inviteRewardDays: Int = 0,
    /** The project's Telegram group or channel (TELEGRAM_COMMUNITY_URL); null = not set (issue #91). */
    val communityUrl: String? = null,
)

/* ---------- server monitoring (owner only) ---------- */

@Serializable
enum class CheckLevel { @SerialName("ok") OK, @SerialName("warning") WARNING, @SerialName("critical") CRITICAL, @SerialName("unknown") UNKNOWN }

/**
 * One health check. [message] is an English text (translation key) with `{placeholders}`
 * filled from [args], e.g. "Packet loss {loss}% to {host}".
 */
@Serializable
data class HealthCheck(
    /** Stable id: "vpn", "db", "https", "cert", "bot", "cpu", "memory", "disk", "channel", "net_errors", "ping", "dns", "traffic". */
    val key: String,
    val level: CheckLevel,
    val message: String,
    val args: Map<String, String> = emptyMap(),
)

/** One minute (or an average over a longer bucket) of server measurements. */
@Serializable
data class MetricPoint(
    val ts: String,
    /** 0..1 */
    val cpu: Double,
    val memUsed: Long,
    val memTotal: Long,
    val diskFree: Long,
    val diskTotal: Long,
    /** Internet interface throughput, bits per second. */
    val rxBps: Long,
    val txBps: Long,
    /** Busiest direction / channel capacity, 0..1; null when the capacity is unknown. */
    val utilization: Double? = null,
    /** Average round trip to the ping targets, ms; null when all pings failed. */
    val pingMs: Double? = null,
    /** 0..100 */
    val lossPct: Double? = null,
    val peers: Int = 0,
    /** Peers with a handshake in the last 3 minutes. */
    val online: Int = 0,
    /** Interface errors and drops in this interval. */
    val errors: Long = 0,
    val drops: Long = 0,
)

@Serializable
data class NetworkInfo(
    /** The internet-facing interface, e.g. "enp1s0". */
    val iface: String?,
    /** Channel capacity in Mbit/s used for the load percentage. */
    val capacityMbps: Long? = null,
    /** "config" (CHANNEL_MBPS), "link" (reported by the network card) or null. */
    val capacitySource: String? = null,
    val monthRxBytes: Long = 0,
    val monthTxBytes: Long = 0,
    /** The hosting plan's monthly traffic allowance, if set. */
    val monthLimitBytes: Long? = null,
)

@Serializable
data class MonitorAlert(
    val id: String,
    val key: String,
    val level: CheckLevel,
    val message: String,
    val args: Map<String, String> = emptyMap(),
    val openedAt: String,
    val resolvedAt: String? = null,
)

@Serializable
data class NotifySettings(val emails: List<String>, val emailReady: Boolean, val telegramChats: Int)

@Serializable
data class MonitorRes(
    val checkedAt: String?,
    val overall: CheckLevel,
    val checks: List<HealthCheck>,
    val network: NetworkInfo,
    /** Oldest first. */
    val series: List<MetricPoint>,
    /** Open alerts first, then the latest resolved ones. */
    val alerts: List<MonitorAlert>,
    val notify: NotifySettings,
)

/* ---------- one-time sign-in links (Telegram /login, owner login from the server) ---------- */

@Serializable
data class LinkLoginReq(val token: String, val device: DeviceInfo)

/* ---------- owner admin panel: settings ---------- */

@Serializable
data class PlanSettings(
    /** 0 = no limit, for all three. */
    val freeMonthlyGb: Long,
    val freeDeviceLimit: Int,
    val freeSpeedMbps: Int = 0,
    /** Days of Free after signing up; then the person is asked to buy a plan. */
    val freeDays: Int = 0,
)

/* ---------- owner admin panel: tariff builder ---------- */

@Serializable
enum class TariffStatus {
    /** On sale. */
    @SerialName("active") ACTIVE,
    /** Not on sale for now. */
    @SerialName("hidden") HIDDEN,
    /** Retired, kept for history. */
    @SerialName("archived") ARCHIVED,
}

/** What the owner sends to create or change a tariff. Already bought subscriptions keep their old terms. */
@Serializable
data class TariffReq(
    val name: String,
    val durationValue: Int,
    val durationUnit: DurationUnit,
    val priceRubMinor: Long,
    val priceEurMinor: Long,
    val deviceLimit: Int,
    /** Per calendar month; null = unlimited. */
    val trafficGb: Long? = null,
    val badge: String? = null,
    val sort: Int = 0,
    val status: TariffStatus = TariffStatus.ACTIVE,
)

@Serializable
data class AdminTariff(
    val id: String,
    val name: String,
    val durationValue: Int,
    val durationUnit: DurationUnit,
    val priceRubMinor: Long,
    val priceEurMinor: Long,
    val deviceLimit: Int,
    val trafficGb: Long? = null,
    val badge: String? = null,
    val sort: Int,
    val status: TariffStatus,
    /** Paid subscriptions bought with it, all time. */
    val sold: Int,
    /** People using it right now. */
    val activeNow: Int,
    val createdAt: String,
)

@Serializable
data class AdminTariffsRes(val tariffs: List<AdminTariff>)

@Serializable
data class SmtpSettings(
    val host: String,
    val port: Int,
    val user: String? = null,
    /** Write only: the server never sends it back. null when saving = keep the current one. */
    val password: String? = null,
    val from: String,
    /** "starttls", "ssl" or "none" */
    val security: String = "starttls",
)

@Serializable
data class AlertSettings(val emails: List<String>, val telegramChats: List<Long>)

/** The server's internet channel, for the load percentage and the monthly traffic warning. */
@Serializable
data class NetworkSettings(
    /** Channel speed limit in Mbit/s (from the hosting plan); null = take what the network card reports. */
    val channelMbps: Long? = null,
    /** Monthly traffic included in the hosting plan, GB; null = unlimited. */
    val monthlyTrafficGb: Long? = null,
)

@Serializable
data class ModeSettings(
    /** Show sign-in codes on screen instead of e-mailing them. Anyone can then sign in as anyone. */
    val showSignInCodes: Boolean,
    /** Built-in test checkout: subscriptions without real money. */
    val testPayments: Boolean,
)

@Serializable
data class AdminSettingsRes(
    val plans: PlanSettings,
    /** null = e-mail not set up. Its password is never returned. */
    val smtp: SmtpSettings? = null,
    val smtpHasPassword: Boolean = false,
    val alerts: AlertSettings,
    val modes: ModeSettings,
    val network: NetworkSettings = NetworkSettings(),
    /** The note for everyone ([ServersRes.notice]). */
    val notice: NoticeSettings = NoticeSettings(),
    /** A real payment service is connected. */
    val paymentsConnected: Boolean,
    val botEnabled: Boolean,
)

@Serializable
data class TestEmailReq(val to: String)

/* ---------- owner admin panel: money ---------- */

@Serializable
data class FinanceDay(val day: String, val revenue: List<MoneyAmount>, val orders: Int, val newSubscriptions: Int, val renewals: Int)

@Serializable
data class PaymentRow(
    val at: String,
    val email: String,
    /** The tariff's name as bought. */
    val product: String,
    /** null for store purchases (the stores report amounts in their own consoles). */
    val amount: MoneyAmount? = null,
    /** "web", "telegram", "apple", "google", "dev" */
    val channel: String,
    val renewal: Boolean,
)

@Serializable
data class FinanceRes(
    val period: ReferralPeriod,
    /** Received in the period, per currency (website and Telegram payments). */
    val revenue: List<MoneyAmount>,
    val paidOrders: Int,
    val newSubscriptions: Int,
    val renewals: Int,
    /** People with a paid subscription right now. */
    val activeSubscribers: Int,
    /** Monthly recurring revenue of active website / Telegram subscriptions, per currency. */
    val mrr: List<MoneyAmount>,
    /** Paid subscriptions in the period by channel ("web", "telegram", "app"). */
    val byChannel: List<CountBy>,
    /** By tariff name. */
    val byProduct: List<CountBy>,
    val days: List<FinanceDay>,
    val recent: List<PaymentRow>,
    /** Orders started but not paid in the period (abandoned checkouts). */
    val unpaidOrders: Int,
)

/* ---------- owner admin panel: VPN nodes (locations) ---------- */

@Serializable
enum class NodeState {
    /** Created; the install command hasn't been run yet. */
    @SerialName("waiting") WAITING,
    /** The agent reports in. */
    @SerialName("online") ONLINE,
    /** No report for a few minutes. */
    @SerialName("offline") OFFLINE,
    /** Switched off by the owner: gets no new devices. */
    @SerialName("disabled") DISABLED,
}

@Serializable
data class AdminNode(
    val id: String,
    val name: String,
    val city: String,
    val countryCode: String,
    /** False for the VPN on the main server itself. */
    val remote: Boolean,
    val state: NodeState,
    val active: Boolean,
    val maxPeers: Int,
    /** Devices and keys on this node. */
    val peers: Int,
    /** Of those, seen in the last 3 minutes. */
    val online: Int,
    val endpoint: String? = null,
    val hostname: String? = null,
    /** The machine's own address, from its last registration. */
    val publicIp: String? = null,
    val protocols: List<String> = emptyList(),
    val lastReportAt: String? = null,
    /** Latest health from the agent (0..1 and bits per second). */
    val cpu: Double? = null,
    val memUsed: Long? = null,
    val memTotal: Long? = null,
    val rxBps: Long? = null,
    val txBps: Long? = null,
    val createdAt: String,
    /** The latest automatic install (the list leaves its log out). */
    val install: NodeInstall? = null,
    /** [NodeStatus] and the note the apps show, set with PUT /admin/nodes/{id}/status. */
    val status: String = NodeStatus.OK,
    val notice: String? = null,
    /** The country's name the apps show, in Russian, if the owner set one (else the standard name). */
    val countryName: String? = null,
    /** A VLESS node's settings (no secrets), for the edit form; null for other protocols. */
    val vless: Vless.NodeSettings? = null,
    /** The location's name in subscriptions and the apps (the flag is added); null = the country (issue #41). */
    val displayName: String? = null,
    /** Locations are listed by this number, then by name. */
    val sortOrder: Int = 0,
    /** A VLESS node: in users' subscriptions and the apps' list, with every user on it. */
    val inSubscription: Boolean = true,
    /** "entry" or "exit" in a cascade (the server-side balancer), null = neither. */
    val cascadeRole: String? = null,
    /** Issue #115: expected to be silent (a hidden spare, a stopped agent): shown as "off (maintenance)", no "no contact" alert. */
    val maintenance: Boolean = false,
)

@Serializable
data class AdminNodesRes(
    val nodes: List<AdminNode>,
    /** VLESS_BALANCER=1 on the server: cascade entries balance over the exits (issue #41). */
    val vlessBalancer: Boolean = false,
)

/**
 * PUT /admin/nodes/order (issue #124): the nodes in their new order, first on top. The listed nodes
 * get sort_order 0, 10, 20… in one transaction; nodes left out keep theirs.
 */
@Serializable
data class NodeOrderReq(val ids: List<String>)

/** PUT /admin/nodes/{id}/maintenance (issue #115). */
@Serializable
data class NodeMaintenanceReq(val maintenance: Boolean = false)

/** PUT /admin/nodes/{id}/status: the node's [NodeStatus] and its note for the apps (empty or null = none). */
@Serializable
data class NodeStatusReq(val status: String = NodeStatus.OK, val notice: String? = null)

/** PUT /admin/settings/notice: one note for everyone, shown by the apps (empty or null = none). */
@Serializable
data class NoticeSettings(val text: String? = null)

@Serializable
data class NodeReq(
    val name: String,
    val city: String,
    /** Two letters, e.g. "DE". */
    val countryCode: String,
    val maxPeers: Int = 250,
    val active: Boolean = true,
    /**
     * Optional DNS name for the VPN address, e.g. de1.vpn.example.com. With it, key files
     * keep working when the node moves to another machine: point the name at the new address.
     */
    val hostname: String? = null,
    /**
     * Only when creating: the node's protocol. null or "amneziawg" = the installer sets up
     * AmneziaWG; "vless" = Xray is set up on the machine by hand and [vless] describes it.
     */
    val protocol: String? = null,
    /** A VLESS node's settings: required to create one, optional (unchanged) when editing. */
    val vless: Vless.NodeSettings? = null,
    /** The country's name in Russian for the apps; null or empty = the standard name. */
    val countryName: String? = null,
    /*
     * Issue #41. null = unchanged (and the default on a new node), so older callers keep the values.
     */
    /** The location's name in subscriptions and the apps; "" = the country's name. */
    val displayName: String? = null,
    val sortOrder: Int? = null,
    val inSubscription: Boolean? = null,
    /** "entry", "exit", or "" for neither. */
    val cascadeRole: String? = null,
)

/** A new node or a new token: [command] is run once as root on the node. Shown only now. */
@Serializable
data class NodeInstallRes(val node: AdminNode, val command: String)

/** SSH access to a fresh server, used once to install a node and never stored. */
@Serializable
data class NodeSshReq(
    /** IP address or host name of the new server. */
    val host: String,
    val port: Int = 22,
    /** root, or a user with sudo that needs no password. */
    val user: String = "root",
    val password: String? = null,
    /** OpenSSH private key text, without a passphrase. */
    val privateKey: String? = null,
)

@Serializable
enum class InstallState { @SerialName("running") RUNNING, @SerialName("done") DONE, @SerialName("failed") FAILED }

/** An automatic install on a node's machine: progress, output and the result. */
@Serializable
data class NodeInstall(
    val state: InstallState,
    val host: String,
    val startedAt: String,
    val finishedAt: String? = null,
    /** The step the install script is on, e.g. "Installing the VPN (AmneziaWG)". */
    val step: String? = null,
    /** Why it failed, in English (translated on screen), with [errorArgs]. */
    val error: String? = null,
    val errorArgs: Map<String, String> = emptyMap(),
    /** The script's output (the last 64 KB). */
    val log: String = "",
)

/** Moves every device of a node to another node (e.g. when the node's address is blocked). */
@Serializable
data class MoveDevicesReq(val to: String)

@Serializable
data class MoveDevicesRes(val moved: Int)

/* ---------------- traffic analytics (owner) ---------------- */

/** Bytes from the user's point of view: down = to the device. torrent*: the BitTorrent part. */
@Serializable
data class TrafficSplit(val down: Long = 0, val up: Long = 0, val torrentDown: Long = 0, val torrentUp: Long = 0)

/** One hour (period 24h) or one day (longer periods), UTC; ts = start of the bucket. */
@Serializable
data class TrafficPoint(val ts: String, val down: Long, val up: Long, val torrent: Long)

@Serializable
data class AnalyticsServer(
    val id: String,
    val name: String,
    val city: String,
    val countryCode: String,
    val active: Boolean,
    val remote: Boolean,
    /** Devices with a tunnel on this server now. */
    val devices: Int,
    /** Devices with traffic on it in the period. */
    val activeDevices: Int,
    val users: Int,
    /** Seen in the last 3 minutes. */
    val online: Int,
    val traffic: TrafficSplit,
    /** BitTorrent counting on the server: "ok", "off", "stale" or an error text. */
    val classes: String,
)

@Serializable
data class AnalyticsUser(
    val id: String,
    /** The note, else the e-mail. */
    val name: String,
    val email: String,
    /** "pro", "test" or "free". */
    val plan: String,
    val devices: Int,
    val activeDevices: Int,
    /** Names of the servers its devices are on now. */
    val servers: List<String>,
    val traffic: TrafficSplit,
    val lastSeenAt: String? = null,
    val telegramUsername: String? = null,
    val telegramFirstName: String? = null,
    val telegramLastName: String? = null,
    val createdAt: String? = null,
    val online: Boolean = false,
    val commercial: AnalyticsUserCommercial? = null,
    val technical: AnalyticsUserTechnical? = null,
)

@Serializable
data class AnalyticsUserCommercial(
    val subStatus: String,
    val planName: String? = null,
    val expiresAt: String? = null,
    val daysLeft: Int? = null,
    val daysSinceExpiry: Int? = null,
    val ltvMinor: Long = 0,
    val paidOrders: Int = 0,
    val renewals: Int = 0,
    val avgCheckMinor: Long = 0,
    val firstPaidAt: String? = null,
    val lastPaidAt: String? = null,
    val abandonedOrders: Int = 0,
    val abandonedAmountMinor: Long = 0,
    val daysToFirstPay: Int? = null,
    val source: String? = null,
    val referrerName: String? = null,
    val referrerHandle: String? = null,
    val referralClicks: Int = 0,
    val invitedFriends: Int = 0,
    val bonusDays: Int = 0,
    val funnelStage: String,
    val lastBotActiveAt: String? = null,
    val botBlocked: Boolean = false,
    val segments: List<String> = emptyList(),
)

@Serializable
data class AnalyticsUserTechnical(
    val online: Boolean = false,
    val lastSeenAt: String? = null,
    val traffic: TrafficSplit = TrafficSplit(),
    val trafficAllTime: TrafficSplit = TrafficSplit(),
    val torrentSharePct: Double? = null,
    val activeDays: Int = 0,
    val periodDays: Int = 0,
    val client: String? = null,
    val os: String? = null,
    val lastSubFetchAt: String? = null,
    val subFetchCount: Int = 0,
    val devices: Int = 0,
    val uniqueIps: Int = 0,
    val ipLimitRejects: Int = 0,
    val ipLimitKicks: Int = 0,
    val fingerprintOverlap: Int = 0,
    val failures: Int = 0,
    val diagnostics: Int = 0,
    val lastDiagnosticAt: String? = null,
    val lastDiagnosticProblem: String? = null,
    val exitName: String? = null,
    val protocol: String? = null,
)

@Serializable
data class AnalyticsCommercialSummary(
    val usersTotal: Int,
    val usersNew: Int,
    val paidActive: Int,
    val paidSharePct: Double,
    val trialActive: Int,
    val ltvMinor: Long,
    val avgCheckMinor: Long,
    val paidOrders: Int,
    val churnRisk: Int,
    val hotLeads: Int,
)

@Serializable
data class AnalyticsTechnicalSummary(
    val onlineNow: Int,
    val usersTotal: Int,
    val traffic: TrafficSplit,
    val torrentSharePct: Double,
    val torrentHeavyUsers: Int,
    val ipLimitUsers: Int,
)

@Serializable
data class AnalyticsOverviewRes(
    val period: String,
    /** "hour" or "day". */
    val bucket: String,
    val totals: TrafficSplit,
    val users: Int,
    val activeDevices: Int,
    val online: Int,
    val points: List<TrafficPoint>,
    val servers: List<AnalyticsServer>,
)

@Serializable
data class AnalyticsServerRes(val period: String, val bucket: String, val server: AnalyticsServer, val points: List<TrafficPoint>, val users: List<AnalyticsUser>)

@Serializable
data class AnalyticsUsersRes(
    val period: String,
    val users: List<AnalyticsUser>,
    val mode: String = "commercial",
    val total: Int = 0,
    val page: Int = 1,
    val pageSize: Int = 500,
    val commercialSummary: AnalyticsCommercialSummary? = null,
    val technicalSummary: AnalyticsTechnicalSummary? = null,
)

@Serializable
data class AnalyticsUsersChartSource(
    val key: String,
    val handle: String? = null,
    val name: String? = null,
    val newUsers: Int,
    val paySumMinor: Long,
    val paidActive: Int,
)

@Serializable
data class AnalyticsUsersChartPoint(
    val ts: String,
    val newUsers: Int = 0,
    val paidActive: Int = 0,
    val trial: Int = 0,
    val paySumMinor: Long = 0,
    val payCount: Int = 0,
    val firstPays: Int = 0,
    val renewals: Int = 0,
    val churnRisk: Int? = null,
    val hotLeads: Int? = null,
    val activeUsers: Int = 0,
    val newDevices: Int = 0,
    val trafficBytes: Long = 0,
    val violations: Int? = null,
    val onlinePeak: Int = 0,
    val newBySource: Map<String, Int> = emptyMap(),
    val payBySource: Map<String, Long> = emptyMap(),
    val paidBySource: Map<String, Int> = emptyMap(),
)

@Serializable
data class AnalyticsUsersChartRes(
    val period: String,
    /** "hour", "day" or "week". */
    val bucket: String,
    val points: List<AnalyticsUsersChartPoint>,
    val sources: List<AnalyticsUsersChartSource> = emptyList(),
    val snapshotFrom: String? = null,
    val snapshotsFiltered: Boolean = false,
    val filteredUsers: Int = 0,
)

@Serializable
data class AnalyticsUserServer(val id: String, val name: String, val countryCode: String, val traffic: TrafficSplit)

@Serializable
data class AnalyticsDevice(
    val id: String,
    val name: String,
    val platform: String,
    val serverName: String? = null,
    val countryCode: String? = null,
    val traffic: TrafficSplit,
    val lastSeenAt: String? = null,
    val removed: Boolean = false,
    /** The user's VLESS key: not counted in the plan's device limit. */
    val outsideLimit: Boolean = false,
)

@Serializable
data class AnalyticsFunnelStep(val key: String, val at: String? = null, val done: Boolean = false)

@Serializable
data class AnalyticsOrderRow(
    val id: String,
    val at: String,
    val label: String,
    val amountMinor: Long,
    val currency: String,
    val status: String,
    val channel: String? = null,
)

@Serializable
data class AnalyticsCommRow(
    val at: String,
    val kind: String,
    val label: String,
    val status: String,
)

@Serializable
data class AnalyticsDayPoint(
    val ts: String,
    val down: Long,
    val up: Long,
    val torrent: Long,
    val active: Boolean = false,
)

@Serializable
data class AnalyticsNamedCount(val name: String, val count: Long, val sharePct: Double? = null)

@Serializable
data class AnalyticsUserEvent(val at: String, val kind: String, val label: String, val status: String? = null)

@Serializable
data class AnalyticsUserDetailCommercial(
    val funnel: List<AnalyticsFunnelStep> = emptyList(),
    val funnelDone: Int = 0,
    val funnelTotal: Int = 6,
    val orders: List<AnalyticsOrderRow> = emptyList(),
    val communications: List<AnalyticsCommRow> = emptyList(),
    val supportOpen: Int = 0,
    val supportTotal: Int = 0,
)

@Serializable
data class AnalyticsUserDetailTechnical(
    val days: List<AnalyticsDayPoint> = emptyList(),
    val protocols: List<AnalyticsNamedCount> = emptyList(),
    val recentIps: List<AnalyticsNamedCount> = emptyList(),
    val events: List<AnalyticsUserEvent> = emptyList(),
    val exitKind: String? = null,
)

@Serializable
data class AnalyticsUserRes(
    val period: String,
    val bucket: String,
    val user: AnalyticsUser,
    val points: List<TrafficPoint>,
    val servers: List<AnalyticsUserServer>,
    val devices: List<AnalyticsDevice>,
    val commercial: AnalyticsUserDetailCommercial? = null,
    val technical: AnalyticsUserDetailTechnical? = null,
)

/* ---------------- Telegram auto-messages (owner) ---------------- */

@Serializable
enum class AutoMessageTrigger {
    @SerialName("expiring_soon") EXPIRING_SOON,
    @SerialName("expired_ago") EXPIRED_AGO,
    @SerialName("trial_expiring_soon") TRIAL_EXPIRING_SOON,
    @SerialName("trial_expired_ago") TRIAL_EXPIRED_AGO,
    @SerialName("start_no_purchase") START_NO_PURCHASE,
    @SerialName("registered_not_connected") REGISTERED_NOT_CONNECTED,
    @SerialName("first_payment") FIRST_PAYMENT,
    @SerialName("renewal_payment") RENEWAL_PAYMENT,
    @SerialName("pending_payment") PENDING_PAYMENT,
    @SerialName("paid_not_connected") PAID_NOT_CONNECTED,
    @SerialName("inactive_days") INACTIVE_DAYS,
    @SerialName("referral_registered") REFERRAL_REGISTERED,
    @SerialName("referral_paid") REFERRAL_PAID,
}

@Serializable
enum class AutoMessageOffsetUnit {
    @SerialName("minutes") MINUTES,
    @SerialName("hours") HOURS,
    @SerialName("days") DAYS,
}

@Serializable
enum class AutoMessageAudience {
    @SerialName("all_tg") ALL_TG,
    @SerialName("active_sub") ACTIVE_SUB,
    @SerialName("trial_only") TRIAL_ONLY,
    @SerialName("no_sub") NO_SUB,
    @SerialName("past_buyers") PAST_BUYERS,
}

@Serializable
enum class AutoMessageFrequency {
    @SerialName("once_ever") ONCE_EVER,
    @SerialName("once_per_period") ONCE_PER_PERIOD,
    @SerialName("once_per_7d") ONCE_PER_7D,
    @SerialName("once_per_30d") ONCE_PER_30D,
}

@Serializable
enum class AutoMessageButton {
    @SerialName("renew") RENEW,
    @SerialName("guide") GUIDE,
    @SerialName("support") SUPPORT,
    @SerialName("none") NONE,
}

/** Fields the owner edits. Used to create, update, estimate reach and send a test. */
@Serializable
data class AutoMessageRuleReq(
    val name: String,
    val enabled: Boolean = false,
    val triggerType: AutoMessageTrigger,
    val offsetValue: Int,
    val offsetUnit: AutoMessageOffsetUnit,
    val audienceFilter: AutoMessageAudience,
    val frequency: AutoMessageFrequency,
    val quietHoursEnabled: Boolean = true,
    val quietHoursStart: Int = 10,
    val quietHoursEnd: Int = 21,
    val messageText: String,
    val buttonAction: AutoMessageButton,
)

@Serializable
data class AutoMessageRule(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val triggerType: AutoMessageTrigger,
    val offsetValue: Int,
    val offsetUnit: AutoMessageOffsetUnit,
    val audienceFilter: AutoMessageAudience,
    val frequency: AutoMessageFrequency,
    val quietHoursEnabled: Boolean,
    val quietHoursStart: Int,
    val quietHoursEnd: Int,
    val messageText: String,
    val buttonAction: AutoMessageButton,
    val createdAt: String,
    val updatedAt: String,
    val sent: Int = 0,
    val blocked: Int = 0,
    val failed: Int = 0,
    val matching: Int = 0,
)

@Serializable
data class AutoMessagesRes(
    val rules: List<AutoMessageRule>,
    /** Minimum minutes between auto-messages to the same user. 0 turns the limit off. */
    val userCooldownMinutes: Int = 5,
)

/** PUT /admin/auto-messages/settings: the per-user auto-message interval. */
@Serializable
data class AutoMessageSettingsReq(val userCooldownMinutes: Int)

@Serializable
data class AutoMessageEstimateReq(
    val triggerType: AutoMessageTrigger,
    val offsetValue: Int,
    val offsetUnit: AutoMessageOffsetUnit,
    val audienceFilter: AutoMessageAudience,
    val frequency: AutoMessageFrequency,
    /** When set, skip people this saved rule already reached for the current period. */
    val ruleId: String? = null,
)

@Serializable
data class AutoMessageEstimateRes(val matching: Int)

/** Optional draft: when present, the test uses these fields instead of the saved rule. */
@Serializable
data class AutoMessageTestReq(
    val name: String? = null,
    val enabled: Boolean? = null,
    val triggerType: AutoMessageTrigger? = null,
    val offsetValue: Int? = null,
    val offsetUnit: AutoMessageOffsetUnit? = null,
    val audienceFilter: AutoMessageAudience? = null,
    val frequency: AutoMessageFrequency? = null,
    val quietHoursEnabled: Boolean? = null,
    val quietHoursStart: Int? = null,
    val quietHoursEnd: Int? = null,
    val messageText: String? = null,
    val buttonAction: AutoMessageButton? = null,
)

/* ---------------- Admin broadcasts (owner) ---------------- */

@Serializable
data class BroadcastUrlButton(
    val text: String,
    val url: String,
)

@Serializable
data class BroadcastReq(
    val messageHtml: String,
    val audience: String,
    val button: String = "none",
    val userIds: List<String>? = null,
    val photoBase64: String? = null,
    val photoMime: String? = null,
    val urlButtons: List<BroadcastUrlButton>? = null,
)

@Serializable
data class BroadcastEstimateReq(
    val audience: String,
    val userIds: List<String>? = null,
)

@Serializable
data class BroadcastEstimateRes(val matching: Int)

@Serializable
data class BroadcastRow(
    val id: String,
    val createdAt: String,
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val authorEmail: String,
    val authorUsername: String? = null,
    val authorTelegramId: Long? = null,
    val source: String,
    val audience: String,
    val selectedCount: Int = 0,
    val button: String,
    val status: String,
    val total: Int,
    val delivered: Int,
    val blocked: Int,
    val otherErrors: Int,
    val preview: String? = null,
    val urlButtons: List<BroadcastUrlButton> = emptyList(),
)

@Serializable
data class BroadcastListRes(val broadcasts: List<BroadcastRow>)

@Serializable
data class BroadcastRecipientRow(
    val userId: String,
    val email: String,
    val telegramId: Long? = null,
    val telegramUsername: String? = null,
    val status: String,
    val telegramErrorCode: Int? = null,
    val sentAt: String? = null,
)

@Serializable
data class BroadcastDetailRes(
    val broadcast: BroadcastRow,
    val messageHtml: String,
    val hasPhoto: Boolean = false,
    val recipients: List<BroadcastRecipientRow>,
)
