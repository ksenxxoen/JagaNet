package dev.jaganet.server.services

import dev.jaganet.api.AppLoginInfo
import dev.jaganet.api.AppLoginPollRes
import dev.jaganet.api.AppLoginStartRes
import dev.jaganet.api.DeviceInfo
import dev.jaganet.api.Platform
import dev.jaganet.api.ErrorCode
import dev.jaganet.api.PairingCodeRes
import dev.jaganet.api.Role
import dev.jaganet.api.SessionRes
import dev.jaganet.api.User
import dev.jaganet.api.i18n.Lang
import org.slf4j.LoggerFactory
import dev.jaganet.server.AppError
import dev.jaganet.server.Ctx
import dev.jaganet.server.db.Row
import dev.jaganet.server.db.Sql
import dev.jaganet.server.badRequest
import dev.jaganet.server.notFound
import dev.jaganet.server.unauthorized
import java.time.Duration

private val OTP_TTL = Duration.ofMinutes(10)
private const val OTP_MAX_ATTEMPTS = 5
private val PAIRING_TTL = Duration.ofMinutes(10)
private val APP_LOGIN_TTL = Duration.ofMinutes(10)
// No 0/O or 1/I: the code is read by eye.
private const val MATCH_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

private val UUID_RE = Regex("^[0-9a-fA-F-]{36}$")

/** [service]: the session's device is a service device (`devices.service`, V25), e.g. the Telegram mini app's, not a device of the user. */
data class Principal(val user: User, val deviceId: String, val tokenHash: String, val service: String? = null)

/** `devices.service` of the Telegram mini app's device (V25). */
const val SERVICE_TG_MINIAPP = "tg_miniapp"

fun Row.toUser() = User(str("id"), str("email"), if (str("role") == "owner") Role.OWNER else Role.USER, instant("created_at").toString())

class AuthService(private val ctx: Ctx) {
    private fun hash(v: String) = Crypto.hmac(ctx.cfg.authSecret, v)

    /** Can people sign in with e-mail codes right now (e-mail set up, or codes shown in test mode)? */
    fun emailSignInAvailable() = ctx.live.showSignInCodes || ctx.mailer.ready()

    suspend fun startEmailLogin(email: String, referral: String?, lang: Lang = Lang.DEFAULT): String {
        if (!emailSignInAvailable()) throw AppError(503, ErrorCode.SERVICE_UNAVAILABLE, "Sign-in by e-mail is temporarily unavailable")
        val code = Crypto.sixDigits()
        ctx.db.run {
            it.exec(
                """INSERT INTO otp_codes (email, code_hash, referral_code, attempts, expires_at) VALUES (?,?,?,0,?)
                   ON CONFLICT (email) DO UPDATE SET code_hash=EXCLUDED.code_hash,
                     referral_code=COALESCE(EXCLUDED.referral_code, otp_codes.referral_code), attempts=0, expires_at=EXCLUDED.expires_at""",
                email, hash("otp:$email:$code"), referral?.uppercase(), ctx.now().plus(OTP_TTL),
            )
        }
        if (ctx.mailer.ready()) {
            try {
                ctx.mailer.sendLoginCode(email, code, lang)
            } catch (e: Exception) {
                LoggerFactory.getLogger("auth").error("sign-in e-mail to $email failed", e)
                if (!ctx.live.showSignInCodes) throw AppError(503, ErrorCode.SERVICE_UNAVAILABLE, "Couldn't send the e-mail, try again later")
            }
        }
        return code
    }

    /* ---- one-time sign-in links: Telegram /login, and the owner's link from the server console ---- */

    private val LINK_TTL = Duration.ofMinutes(15)

    /** A link that signs [userId] in once, within [ttl] (15 minutes; the Telegram bot's are shorter). */
    suspend fun createLoginLink(userId: String, ttl: Duration = LINK_TTL): String {
        val token = Crypto.newToken()
        ctx.db.run { sql ->
            sql.exec("DELETE FROM login_links WHERE expires_at < ?", ctx.now())
            sql.exec("INSERT INTO login_links (token_hash, user_id, expires_at) VALUES (?,?::uuid,?)", hash("link:$token"), userId, ctx.now().plus(ttl))
        }
        return "${ctx.cfg.publicUrl.trimEnd('/')}/#/login?token=$token"
    }

