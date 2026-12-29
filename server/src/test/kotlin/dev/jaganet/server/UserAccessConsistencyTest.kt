package dev.jaganet.server

import dev.jaganet.api.PlanId
import dev.jaganet.server.services.AccessKind
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Every surface that shows one user's access uses the same current-access result:
 * paid, free period, or none. Cancelled rows never count as current.
 */
class UserAccessConsistencyTest {
    @Test fun `paid, free period, cancelled test, referral and no access agree on every surface`() = harness(mapOf("FREE_DAYS" to "7")) {
        val owner = signIn("owner@test.dev")
        val paid = signIn("paid@example.com")
        buy(paid.api)

        val expired = signIn("expired@example.com")
        buy(expired.api)
        ctx.db.run {
            it.exec(
                "UPDATE subscriptions SET started_at=?, expires_at=? WHERE user_id=?::uuid",
                clock.minus(Duration.ofDays(40)), clock.minus(Duration.ofDays(10)), expired.session.user.id,
            )
            it.exec(
                "UPDATE users SET created_at=?, free_period_started_at=? WHERE id=?::uuid",
                clock.minus(Duration.ofDays(40)), clock.minus(Duration.ofDays(40)), expired.session.user.id,
            )
        }

        val free = signIn("free@example.com")

        val freeOver = signIn("freeover@example.com")
        ctx.db.run {
            it.exec(
                "UPDATE users SET created_at=?, free_period_started_at=? WHERE id=?::uuid",
                clock.minus(Duration.ofDays(10)), clock.minus(Duration.ofDays(10)), freeOver.session.user.id,
            )
        }

        val cancelled = signIn("cancelled@example.com")
        ctx.db.run {
            it.exec(
                """INSERT INTO subscriptions (user_id, product_id, source, status, started_at, expires_at, external_id, tariff_name)
                   VALUES (?::uuid, 'pro', 'test', 'cancelled', ?, ?, ?, 'Pro')""",
                cancelled.session.user.id, clock.minus(Duration.ofDays(1)), clock.plus(Duration.ofDays(400)),
                "cancel-${UUID.randomUUID()}",
            )
        }

        val referral = signIn("referral@example.com")
        ctx.db.run {
            it.exec(
                """INSERT INTO subscriptions (user_id, product_id, source, status, started_at, expires_at, external_id, tariff_name)
                   VALUES (?::uuid, 'referral', 'referral', 'active', ?, ?, ?, NULL)""",
                referral.session.user.id, clock, clock.plus(Duration.ofDays(14)), "ref-${UUID.randomUUID()}",
            )
        }

        val none = signIn("none@example.com")
        ctx.db.run {
            it.exec(
                "UPDATE users SET created_at=?, free_period_started_at=? WHERE id=?::uuid",
                clock.minus(Duration.ofDays(10)), clock.minus(Duration.ofDays(10)), none.session.user.id,
            )
        }

        data class Case(val email: String, val id: String, val api: dev.jaganet.api.ApiClient, val kind: AccessKind)
        val cases = listOf(
            Case("paid@example.com", paid.session.user.id, paid.api, AccessKind.PAID),
            Case("expired@example.com", expired.session.user.id, expired.api, AccessKind.NONE),
            Case("free@example.com", free.session.user.id, free.api, AccessKind.FREE_PERIOD),
            Case("freeover@example.com", freeOver.session.user.id, freeOver.api, AccessKind.NONE),
            Case("cancelled@example.com", cancelled.session.user.id, cancelled.api, AccessKind.FREE_PERIOD),
            Case("referral@example.com", referral.session.user.id, referral.api, AccessKind.PAID),
            Case("none@example.com", none.session.user.id, none.api, AccessKind.NONE),
        )

        for (c in cases) {
            val access = ctx.db.run { sql -> services.ent.currentAccess(sql, c.id) }
            assertEquals(c.kind, access.kind, c.email)

            val me = c.api.me().entitlement
            if (c.kind == AccessKind.PAID) {
                assertEquals(PlanId.PRO, me.plan, c.email)
                assertEquals(access.accessUntil?.toString(), me.expiresAt, c.email)
                assertFalse(me.freeEnded, c.email)
            } else {
                assertEquals(PlanId.FREE, me.plan, c.email)
                assertEquals(access.entitlement.expiresAt, me.expiresAt, c.email)
                assertEquals(c.kind == AccessKind.NONE, me.freeEnded, c.email)
            }

            val card = services.control.card(c.id)
            assertEquals(access.adminState(), card.user.state, c.email)
            assertEquals(if (c.kind == AccessKind.PAID) access.planName else null, card.user.tariffName, c.email)
            assertEquals(if (c.kind == AccessKind.NONE) null else access.accessUntil?.toString(), card.user.accessUntil, c.email)
            assertEquals(access.periodStart?.toString(), card.startedAt, c.email)
            assertEquals(access.daysLeft, card.user.daysLeft, c.email)

            val listed = services.control.search(c.email).users.single()
            assertEquals(card.user.state, listed.state, c.email)
            assertEquals(card.user.accessUntil, listed.accessUntil, c.email)
            assertEquals(card.user.tariffName, listed.tariffName, c.email)
            assertEquals(card.user.daysLeft, listed.daysLeft, c.email)

            val analytics = owner.api.analyticsUsers(period = "all", q = c.email, page = 1, pageSize = 10)
            val row = analytics.users.single { it.email == c.email }
            val commercial = assertNotNull(row.commercial, c.email)
            assertEquals(access.planName, commercial.planName, c.email)
            assertEquals(access.accessUntil?.toString(), commercial.expiresAt, c.email)
            if (c.kind != AccessKind.NONE && access.accessUntil != null) {
                assertEquals(access.daysLeft, commercial.daysLeft, c.email)
            }
            when (c.kind) {
                AccessKind.PAID -> assertTrue(commercial.subStatus in setOf("active", "expiring_soon"), c.email)
                AccessKind.FREE_PERIOD -> assertEquals("trial", commercial.subStatus, c.email)
                AccessKind.NONE -> assertTrue(commercial.subStatus in setOf("expired", "free", "none"), c.email)
            }

            val detail = owner.api.analyticsUser(c.id, "all")
            assertEquals(commercial.subStatus, detail.user.commercial?.subStatus, c.email)
            assertEquals(commercial.expiresAt, detail.user.commercial?.expiresAt, c.email)
            assertEquals(commercial.planName, detail.user.commercial?.planName, c.email)
            val registered = detail.commercial!!.funnel.first { it.key == "registered" }
            for (step in detail.commercial!!.funnel) {
                if (step.at != null) assertTrue(step.at!! >= registered.at!!, "${c.email} ${step.key} before registration")
            }
            if (c.email == "cancelled@example.com") {
                assertEquals("trial", commercial.subStatus)
                assertTrue(commercial.planName != "Pro")
                assertTrue(card.subscriptions.any { it.status == "cancelled" })
            }
        }
    }
}
