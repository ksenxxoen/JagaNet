package dev.jaganet.server

import dev.jaganet.api.PlanId
import dev.jaganet.api.ReferralPeriod
import dev.jaganet.server.services.Billing
import kotlin.test.Test
import kotlin.test.assertEquals

class SignupProTest {
    private suspend fun Harness.ent(id: String) = services.ctx.db.run { services.ent.entitlement(it, id) }
    private suspend fun Harness.gifts(id: String) = services.ctx.db.run { it.one("SELECT count(*)::int AS n FROM subscriptions WHERE user_id=?::uuid AND external_id LIKE 'gift:%'", id)!!.int("n") }

    @Test fun `off by default`() = harness {
        val u = signIn("a@example.com")
        assertEquals(PlanId.FREE, ent(u.session.user.id).plan)
    }

    @Test fun `new accounts get a year of Pro once and a gift does not shorten a longer subscription`() = harness(mapOf("SIGNUP_PRO_DAYS" to "365")) {
        val owner = signIn("owner@test.dev")
        assertEquals(0, gifts(owner.session.user.id))

        val u = signIn("a@example.com")
        val e = ent(u.session.user.id)
        assertEquals(PlanId.PRO, e.plan)
        assertEquals(clock.plusSeconds(365 * 86400L).toString(), e.expiresAt)
        assertEquals(5, e.deviceLimit)
        assertEquals(null, e.monthlyDataLimitBytes)
        signIn("a@example.com") // signing in again gives nothing more
        assertEquals(1, gifts(u.session.user.id))
        assertEquals(0, owner.api.adminFinance(ReferralPeriod.ALL).newSubscriptions)

        // A gift takes the later end when a longer active subscription is already there.
        val longer = clock.plusSeconds(14 * 86400L)
        val id = services.ctx.db.tx { sql ->
            val id = sql.one(
                "INSERT INTO users (email, referral_code, created_at) VALUES (?,?,?) RETURNING id",
                "longer@example.com", "LONGER01", clock,
            )!!.str("id")
            sql.exec(
                """INSERT INTO subscriptions (user_id, product_id, source, external_id, started_at, expires_at, auto_renew, tariff_name, device_limit, created_at)
                   VALUES (?::uuid,'admin','test',?,?,?,false,'Pro',5,?)""",
                id, "admin:$id", clock, longer, clock,
            )
            Billing.grantSignupPro(sql, id, 1, clock)
            id
        }
        assertEquals(longer.toString(), ent(id).expiresAt)
        assertEquals(1, gifts(id))
    }
}