    suspend fun redeemLoginLink(token: String, device: DeviceInfo): SessionRes = ctx.db.tx { sql ->
        val user = sql.one(
            """UPDATE login_links l SET used_at=? FROM users u
                WHERE l.token_hash=? AND l.used_at IS NULL AND l.expires_at > ? AND u.id = l.user_id RETURNING u.*""",
            ctx.now(), hash("link:$token"), ctx.now(),
        ) ?: throw AppError(400, ErrorCode.INVALID_CODE, "This link is used or has expired, ask for a new one")
        createSession(sql, user, device)
    }

    /** The owner's account (made if it doesn't exist yet) and a sign-in link for it. */
    suspend fun ownerLoginLink(): String {
        val email = ctx.cfg.ownerEmail ?: throw AppError(503, ErrorCode.SERVICE_UNAVAILABLE, "OWNER_EMAIL is not set")
        val id = ctx.db.tx { sql ->
            sql.one("SELECT id FROM users WHERE email=?", email)?.str("id")
                ?: sql.one("INSERT INTO users (email, role, referral_code, created_at, free_period_started_at) VALUES (?,'owner',?,?,?) RETURNING id", email, Crypto.referralCode(email), ctx.now(), ctx.now())!!.str("id")
        }
        ctx.db.run { it.exec("UPDATE users SET role='owner' WHERE id=?::uuid", id) }
        return createLoginLink(id)
    }

    suspend fun verifyEmailLogin(email: String, code: String, device: DeviceInfo): SessionRes {
        val h = hash("otp:$email:$code")
        ctx.db.run { sql ->
            val otp = sql.one("SELECT * FROM otp_codes WHERE email=?", email)
            if (otp == null || otp.instant("expires_at") < ctx.now()) throw AppError(400, ErrorCode.INVALID_CODE, "Code expired, ask for a new one")
            if (otp.int("attempts") >= OTP_MAX_ATTEMPTS) throw AppError(429, ErrorCode.TOO_MANY_ATTEMPTS, "Too many attempts, ask for a new code")
            if (!Crypto.safeEqual(otp.str("code_hash"), h)) {
                // Autocommit, outside any transaction, so the failed attempt is never rolled back.
                sql.exec("UPDATE otp_codes SET attempts=attempts+1 WHERE email=?", email)
                throw AppError(400, ErrorCode.INVALID_CODE, "Wrong code")
            }
        }
        return ctx.db.tx { sql ->
            // Consume atomically: of two concurrent requests with the right code only one wins.
            val used = sql.one("DELETE FROM otp_codes WHERE email=? AND code_hash=? AND attempts < ? RETURNING referral_code", email, h, OTP_MAX_ATTEMPTS)
                ?: throw AppError(400, ErrorCode.INVALID_CODE, "Code expired, ask for a new one")
            val user = sql.one("SELECT * FROM users WHERE email=?", email) ?: run {
                val referrer = Referrals.resolve(sql, used.strOrNull("referral_code"))
                val role = if (ctx.cfg.ownerEmail == email) "owner" else "user"
                sql.one(
                    "INSERT INTO users (email, role, referral_code, referred_by, referral_link_id, created_at, free_period_started_at) VALUES (?,?,?,?::uuid,?::uuid,?,?) RETURNING *",
                    email, role, Crypto.referralCode(email), referrer?.userId, referrer?.linkId, ctx.now(), ctx.now(),
                )!!.also {
                    if (role != "owner") Billing.grantSignupPro(sql, it.str("id"), ctx.cfg.signupProDays, ctx.now())
                    ReferralRewards.onSignup(sql, ctx, it.str("id"))
                }
            }
            createSession(sql, user, device)
        }
    }

