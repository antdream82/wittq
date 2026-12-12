package com.fortq.wittq

import java.time.ZoneId
import java.time.ZonedDateTime

object MarketRefreshSchedule {
    val newYorkZone: ZoneId = UsSessions.zone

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
            if (!closeFinalized && ny >= close && ny < close.plusMinutes(5)) return close.plusMinutes(5)
            if (ny.hour < 20 || UsSessions.isSession(date.plusDays(1))) return slot
        }
        val overnight = UsSessions.next(date).minusDays(1).atTime(20, 0).atZone(newYorkZone)
        return if (ny < overnight) overnight else slot
    }
}
