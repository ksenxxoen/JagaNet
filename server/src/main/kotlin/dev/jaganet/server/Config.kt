package dev.jaganet.server

import dev.jaganet.api.i18n.Lang

enum class Mode { PRODUCTION, SIMULATION, TEST }

data class Plans(
    /** 0 = no data limit. */
    val freeMonthlyBytes: Long,
    val freeDeviceLimit: Int,
    /** Devices on paid subscriptions bought before tariffs kept their own terms. */
    val proDeviceLimit: Int,
    /** Speed per device on Free, 0 = no limit. */
    val freeSpeedMbps: Int = 0,
    /** Days of Free after signing up, then the user is asked to buy; 0 = for ever. */
    val freeDays: Int = 0,
    /** Prices ("RUB", "EUR") of the two tariffs made on first start; after that tariffs live in the database. */
    val prices: Map<String, Price>,
) {
    /** Russian pays in rubles, German and English in euros. */
    fun currencyFor(lang: Lang): String = if (lang == Lang.RU) "RUB" else "EUR"
}

/** Prices in minor units (kopecks, cents). */
data class Price(val monthlyMinor: Long, val yearlyMinor: Long)

data class Config(
    val mode: Mode,
    val port: Int,
    val databaseUrl: String?,
    val databaseUser: String?,
    val databasePassword: String?,
    val authSecret: String,
    val publicUrl: String,
    val ownerEmail: String?,
    val protocols: List<String>,
    /** Simulation only: return sign-in codes in the API response. */
    val exposeOtp: Boolean,
    val plans: Plans,
    /** Website / Telegram checkout: "test" (built-in fake checkout) or a real provider id; null = selling off. */
    val paymentProvider: String? = null,
    /** PLATEGA_MERCHANT_ID / PLATEGA_SECRET / PLATEGA_PAYMENT_METHOD (issue #154); null = Platega not set up. */
    val platega: dev.jaganet.server.services.PlategaConfig? = null,
    /** From @BotFather. Unset = no Telegram bot. */
    val telegramBotToken: String? = null,
    /** The bot's mode, support chat, login widget… (TELEGRAM_* variables, issue #38). */
    val telegram: dev.jaganet.server.telegram.TelegramConfig = dev.jaganet.server.telegram.TelegramConfig(),
    /** Where the website's "Download for Android" points. Default: $publicUrl/download/android. */
    val androidAppUrl: String? = null,
    val iosAppUrl: String? = null,
    /** Files served at /download/… (jaganet.apk). */
    val downloadsDir: String? = null,
    /** Outgoing e-mail (sign-in codes, alerts). Null = not set up. */
    val smtp: Smtp? = null,
    val monitor: MonitorConfig = MonitorConfig(),
    val latency: LatencyConfig = LatencyConfig(),
    /** BitTorrent counters of this machine's VPN devices, written by traffic.py; missing = no split. */
    val trafficClassesFile: String = "/run/boop/traffic.json",
    /** Where the free plan's speed limit for this machine's VPN is written for traffic.py; null = not written. */
    val speedLimitsFile: String? = null,
    /** Days of Pro given to every new (non-owner) account on sign-up; 0 = none. */
    val signupProDays: Int = 0,
    /** true = every user sees the referral program; false = only admins (owners). */
    val referralsPublic: Boolean = false,
    /** VLESS_BALANCER=1: cascade entries balance over exit nodes (issue #41) and lead the subscription as "Auto". */
    val vlessBalancer: Boolean = false,
    /** What VLESS subscriptions tell the clients besides the links: DNS, the QUIC block, Xray JSON (VLESS_SUB_*, issue #59). */
    val vlessSub: dev.jaganet.server.services.SubscriptionOptions = dev.jaganet.server.services.SubscriptionOptions(),
    /** VLESS_ENTRY_BLOCK_QUIC=0 leaves the UDP 443 block out of a cascade entry's balancer fragment (issue #59). */
    val entryBlockQuic: Boolean = true,
    /** VLESS_ENTRY_TRANSPORT / _MUX / _PROBE_INTERVAL: how a cascade entry talks to its exits (issue #109). */
    val entryLink: dev.jaganet.server.services.XrayBalancer.Options = dev.jaganet.server.services.XrayBalancer.Options(),
    /** SUPPORT_URL: the `support-url` header of VLESS subscriptions; default the Telegram bot, else the website. */
    val supportUrl: String? = null,
    /** Hours clients wait before refreshing a VLESS subscription (`profile-update-interval`). SUBSCRIPTION_UPDATE_INTERVAL_HOURS, default 3. */
    val subscriptionUpdateIntervalHours: Int = 3,
    /** SUPPORT_EMAIL: where the website's support form sends messages; default OWNER_EMAIL. */
    val supportEmail: String? = null,
    /** "Invite a friend" rewards (issue #40): REFERRAL_* variables, then the admin panel. */
    val referralRewards: RewardRules = RewardRules(),
    /** HOSTKEY_API_KEY: optional hosting inventory for the topology view. Unset = skip the hoster. */
    val hostkeyApiKey: String? = null,
    /** HOSTKEY_API_URL: InvAPI base, default the public InvAPI host. */
    val hostkeyApiUrl: String = "https://invapi.hostkey.ru",
    /** HOSTKEY_CACHE_SECONDS: in-memory TTL for hoster answers, 60 to 120. */
    val hostkeyCacheSeconds: Int = 90,
    /** Sticky per-user exit assignments on cascade entries. Off when VLESS_BALANCER is off or STICKY_BALANCER_ENABLED=0. */
    val sticky: dev.jaganet.server.services.StickyBalancerConfig = dev.jaganet.server.services.StickyBalancerConfig(),
    /**
     * Fixed offset used for auto-message quiet hours and `{expires_at}` dates.
     * AUTO_MESSAGES_TZ_OFFSET, default +03:00.
     */
    val autoMessagesZone: java.time.ZoneOffset = java.time.ZoneOffset.ofHours(3),
) {
    companion object {
        fun load(env: Map<String, String> = System.getenv()): Config {
            val mode = env["JAGANET_MODE"]?.let { Mode.valueOf(it.uppercase()) } ?: Mode.PRODUCTION
            val secret = env["AUTH_SECRET"].orEmpty()
            if (mode == Mode.PRODUCTION) {
                require(secret.length >= 32) { "AUTH_SECRET must be at least 32 characters" }
                require(!env["DATABASE_URL"].isNullOrBlank()) { "DATABASE_URL is required" }
            }
            fun num(k: String, d: Long) = env[k]?.takeIf { it.isNotBlank() }?.toLong() ?: d
            val platega = dev.jaganet.server.services.PlategaConfig.load(env)
            val provider = env["PAYMENT_PROVIDER"]?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            return Config(
                mode = mode,
                port = num("PORT", 4000).toInt(),
                databaseUrl = env["DATABASE_URL"]?.takeIf { it.isNotBlank() },
                databaseUser = env["DATABASE_USER"],
                databasePassword = env["DATABASE_PASSWORD"],
                authSecret = secret.ifEmpty { "simulation-only-secret-do-not-use-in-production" },
                publicUrl = env["PUBLIC_URL"] ?: "http://localhost:4000",
                ownerEmail = env["OWNER_EMAIL"]?.lowercase()?.takeIf { it.isNotBlank() },
                protocols = (env["PROTOCOLS"] ?: "amneziawg,wireguard,vless").split(',').map { it.trim() }.filter { it.isNotEmpty() },
                // Production: only with TEST_SHOW_SIGNIN_CODES=1, for a server that has no email set up yet.
                // Anyone can then sign in as anyone; turn it off before real users arrive.
                exposeOtp = if (mode == Mode.PRODUCTION) env["TEST_SHOW_SIGNIN_CODES"] == "1" else env["EXPOSE_OTP"] != "0",
                plans = Plans(
                    freeMonthlyBytes = num("FREE_MONTHLY_GB", 10) * 1_000_000_000,
                    freeDeviceLimit = num("FREE_DEVICE_LIMIT", 1).toInt(),
                    proDeviceLimit = num("PRO_DEVICE_LIMIT", 5).toInt(),
                    freeSpeedMbps = num("FREE_SPEED_MBPS", 0).toInt(),
                    freeDays = num("FREE_DAYS", 0).toInt(),
                    // Minor units: 29900 = 299 ₽, 499 = 4,99 €.
                    prices = mapOf(
                        "RUB" to Price(num("PRICE_RUB_MONTHLY", 29_900), num("PRICE_RUB_YEARLY", 249_000)),
                        "EUR" to Price(num("PRICE_EUR_MONTHLY", 499), num("PRICE_EUR_YEARLY", 3_999)),
                    ),
                ),
                signupProDays = num("SIGNUP_PRO_DAYS", 0).toInt().coerceAtLeast(0),
                referralsPublic = env["REFERRALS_PUBLIC"] == "1",
                vlessBalancer = env["VLESS_BALANCER"] == "1",
                vlessSub = dev.jaganet.server.services.SubscriptionOptions.load(env),
                entryBlockQuic = env["VLESS_ENTRY_BLOCK_QUIC"]?.trim() != "0",
                entryLink = dev.jaganet.server.services.XrayBalancer.Options.load(env),
                supportUrl = env["SUPPORT_URL"]?.takeIf { it.isNotBlank() },
                subscriptionUpdateIntervalHours = num("SUBSCRIPTION_UPDATE_INTERVAL_HOURS", 3).coerceIn(1, Int.MAX_VALUE.toLong()).toInt(),
                supportEmail = env["SUPPORT_EMAIL"]?.trim()?.takeIf { it.isNotBlank() },
                referralRewards = RewardRules(
                    days = num("REFERRAL_REWARD_DAYS", 14).toInt().coerceIn(0, 3650),
                    condition = RewardRules.condition(env["REFERRAL_REWARD_CONDITION"]),
                    inviteeDays = num("REFERRAL_INVITEE_DAYS", 0).toInt().coerceIn(0, 3650),
                    monthlyCap = num("REFERRAL_MONTHLY_CAP", 10).toInt().coerceIn(0, 10_000),
                ),
                hostkeyApiKey = env["HOSTKEY_API_KEY"]?.trim()?.takeIf { it.isNotBlank() },
                hostkeyApiUrl = env["HOSTKEY_API_URL"]?.trim()?.trimEnd('/')?.takeIf { it.startsWith("https://") } ?: "https://invapi.hostkey.ru",
                hostkeyCacheSeconds = num("HOSTKEY_CACHE_SECONDS", 90).toInt().coerceIn(60, 120),
                sticky = dev.jaganet.server.services.StickyBalancerConfig.load(env, env["VLESS_BALANCER"] == "1"),
                autoMessagesZone = dev.jaganet.server.services.AutoMessages.parseTzOffset(env["AUTO_MESSAGES_TZ_OFFSET"]),
                // Platega only with its merchant id and secret; without them selling stays off (never a fallback to test).
                paymentProvider = when {
                    provider == dev.jaganet.server.services.PlategaProvider.ID -> provider.takeIf { platega != null }
                    provider != null -> provider
                    else -> "test".takeIf { mode != Mode.PRODUCTION }
                },
                platega = platega,
                telegramBotToken = env["TELEGRAM_BOT_TOKEN"]?.takeIf { it.isNotBlank() },
                telegram = dev.jaganet.server.telegram.TelegramConfig.load(env),
                androidAppUrl = env["ANDROID_APP_URL"]?.takeIf { it.isNotBlank() },
                iosAppUrl = env["IOS_APP_URL"]?.takeIf { it.isNotBlank() },
                downloadsDir = env["DOWNLOADS_DIR"]?.takeIf { it.isNotBlank() },
                smtp = env["SMTP_HOST"]?.takeIf { it.isNotBlank() }?.let { host ->
                    val security = env["SMTP_SECURITY"]?.lowercase() ?: "starttls"
                    Smtp(
                        host = host,
                        port = num("SMTP_PORT", if (security == "ssl") 465 else 587).toInt(),
                        user = env["SMTP_USER"]?.takeIf { it.isNotBlank() },
                        password = env["SMTP_PASSWORD"],
                        from = env["SMTP_FROM"]?.takeIf { it.isNotBlank() } ?: env["SMTP_USER"] ?: "jaganet@localhost",
                        security = security,
                    )
                },
                latency = LatencyConfig(
                    openAfter = (env["LATENCY_OPEN_MINUTES"]?.trim()?.toIntOrNull() ?: 2).coerceIn(1, 30),
                    closeAfter = (env["LATENCY_CLOSE_MINUTES"]?.trim()?.toIntOrNull() ?: 2).coerceIn(1, 30),
                    spikeMinMs = env["LATENCY_SPIKE_MIN_MS"]?.trim()?.toDoubleOrNull() ?: 250.0,
                    spikeMult = env["LATENCY_SPIKE_MULT"]?.trim()?.toDoubleOrNull() ?: 3.0,
                    spikeAddMs = env["LATENCY_SPIKE_ADD_MS"]?.trim()?.toDoubleOrNull() ?: 100.0,
                    recoverMult = env["LATENCY_RECOVER_MULT"]?.trim()?.toDoubleOrNull() ?: 2.0,
                    recoverAddMs = env["LATENCY_RECOVER_ADD_MS"]?.trim()?.toDoubleOrNull() ?: 50.0,
                    baselineMinutes = (env["LATENCY_BASELINE_MINUTES"]?.trim()?.toIntOrNull() ?: 60).coerceIn(10, 24 * 60),
                    baselineMinSamples = (env["LATENCY_BASELINE_MIN_SAMPLES"]?.trim()?.toIntOrNull() ?: 10).coerceIn(3, 120),
                    alertCooldownMinutes = (env["LATENCY_ALERT_COOLDOWN_MINUTES"]?.trim()?.toIntOrNull() ?: 30).coerceIn(1, 24 * 60),
                    retransPct = env["LATENCY_RETRANS_PCT"]?.trim()?.toDoubleOrNull() ?: 1.0,
                    stealPct = env["LATENCY_STEAL_PCT"]?.trim()?.toDoubleOrNull() ?: 5.0,
                    softirqPct = env["LATENCY_SOFTIRQ_PCT"]?.trim()?.toDoubleOrNull() ?: 20.0,
                    loadPerCore = env["LATENCY_LOAD_PER_CORE"]?.trim()?.toDoubleOrNull() ?: 1.5,
                    saturationBps = env["LATENCY_SATURATION_BPS"]?.trim()?.toLongOrNull() ?: 80_000_000L,
                    topPeerShare = env["LATENCY_TOP_PEER_SHARE"]?.trim()?.toDoubleOrNull() ?: 0.5,
                ),
                monitor = MonitorConfig(
                    enabled = env["MONITOR"]?.let { it != "0" } ?: (mode != Mode.TEST),
                    alertEmails = (env["ALERT_EMAILS"] ?: env["OWNER_EMAIL"].orEmpty()).split(',').map { it.trim().lowercase() }
                        .filter { '@' in it && !it.endsWith("@jaganet.dev") },
                    alertTelegramChats = env["ALERT_TELEGRAM_CHAT_IDS"].orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() },
                    channelMbps = env["CHANNEL_MBPS"]?.takeIf { it.isNotBlank() }?.toLong(),
                    monthlyTrafficLimitBytes = env["HOST_TRAFFIC_LIMIT_GB"]?.takeIf { it.isNotBlank() }?.toLong()?.times(1_000_000_000),
                    wanInterface = env["WAN_INTERFACE"]?.takeIf { it.isNotBlank() },
                    pingTargets = (env["PING_TARGETS"] ?: "1.1.1.1,8.8.8.8").split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    blocklistRknUrl = env["BLOCKLIST_RKN_URL"] ?: "https://antifilter.network/download/ipsum.lst",
                    rknSubnetWarnPrefix = env["RKN_SUBNET_WARN_PREFIX"]?.trim()?.toIntOrNull()?.coerceIn(0, 32) ?: 32,
                    alertRemindHours = env["ALERT_REMIND_HOURS"]?.trim()?.toLongOrNull()?.coerceAtLeast(1) ?: 24,
                    blocklistCdnUrl = env["BLOCKLIST_CDN_URL"] ?: "https://raw.githubusercontent.com/123jjck/cdn-ip-ranges/refs/heads/main/all/all.csv",
                ),
                trafficClassesFile = env["TRAFFIC_CLASSES_FILE"]?.takeIf { it.isNotBlank() } ?: "/run/boop/traffic.json",
                speedLimitsFile = env["SPEED_LIMITS_FILE"]?.takeIf { it.isNotBlank() },
            )
        }
    }
}

