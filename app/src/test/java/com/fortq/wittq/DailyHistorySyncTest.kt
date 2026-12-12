package com.fortq.wittq

import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DailyHistorySyncTest {
    private val through = LocalDate.parse("2026-09-22")
    private val start = DailyHistorySync.firstRequired(through)
    private val oldest = LocalDate.parse("2015-01-02")
    private fun stamp(day: LocalDate, hour: Int, minute: Int = 0) =
        day.atTime(hour, minute).atZone(UsSessions.zone).toInstant().toEpochMilli()
    private val now = stamp(through, 16, 20)

    private fun bars(from: LocalDate, price: Double = 50.0, end: LocalDate = through): MarketData {
        val days = UsSessions.sessions(from, end).toList()
        return MarketData(price, price, days.map { price }, days.map { stamp(it, 9, 30) }, stamp(end, 16))
    }

    private fun prepare(old: MarketData?, at: Long = now, fetch: (LocalDate) -> MarketData) =
        runBlocking { DailyHistorySync.prepare("TQQQ", old, start, at) { fetch(it) } }

    @Test fun firstInstallUsesFiveYearsAndNeverStoresLiveBars() {
        val first = prepare(null) { bars(it) }
        assertTrue(first.replace)
        assertEquals(through.minusYears(5), first.bars.dailyMap().keys.first())
        val live = prepare(first.bars, stamp(through.plusDays(1), 12)) {
            bars(it, end = through.plusDays(1)).copy(regularMarketTimeMillis = stamp(through.plusDays(1), 12))
        }
        assertFalse(live.replace)
        assertEquals(through, live.bars.dailyMap().keys.last())
        assertThrows(IllegalArgumentException::class.java) { prepare(null) { bars(it.plusDays(1)) } }
    }

    @Test fun incrementalSyncBridgesLongAbsenceAndRetainsOlderHistory() {
        for (end in listOf(through.minusDays(1), through.minusYears(6))) {
            val old = bars(oldest, end = end)
            val plan = prepare(old) {
                assertEquals(old.dailyMap().keys.last().minusDays(35), it)
                bars(it)
            }
            assertFalse(plan.replace)
            assertEquals(bars(oldest).dailyMap(), old.dailyMap() + plan.bars.dailyMap())
        }
    }

    @Test fun bothSplitDirectionsRebuildFromRetainedStart() {
        for (price in listOf(25.0, 100.0)) {
            val requests = mutableListOf<LocalDate>()
            val result = prepare(bars(oldest)) { requests += it; bars(it, price) }
            assertEquals(listOf(through.minusDays(35), oldest), requests)
            assertTrue(result.replace)
            assertEquals(bars(oldest, price), result.bars)
        }
    }

    @Test fun missingOrInconsistentReplacementCannotProduceAWritePlan() {
        val old = bars(oldest)
        assertThrows(IllegalArgumentException::class.java) {
            prepare(old) { bars(if (it == oldest) start else it, 25.0) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            prepare(old) { bars(it, if (it == oldest) 50.0 else 25.0) }
        }
        assertThrows(IllegalArgumentException::class.java) { prepare(old) { bars(through) } }
    }

    @Test fun unchangedPrefixWithAdjustedTailIsRejectedButSingleCorrectionsAreIncremental() {
        val old = bars(oldest)
        assertThrows(IllegalArgumentException::class.java) {
            prepare(old) { from ->
                val data = bars(from, 25.0)
                if (from == oldest) data.copy(history = old.history.dropLast(60) + data.history.takeLast(60))
                else data
            }
        }
        val corrected = prepare(old) {
            val recent = bars(it)
            recent.copy(history = listOf(49.0) + recent.history.drop(1))
        }
        assertFalse(corrected.replace)
    }

    @Test fun hiddenLocalGapForcesFullRepair() {
        val old = bars(oldest)
        val gap = old.copy(history = old.history.dropLast(1),
            timestamps = old.timestamps.filterIndexed { i, _ -> i != 91 })
        val result = prepare(gap) { bars(it) }
        assertTrue(result.replace)
        assertEquals(old, result.bars)
    }

    @Test fun postCloseRejectsCachedIntradayWrongDateFutureAndUnconfirmedPrices() {
        val old = bars(oldest)
        for (time in listOf(null, stamp(through, 15, 59), stamp(through.minusDays(1), 16), stamp(through, 17))) {
            assertThrows(IllegalArgumentException::class.java) {
                prepare(old) { bars(it).copy(regularMarketTimeMillis = time) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            prepare(old) { bars(it).copy(currentPrice = 50.1) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            prepare(old) { bars(it).copy(marketState = "REGULAR") }
        }
    }

    @Test fun holidaysExceptionalClosuresAndEarlyCloseCutoff() {
        for (date in listOf("2012-10-29", "2018-12-05", "2025-01-09", "2026-04-03",
            "2026-06-19", "2026-07-03", "2026-11-26")) {
            assertFalse(UsSessions.isSession(LocalDate.parse(date)))
        }
        assertTrue(UsSessions.isSession(LocalDate.parse("2021-12-31")))
        for (date in listOf("2025-07-03", "2026-11-27", "2026-12-24")) {
            val day = LocalDate.parse(date)
            assertTrue(UsSessions.latestOfficial(stamp(day, 13, 19).inNewYork()) < day)
            val cutoff = stamp(day, 13, 20).inNewYork()
            assertEquals(day, UsSessions.latestOfficial(cutoff))
            assertEquals(cutoff, MarketRefreshSchedule.nextSlot(cutoff.minusMinutes(1)))
            assertEquals(cutoff.plusMinutes(20), MarketRefreshSchedule.nextSlot(cutoff))
        }
    }

    @Test fun nextSlotTracksBothDaylightSavingChanges() {
        assertEquals("2026-03-09T13:30:00Z",
            MarketRefreshSchedule.nextSlot(ZonedDateTime.parse("2026-03-06T22:00Z")).toInstant().toString())
        assertEquals("2026-11-02T14:30:00Z",
            MarketRefreshSchedule.nextSlot(ZonedDateTime.parse("2026-10-30T22:00Z")).toInstant().toString())
    }
}
