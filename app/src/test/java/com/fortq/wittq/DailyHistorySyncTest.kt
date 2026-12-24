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
                assertEquals(old.dailyMap().keys.toList().takeLast(20).first(), it)
                bars(it)
            }
            assertFalse(plan.replace)
            assertEquals(bars(oldest).dailyMap(), old.dailyMap() + plan.bars.dailyMap())
        }
    }

    @Test fun incompleteBootstrapRequiresFullHistoryEvenWithAuditedSplitsAndCleanOverlap() = runBlocking {
        val old = bars(oldest)
        val requests = mutableListOf<LocalDate>()
        val repaired = DailyHistorySync.prepare("SPY", old, start, now, emptySet(), forceFull = true) {
            requests += it
            bars(it)
        }
        assertEquals(listOf(oldest), requests)
        assertTrue(repaired.replace)
        assertEquals(old.dailyMap(), repaired.bars.dailyMap())
        requests.clear()
        val next = DailyHistorySync.prepare("SPY", repaired.bars, start, now, emptySet()) {
            requests += it
            bars(it)
        }
        assertFalse(next.replace)
        assertEquals(listOf(old.dailyMap().keys.toList().takeLast(20).first()), requests)
    }

    @Test fun responseClockAcceptsQuotesReceivedDuringFetchWithoutAdvancingSessionCutoff() = runBlocking {
        val liveDay = UsSessions.next(through)
        val cycleStart = stamp(liveDay, 12)
        val responseAt = cycleStart + 4_000L
        val quoteAt = cycleStart + 3_000L
        val old = bars(oldest)
        val plan = DailyHistorySync.prepare("SPY", old, start, cycleStart, forceFull = true,
            receivedAt = { responseAt }) {
            bars(it, end = liveDay).copy(regularMarketTimeMillis = quoteAt, marketState = "REGULAR")
        }
        assertTrue(plan.replace)
        assertEquals(through, plan.bars.dailyMap().keys.last())
        for (invalid in listOf(
            bars(oldest, end = liveDay).copy(regularMarketTimeMillis = responseAt + 1),
            bars(oldest, end = liveDay).copy(regularMarketTimeMillis = quoteAt, currentPrice = 0.0),
            bars(oldest, end = liveDay).copy(regularMarketTimeMillis = quoteAt, currentPrice = Double.NaN)
        )) {
            try {
                DailyHistorySync.prepare("SPY", old, start, cycleStart, forceFull = true,
                    receivedAt = { responseAt }) { invalid }
                fail("Invalid quote accepted")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message, e.message!!.startsWith("SPY 시세"))
            }
        }
        val beforeClose = stamp(liveDay, 15, 59) + 59_000L
        val closing = DailyHistorySync.prepare("SPY", old, start, beforeClose, forceFull = true,
            receivedAt = { stamp(liveDay, 16) + 1_000 }) {
            bars(it, end = liveDay)
        }
        assertEquals(through, closing.bars.dailyMap().keys.last())
    }

    @Test fun bothSplitDirectionsRebuildFromRetainedStart() {
        for (price in listOf(25.0, 100.0)) {
            val requests = mutableListOf<LocalDate>()
            val result = prepare(bars(oldest)) { requests += it; bars(it, price) }
            assertEquals(listOf(bars(oldest).dailyMap().keys.toList().takeLast(20).first(), oldest), requests)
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
            assertTrue(UsSessions.latestOfficial(stamp(day, 12, 59).inNewYork()) < day)
            val cutoff = stamp(day, 13, 0).inNewYork()
            assertEquals(day, UsSessions.latestOfficial(cutoff))
            assertEquals(cutoff, MarketRefreshSchedule.nextSlot(cutoff.minusMinutes(1)))
            assertEquals(cutoff.plusMinutes(1), MarketRefreshSchedule.nextSlot(cutoff))
        }
    }

    @Test fun nextSlotTracksBothDaylightSavingChanges() {
        assertEquals("2026-03-09T13:30:00Z",
            MarketRefreshSchedule.nextSlot(ZonedDateTime.parse("2026-03-09T13:29Z")).toInstant().toString())
        assertEquals("2026-11-02T14:30:00Z",
            MarketRefreshSchedule.nextSlot(ZonedDateTime.parse("2026-11-02T14:29Z")).toInstant().toString())
    }
    @Test fun minimumTargetConsistencyAndToleranceBoundaries() {
        assertFalse(DailyHistorySync.canAppend(List(9) { 1.0 }))
        assertTrue(DailyHistorySync.canAppend(List(10) { 1.0 }))
        val baseline = List(17) { 1.0 }
        assertTrue(DailyHistorySync.canAppend(baseline + listOf(.995, 1.006, .992)))
        assertTrue(DailyHistorySync.canAppend(baseline + listOf(1.005, 1.006, .992)))
        assertFalse(DailyHistorySync.canAppend(baseline + listOf(.9949, 1.006, .992)))
        assertFalse(DailyHistorySync.canAppend(baseline + listOf(1.0, .5, .5)))
        assertFalse(DailyHistorySync.canAppend(baseline + listOf(1.0, 1.0, 2.0)))
        assertFalse(DailyHistorySync.canAppend(List(20) { .5 }))
    }

    @Test fun mixedOldUnitsWithUnityMedianRequireCompleteRepair() {
        val clean = bars(oldest)
        val partlyAdjusted = clean.copy(history = clean.history.dropLast(15).map { it * 2 } + clean.history.takeLast(15))
        val requests = mutableListOf<LocalDate>()
        val plan = prepare(partlyAdjusted) { requests += it; bars(it) }
        assertEquals(20, UsSessions.sessions(requests.first(), through).count())
        assertEquals(oldest, requests.last())
        assertTrue(plan.replace)
        assertEquals(clean, plan.bars)
        assertThrows(IllegalArgumentException::class.java) {
            prepare(clean) { from ->
                val data = bars(from)
                data.copy(history = data.history.dropLast(5) + List(5) { 25.0 }, currentPrice = 25.0)
            }
        }
    }

    @Test fun newEventRepairsOldPrefixOutsideOverlapOnlyOnce() {
        val event = setOf("2026-09-21=2.0")
        val clean = bars(oldest).copy(splitIds = event)
        val partial = clean.copy(history = clean.history.dropLast(50).map { it * 2 } + clean.history.takeLast(50))
        val requests = mutableListOf<LocalDate>()
        fun sync(stored: MarketData, processed: Set<String>?) = runBlocking {
            DailyHistorySync.prepare("TQQQ", stored, start, now, processed) {
                requests += it
                bars(it).copy(splitIds = event)
            }
        }
        val result = sync(partial, emptySet())
        assertEquals(2, requests.size)
        assertTrue(result.replace)
        assertEquals(clean, result.bars)
        requests.clear()
        assertFalse(sync(clean, result.bars.splitIds).replace)
        assertEquals(1, requests.size)
        val corrected = sync(clean, setOf("2026-09-21=3.0", "2023-05-01=4.0"))
        assertTrue(corrected.replace)
        assertEquals(event + "2023-05-01=4.0", corrected.bars.splitIds)
        requests.clear()
        assertEquals(clean, sync(partial, null).bars)
        assertEquals(listOf(oldest), requests)
        assertThrows(IllegalArgumentException::class.java) {
            prepare(partial) { if (it == oldest) bars(it) else bars(it).copy(splitIds = event) }
        }
    }

    @Test fun insufficientRetainedOverlapRequiresAFullRequest() {
        val since = UsSessions.sessions(start, through).take(9).last()
        val old = bars(start, end = since)
        val plan = prepare(old) { from ->
            assertEquals(start, from)
            bars(from)
        }
        assertTrue(plan.replace)
        assertEquals(bars(start), plan.bars)
    }

    @Test fun conflictingQuotesFailEvenWithDifferentTimesOnTheSameDay() {
        val prices = bars(oldest)
        assertThrows(IllegalArgumentException::class.java) {
            prepare(prices) { from ->
                val fresh = bars(from, 25.0)
                if (from == oldest) fresh.copy(history = fresh.history.dropLast(2) + listOf(25.0001, 25.0))
                else fresh
            }
        }
        val same = prices.copy(history = prices.history + prices.history.last(),
            timestamps = prices.timestamps + stamp(through, 16))
        assertEquals(prices.dailyMap(), same.dailyMap())
        assertThrows(IllegalArgumentException::class.java) {
            prepare(null) { same.copy(history = prices.history + 30.0) }
        }
    }

    @Test fun yahooSplitPayloadIncludesForwardReverseAndRatioOnlyEvents() {
        val time = stamp(through, 10) / 1000
        val previous = stamp(through.minusDays(1), 10) / 1000
        val payload = """{"chart":{"result":[{
            "meta":{"regularMarketPrice":50,"previousClose":51},
            "timestamp":[$time],"indicators":{"quote":[{"close":[50]}]},
            "events":{"splits":{
              "$time":{"date":$time,"numerator":2.0,"denominator":1,"splitRatio":"2:1"},
              "$previous":{"splitRatio":"1/4"}
            }}
        }]}}"""
        val parsed = com.google.gson.Gson().fromJson(payload, YahooResponse::class.java)
        assertEquals(setOf("2026-09-22=2.0", "2026-09-21=0.25"),
            StockApiEngine.parseMarketData(parsed)!!.splitIds)
        assertThrows(IllegalArgumentException::class.java) { YahooSplit(time, 2.0, 0.0).ratio() }
        assertThrows(IllegalArgumentException::class.java) { YahooSplit(time, 2.0, 1.0, "1:2").ratio() }
    }
}