/**
 * "Invite a friend, get +14 days" (issue #40). The inviter gets [days] of Pro when the invited person
 * pays for the first time ([condition] "first_payment") or right at sign-up ("signup"). [inviteeDays] > 0
 * also gives the invited person a bonus. At most [monthlyCap] rewards per inviter per calendar month
 * (UTC), 0 = no cap. [days] = 0 turns the rewards off.
 */
data class RewardRules(
    val days: Int = 14,
    val condition: String = FIRST_PAYMENT,
    val inviteeDays: Int = 0,
    val monthlyCap: Int = 10,
) {
    val enabled get() = days > 0

    companion object {
        const val FIRST_PAYMENT = "first_payment"
        const val SIGNUP = "signup"
        val CONDITIONS = listOf(FIRST_PAYMENT, SIGNUP)
        fun condition(v: String?): String = v?.trim()?.lowercase()?.takeIf { it in CONDITIONS } ?: FIRST_PAYMENT
    }
}

data class Smtp(val host: String, val port: Int, val user: String?, val password: String?, val from: String, /** "starttls", "ssl" or "none" */ val security: String)

data class MonitorConfig(
    /** Checks every minute; on by default except in tests. */
    val enabled: Boolean = false,
    /** Who gets alert e-mails. Default: OWNER_EMAIL (unless it is the placeholder). */
    val alertEmails: List<String> = emptyList(),
    /** Telegram chats that get alerts (the bot's /myid shows a chat's id). */
    val alertTelegramChats: List<Long> = emptyList(),
    /** Internet channel capacity, Mbit/s, for the load percentage; else what the network card reports. */
    val channelMbps: Long? = null,
    /** The hosting plan's monthly traffic allowance. */
    val monthlyTrafficLimitBytes: Long? = null,
    /** Internet interface; default: the one with the default route. */
    val wanInterface: String? = null,
    val pingTargets: List<String> = listOf("1.1.1.1", "8.8.8.8"),
    /** Subnets on the Roskomnadzor block list (antifilter.network, as cheburcheck.ru uses); empty = off. */
    val blocklistRknUrl: String = "",
    /** Hosting and CDN ranges throttled in Russia (123jjck/cdn-ip-ranges, as cheburcheck.ru uses); empty = off. */
    val blocklistCdnUrl: String = "",
    /** IPv4 registry subnets with a prefix shorter than this are only a warning (the address itself is not listed); 32 = only an exact match is an alarm. */
    val rknSubnetWarnPrefix: Int = 32,
    /** How often a still-open critical problem is repeated, in hours. */
    val alertRemindHours: Long = 24,
)

/** Thresholds for node latency spikes, incident lifetime and alert cooldown. */
data class LatencyConfig(
    val openAfter: Int = 2,
    val closeAfter: Int = 2,
    val spikeMinMs: Double = 250.0,
    val spikeMult: Double = 3.0,
    val spikeAddMs: Double = 100.0,
    val recoverMult: Double = 2.0,
    val recoverAddMs: Double = 50.0,
    val baselineMinutes: Int = 60,
    val baselineMinSamples: Int = 10,
    val alertCooldownMinutes: Int = 30,
    val retransPct: Double = 1.0,
    val timeoutMin: Int = 3,
    val stealPct: Double = 5.0,
    val softirqPct: Double = 20.0,
    val loadPerCore: Double = 1.5,
    val softnetDropMin: Long = 10,
    val qdiscBacklogMin: Long = 10,
    val qdiscDropMin: Long = 5,
    val saturationBps: Long = 80_000_000L,
    val topPeerShare: Double = 0.5,
    val synSentMin: Int = 3,
    val probeFailMin: Int = 2,
)
