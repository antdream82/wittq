package com.fortq.wittq

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class Dd4d76DataSourceTest {
    private val zone = ZoneId.of("America/New_York")
    private val dates = generateSequence(actualStart) { it.plusDays(1) }
        .filter { it.dayOfWeek.value <= 5 }.take(601).toList()
    private val today = dates.last()
    private fun time(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()
    private val seed = Warmup((243 downTo 0).map {
        Dd4d76Bar(actualStart.minusDays(it.toLong()), 100.0, 50.0, 120.0, 20.0)
    }, .1, .1)
    private fun data(base: Double, current: Double = base, days: List<LocalDate> = dates) =
        MarketData(current, base, days.indices.map { base + it * .01 }, days.map { time(it, 10) })

    private fun snapshot(price: Double = 56.0, vix: MarketData = data(20.0), now: Long = time(today, 12)) =
        Dd4d76DataSource.calculate(data(50.0, price), data(100.0, 106.0), data(120.0, 126.0), vix, seed, now)

    @Test fun previewReplaysSeparatelyAndOnlyForCompleteCurrentQuotes() {
        val one = snapshot()
        val two = snapshot(9.0, data(20.0, 80.0))
        assertEquals(dates[599], one.officialDate)
        assertEquals(today, one.previewDate)
        assertNotEquals(one.preview.hardRisk, two.preview.hardRisk)
        assertEquals(one.official, two.official)
        assertEquals(one.trailingReturn1y, two.trailingReturn1y)
        assertEquals(one.priceHistory, two.priceHistory)
        assertEquals(one.official, snapshot(Double.NaN).preview)
        assertEquals(one.official, snapshot(vix = data(20.0, days = dates.dropLast(1))).preview)
        val closed = snapshot(now = time(today, 17))
        assertEquals(today, closed.officialDate)
        assertEquals(closed.preview, closed.official)
    }

    @Test fun incompleteHistoryAndWrongSeedFailClosed() {
        assertThrows(IllegalArgumentException::class.java) { snapshot(vix = data(20.0, days = dates.drop(1))) }
        assertThrows(IllegalArgumentException::class.java) { Warmup.parse("17d".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { Dd4d76DataSource.validateCalendar(dates + today.plusDays(9)) }
        val stale = snapshot(now = time(today.plusDays(8), 12))
        assertTrue(stale.stale)
        assertEquals(stale.official, stale.preview)
    }

    @Test fun priorProfileCannotBeShownOrTriggerNotification() {
        val store = Dd4d76SnapshotStore
        assertTrue(store.KEY_SNAPSHOT.contains(STRATEGY_ID))
        assertNull(store.decode("""{"officialTarget":97.5}""", today, null))
        val snap = snapshot()
        val raw = Gson().toJson(snap.display())
        assertEquals(snap.display(), store.decode(raw, today, null))
        assertNull(store.decode(raw.replace(STRATEGY_ID, "17d"), today, null))
        assertTrue(store.decode(raw, today, "missing")!!.stale)
        assertNull(store.decode(raw, today.plusDays(7), null)!!.previewDate)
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

    @Test
    fun incrementalRangeUsesSmallestReasonableOverlapWindow() {
        val today = LocalDate.of(2026, 8, 25)
        // Fresh installs use explicit period1/period2 bootstrap and never call this helper.
        assertEquals("5y", Dd4d76DataSource.chooseIncrementalRange(null, today))
        assertEquals("1mo", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(5), today))
        assertEquals("3mo", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(45), today))
        assertEquals("6mo", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(120), today))
        assertEquals("1y", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(250), today))
        assertEquals("2y", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(500), today))
        assertEquals("5y", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(1_000), today))
        assertEquals("5y", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(2_000), today))
        assertEquals("5y", Dd4d76DataSource.chooseIncrementalRange(today.minusDays(4_000), today))
    }
}