    fun createSession(sql: Sql, user: Row, device: DeviceInfo): SessionRes {
        val deviceId = sql.one(
            "INSERT INTO devices (user_id, name, platform, last_seen_at) VALUES (?::uuid,?,?,?) RETURNING id",
            user.str("id"), device.name.trim().take(60), device.platform.name.lowercase(), ctx.now(),
        )!!.str("id")
        val token = Crypto.newToken()
        sql.exec("INSERT INTO sessions (token_hash, user_id, device_id) VALUES (?,?::uuid,?::uuid)", hash(token), user.str("id"), deviceId)
        return SessionRes(token, user.toUser(), deviceId)
    }

    /**
     * A session on the user's service device [service] (V25), ending after [ttl]. The device is made
     * once and reused, so signing in again and again (the Telegram mini app does it on every open)
     * adds no devices. It has no tunnel, so it never counts toward the device limit, and device lists
     * leave it out. The device's sessions that have already ended are cleaned up here.
     */
    fun createServiceSession(sql: Sql, user: Row, service: String, name: String, ttl: Duration): SessionRes {
        val userId = user.str("id")
        val now = ctx.now()
        val deviceId = sql.one("SELECT id FROM devices WHERE user_id=?::uuid AND service=? AND removed_at IS NULL", userId, service)?.str("id")
            ?: sql.one(
                """INSERT INTO devices (user_id, name, platform, last_seen_at, service) VALUES (?::uuid,?,'other',?,?)
                   ON CONFLICT (user_id, service) WHERE service IS NOT NULL AND removed_at IS NULL DO UPDATE SET last_seen_at=EXCLUDED.last_seen_at
                   RETURNING id""",
                userId, name, now, service,
            )!!.str("id")
        sql.exec("DELETE FROM sessions WHERE device_id=?::uuid AND expires_at <= ?", deviceId, now)
        val token = Crypto.newToken()
        sql.exec("INSERT INTO sessions (token_hash, user_id, device_id, expires_at) VALUES (?,?::uuid,?::uuid,?)", hash(token), userId, deviceId, now.plus(ttl))
        return SessionRes(token, user.toUser(), deviceId)
    }

    suspend fun authenticate(header: String?): Principal {
        val token = header?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ") ?: throw unauthorized()
        val th = hash(token)
        return ctx.db.run { sql ->
            val row = sql.one(
                """SELECT u.*, s.device_id, d.service AS device_service FROM sessions s
                     JOIN users u ON u.id = s.user_id
                     JOIN devices d ON d.id = s.device_id
                    WHERE s.token_hash=? AND s.revoked_at IS NULL AND d.removed_at IS NULL
                      AND (s.expires_at IS NULL OR s.expires_at > ?)""",
                th, ctx.now(),
            ) ?: throw unauthorized()
            // Blocked by the admin (issue #39): the session stays, every request is refused until unblocked.
            if (row["blocked_at"] != null) throw AppError(403, ErrorCode.FORBIDDEN, "This account is blocked")
            sql.exec("UPDATE sessions SET last_used_at=? WHERE token_hash=?", ctx.now(), th)
            sql.exec("UPDATE devices SET last_seen_at=? WHERE id=?::uuid", ctx.now(), row.str("device_id"))
            Principal(row.toUser(), row.str("device_id"), th, row.strOrNull("device_service"))
        }
    }

    suspend fun logout(p: Principal) = ctx.db.run { it.exec("UPDATE sessions SET revoked_at=? WHERE token_hash=?", ctx.now(), p.tokenHash) }

    /** "Add device": a signed-in device shows a code, the new device types it in. */
    suspend fun createPairingCode(p: Principal): PairingCodeRes = createPairingCodeFor(p.user.id)

    suspend fun createPairingCodeFor(userId: String): PairingCodeRes = ctx.db.run { sql ->
        val expires = ctx.now().plus(PAIRING_TTL)
        sql.exec("DELETE FROM pairing_codes WHERE user_id=?::uuid OR expires_at < ?", userId, ctx.now())
        repeat(5) {
            val code = Crypto.sixDigits()
            val ok = sql.query(
                "INSERT INTO pairing_codes (code_hash, user_id, expires_at) VALUES (?,?::uuid,?) ON CONFLICT DO NOTHING RETURNING 1",
                hash("pair:$code"), userId, expires,
            )
            if (ok.isNotEmpty()) return@run PairingCodeRes(code, expires.toString())
        }
        throw AppError(503, ErrorCode.INTERNAL, "Try again")
    }

