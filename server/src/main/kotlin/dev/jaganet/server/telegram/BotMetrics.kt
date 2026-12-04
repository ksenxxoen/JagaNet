package dev.jaganet.server.telegram

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedDeque
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * How fast the bot is (issue #160): the time of each Bot API call by method, the time to handle
 * an update, errors and timeouts. Kept in memory for the last hour; the monitoring page shows
 * p50 / p95 and the counts. Method names only: no token, no URL, no chat.
 */
class BotMetrics(private val now: () -> Instant = Instant::now, private val window: Duration = Duration.ofHours(1)) {
    private class Sample(val at: Instant, val method: String, val ms: Long, val error: Boolean, val timeout: Boolean)

    private val calls = ConcurrentLinkedDeque<Sample>()
    private val updates = ConcurrentLinkedDeque<Sample>()

    fun call(method: String, ms: Long, error: Boolean = false, timeout: Boolean = false) = add(calls, Sample(now(), method, ms, error, timeout))
    fun update(ms: Long, slowest: String?) = add(updates, Sample(now(), slowest ?: "", ms, false, false))

    private fun add(q: ConcurrentLinkedDeque<Sample>, s: Sample) {
        q.addLast(s)
        val from = s.at.minus(window)
        while (true) {
            val head = q.peekFirst() ?: break
            if (head.at >= from && q.size <= MAX) break
            q.pollFirst()
        }
    }

    /** What the monitoring page shows. Null fields when there were no samples in the window. */
    data class Snapshot(
        val calls: Int,
        val callP50: Long?,
        val callP95: Long?,
        val updates: Int,
        val updateP50: Long?,
        val updateP95: Long?,
        val errors: Int,
        val timeouts: Int,
        /** method to (count, p50, p95), slowest p95 first. */
        val byMethod: List<Triple<String, Int, Pair<Long, Long>>>,
    )

    fun snapshot(): Snapshot {
        val from = now().minus(window)
        val c = calls.filter { it.at >= from }
        val u = updates.filter { it.at >= from }
        val byMethod = c.groupBy { it.method }.map { (m, list) -> Triple(m, list.size, pct(list, 50)!! to pct(list, 95)!!) }
            .sortedByDescending { it.third.second }
        return Snapshot(
            c.size, pct(c, 50), pct(c, 95), u.size, pct(u, 50), pct(u, 95),
            c.count { it.error }, c.count { it.timeout }, byMethod,
        )
    }

    private fun pct(list: List<Sample>, p: Int): Long? {
        if (list.isEmpty()) return null
        val sorted = list.map { it.ms }.sorted()
        return sorted[((sorted.size - 1) * p / 100.0).toInt().coerceIn(0, sorted.size - 1)]
    }

    companion object {
        private const val MAX = 20_000
    }
}

/** The slowest Bot API call while handling one update, for the "update handled in N ms" warning. */
class UpdateTrace : AbstractCoroutineContextElement(UpdateTrace) {
    companion object Key : CoroutineContext.Key<UpdateTrace>

    @Volatile var slowest: String? = null
        private set
    @Volatile private var slowestMs = -1L

    @Synchronized
    fun record(method: String, ms: Long) {
        if (ms > slowestMs) { slowestMs = ms; slowest = "$method $ms ms" }
    }
}

/** [api] with every call timed into [metrics] and the current [UpdateTrace]. */
class MeteredTelegramApi(private val api: TelegramApi, private val metrics: BotMetrics) : TelegramApi {
    override suspend fun call(method: String, params: JsonObject, upload: Upload?): JsonElement {
        val started = System.nanoTime()
        var error = false
        var timeout = false
        try {
            return api.call(method, params, upload)
        } catch (e: TelegramException) {
            // Telegram's own refusals (400 "message is not modified" and the like) are answers, not failures of the channel.
            error = e.code <= 0 || e.code >= 500 || e.code == 429
            timeout = e.timeout
            throw e
        } catch (e: CancellationException) {
            throw e
        } finally {
            val ms = (System.nanoTime() - started) / 1_000_000L
            metrics.call(method, ms, error, timeout)
            coroutineContext[UpdateTrace]?.record(method, ms)
        }
    }
}
