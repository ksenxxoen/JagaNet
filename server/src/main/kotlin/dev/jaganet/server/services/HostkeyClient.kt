package dev.jaganet.server.services

import dev.jaganet.server.Ctx
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** Hosting fields of one matched exit node. Every value comes from the hoster API. */
@Serializable
data class HostingInfo(
    val location: String? = null,
    val hostname: String? = null,
    val dueDate: String? = null,
    val daysRemaining: Int? = null,
    val trafficUsedTb: Double? = null,
    val trafficLimitTb: Double? = null,
    val trafficReset: String? = null,
    val overQuota: Boolean = false,
    val portMbps: Int? = null,
    val shaperActive: Boolean? = null,
    val rentalStatus: String? = null,
    val suspendReason: String? = null,
    val monthlyTariff: String? = null,
    val hourlyRate: String? = null,
    val credit: String? = null,
    val billingCycle: String? = null,
)

/**
 * Optional InvAPI client. Unset HOSTKEY_API_KEY, a failed login, or an unreachable hoster
 * all return an empty map: the panel keeps running. Answers stay in memory for the configured TTL.
 */
class HostkeyClient(
    private val ctx: Ctx,
    private val post: suspend (path: String, form: Map<String, String>) -> JsonObject = { path, form -> defaultPost(ctx.cfg.hostkeyApiUrl, path, form) },
) {
    private val log = LoggerFactory.getLogger("hostkey")
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = AtomicBoolean(false)
    @Volatile private var cachedAt: Instant? = null
    @Volatile private var cached: Map<String, HostingInfo> = emptyMap()
    @Volatile private var seenAt: Map<String, Instant> = emptyMap()
    @Volatile private var token: String? = null
    @Volatile private var tokenUntil: Instant? = null

    val enabled get() = !ctx.cfg.hostkeyApiKey.isNullOrBlank()

    /** Start a background inventory load so the first topology request can use a warm cache. */
    fun warm() {
        if (enabled) startRefresh()
    }

    /** Hosting info keyed by every IP of the matched hoster server (primary and additional). */
    suspend fun byIp(): Map<String, HostingInfo> {
        if (!enabled) return emptyMap()
        val now = ctx.now()
        val ttl = Duration.ofSeconds(ctx.cfg.hostkeyCacheSeconds.toLong())
        val at = cachedAt
        if (at != null && Duration.between(at, now) < ttl) return cached
        if (at != null) {
            startRefresh()
            return cached
        }
        startRefresh()
        withTimeoutOrNull(COLD_WAIT_MS) {
            while (cachedAt == null && refreshing.get()) delay(20)
        }
        return cached
    }

    /** Wait until the in-flight inventory refresh finishes. Used by tests. */
    suspend fun awaitRefresh() {
        while (refreshing.get()) delay(20)
    }

    private fun startRefresh() {
        if (!refreshing.compareAndSet(false, true)) return
        scope.launch {
            try {
                refreshNow()
            } finally {
                refreshing.set(false)
            }
        }
    }

    private suspend fun refreshNow() = mutex.withLock {
        val loaded = runCatching { load() }
        val nowDone = ctx.now()
        val next = loaded.getOrElse {
            log.warn("hoster inventory unavailable: {}", it.message)
            cached
        }
        val merged = if (loaded.isFailure || (next.isEmpty() && cached.isNotEmpty())) {
            cached
        } else {
            mergeInventory(cached, seenAt, next, nowDone)
        }
        cached = merged
        seenAt = seenAt.filterKeys { it in merged } + next.keys.associateWith { nowDone }
        cachedAt = nowDone
    }

    private fun mergeInventory(
        previous: Map<String, HostingInfo>,
        seen: Map<String, Instant>,
        fresh: Map<String, HostingInfo>,
        now: Instant,
    ): Map<String, HostingInfo> {
        if (previous.isEmpty()) return fresh
        val out = linkedMapOf<String, HostingInfo>()
        out.putAll(fresh)
        val keepUntil = now.minus(RETAIN_MISSING)
        for ((ip, info) in previous) {
            if (ip in out) continue
            val at = seen[ip] ?: continue
            if (!at.isBefore(keepUntil)) out[ip] = info
        }
        return out
    }

    private suspend fun load(): Map<String, HostingInfo> {
        val tok = session() ?: return emptyMap()
        // Monthly servers appear in list only after update_servers finishes.
        call("eq.php", mapOf("action" to "update_servers", "token" to tok))
        val list = call("eq.php", mapOf("action" to "list", "token" to tok, "full" to "1"))
        val ids = serverIds(list)
        if (ids.isEmpty()) return emptyMap()
        val credit = runCatching { clientCredit(tok) }.getOrNull()
        val out = linkedMapOf<String, HostingInfo>()
        for (id in ids) {
            val show = runCatching { call("eq.php", mapOf("action" to "show", "token" to tok, "id" to id.toString())) }.getOrNull() ?: continue
            val billing = runCatching { call("whmcs.php", mapOf("action" to "get_billing_data", "token" to tok, "id" to id.toString())) }.getOrNull()
            val info = hostingOf(show, billing, credit, ctx.now())
            for (ip in ipsOf(show)) out.putIfAbsent(ip, info)
        }
        return out
    }

    private suspend fun session(): String? {
        val now = ctx.now()
        token?.let { t -> tokenUntil?.let { if (now.isBefore(it)) return t } }
        val key = ctx.cfg.hostkeyApiKey ?: return null
        val res = call("auth.php", mapOf("action" to "login", "key" to key))
        val result = res["result"]
        val tok = when (result) {
            is JsonObject -> result.str("token")
            is JsonPrimitive -> result.contentOrNull?.takeIf { it != "OK" }
            else -> res.str("token")
        } ?: return null
        token = tok
        val exp = (result as? JsonObject)?.long("token_expire")
        tokenUntil = if (exp != null && exp > 0) Instant.ofEpochSecond(exp).minusSeconds(30) else now.plusSeconds(600)
        return tok
    }

    private suspend fun clientCredit(tok: String): String? {
        val res = call("whmcs.php", mapOf("action" to "get_client", "token" to tok))
        val client = res["client"] as? JsonObject ?: res
        return client.str("credit") ?: (client["client"] as? JsonObject)?.str("credit")
    }

    private suspend fun call(path: String, form: Map<String, String>): JsonObject = post(path, form)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val RETAIN_MISSING: Duration = Duration.ofHours(1)
        private const val COLD_WAIT_MS = 2_500L
        private val http by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build() }

        suspend fun defaultPost(base: String, path: String, form: Map<String, String>): JsonObject = withContext(Dispatchers.IO) {
            val body = form.entries.joinToString("&") { (k, v) ->
                URLEncoder.encode(k, StandardCharsets.UTF_8) + "=" + URLEncoder.encode(v, StandardCharsets.UTF_8)
            }
            val req = HttpRequest.newBuilder(URI(base.trimEnd('/') + "/" + path.trimStart('/')))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val res = http.send(req, HttpResponse.BodyHandlers.ofString())
            check(res.statusCode() in 200..299) { "HTTP ${res.statusCode()}" }
            json.parseToJsonElement(res.body()).jsonObject
        }

        internal fun serverIds(list: JsonObject): List<Int> {
            val servers = list["servers"] ?: return emptyList()
            if (servers !is JsonArray) return emptyList()
            return servers.mapNotNull { el ->
                when (el) {
                    is JsonPrimitive -> el.intOrNull ?: el.contentOrNull?.toIntOrNull()
                    is JsonObject -> el.int("id")
                    else -> null
                }
            }
        }

        internal fun ipsOf(show: JsonObject): List<String> {
            val ips = mutableListOf<String>()
            fun take(el: JsonElement?) {
                when (el) {
                    is JsonPrimitive -> el.contentOrNull?.let { if (looksLikeIp(it)) ips += it }
                    is JsonObject -> {
                        el.str("IP")?.let { ips += it }
                        el.str("ip")?.let { ips += it }
                    }
                    is JsonArray -> el.forEach(::take)
                    else -> {}
                }
            }
            take(show["IP"])
            take(show["ip"])
            take(show["additional_ips"])
            take(show["ip_list"])
            (show["server_data"] as? JsonObject)?.let { data ->
                take(data["IP"])
                take(data["ip"])
                take(data["additional_ips"])
                take(data["ip_list"])
            }
            take(show["interfaces"])
            return ips.map { it.trim() }.filter { looksLikeIp(it) }.distinct()
        }

        internal fun hostingOf(show: JsonObject, billing: JsonObject?, credit: String?, now: Instant): HostingInfo {
            val data = show["server_data"] as? JsonObject ?: show
            val place = show["location"] as? JsonObject
            val loc = place?.str("dc_location")
                ?: place?.str("location")
                ?: place?.str("country")
                ?: place?.str("region")
                ?: data.str("location")
                ?: data.str("dc_location")
                ?: show.str("location")
            val due = billing?.str("next_due_date") ?: data.str("due_date")
            val days = billing?.int("days_left") ?: data.int("days_left") ?: daysUntil(due, now)
            val limitRaw = data.dbl("limit_traffic") ?: 0.0
            // The monthly quota is billed on outgoing traffic. Incoming plus outgoing doubles the figure.
            val usedRaw = data.dbl("trafficPeriodOutBilling")?.takeIf { it > 0.0 }
                ?: data.dbl("trafficPeriodOut")
                ?: 0.0
            // Outgoing counters are gigabytes. The plan limit is terabytes unless the figure is larger than 100.
            val limitTb = if (limitRaw > 100.0) limitRaw / 1000.0 else limitRaw
            val usedTb = usedRaw / 1000.0
            val reset = data.str("datePeriod")?.take(10) ?: due
            val shape = show["shape"] as? JsonObject
            val shaper = shape?.bool("active") ?: data.int("IsShape")?.let { it != 0 }
            val port = shape?.int("speed_mbps") ?: data.int("limit_bands")
            val cycle = billing?.str("billing_cycle")
            val recurring = billing?.str("billing_reccuring") ?: billing?.str("billing_recurring")
            val suffix = billing?.str("currencysuffix") ?: billing?.str("currencyprefix") ?: ""
            val hourly = cycle?.contains("hour", ignoreCase = true) == true
            val tariff = recurring?.let { amount -> listOf(amount, suffix).filter { it.isNotBlank() }.joinToString(" ") }
            val status = billing?.str("billing_status") ?: data.str("status") ?: data.str("Condition_Component")
            val reason = listOf(
                billing?.str("suspend_reason"),
                billing?.str("suspend_reason_service"),
                billing?.str("suspend_reason_server"),
                data.str("suspend_reason_server"),
            ).firstOrNull { !it.isNullOrBlank() }
            val hostName = data.str("hostname") ?: data.str("name") ?: show.str("hostname")
            return HostingInfo(
                location = loc,
                hostname = hostName,
                dueDate = due,
                daysRemaining = days,
                trafficUsedTb = usedTb,
                trafficLimitTb = limitTb.takeIf { it > 0 },
                trafficReset = reset,
                overQuota = limitTb > 0 && usedTb > limitTb,
                portMbps = port?.takeIf { it > 0 },
                shaperActive = shaper,
                rentalStatus = status,
                suspendReason = reason,
                monthlyTariff = tariff.takeIf { !hourly },
                hourlyRate = tariff.takeIf { hourly },
                credit = credit.takeIf { hourly || !it.isNullOrBlank() },
                billingCycle = cycle,
            )
        }

        private fun daysUntil(due: String?, now: Instant): Int? {
            val day = due?.take(10) ?: return null
            return runCatching { ChronoUnit.DAYS.between(LocalDate.ofInstant(now, ZoneOffset.UTC), LocalDate.parse(day)).toInt() }.getOrNull()
        }

        private fun looksLikeIp(s: String) = s.any { it == '.' || it == ':' } && s.all { it.isDigit() || it == '.' || it == ':' || it in 'a'..'f' || it in 'A'..'F' }

        private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() && it != "null" }
        private fun JsonObject.int(k: String) = (this[k] as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
        private fun JsonObject.long(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
        private fun JsonObject.dbl(k: String) = (this[k] as? JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }
        private fun JsonObject.bool(k: String) = (this[k] as? JsonPrimitive)?.let { it.booleanOrNull ?: it.contentOrNull?.let { v -> v == "1" || v.equals("true", true) } }
    }
}
