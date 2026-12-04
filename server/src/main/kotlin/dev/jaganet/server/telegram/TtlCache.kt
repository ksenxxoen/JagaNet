package dev.jaganet.server.telegram

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * A small time-limited cache (issue #160): what the menu shows changes rarely, and a tap should not
 * wait for five queries every time. Entries live [ttl]; payments, admin changes, rewards and devices
 * drop them at once ([invalidate]), so the short TTL only covers changes nobody announced.
 */
class TtlCache<K : Any, V : Any>(private val ttl: Duration, private val nanos: () -> Long = System::nanoTime) {
    private class Entry<V>(val value: V, val at: Long)

    private val map = ConcurrentHashMap<K, Entry<V>>()
    /** Bumped by every invalidation: a value loaded before it is not stored (it may be stale). */
    private val version = java.util.concurrent.atomic.AtomicLong()

    suspend fun get(key: K, load: suspend () -> V): V {
        val now = nanos()
        map[key]?.let { if (now - it.at < ttl.toNanos()) return it.value }
        val before = version.get()
        val v = load()
        if (version.get() == before) map[key] = Entry(v, now)
        if (map.size > MAX) map.entries.removeIf { now - it.value.at >= ttl.toNanos() }
        return v
    }

    fun invalidate(key: K) { version.incrementAndGet(); map.remove(key) }
    fun clear() { version.incrementAndGet(); map.clear() }

    private companion object {
        const val MAX = 10_000
    }
}
