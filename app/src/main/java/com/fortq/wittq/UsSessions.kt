package com.fortq.wittq

import java.time.DayOfWeek.*
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters.*
import java.util.concurrent.ConcurrentHashMap

/** US equity sessions for the TQQQ era. NYSE hours and holiday observances:
 * https://www.nyse.com/markets/hours-calendars
 * Add new extraordinary closures explicitly. All wall times are Eastern.
 */
internal object UsSessions {
    val zone: ZoneId = ZoneId.of("America/New_York")
    val open: LocalTime = LocalTime.of(9, 30)
    private val holidays = ConcurrentHashMap<Int, Set<LocalDate>>()
    private val exceptions = setOf("2012-10-29", "2012-10-30", "2018-12-05", "2025-01-09")
        .map(LocalDate::parse).toSet()

    // Gregorian computus for Good Friday.
    private fun easter(y: Int): LocalDate {
        val a = y % 19
        val b = y / 100
        val c = y % 100
        val h = (19 * a + b - b / 4 - (b - (b + 8) / 25 + 1) / 3 + 15) % 30
        val l = (32 + 2 * (b % 4) + 2 * (c / 4) - h - c % 4) % 7
        val n = h + l - 7 * ((a + 11 * h + 22 * l) / 451) + 114
        return LocalDate.of(y, n / 31, n % 31 + 1)
    }

    private fun thanksgiving(year: Int) = LocalDate.of(year, 11, 1).with(dayOfWeekInMonth(4, THURSDAY))

    private fun closures(year: Int): Set<LocalDate> = buildSet {
        fun observed(month: Int, day: Int): LocalDate {
            val d = LocalDate.of(year, month, day)
            return when (d.dayOfWeek) {
                SATURDAY -> d.minusDays(1) // New Year's previous Friday falls outside this year.
                SUNDAY -> d.plusDays(1)
                else -> d
            }
        }
        add(observed(1, 1))
        add(LocalDate.of(year, 1, 1).with(dayOfWeekInMonth(3, MONDAY)))
        add(LocalDate.of(year, 2, 1).with(dayOfWeekInMonth(3, MONDAY)))
        add(easter(year).minusDays(2))
        add(LocalDate.of(year, 5, 1).with(lastInMonth(MONDAY)))
        if (year >= 2022) add(observed(6, 19))
        add(observed(7, 4))
        add(LocalDate.of(year, 9, 1).with(firstInMonth(MONDAY)))
        add(thanksgiving(year))
        add(observed(12, 25))
    }

    fun isSession(day: LocalDate) = day.dayOfWeek.value <= 5 && day !in exceptions &&
        day !in holidays.computeIfAbsent(day.year, ::closures)

    fun close(day: LocalDate): LocalTime {
        require(isSession(day))
        val early = (day.monthValue == 7 && day.dayOfMonth == 3) ||
            (day.monthValue == 12 && day.dayOfMonth == 24) ||
            day == thanksgiving(day.year).plusDays(1)
        return LocalTime.of(if (early) 13 else 16, 0)
    }

    fun isLive(ny: ZonedDateTime): Boolean {
        val day = ny.toLocalDate()
        return isSession(day) && ny.toLocalTime() >= open && ny.toLocalTime() < close(day)
    }

    fun latestOfficial(now: ZonedDateTime): LocalDate {
        val ny = now.withZoneSameInstant(zone)
        val d = ny.toLocalDate()
        if (isSession(d) && ny.toLocalTime() >= close(d)) return d
        return generateSequence(d.minusDays(1)) { it.minusDays(1) }.first(::isSession)
    }

    fun next(day: LocalDate) = generateSequence(day.plusDays(1)) { it.plusDays(1) }.first(::isSession)
    fun previous(day: LocalDate) = generateSequence(day.minusDays(1)) { it.minusDays(1) }.first(::isSession)
    fun cutoff(day: LocalDate) = day.atTime(close(day)).atZone(zone).toInstant().toEpochMilli()

    fun vixOpen(ny: ZonedDateTime): Boolean {
        val t = ny.toLocalTime()
        return isSession(ny.toLocalDate()) && t >= LocalTime.of(3, 15) &&
            t < close(ny.toLocalDate()).plusMinutes(15) &&
            (t < LocalTime.of(9, 25) || t >= open)
    }

    fun sessions(from: LocalDate, through: LocalDate) =
        generateSequence(from) { it.plusDays(1) }.takeWhile { it <= through }.filter(::isSession)
}
