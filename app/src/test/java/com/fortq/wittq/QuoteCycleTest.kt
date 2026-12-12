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
        for (table in listOf("official_v1", "marks_v1", "daily_bars", "metadata")) {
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
        assertTrue(message.contains("QQQ 620.00 12/11 19:00 LAST"))
        assertTrue(message.contains("VIX 20.00 12/11 16:15 CLOSED"))
        assertTrue(message.contains("ETF 시각 불일치"))
        assertFalse(SessionQuotes.aligned(prices))
        val held = prices[0]
        val overnight = end + 4 * 3600_000L
        assertFalse(SessionQuotes.recent(Print(42.0, overnight - 1), overnight))
        val invalid = MarketData(0.0, 0.0, listOf(Double.NaN, -1.0, 500.0), listOf(at, at, at+1))
        assertEquals(held, SessionQuotes.latest(invalid, invalid, at, held))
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
                    val value = if (symbol == "^VIX" && final) 46.1 else 45.9
                    MarketData(value, 20.0, days.map { if (it == day) value else 20.0 },
                        days.map(UsSessions::cutoff), if (symbol == "^VIX" && final) end + 900_000 else end)
                }
                "15m" -> MarketData(45.9, 20.0, listOf(45.9), listOf(end - 900_000),
                    if (late) end - 1 else end)
                else -> {
                    assertNotNull(early)
                    if (limit) throw YahooThrottled()
                    if (symbol == "QQQ") throw java.io.IOException("optional")
                    MarketData(45.9, 20.0, listOf(50.0), listOf(at - 1000), end)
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
        assertEquals(46.1, store.read("^VIX")!!.dailyMap().getValue(day), 0.0)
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
}
