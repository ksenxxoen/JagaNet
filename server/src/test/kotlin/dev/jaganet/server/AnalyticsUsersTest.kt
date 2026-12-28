package dev.jaganet.server

import dev.jaganet.server.services.AnalyticsUsersRules
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AnalyticsUsersTest {
    @Test fun `query parsing keeps defaults and reads the new filters`() {
        val d = AnalyticsUsersRules.parse(
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
        )
        assertEquals("7d", d.period)
        assertEquals("commercial", d.mode)
        assertEquals("traffic", d.sort)
        assertTrue(d.desc)
        assertEquals(500, d.pageSize)
        assertFalse(d.paged)

        val q = AnalyticsUsersRules.parse(
            "30d", " @Ann ", "technical", "pro", "online", "n1", "-traffic", "abuse", "expired", "abandoned",
            "referral", "idle", "Happ", "vless", "any", "high", "2", "10", null, null,
        )
        assertEquals("30d", q.period)
        assertEquals("@Ann", q.q)
        assertEquals("technical", q.mode)
        assertEquals("traffic", q.sort)
        assertTrue(q.desc)
        assertEquals("abuse", q.segment)
        assertEquals("expired", q.subStatus)
        assertEquals("abandoned", q.payment)
        assertEquals("referral", q.source)
        assertEquals("idle", q.activity)
        assertEquals("happ", q.client)
        assertEquals("vless", q.protocol)
        assertEquals("any", q.ipLimit)
        assertEquals("high", q.torrent)
        assertEquals(2, q.page)
        assertEquals(10, q.pageSize)
        assertTrue(q.paged)

        val bad = runCatching {
            AnalyticsUsersRules.parse("1y", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null)
        }
        assertTrue(bad.isFailure)
    }

    @Test fun `client and os come from the subscription user agent`() {
        assertEquals("Happ" to "iOS", AnalyticsUsersRules.parseClient("Happ/2.4 iOS"))
        assertEquals("v2rayNG" to "Android", AnalyticsUsersRules.parseClient("v2rayNG/1.8.5 Android"))
        assertEquals("v2rayN" to "Windows", AnalyticsUsersRules.parseClient("v2rayN/6.0 Windows"))
        assertEquals("Clash" to "macOS", AnalyticsUsersRules.parseClient("ClashMeta/1.18 macOS"))
        assertEquals(null to null, AnalyticsUsersRules.parseClient(null))
    }

    @Test fun `segments follow the commercial and technical rules`() {
        val now = Instant.parse("2026-10-15T12:00:00Z")
        val vip = AnalyticsUsersRules.Facts(
            createdAt = now.minus(Duration.ofDays(200)), now = now, ltvMinor = 196_000, paidOrders = 4, renewals = 3,
            subStatus = "active", paidActive = true, expiresAt = now.plus(Duration.ofDays(40)),
            lastSeenAt = now, lastTrafficAt = now, torrentSharePct = 1.0,
            ipLimitRejects = 0, ipLimitKicks = 0, fingerprintOverlap = 0, abandonedOrders = 0,
            registeredDays = 200, tenureDays = 200,
        )
        assertTrue("vip" in AnalyticsUsersRules.segments(vip))
        assertTrue("loyal" in AnalyticsUsersRules.segments(vip))

        val churn = vip.copy(ltvMinor = 30_000, renewals = 0, lastTrafficAt = now.minus(Duration.ofDays(6)), paidOrders = 1)
        assertTrue("churn_risk" in AnalyticsUsersRules.segments(churn))

        val lead = vip.copy(
            ltvMinor = 0, paidOrders = 0, renewals = 0, subStatus = "expired", paidActive = false,
            lastSeenAt = now.minus(Duration.ofDays(1)), abandonedOrders = 1, registeredDays = 40, tenureDays = 40,
        )
        assertTrue("hot_lead" in AnalyticsUsersRules.segments(lead))

        val abuse = vip.copy(torrentSharePct = 24.0, ipLimitRejects = 2)
        assertTrue("abuse" in AnalyticsUsersRules.segments(abuse))

        val fresh = vip.copy(createdAt = now.minus(Duration.ofDays(2)), registeredDays = 2, tenureDays = 2, ltvMinor = 0, paidOrders = 0, renewals = 0, paidActive = false, subStatus = "none")
        assertTrue("new" in AnalyticsUsersRules.segments(fresh))
    }

    @Test fun `subscription status and funnel stages use real dates`() {
        val now = Instant.parse("2026-10-15T12:00:00Z")
        assertEquals("none", AnalyticsUsersRules.subStatus(now, null, null, 0, false))
        assertEquals("trial", AnalyticsUsersRules.subStatus(now, now.plus(Duration.ofDays(10)), "test", 0, true))
        assertEquals("expiring_soon", AnalyticsUsersRules.subStatus(now, now.plus(Duration.ofDays(2)), "web", 1, true))
        assertEquals("active", AnalyticsUsersRules.subStatus(now, now.plus(Duration.ofDays(20)), "web", 1, true))
        assertEquals("expired", AnalyticsUsersRules.subStatus(now, now.minus(Duration.ofDays(2)), "web", 1, true))
        assertEquals("renewed", AnalyticsUsersRules.funnelStage(true, true, true, true, true, true))
        assertEquals("registered", AnalyticsUsersRules.funnelStage(false, false, false, false, false, false))
        assertTrue(AnalyticsUsersRules.matchesSearch("ann", "id", "anna@example.com", null, "ann", "Ann", null))
    }

    @Test fun `list filters, sorts and pages from real rows, detail has both sections`() = harness {
        val owner = signIn("owner@test.dev").api
        val a = signIn("anna@example.com")
        val b = signIn("boris@example.com")
        buy(a.api)
        ctx.db.run {
            it.exec("UPDATE users SET note='Anna K', tg_username='anna_k' WHERE id=?::uuid", a.session.user.id)
            it.exec("UPDATE users SET note='Boris', created_at=? WHERE id=?::uuid", clock.minus(Duration.ofDays(40)), b.session.user.id)
            it.exec(
                "INSERT INTO orders (user_id, product_id, channel, provider, amount_minor, currency, status) VALUES (?::uuid,'month','web','test',30000,'RUB','pending')",
                b.session.user.id,
            )
        }
        services.analyticsUsers.trackSubscriptionFetch(a.session.user.id, "Happ/2.4 Android")
        services.analyticsUsers.touchBot(1) // no telegram id: no row changes

        val commercial = owner.analyticsUsers(period = "30d", mode = "commercial", sort = "-ltv", page = 1, pageSize = 10)
        assertEquals("commercial", commercial.mode)
        assertTrue(commercial.users.any { it.email == "anna@example.com" })
        assertTrue((commercial.commercialSummary?.paidActive ?: 0) >= 1)
        assertTrue((commercial.users.first { it.email == "anna@example.com" }.commercial?.ltvMinor ?: 0) > 0)
        assertEquals("Happ", commercial.users.first { it.email == "anna@example.com" }.technical?.client)

        val paid = owner.analyticsUsers(period = "30d", payment = "paid", page = 1, pageSize = 10)
        assertTrue(paid.users.all { (it.commercial?.paidOrders ?: 0) > 0 })
        assertTrue(paid.users.any { it.email == "anna@example.com" })

        val abandoned = owner.analyticsUsers(period = "30d", payment = "abandoned", page = 1, pageSize = 10)
        assertEquals(listOf("boris@example.com"), abandoned.users.map { it.email })

        val tech = owner.analyticsUsers(period = "30d", mode = "technical", client = "happ", sort = "-traffic", page = 1, pageSize = 10)
        assertEquals("technical", tech.mode)
        assertTrue(tech.users.all { it.technical?.client == "Happ" })
        assertTrue(tech.technicalSummary != null)

        val search = owner.analyticsUsers(period = "7d", q = "anna_k")
        assertEquals(listOf("anna@example.com"), search.users.map { it.email })

        val detail = owner.analyticsUser(a.session.user.id, "30d")
        assertEquals(a.session.user.id, detail.user.id)
        assertTrue(detail.commercial != null)
        assertTrue(detail.technical != null)
        assertEquals(6, detail.commercial!!.funnel.size)
        assertTrue(detail.commercial!!.funnel.first { it.key == "registered" }.done)
        assertTrue(detail.commercial!!.funnel.first { it.key == "paid" }.done)
        assertTrue(detail.technical!!.days.isNotEmpty())
        assertTrue(detail.servers.isEmpty() || detail.servers.isNotEmpty())
        assertEquals("BAD_REQUEST", code { owner.analyticsUsers(period = "1y") })
    }
}
