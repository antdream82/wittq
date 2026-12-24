package com.fortq.wittq

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class QuoteCycleTest {
    @org.junit.Before
    @org.junit.After
    fun isolateDatabase() {
        val context: Context = RuntimeEnvironment.getApplication()
        // The singleton can outlive Robolectric's application context. Reset its
        // native test connection directly, including rows from other test classes.
        val store = SoftRunner17dHistoryStore.get(context)
        val db = store.writableDatabase
        for (table in listOf("official_153333_v1", "marks_153333_v1", "daily_bars", "metadata")) {
            db.delete(table, null, null)
        }
        store.close()
    }

    private val day = LocalDate.parse("2026-12-11")
    private val end = UsSessions.cutoff(day)

    @Test fun mixedClockClosedVixAndMissingOptionalQuotes() {
        val at = end + 5 * 3600_000L
        val prices = listOf(Print(41.0, at), Print(620.0, at - 7200_000),
            Print(700.0, at), Print(20.0, end + 900_000))
        val message = SessionQuotes.describe(prices, at)
        assertTrue(message.contains("QQQ 620.00 12/12 09:00 지연"))
        assertTrue(message.contains("VIX 20.00 12/12 06:15 마감"))
        assertTrue(message.endsWith(" KST"))
        assertTrue(message.contains("ETF 시각 불일치"))
        assertFalse(SessionQuotes.aligned(prices))
        val held = prices[0]
        val overnight = end + 4 * 3600_000L
        assertFalse(SessionQuotes.recent(Print(42.0, overnight - 1), overnight))
        val invalid = MarketData(0.0, 0.0, listOf(Double.NaN, -1.0, 500.0), listOf(at, at, at+1))
        assertEquals(held, SessionQuotes.latest(invalid, invalid, at, held))
    }

    @Test fun koreanQuoteTimeHandlesWinterSummerAndDateRollover() {
        fun at(day: String, hour: Int, minute: Int = 0) = LocalDate.parse(day).atTime(hour, minute)
            .atZone(UsSessions.zone).toInstant().toEpochMilli()
        assertEquals("12/25 01:34", SessionQuotes.formatKst(at("2026-12-24", 11, 34)))
        assertEquals("07/02 00:34", SessionQuotes.formatKst(at("2026-07-01", 11, 34)))
        val now = at("2026-12-24", 11, 34)
        val quotes = List(3) { Print(100.0, now) } + Print(14.95, now - 900_000)
        val text = SessionQuotes.describe(quotes, now)
        assertTrue(text.contains("SPY 100.00 12/25 01:34 최신"))
        assertTrue(text.contains("VIX 14.95 12/25 01:19 지연"))
        assertTrue(text.endsWith(" KST"))
        assertEquals("LAST", SessionQuotes.vixStatus(quotes.last(), now, false))
    }

    @Test fun retryAndHolidaySlots() {
        val close = end.inNewYork()
        assertEquals(close.plusMinutes(1), MarketRefreshSchedule.nextSlot(close))
        assertEquals(close.plusMinutes(15), MarketRefreshSchedule.nextSlot(close, true))
        val sunday = close.plusDays(2).withHour(20)
        assertEquals(sunday.plusHours(1), MarketRefreshSchedule.nextSlot(sunday))
        assertTrue(MarketRefreshSchedule.quoteWindow(sunday))
        assertFalse(MarketRefreshSchedule.quoteWindow(close.plusHours(6)))
        assertFalse(MarketRefreshSchedule.quoteWindow(close.plusDays(1)))
        assertFalse(MarketRefreshSchedule.quoteWindow(close.plusWeeks(2)))
        assertTrue(MarketRefreshSchedule.quoteWindow(sunday.plusHours(8)))
    }

    @Test fun delayedCloseRestartsAndPublishesBeforeOptional429() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = SoftRunner17dHistoryStore.get(context)
        var at = end
        val requests = mutableListOf<String>()
        var early: Dd4d76AppSnapshot? = null
        var late = true
        var limit = true
        suspend fun poll() = Dd4d76DataSource.load(context, at, { symbol, from, _, interval ->
            requests += "$symbol/$interval"
            when (interval) {
                "1d" -> {
                    val days = UsSessions.sessions((from * 1000).inNewYork().toLocalDate(), day).toList()
                    val final = at >= end + 900_000
                    val value = if (symbol == "^VIX" && final) 45.6 else 45.4
                    MarketData(value, 20.0, days.map { if (it == day) value else 20.0 },
                        days.map(UsSessions::cutoff), if (symbol == "^VIX" && final) end + 900_000 else end)
                }
                "15m" -> MarketData(45.4, 20.0, listOf(45.4), listOf(end - 900_000),
                    if (late) end - 1 else end)
                else -> {
                    assertNotNull(early)
                    if (limit) throw YahooThrottled()
                    if (symbol == "QQQ") throw java.io.IOException("optional")
                    MarketData(45.4, 20.0, listOf(50.0), listOf(at - 1000), end)
                }
            }
        }) {
            early = it
            Dd4d76SnapshotStore.save(context, it)
            Dd4d76Notifier.process(context, it)
        }
        try {
            poll()
            fail("partial VIX bucket")
        } catch (_: IllegalArgumentException) {
            assertNull(OfficialLedger(store.readableDatabase).last())
        }
        late = false
        at += 60_000
        requests.clear()
        val first = poll()
        assertEquals(listOf("^VIX/15m", "TQQQ/1m"), requests)
        assertEquals(early!!.official, first.official)
        assertTrue(Dd4d76Notifier.hasProcessed(context, day.toString()))
        assertFalse(first.previewNotice)
        assertTrue(first.statusMessage.contains("429"))
        assertFalse(first.official.hardVixZero)
        store.close()
        limit = false
        at = end + 1200_000
        requests.clear()
        val second = poll()
        assertEquals(listOf("^VIX/1d", "TQQQ/1m", "QQQ/1m", "SPY/1m"), requests)
        assertTrue(second.statusMessage.contains("ETF 시각 불일치"))
        assertEquals(first.official, second.official)
        assertEquals(45.6, store.read("^VIX")!!.dailyMap().getValue(day), 0.0)
        assertTrue(second.preview.hardVixZero)
        at += 900_000
        requests.clear()
        assertEquals(first.official, poll().official)
        assertEquals(listOf("TQQQ/1m", "QQQ/1m", "SPY/1m"), requests)
        at += 86400_000
        requests.clear()
        assertEquals(first.official, poll().official)
        assertTrue(requests.isEmpty())
    }

    @Test fun incompleteSpyAndVixRecoverIndividuallyWithoutResettingOfficialLedger() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = SoftRunner17dHistoryStore.get(context)
        val through = LocalDate.parse("2026-12-23")
        val liveDay = UsSessions.next(through)
        val earliest = through.minusYears(6)
        val symbols = listOf("TQQQ", "QQQ", "SPY", "^VIX")
        val close = UsSessions.cutoff(through)
        val cycleStart = liveDay.atTime(9, 47).atZone(UsSessions.zone).toInstant().toEpochMilli()
        fun daily(symbol: String, begin: LocalDate, quoteAt: Long): MarketData {
            val days = UsSessions.sessions(begin, through).toList()
            val price = if (symbol == "^VIX") 20.0 else 100.0
            return MarketData(price, price, days.map { price }, days.map(UsSessions::cutoff), quoteAt)
        }
        val originalData = symbols.map { daily(it, earliest, close) }
        symbols.zip(originalData).forEach { (key, data) ->
            store.replaceBootstrap(key, data, "full", minRows = data.history.size)
        }
        val ledger = OfficialLedger(store.writableDatabase)
        val original = SessionBook(originalData, through).advance(null, { Print(20.0, close) }, ledger::append)
        val originalMarks = ledger.marks()
        val originalVersions = symbols.associateWith(store::unitVersion)
        val originalPrices = symbols.associateWith { store.read(it)!!.dailyMap() }

        // Same APK, legacy on-device histories with matching split markers but
        // missing canonical markers for exactly the two symbols in the incident.
        store.writableDatabase.execSQL(
            "DELETE FROM metadata WHERE meta_key IN ('bootstrap_SPY', 'bootstrap_^VIX')"
        )
        assertTrue(store.isBootstrapComplete("TQQQ"))
        assertTrue(store.isBootstrapComplete("QQQ"))
        assertFalse(store.isBootstrapComplete("SPY"))
        assertFalse(store.isBootstrapComplete("^VIX"))
        assertEquals(emptySet<String>(), store.processedSplits("SPY"))
        for (key in symbols.take(3)) store.markChecked(key, "$liveDay/night")
        var corrupt = true
        val requests = mutableListOf<Pair<String, LocalDate>>()
        suspend fun poll() = Dd4d76DataSource.load(context, cycleStart, { key, from, _, interval ->
            if (interval != "1d") null else {
                val begin = (from * 1000).inNewYork().toLocalDate()
                requests += key to begin
                val feed = daily(key, begin, cycleStart + 2_000)
                if (key == "SPY" && corrupt) feed.copy(currentPrice = 0.0) else feed
            }
        }, receivedAt = { cycleStart + 3_000 }) {}
        try {
            poll()
            fail("Corrupt SPY quote accepted")
        } catch (e: IllegalArgumentException) {
            assertEquals("SPY 시세 가격 오류", e.message)
        }
        assertEquals(listOf("SPY" to earliest), requests)
        assertFalse(store.isBootstrapComplete("SPY"))
        assertFalse(store.isBootstrapComplete("^VIX"))
        assertEquals(originalPrices, symbols.associateWith { store.read(it)!!.dailyMap() })
        assertEquals(originalVersions, symbols.associateWith(store::unitVersion))
        assertEquals(original, ledger.last())
        assertEquals(originalMarks, ledger.marks())

        corrupt = false
        requests.clear()
        val repaired = poll()
        assertEquals(listOf("SPY" to earliest, "^VIX" to earliest), requests)
        assertTrue(symbols.all(store::isBootstrapComplete))
        assertEquals(originalPrices, symbols.associateWith { store.read(it)!!.dailyMap() })
        assertEquals(originalVersions.getValue("SPY") + 1, store.unitVersion("SPY"))
        for (key in listOf("TQQQ", "QQQ", "^VIX")) {
            assertEquals(originalVersions.getValue(key), store.unitVersion(key))
        }
        assertEquals(original, ledger.last())
        assertEquals(originalMarks, ledger.marks())
        assertEquals(original.signal, repaired.official)
        store.close()
        requests.clear()
        assertEquals(original.signal, poll().official)
        assertTrue(requests.isEmpty())
        assertEquals(original, OfficialLedger(store.readableDatabase).last())
    }

    // Actual worker data path with independent daily, minute and event publication clocks.
    private inner class Feed(val symbol: String, val ratio: Double) {
        val context: Context = RuntimeEnvironment.getApplication()
        val store = SoftRunner17dHistoryStore.get(context)
        val target = UsSessions.next(day)
        val id = "$target=$ratio"
        val dailyRequests = mutableListOf<Pair<String, LocalDate>>()
        var at = end + 1800_000L
        var report = false
        var adjusted = false
        var trading = false
        var crash = false
        var delayed = false
        var oldReference = false
        fun clock(hour: Int, minute: Int = 5) {
            at = target.minusDays(if (hour >= 20) 1 else 0).atTime(hour, minute)
                .atZone(UsSessions.zone).toInstant().toEpochMilli()
        }
        suspend fun poll() = Dd4d76DataSource.load(context, at, { key, from, _, interval ->
            val affected = key == symbol
            val ids = if (report && affected) setOf(id) else emptySet()
            val price = if (key == "^VIX") 20.0 else 100.0
            when (interval) {
                "1d" -> {
                    val begin = (from * 1000).inNewYork().toLocalDate()
                    dailyRequests += key to begin
                    val days = UsSessions.sessions(begin, day).toList()
                    val value = if (affected && adjusted) price / ratio else price
                    MarketData(value, price, days.map { value }, days.map(UsSessions::cutoff),
                        if (key == "^VIX") end + 900_000 else end, splitIds = ids)
                }
                "15m" -> MarketData(price, price, listOf(price), listOf(end - 900_000), end)
                else -> {
                    val stamp = if (affected && delayed) end else at - 1000
                    val value = if (affected && (trading || crash)) price / ratio else price
                    val ref = if (affected && adjusted && !oldReference) price / ratio else price
                    MarketData(value, ref, listOf(value), listOf(stamp), stamp, splitIds = ids)
                }
            }
        }) {}
        fun assertPaused(view: Dd4d76AppSnapshot) {
            assertFalse(view.previewNotice)
            assertTrue(view.statusMessage, view.statusMessage.contains("SPLIT SYNC"))
            assertNull(view.display().previewDate)
        }
    }

    private fun exercise(symbol: String, ratio: Double) = runBlocking {
        val f = Feed(symbol, ratio)
        val original = f.poll()
        val version = f.store.unitVersion(symbol)
        f.report = true
        f.clock(20)
        f.dailyRequests.clear()
        f.assertPaused(f.poll())
        assertEquals(3, f.dailyRequests.size)
        assertTrue(f.dailyRequests.all { it.second > day.minusDays(40) })
        assertEquals(setOf(f.id), f.store.events(symbol))
        assertEquals(version, f.store.unitVersion(symbol))
        f.store.close()
        f.report = false
        f.trading = true
        f.clock(6)
        if (symbol != "SPY") f.assertPaused(f.poll())
        f.clock(8)
        f.delayed = true
        f.assertPaused(f.poll())
        f.delayed = false
        f.clock(8, 10)
        f.assertPaused(f.poll()) // minutes already adjusted, history pending
        f.adjusted = true
        f.trading = false
        f.clock(8, 15)
        f.assertPaused(f.poll()) // history adjusted first
        f.trading = true
        f.oldReference = true
        f.clock(10)
        f.assertPaused(f.poll())
        f.oldReference = false
        f.clock(10, 10)
        val fresh = f.poll()
        assertTrue(fresh.statusMessage, fresh.previewNotice)
        assertEquals(original.official, fresh.official)
        assertEquals(original.preview.finalTarget, fresh.preview.finalTarget, 0.0)
        assertEquals(original.preview.equity, fresh.preview.equity, 1e-7)
        assertEquals(if (symbol == "TQQQ") 100.0 / ratio else 100.0, fresh.sma130History.last()!!, 1e-9)
        assertEquals(version + 1, f.store.unitVersion(symbol))
        assertEquals(setOf(f.id), f.store.processedSplits(symbol))
        assertEquals(1, f.dailyRequests.count { it.second < day.minusYears(4) })
        f.store.close()
        f.clock(10, 15)
        f.report = true
        f.dailyRequests.clear()
        val again = f.poll()
        assertTrue(f.dailyRequests.isEmpty())
        assertEquals(fresh.preview, again.preview)
        assertEquals(version + 1, f.store.unitVersion(symbol))
        assertEquals(original.official, OfficialLedger(f.store.readableDatabase).last()!!.signal)
    }

    @Test fun tqqqTwoForOne() = exercise("TQQQ", 2.0)
    @Test fun tqqqReverse() = exercise("TQQQ", .25)
    @Test fun qqqIndependentUnits() = exercise("QQQ", 2.0)
    @Test fun spyIndependentUnits() = exercise("SPY", 2.0)

    @Test fun missedEveningAndDelayedEventAfterEventlessRepair() = runBlocking {
        val f = Feed("TQQQ", 2.0)
        val original = f.poll()
        f.adjusted = true
        f.trading = true
        f.clock(11)
        val repaired = f.poll()
        assertTrue(repaired.previewNotice)
        assertEquals(50.0, repaired.priceHistory.last(), 0.0)
        assertEquals(original.official, repaired.official)
        val version = f.store.unitVersion(f.symbol)
        f.report = true
        f.clock(12)
        val late = f.poll()
        assertTrue(late.statusMessage, late.previewNotice)
        assertEquals(repaired.preview, late.preview)
        assertEquals(version, f.store.unitVersion(f.symbol))
        assertEquals(setOf(f.id), f.store.processedSplits(f.symbol))
        assertEquals(50.0, late.priceHistory.last(), 0.0)
    }

    @Test fun realCrashDoesNotRescale() = runBlocking {
        val f = Feed("TQQQ", 2.0)
        f.poll()
        val v = f.store.unitVersion(f.symbol)
        f.crash = true
        f.clock(12)
        val view = f.poll()
        assertTrue(view.previewNotice)
        assertEquals(50.0, view.preview.tqqqClose, 0.0)
        assertEquals(100.0, view.priceHistory.last(), 0.0)
        assertEquals(v, f.store.unitVersion(f.symbol))
        assertTrue(f.store.processedSplits(f.symbol)!!.isEmpty())
    }
}
