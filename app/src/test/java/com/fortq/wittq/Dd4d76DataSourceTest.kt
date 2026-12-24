package com.fortq.wittq

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate


class Dd4d76DataSourceTest {
    private val zone = UsSessions.zone
    private val today = LocalDate.of(2026, 9, 22)
    private val previous = today.minusDays(1)
    private val dates = UsSessions.sessions(previous.minusYears(5), previous).toList()
    private fun time(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private fun data(base: Double, current: Double = base, days: List<LocalDate> = dates,
                     quoteTime: Long = time(today, 12)) =
        MarketData(current, base, days.indices.map { base + it * .01 }, days.map { time(it, 10) }, quoteTime)

    private fun calculate(t: MarketData, q: MarketData, s: MarketData, v: MarketData, now: Long): Dd4d76AppSnapshot {
        val rows = listOf(t, q, s, v)
        val day = UsSessions.latestOfficial(now.inNewYork())
        val book = SessionBook(rows, day)
        val marks = mutableListOf<Mark>()
        val official = book.advance(null, { Print(24.0, UsSessions.cutoff(it)) }) { value, initial ->
            marks.addAll(initial)
            marks.add(Mark(value.day, value.signal.equity))
        }
        return book.view(official, marks, rows.map {
            Print(it.currentPrice.takeIf(Double::isFinite) ?: it.history.last(), it.regularMarketTimeMillis!!)
        }, now)
    }

    private fun snapshot(price: Double = 65.0, vix: MarketData = data(20.0), now: Long = time(today, 12)) =
        calculate(data(50.0, price), data(100.0, 116.0), data(120.0, 136.0), vix, now)

    @Test fun previewUsesLastAvailablePricesAndNeverChangesOfficial() {
        val one = snapshot()
        val two = snapshot(9.0, data(20.0, 80.0))
        assertEquals(previous, one.officialDate)
        assertEquals(today, one.previewDate)
        assertNotEquals(one.preview.hardRisk, two.preview.hardRisk)
        assertEquals(one.official, two.official)
        assertEquals(one.trailingReturn1y, two.trailingReturn1y)
        assertEquals(one.priceHistory, two.priceHistory)
        assertEquals(today, snapshot(Double.NaN).previewDate)
        assertTrue(snapshot(vix = data(20.0, quoteTime = time(previous, 16))).statusMessage.contains("지연"))
        val closed = data(55.0, days = dates + today, quoteTime = time(today, 16))
        val result = calculate(closed, closed, closed, closed, time(today, 17))
        assertEquals(today, result.officialDate)
        assertEquals(UsSessions.next(today), result.previewDate)
    }

    @Test fun legacyQuoteTextRetainsEtAndNewCachedQuotesAgeToDelayed() {
        val now = time(today, 12).inNewYork()
        val store = Dd4d76SnapshotStore
        val modern = snapshot().display()
        val old = Gson().toJsonTree(modern).asJsonObject
        old.remove("indicators")
        old.addProperty("statusMessage", "OFFICIAL $previous\nPREVIEW $today ET\nTQQQ 65.00 09/22 12:00 ASOF")
        val legacy = store.decode(old.toString(), now, null)!!
        assertNull(legacy.indicators)
        assertTrue(legacy.statusMessage.endsWith("12:00 ASOF ET"))
        assertEquals(modern, store.decode(Gson().toJson(modern), now, null))
        val aged = store.decode(Gson().toJson(modern), now.plusMinutes(21), null)!!
        assertTrue(aged.statusMessage.contains("지연"))
        assertFalse(aged.statusMessage.contains("최신"))
        assertTrue(aged.statusMessage.endsWith(" KST"))
    }

    @Test fun insufficientHistoryAndMissingSessionsFailClosed() {
        assertThrows(IllegalArgumentException::class.java) { snapshot(vix = data(20.0, days = dates.drop(1))) }
        assertThrows(IllegalArgumentException::class.java) { snapshot(vix = data(20.0, days = dates - dates[800])) }
        assertThrows(IllegalArgumentException::class.java) { snapshot(now = time(today, 17)) }
        val gap = data(20.0, days = dates - dates[800])
        assertThrows(IllegalArgumentException::class.java) {
            calculate(gap, gap, gap, gap, time(today, 12))
        }
    }

    @Test fun sameTargetReleaseAndCatchupAreCoalescedAndDeduplicated() {
        val base = snapshot()
        val released = base.copy(previousR4 = true, official = base.official.copy(r4 = false, pending = null))
        val order = released.copy(official = released.official.copy(pending = IntentAtClose(.5, false, true)))
        val prior = previous.minusDays(3).toString()
        fun event(s: Dd4d76AppSnapshot, date: String? = prior) =
            Dd4d76Notifier.officialEvent(date, s.official.finalTarget, s)
        assertTrue(event(released)!!.contains("차단 해제"))
        assertTrue(event(order.copy(previousR4 = false))!!.contains("추가 매수 예정"))
        assertEquals("R4 매수 차단 해제 · 다음 종가 추가 매수 예정", event(order))
        assertNull(event(order, previous.toString()))
        assertNull(event(order, today.toString()))
        assertNull(event(order, null))
        assertNull(event(order.copy(stale = true)))
        assertNull(event(released.copy(previousR4 = false)))
    }

    @Test fun priorProfileCannotBeShownOrTriggerNotification() {
        val now = time(today, 12).inNewYork()
        val store = Dd4d76SnapshotStore
        assertTrue(store.KEY_SNAPSHOT.contains(STRATEGY_ID))
        assertNull(store.decode("""{"officialTarget":97.5}""", now, null))
        val snap = snapshot()
        val raw = Gson().toJson(snap.display())
        assertEquals(snap.display(), store.decode(raw, now, null))
        assertNull(store.decode(raw.replace(STRATEGY_ID, "17d"), now, null))
        assertTrue(store.decode(raw, now, "missing")!!.stale)
        assertNull(store.decode(raw, now.plusDays(7), null)!!.previewDate)
        assertTrue(store.decode(raw, now.withHour(17), null)!!.stale)
        val notifier = Dd4d76Notifier
        assertTrue(notifier.PREFS.contains(STRATEGY_ID))
        assertFalse(notifier.changed(null, "a", 97.5, 15.0))
        assertFalse(notifier.changed("b", "a", 97.5, 15.0))
        assertFalse(notifier.changed("b", "b", 92.5, 15.0))
        assertFalse(notifier.changed("a", "b", 66.67f.toDouble(), 66.67))
        assertTrue(notifier.changed("a", "b", 92.5, 15.0))
        assertTrue(notifier.changed("b", "b", 92.5, 15.0, preview = true))
        assertFalse(notifier.changed("b", "b", 15.0, 15.0, preview = true))
    }

}
