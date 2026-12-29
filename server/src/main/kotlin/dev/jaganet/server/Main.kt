package dev.jaganet.server

import dev.jaganet.server.db.Db
import dev.jaganet.server.http.Services
import dev.jaganet.server.http.jaganet
import dev.jaganet.server.protocols.DriverRegistry
import dev.jaganet.server.protocols.ProtocolDriver
import dev.jaganet.server.protocols.AmneziaWgDriver
import dev.jaganet.server.protocols.VlessDriver
import dev.jaganet.server.protocols.WireGuardDriver
import dev.jaganet.server.services.GeoFiles
import dev.jaganet.server.services.LiveMailer
import dev.jaganet.server.telegram.startTelegramBot
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/** Drivers this build knows. Add a protocol: implement ProtocolDriver and list it here. */
val AVAILABLE_DRIVERS: Map<String, () -> ProtocolDriver> = mapOf(
    "amneziawg" to { AmneziaWgDriver() },
    "wireguard" to { WireGuardDriver() },
    "vless" to { VlessDriver() },
)

/** Production entry: real PostgreSQL (DATABASE_URL), real protocol drivers. */
fun main() {
    System.setProperty("java.awt.headless", "true") // QR code images on a server without a display
    val cfg = Config.load()
    val db = Db.pooled(cfg.databaseUrl!!, cfg.databaseUser, cfg.databasePassword).also { it.migrate() }
    val drivers = DriverRegistry()
    // PROTOCOLS order = preference: the first is what "Automatic" picks on devices that support it.
    for (id in cfg.protocols) {
        val make = requireNotNull(AVAILABLE_DRIVERS[id]) { "No driver for protocol \"$id\". Known: ${AVAILABLE_DRIVERS.keys}" }
        drivers.register(make())
    }
    if (cfg.exposeOtp) {
        LoggerFactory.getLogger("jaganet").warn(
            "TEST_SHOW_SIGNIN_CODES=1: sign-in codes are returned by the API, so anyone can sign in as anyone. " +
                "Set up email and turn this off before real users arrive.",
        )
    }
    lateinit var ctx: Ctx
    ctx = Ctx(cfg, db, drivers, LiveMailer { ctx.live.smtp })
    serve(ctx, collectEveryMs = 60_000)
}

fun serve(ctx: Ctx, collectEveryMs: Long, wait: Boolean = true, background: (suspend (Services) -> Unit)? = null) {
    val services = Services(ctx)
    // Settings changed in the admin panel override the environment file.
    kotlinx.coroutines.runBlocking { services.settings.load(); services.referralRewards.load() }
    val log = LoggerFactory.getLogger("jaganet")
    embeddedServer(Netty, port = ctx.cfg.port, host = "0.0.0.0") {
        jaganet(services)
        // Telegram bot (TELEGRAM_BOT_TOKEN): polling or webhook, in its own scope (telegram/TelegramRuntime.kt).
        startTelegramBot(services)
        if (ctx.cfg.monitor.enabled) launch {
            delay(5_000)
            while (true) {
                runCatching { services.monitor.tick() }.onFailure { log.error("monitoring failed", it) }
                delay(60_000)
            }
        }
        if (ctx.cfg.monitor.enabled) launch {
            // Russian block lists (cheburcheck.ru's sources): every 12 hours, sooner after a failed download.
            while (true) {
                val ok = runCatching { services.blocklists.refresh() }.getOrDefault(false)
                delay(if (ok) 12 * 3_600_000L else 600_000L)
            }
        }
        launch {
            // Invite rewards (issue #40): tell recipients not told yet (sign-up rewards, retries after a Telegram outage).
            while (true) {
                delay(60_000)
                runCatching { services.referralRewards.deliver() }.onFailure { log.error("invite reward notices failed", it) }
            }
        }
        launch {
            runCatching { services.hostkey.warm() }.onFailure { log.error("hoster inventory warm-up failed", it) }
        }
        launch {
            runCatching { services.analyticsUsers.captureSegmentSnapshot() }.onFailure { log.error("analytics segment snapshot failed", it) }
        }
        launch {
            runCatching { services.tunnels.resyncLocalPeers() }
                .onSuccess { log.info("VPN peers in place: {}", it) }.onFailure { log.error("peer sync failed", it) }
        }
        launch {
            // Failure reports and problem reports from the apps are kept 30 days.
            while (true) {
                runCatching { services.tunnels.pruneFailures() }.onFailure { log.error("failure cleanup failed", it) }
                runCatching { services.diagnostics.prune() }.onFailure { log.error("problem report cleanup failed", it) }
                // Client addresses (admin panel, issue #39) are kept 7 days.
                runCatching { ctx.db.run { dev.jaganet.server.services.ClientIps.prune(it, ctx.now()) } }.onFailure { log.error("client address cleanup failed", it) }
                runCatching { ctx.db.run { services.ipLimits.prune(it, ctx.now()) } }.onFailure { log.error("IP limit cleanup failed", it) }
                // Node health samples for the status page are kept 30 days.
                runCatching { services.nodes.pruneMetrics() }.onFailure { log.error("node metrics cleanup failed", it) }
                runCatching { services.analyticsUsers.captureSegmentSnapshot() }.onFailure { log.error("analytics segment snapshot failed", it) }
                delay(3_600_000L)
            }
        }
        val geo = ctx.cfg.vlessSub
        if (!geo.geoFilesDir.isNullOrBlank() && !geo.geoFilesSourceUrl.isNullOrBlank()) launch {
            // About once a week; an hour later when a download or checksum check fails (the old files stay).
            while (true) {
                val ok = runCatching { services.geoFiles.refresh() }.getOrDefault(false)
                delay(GeoFiles.delayAfter(ok))
            }
        }
        launch {
            // Everyone with access gets their VLESS key (issue #33): at start (backfill), then every 5 minutes
            // (new users, renewals, ended access, nodes switched off). Idempotent.
            while (true) {
                runCatching { services.vlessKeys.sync() }
                    .onSuccess { if (it.created + it.enabled + it.disabled + it.moved + it.failed > 0) log.info("VLESS keys: {}", it) }
                    .onFailure { log.error("VLESS key sync failed", it) }
                delay(300_000L)
            }
        }
        // The simulator's stand-in node agents.
        if (background != null) launch { background(services) }
        launch {
            while (true) {
                delay(collectEveryMs)
                runCatching { services.traffic.collect() }.onFailure { log.error("traffic collection failed", it) }
            }
        }
        if (ctx.cfg.sticky.enabled) launch {
            val every = ctx.cfg.sticky.intervalSeconds * 1000L
            delay(every)
            while (true) {
                runCatching { services.sticky.tick() }.onFailure { log.error("sticky balancer failed", it) }
                delay(every)
            }
        }
    }.start(wait = wait)
}
