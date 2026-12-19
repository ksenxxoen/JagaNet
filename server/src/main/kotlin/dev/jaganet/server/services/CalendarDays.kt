package dev.jaganet.server.services

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Calendar days for admin registration counters, filters and user analytics.
 * Change [ADMIN_DAY_OFFSET] to use another fixed offset; the default is UTC+5.
 */
const val ADMIN_DAY_OFFSET = "+05:00"

val ADMIN_DAY_ZONE: ZoneOffset = ZoneOffset.of(ADMIN_DAY_OFFSET)

fun adminLocalDate(at: Instant): LocalDate = at.atOffset(ADMIN_DAY_ZONE).toLocalDate()

fun adminDayStart(day: LocalDate): Instant = day.atStartOfDay().toInstant(ADMIN_DAY_ZONE)

/** Inclusive calendar windows that end at the start of the next local day. */
data class AdminDays(
    val today: LocalDate,
    val todayStart: Instant,
    val tomorrowStart: Instant,
    val yesterdayStart: Instant,
    /** Start of the local day six days before today (seven calendar days including today). */
    val days7Start: Instant,
    /** Start of the local day 29 days before today (30 calendar days including today). */
    val days30Start: Instant,
    /** Start of the local day 89 days before today (90 calendar days including today). */
    val days90Start: Instant,
)

fun adminDays(now: Instant): AdminDays {
    val today = adminLocalDate(now)
    return AdminDays(
        today = today,
        todayStart = adminDayStart(today),
        tomorrowStart = adminDayStart(today.plusDays(1)),
        yesterdayStart = adminDayStart(today.minusDays(1)),
        days7Start = adminDayStart(today.minusDays(6)),
        days30Start = adminDayStart(today.minusDays(29)),
        days90Start = adminDayStart(today.minusDays(89)),
    )
}

/** Inclusive calendar window of [length] days ending today, and the same-length window immediately before it. */
fun adminPeriodWindow(now: Instant, length: Int): Pair<Instant, Instant> {
    val today = adminLocalDate(now)
    val start = adminDayStart(today.minusDays((length - 1).toLong()))
    return start to adminDayStart(today.plusDays(1))
}

fun adminPreviousPeriodWindow(now: Instant, length: Int): Pair<Instant, Instant> {
    val today = adminLocalDate(now)
    val end = adminDayStart(today.minusDays((length - 1).toLong()))
    val start = adminDayStart(today.minusDays((length * 2 - 1).toLong()))
    return start to end
}

fun adminPeriodLength(period: String?): Int = when (period) {
    "7d" -> 7
    "90d" -> 90
    else -> 30
}

fun deltaPercent(current: Int, previous: Int): Int? =
    if (previous <= 0) null else kotlin.math.round((current - previous) * 100.0 / previous).toInt()
