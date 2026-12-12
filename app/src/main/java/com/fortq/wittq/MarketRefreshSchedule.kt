package com.fortq.wittq

import java.time.ZoneId
import java.time.ZonedDateTime

object MarketRefreshSchedule {
    val newYorkZone: ZoneId = UsSessions.zone

    fun quoteWindow(ny: ZonedDateTime): Boolean {
        val d = ny.toLocalDate()
        return UsSessions.isSession(if (ny.hour >= 20) d.plusDays(1) else d) ||
            (ny.hour == 20 && ny.minute < 15 && UsSessions.isSession(d))
    }

    fun nextSlot(
        now: ZonedDateTime = ZonedDateTime.now(newYorkZone),
        closeFinalized: Boolean = false,
    ): ZonedDateTime {
        val ny = now.withZoneSameInstant(newYorkZone)
        val date = ny.toLocalDate()
        // No accumulated drift. Include the evening preceding a trading session.
        val slot = ny.withSecond(0).withNano(0).plusMinutes((15 - ny.minute % 15).toLong())
        if (UsSessions.isSession(date)) {
            val close = date.atTime(UsSessions.close(date)).atZone(newYorkZone)
            if (!closeFinalized && ny >= close && ny < close.plusMinutes(15))
                return ny.withSecond(0).withNano(0).plusMinutes(1)
            if (ny.hour < 3) return ny.withMinute(0).withSecond(0).withNano(0).plusHours(1)
            if (ny.hour < 20) return slot
            if (UsSessions.isSession(date.plusDays(1)))
                return ny.withMinute(0).withSecond(0).withNano(0).plusHours(1)
        }
        val overnight = UsSessions.next(date).minusDays(1).atTime(20, 0).atZone(newYorkZone)
        return when {
            ny < overnight -> overnight
            ny.hour >= 20 -> ny.withMinute(0).withSecond(0).withNano(0).plusHours(1)
            else -> slot
        }
    }
}
