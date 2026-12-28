package dev.jaganet.server

import dev.jaganet.api.AnalyticsUser
import dev.jaganet.api.TrafficSplit
import dev.jaganet.server.services.parseAnalyticsUserSort
import dev.jaganet.server.services.parseAnalyticsUsersQuery
import dev.jaganet.server.services.sortAnalyticsUsers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AnalyticsUserSortTest {
    private fun user(
        id: String,
        email: String = "$id@example.com",
        name: String = email,
        plan: String = "free",
        devices: Int = 1,
        active: Int = 1,
        servers: List<String> = listOf("Node 1"),
        down: Long = 0,
        up: Long = 0,
        torrentDown: Long = 0,
        lastSeenAt: String? = "2026-10-15T12:00:00Z",
        telegramUsername: String? = null,
    ) = AnalyticsUser(
        id, name, email, plan, devices, active, servers, TrafficSplit(down, up, torrentDown, 0),
        lastSeenAt, telegramUsername,
    )

    @Test fun `sort keys and unknown values`() {
        assertEquals("traffic" to true, parseAnalyticsUserSort("-traffic"))
        assertEquals("user" to false, parseAnalyticsUserSort("user"))
        assertFailsWith<dev.jaganet.server.AppError> { parseAnalyticsUserSort("nope") }
        assertFailsWith<dev.jaganet.server.AppError> { parseAnalyticsUsersQuery(null, "gold", null, null, null) }
        assertFailsWith<dev.jaganet.server.AppError> { parseAnalyticsUsersQuery(null, null, "away", null, null) }
        val q = parseAnalyticsUsersQuery("  Ann ", "pro", "online", " n1 ", "-seen")
        assertEquals("Ann", q.q)
        assertEquals("pro", q.plan)
        assertEquals("n1", q.node)
        assertEquals("-seen", q.sort)
    }

    @Test fun `sort puts empty values last and covers every key`() {
        val anna = user("a", name = "Anna", plan = "pro", devices = 3, active = 2, down = 100, up = 50, torrentDown = 15)
        val ben = user("b", name = "Ben", plan = "free", devices = 1, active = 1, servers = listOf("East", "West"), down = 10, up = 5, lastSeenAt = "2026-10-01T12:00:00Z")
        val cara = user("c", email = "tg1@telegram.invalid", name = "tg1@telegram.invalid", plan = "test", devices = 0, active = 0, servers = emptyList(), lastSeenAt = null, telegramUsername = "cara")
        val rows = listOf(cara, anna, ben)
        assertEquals(listOf("c", "a", "b"), sortAnalyticsUsers(rows, "user").map { it.id })
        assertEquals(listOf("a", "b", "c"), sortAnalyticsUsers(rows, "-traffic").map { it.id })
        assertEquals(listOf("c", "b", "a"), sortAnalyticsUsers(rows, "traffic").map { it.id })
        assertEquals(listOf("c", "b", "a"), sortAnalyticsUsers(rows, "down").map { it.id })
        assertEquals(listOf("a", "b", "c"), sortAnalyticsUsers(rows, "-up").map { it.id })
        assertEquals(listOf("a", "c", "b"), sortAnalyticsUsers(rows, "-plan").map { it.id })
        assertEquals(listOf("c", "b", "a"), sortAnalyticsUsers(rows, "devices").map { it.id })
        assertEquals(listOf("a", "b", "c"), sortAnalyticsUsers(rows, "-allDevices").map { it.id })
        assertEquals(listOf("b", "a", "c"), sortAnalyticsUsers(rows, "servers").map { it.id })
        assertEquals(listOf("a", "b", "c"), sortAnalyticsUsers(rows, "-torrents").map { it.id })
        assertEquals(listOf("b", "a", "c"), sortAnalyticsUsers(rows, "seen").map { it.id })
        assertEquals(listOf("a", "b", "c"), sortAnalyticsUsers(rows, "-seen").map { it.id })
        assertEquals(listOf("a", "b", "c"), sortAnalyticsUsers(rows, "email").map { it.id })
    }
}
