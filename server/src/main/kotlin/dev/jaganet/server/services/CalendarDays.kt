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
    )
}