    /** An app asks to be signed in from the website. */
    suspend fun startAppLogin(device: DeviceInfo): AppLoginStartRes = ctx.db.run { sql ->
        sql.exec("DELETE FROM app_logins WHERE expires_at < ?", ctx.now())
        val secret = Crypto.newToken()
        val code = (1..4).map { MATCH_ALPHABET[Crypto.randomInt(MATCH_ALPHABET.length)] }.joinToString("")
        val expires = ctx.now().plus(APP_LOGIN_TTL)
        val id = sql.one(
            "INSERT INTO app_logins (secret_hash, device_name, platform, match_code, expires_at) VALUES (?,?,?,?,?) RETURNING id",
            hash("app:$secret"), device.name.trim().take(60), device.platform.name.lowercase(), code, expires,
        )!!.str("id")
        AppLoginStartRes(id, secret, code, "${ctx.cfg.publicUrl.trimEnd('/')}/#/app-login?id=$id", expires.toString())
    }

    private fun appLoginRow(sql: Sql, id: String): Row {
        if (!UUID_RE.matches(id)) throw notFound("This request has expired, start again in the app")
        return sql.one("SELECT * FROM app_logins WHERE id=?::uuid AND expires_at > ?", id, ctx.now())
            ?: throw notFound("This request has expired, start again in the app")
    }

    suspend fun appLogin(id: String): AppLoginInfo = ctx.db.run { sql ->
        val r = appLoginRow(sql, id)
        AppLoginInfo(r.str("device_name"), Platform.entries.firstOrNull { it.name.equals(r.str("platform"), true) } ?: Platform.OTHER, r.str("match_code"), r.instant("expires_at").toString())
    }

    /** The signed-in person allows it on the website. */
    suspend fun allowAppLogin(p: Principal, id: String) = ctx.db.run { sql ->
        val r = appLoginRow(sql, id)
        if (r.strOrNull("user_id") != null && r.str("user_id") != p.user.id) throw badRequest("This request has expired, start again in the app")
        sql.exec("UPDATE app_logins SET user_id=?::uuid WHERE id=?::uuid", p.user.id, id)
    }

    /** The app asks whether it's allowed yet; once allowed it gets its session, once. */
    suspend fun pollAppLogin(id: String, secret: String): AppLoginPollRes = ctx.db.tx { sql ->
        if (!UUID_RE.matches(id)) throw notFound("This request has expired, start again in the app")
        val r = sql.one("SELECT * FROM app_logins WHERE id=?::uuid AND expires_at > ? FOR UPDATE", id, ctx.now())
        if (r == null || !Crypto.safeEqual(r.str("secret_hash"), hash("app:$secret"))) throw notFound("This request has expired, start again in the app")
        val userId = r.strOrNull("user_id") ?: return@tx AppLoginPollRes()
        sql.exec("DELETE FROM app_logins WHERE id=?::uuid", id)
        val user = sql.one("SELECT * FROM users WHERE id=?::uuid", userId)!!
        val platform = Platform.entries.firstOrNull { it.name.equals(r.str("platform"), true) } ?: Platform.OTHER
        AppLoginPollRes(createSession(sql, user, DeviceInfo(r.str("device_name"), platform)))
    }

    suspend fun redeemPairingCode(code: String, device: DeviceInfo): SessionRes = ctx.db.tx { sql ->
        val user = sql.one(
            """UPDATE pairing_codes pc SET used_at=?
                 FROM users u
                WHERE pc.code_hash=? AND pc.used_at IS NULL AND pc.expires_at > ? AND u.id = pc.user_id
                RETURNING u.*""",
            ctx.now(), hash("pair:$code"), ctx.now(),
        ) ?: throw AppError(400, ErrorCode.INVALID_CODE, "Code is wrong or has expired")
        createSession(sql, user, device)
    }
}
