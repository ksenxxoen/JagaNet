package dev.jaganet.server

import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyticsUsersChartTest {
    @Test fun `chart buckets paid trial and payments, matches KPI cards, honours filters`() = harness(mapOf("FREE_DAYS" to "10")) {
        val owner = signIn("owner@test.dev").api
        val paid = signIn("paid@example.com")
        signIn("trial@example.com")
        val code = ctx.db.run { it.one("SELECT referral_code FROM users WHERE id=?::uuid", paid.session.user.id)!!.str("referral_code") }
        signIn("guest@example.com", referral = code)
        buy(paid.api)

        val list = owner.analyticsUsers(period = "30d", mode = "commercial", page = 1, pageSize = 50)
        val chart = owner.analyticsUsersChart(period = "30d")
        assertEquals("day", chart.bucket)
        assertTrue(chart.points.size >= 29)
        val last = chart.points.last()
        val kpi = list.commercialSummary!!
        assertEquals(kpi.paidActive, last.paidActive)
        assertEquals(kpi.trialActive, last.trial)
        assertTrue(chart.points.sumOf { it.payCount } >= 1)
        assertTrue(chart.points.sumOf { it.paySumMinor } >= 30_000)
        assertTrue(chart.points.sumOf { it.firstPays } >= 1)
        assertTrue(last.paidActive >= 1)
        assertTrue(last.trial >= 1)

        val paidOnly = owner.analyticsUsersChart(period = "30d", payment = "paid")
        assertTrue(paidOnly.filteredUsers >= 1)
        assertTrue(paidOnly.points.last().paidActive >= 1)
        assertEquals(0, paidOnly.points.last().trial)
        assertTrue(paidOnly.snapshotsFiltered)
        assertNull(paidOnly.points.last().churnRisk)

        services.analyticsUsers.captureSegmentSnapshot()
        val snapped = owner.analyticsUsersChart(period = "30d")
        assertNotNull(snapped.snapshotFrom)
        assertEquals(kpi.churnRisk, snapped.points.last().churnRisk)
        assertEquals(kpi.hotLeads, snapped.points.last().hotLeads)
    }

    @Test fun `referral and test access without payment stay out of active paid, cancelled rows ignored`() = harness {
        val owner = signIn("owner@test.dev").api
        val host = signIn("host@example.com")
        val code = ctx.db.run { it.one("SELECT referral_code FROM users WHERE id=?::uuid", host.session.user.id)!!.str("referral_code") }
        val guest = signIn("ref@example.com", referral = code)
        val cancelled = signIn("gone@example.com")
        buy(cancelled.api)
        ctx.db.run { sql ->
            sql.exec(
                """INSERT INTO subscriptions (user_id, product_id, source, external_id, started_at, expires_at, status)
                   VALUES (?::uuid,'month','referral','ref-only',?,?, 'active')""",
                guest.session.user.id, clock.minus(Duration.ofDays(1)), clock.plus(Duration.ofDays(10)),
            )
            sql.exec(
                """INSERT INTO subscriptions (user_id, product_id, source, external_id, started_at, expires_at, status)
                   VALUES (?::uuid,'month','test','test-only',?,?, 'active')""",
                host.session.user.id, clock.minus(Duration.ofDays(1)), clock.plus(Duration.ofDays(3)),
            )
            sql.exec(
                "UPDATE subscriptions SET status='cancelled', cancelled_at=? WHERE user_id=?::uuid",
                clock, cancelled.session.user.id,
            )
        }
        val chart = owner.analyticsUsersChart(period = "7d")
        val list = owner.analyticsUsers(period = "7d", page = 1, pageSize = 50)
        assertEquals(list.commercialSummary!!.paidActive, chart.points.last().paidActive)
        assertEquals(list.commercialSummary!!.trialActive, chart.points.last().trial)
        assertEquals(0, chart.points.last().paidActive)
    }

    @Test fun `chart is owner only`() = harness {
        val user = signIn("user@example.com")
        assertEquals("FORBIDDEN", code { user.api.analyticsUsersChart() })
    }
}
