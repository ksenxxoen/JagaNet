package dev.jaganet.server

import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Paid purchases start now or after current paid time. Gifts and invite rewards do not delay them. */
class PaidPeriodTest {
    private suspend fun Harness.grant(userId: String, source: String, days: Long) = ctx.db.run {
        it.exec(
            """INSERT INTO subscriptions (user_id, product_id, source, status, started_at, expires_at, external_id, tariff_name, device_limit)
               VALUES (?::uuid, 'gift', ?, 'active', ?, ?, ?, 'Pro', 5)""",
            userId, source, clock, clock.plus(Duration.ofDays(days)), "$source-${UUID.randomUUID()}",
        )
    }

    private suspend fun Harness.paidRow(userId: String) = ctx.db.run {
        it.one(
            """SELECT started_at, expires_at FROM subscriptions
                WHERE user_id=?::uuid AND source NOT IN ('referral','test') ORDER BY started_at DESC LIMIT 1""",
            userId,
        )!!
    }

    @Test fun `a test gift does not push the paid period into the future`() = harness {
        val u = signIn("gift@example.com")
        grant(u.session.user.id, "test", 365)
        val giftEnd = clock.plus(Duration.ofDays(365))
        buy(u.api, MONTH)
        val paid = paidRow(u.session.user.id)
        assertEquals(clock, paid.instant("started_at"))
        assertEquals(clock.atZone(java.time.ZoneOffset.UTC).plusMonths(1).toInstant(), paid.instant("expires_at"))
        // Gift stays; access lasts until the later end.
        assertEquals(giftEnd.toString(), u.api.me().entitlement.expiresAt)
        assertEquals(paid.instant("expires_at").toString(), u.api.me().entitlement.paidUntil)
        assertTrue(giftEnd > paid.instant("expires_at"))
    }

    @Test fun `a renewal starts after the current paid period`() = harness {
        val u = signIn("renew@example.com")
        buy(u.api, MONTH)
        val firstEnd = paidRow(u.session.user.id).instant("expires_at")
        clock = clock.plusSeconds(1)
        buy(u.api, YEAR)
        val second = paidRow(u.session.user.id)
        assertEquals(firstEnd, second.instant("started_at"))
        assertEquals(firstEnd.atZone(java.time.ZoneOffset.UTC).plusMonths(12).toInstant(), second.instant("expires_at"))
        assertEquals(second.instant("expires_at").toString(), u.api.me().entitlement.paidUntil)
    }

    @Test fun `referral bonus days do not delay a purchase`() = harness {
        val u = signIn("bonus@example.com")
        grant(u.session.user.id, "referral", 14)
        buy(u.api, MONTH)
        val paid = paidRow(u.session.user.id)
        assertEquals(clock, paid.instant("started_at"))
        val bonusEnd = clock.plus(Duration.ofDays(14))
        val paidEnd = paid.instant("expires_at")
        assertEquals(maxOf(bonusEnd, paidEnd).toString(), u.api.me().entitlement.expiresAt)
        assertEquals(paidEnd.toString(), u.api.me().entitlement.paidUntil)
    }
}
