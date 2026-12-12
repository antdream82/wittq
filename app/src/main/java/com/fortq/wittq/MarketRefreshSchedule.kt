package com.fortq.wittq

import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

object MarketRefreshSchedule {
    val newYorkZone: ZoneId = UsSessions.zone
    private val marketOpen = UsSessions.open

    fun nextSlot(
        now: ZonedDateTime = ZonedDateTime.now(newYorkZone),
        closeFinalized: Boolean = false,
    ): ZonedDateTime {
        val ny = now.withZoneSameInstant(newYorkZone)
        val date = ny.toLocalDate()
        val time = ny.toLocalTime()

        if (!UsSessions.isSession(date)) return nextOpen(date.plusDays(1))
        val marketClose = UsSessions.close(date)
        val closeFinalize = marketClose.plusMinutes(20)
        val closeRetry = marketClose.plusMinutes(40)

        if (time.isBefore(marketOpen)) {
            return ZonedDateTime.of(date, marketOpen, newYorkZone)
        }

        if (time.isBefore(marketClose)) {
            val minuteOfDay = time.hour * 60 + time.minute
            val nextMinute = ((minuteOfDay / 15) + 1) * 15
            val nextTime = LocalTime.of(nextMinute / 60, nextMinute % 60)
            return ZonedDateTime.of(date, nextTime, newYorkZone)
        }

        if (time.isBefore(closeFinalize)) {
            return ZonedDateTime.of(date, closeFinalize, newYorkZone)
        }

        if (time.isBefore(closeRetry) && !closeFinalized) {
            return ZonedDateTime.of(date, closeRetry, newYorkZone)
        }

        return nextOpen(date.plusDays(1))
    }

    private fun nextOpen(start: LocalDate): ZonedDateTime {
        var date = start
        while (!UsSessions.isSession(date)) date = date.plusDays(1)
        return ZonedDateTime.of(date, marketOpen, newYorkZone)
    }
}
