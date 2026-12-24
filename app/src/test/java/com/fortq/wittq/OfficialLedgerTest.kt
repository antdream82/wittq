package com.fortq.wittq

import android.database.sqlite.SQLiteDatabase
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
class OfficialLedgerTest {
    private val d = LocalDate.parse("2026-11-27")
    private val next = UsSessions.next(d)
    private val third = UsSessions.next(next)
    private val end = UsSessions.cutoff(d)
    private val dates = UsSessions.sessions(d.minusYears(5), third).toList()
    private fun data(day: LocalDate, value: (LocalDate) -> Double): MarketData {
        val days = dates.takeWhile { it <= day }
        return MarketData(value(day), 20.0, days.map(value), days.map(UsSessions::cutoff), UsSessions.cutoff(day))
    }

    private fun book(day: LocalDate, final: Double = 45.6, scale: Double = 1.0): SessionBook {
        val t = data(day) { (50 + it.toEpochDay() % 500 * .0001) * scale }
        val q = data(day) { 100.0 }
        val v = data(day) { when (it) {
            d -> final
            UsSessions.previous(d) -> 35.0
            else -> 20.0
        } }
        return SessionBook(listOf(t, q, q, v), day)
    }

    private fun cut(day: LocalDate) = Print(when(day) {
        d -> 45.4
        next -> 59.15
        else -> 20.0
    }, UsSessions.cutoff(day))

    @Test fun restartFinalRevisionR4AndAtomicFailure() {
        val store = SoftRunner17dHistoryStore.get(RuntimeEnvironment.getApplication())
        val db = store.writableDatabase
        var ledger = OfficialLedger(db)
        db.execSQL("CREATE TRIGGER fail_mark BEFORE INSERT ON marks_153333_v1 BEGIN SELECT RAISE(ABORT,'stop'); END")
        assertThrows(RuntimeException::class.java) { book(d).advance(null, ::cut, ledger::append) }
        assertNull(ledger.last())
        assertTrue(ledger.marks().isEmpty())
        db.execSQL("DROP TRIGGER fail_mark")
        val first = book(d, 45.4).advance(null, ::cut, ledger::append)
        assertFalse(first.state.vixLock)
        assertFalse(first.state.r4)
        assertTrue(book(d).advance(null, { Print(45.6, end) }) { _, _ -> }.state.vixLock)
        store.close()
        ledger = OfficialLedger(store.writableDatabase)
        val restored = ledger.last()!!
        assertEquals(first, restored)
        assertThrows(IllegalArgumentException::class.java) { ledger.append(first) }
        val revised = book(d)
        assertEquals(first, revised.advance(restored, { error("redecided") }, ledger::append))
        val quotes = listOf(50.0, 100.0, 100.0, 45.6).map { Print(it, end + 900_000) }
        val now = end + 9 * 3600_000
        val preview = revised.view(restored, ledger.marks(), quotes, now)
        assertTrue(preview.statusMessage.contains("마감"))
        assertEquals(LocalDate.parse("2026-11-30"), preview.previewDate)
        assertTrue(preview.preview.hardVixZero)
        repeat(20) {
            val shock = listOf(if (it % 2 == 0) 10.0 else 90.0, 70.0, 110.0, 18.0).map { price -> Print(price, now) }
            val tick = revised.view(restored, ledger.marks(), shock, now)
            assertFalse(tick.preview.hardVixZero)
            assertEquals(first.signal, tick.official)
            assertEquals(preview, revised.view(restored, ledger.marks(), quotes, now))
        }
        assertEquals(first, ledger.last())
        val later = book(third).advance(first, ::cut, ledger::append)
        assertEquals(20.0, later.denominator, 0.0)
        assertFalse(later.signal.r4)
        val nextDecision = book(next).advance(first, ::cut) { _, _ -> }
        assertEquals(45.6, nextDecision.denominator, 0.0)
        assertFalse(nextDecision.signal.r4)
        assertTrue(book(next, 45.4).advance(first, ::cut) { _, _ -> }.signal.r4)
        assertEquals(later, ledger.last())
        assertEquals(302, store.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM marks_153333_v1", null).use { c -> c.moveToFirst(); c.getInt(0) })
    }

    @Test fun oldOfficialRecordWithoutDisplayDiagnosticsRemainsReadable() {
        val store = SoftRunner17dHistoryStore.get(RuntimeEnvironment.getApplication())
        val db = store.writableDatabase
        val ledger = OfficialLedger(db)
        db.delete("official_153333_v1", null, null)
        db.delete("marks_153333_v1", null, null)
        try {
            val first = book(d).advance(null, ::cut, ledger::append)
            val raw = db.rawQuery("SELECT record FROM official_153333_v1", null).use { c ->
                assertTrue(c.moveToFirst()); c.getString(0)
            }
            val legacy = com.google.gson.Gson().fromJson(raw, com.google.gson.JsonObject::class.java)
            legacy.getAsJsonObject("signal").remove("ruleChecks")
            db.execSQL("UPDATE official_153333_v1 SET record = ?", arrayOf(legacy.toString()))
            val restored = ledger.last()!!
            assertEquals(first.copy(signal = first.signal.copy(ruleChecks = null)), restored)
            assertEquals(first.signal.riskIndicators("OFF").primary, restored.signal.riskIndicators("OFF").primary)
        } finally {
            db.delete("official_153333_v1", null, null)
            db.delete("marks_153333_v1", null, null)
        }
    }

    @Test fun oneDayR4PreviewRequiresFinalPreviousEquitySession() {
        val first = book(d, 45.4).advance(null, ::cut) { _, _ -> }
        val at = end + 3600_000L
        val quotes = listOf(50.0, 100.0, 100.0, 59.15).map { Print(it, at) }
        val pending = book(d).view(first, emptyList(), quotes, end + 60_000)
        assertFalse(pending.previewNotice)
        assertTrue(pending.finalPending)
        assertNull(pending.display().previewDate)
        val unavailable = book(d).view(first, emptyList(), quotes, at, finalPending = true)
        assertFalse(unavailable.previewNotice)
        assertTrue(unavailable.finalPending)
        assertEquals(first.signal, unavailable.official)
        val confirmed = book(d).view(first, emptyList(), quotes, at)
        assertFalse(confirmed.finalPending)
        assertFalse(confirmed.preview.r4) // 59.15 / final 45.6 - 1 < 30%
        val different = book(d, 45.4).view(first, emptyList(), quotes, at)
        assertTrue(different.preview.r4) // 59.15 / final 45.4 - 1 > 30%
        assertEquals(first.signal, confirmed.official)
    }

    @Test fun splitChangesWorkingUnitsOnlyAndOnlyOnce() {
        val first = book(d).advance(null, ::cut) { _, _ -> }
        val normal = book(next).advance(first, ::cut) { _, _ -> }
        val adjusted = book(next, scale = .5).advance(first, ::cut) { _, _ -> }
        assertEquals(normal.signal.equity, adjusted.signal.equity, 1e-7)
        assertEquals(normal.signal.account.quantity * 2, adjusted.signal.account.quantity, 1e-7)
        assertEquals(adjusted.state, adjusted.resume(adjusted.signal.tqqqClose))
        val held = first.copy(state = first.state.copy(campaignAnchor = 60.0, softAnchor = 50.0,
            account = Account(quantity = 100.0, average = 48.0), entryMark = 70.0, releaseCloseSource = 80.0))
        val copy = held.resume(held.signal.tqqqClose * .5)
        assertEquals(200.0, copy.account.quantity, 0.0)
        assertEquals(24.0, copy.account.average, 0.0)
        assertEquals(listOf(30.0, 25.0, 35.0, 40.0),
            listOf(copy.campaignAnchor, copy.softAnchor, copy.entryMark, copy.releaseCloseSource))
        assertEquals(100.0, held.state.account.quantity, 0.0)
    }

    @Test fun migrationKeepsExistingData() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE daily_bars(close REAL)")
            db.execSQL("INSERT INTO daily_bars VALUES (45.9)")
            SoftRunner17dHistoryStore.get(RuntimeEnvironment.getApplication()).onUpgrade(db, 1, 4)
            assertNull(OfficialLedger(db).last())
            db.rawQuery("SELECT close FROM daily_bars", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(45.9, c.getDouble(0), 0.0)
            }
        }
    }

    @Test fun strategyMigrationPreservesDd4d76LedgerAndStartsFresh() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE daily_bars(close REAL)")
            db.execSQL("INSERT INTO daily_bars VALUES (45.9)")
            db.execSQL("CREATE TABLE official_v1(day TEXT PRIMARY KEY NOT NULL, record TEXT NOT NULL)")
            db.execSQL("CREATE TABLE marks_v1(day TEXT PRIMARY KEY NOT NULL, equity REAL NOT NULL)")
            db.execSQL("INSERT INTO official_v1 VALUES ('2026-11-27', 'old-strategy-record')")
            db.execSQL("INSERT INTO marks_v1 VALUES ('2026-11-27', 123456)")
            db.execSQL("CREATE TABLE official_5ad83a_v1(day TEXT PRIMARY KEY NOT NULL, record TEXT NOT NULL)")
            db.execSQL("CREATE TABLE marks_5ad83a_v1(day TEXT PRIMARY KEY NOT NULL, equity REAL NOT NULL)")
            db.execSQL("INSERT INTO official_5ad83a_v1 VALUES ('2026-11-27', 'old-5ad83a-record')")
            db.execSQL("INSERT INTO marks_5ad83a_v1 VALUES ('2026-11-27', 654321)")
            SoftRunner17dHistoryStore.get(RuntimeEnvironment.getApplication()).onUpgrade(db, 3, 4)
            assertNull(OfficialLedger(db).last())
            assertTrue(OfficialLedger(db).marks().isEmpty())
            db.rawQuery("SELECT record FROM official_5ad83a_v1", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals("old-5ad83a-record", c.getString(0))
            }
            db.rawQuery("SELECT equity FROM marks_5ad83a_v1", null).use { c ->
                assertTrue(c.moveToFirst()); assertEquals(654321.0, c.getDouble(0), 0.0)
            }
            db.rawQuery("SELECT record FROM official_v1", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("old-strategy-record", c.getString(0))
            }
            db.rawQuery("SELECT equity FROM marks_v1", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(123456.0, c.getDouble(0), 0.0)
            }
            db.rawQuery("SELECT close FROM daily_bars", null).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(45.9, c.getDouble(0), 0.0)
            }
        }
    }

    @Test fun delayedVixAndMissingConflictingOrPostCloseBucketsCannotFinalize() {
        val intraday = MarketData(46.1, 20.0, listOf(45.4, 46.1), listOf(end - 900_000, end), end + 900_000)
        fun sample(data: MarketData) = SessionQuotes.cutoff(data, d, end + 900_000)
        assertEquals(cut(d), sample(intraday))
        assertEquals(13, end.inNewYork().hour)
        assertThrows(IllegalArgumentException::class.java) { sample(intraday.copy(regularMarketTimeMillis = end - 1)) }
        assertThrows(IllegalArgumentException::class.java) { sample(intraday.copy(timestamps = listOf(end))) }
        assertThrows(IllegalArgumentException::class.java) {
            sample(intraday.copy(timestamps = List(2) { end - 900_000 }))
        }
        val extended = intraday.copy(timestamps = listOf(end - 60_000, end + 60_000), regularMarketTimeMillis = end)
        assertEquals(Print(46.1, end + 60_000), SessionQuotes.latest(extended, extended, end + 90_000))
        assertThrows(IllegalArgumentException::class.java) {
            DailyHistorySync.validateClose("SPY", extended.copy(regularMarketTimeMillis = end + 900_000),
                d, 46.1, end + 900_000)
        }
    }

    @Test fun vixOnlyHolidayDoesNotAdvanceTheEquityCalendar() = runBlocking {
        val holiday = d.minusDays(1)
        val prior = UsSessions.previous(holiday)
        val at = holiday.atTime(12, 0).atZone(UsSessions.zone).toInstant().toEpochMilli()
        val plan = DailyHistorySync.prepare("^VIX", null, dates.first(), at) {
            val input = data(prior) { 20.0 }
            input.copy(timestamps = input.timestamps + at, history = input.history + 23.0,
                currentPrice = 23.0, regularMarketTimeMillis = at)
        }
        assertEquals(prior, plan.bars.dailyMap().keys.last())
        assertEquals(d, UsSessions.next(prior))
        assertEquals(Print(23.0, at), SessionQuotes.latest(plan.bars, null, at))
    }

    @Test fun lockCalmCountUsesOnlyOfficialObservations() {
        val first = book(d).advance(null, { Print(45.6, end) }) { _, _ -> }
        assertTrue(first.state.vixLock)
        val second = book(next, 19.0).advance(first, { Print(20.0, UsSessions.cutoff(it)) }) { _, _ -> }
        assertEquals(1, second.state.vixCalmDays)
        val thirdRecord = book(third, 55.0).advance(second, { Print(20.0, UsSessions.cutoff(it)) }) { _, _ -> }
        assertEquals(2, thirdRecord.state.vixCalmDays)
        assertTrue(thirdRecord.state.vixLock)
        assertEquals(20.0, thirdRecord.denominator, 0.0)
    }

    @Test fun onlyFinalVixRowsEnterMarketHistory() = runBlocking {
        val input = data(d) { if (it == d) 46.1 else 20.0 }
        suspend fun sync(at: Long, stamp: Long) = DailyHistorySync.prepare("^VIX", null, dates.first(), at) {
            input.copy(regularMarketTimeMillis = stamp)
        }.bars.dailyMap()
        assertFalse(d in sync(end, end))
        assertFalse(d in sync(end + 1200_000, end + 600_000))
        assertEquals(46.1, sync(end + 1200_000, end + 900_000)[d]!!, 0.0)
        assertEquals(LocalDate.parse("2026-11-25"), UsSessions.previous(d))
        assertEquals(LocalDate.parse("2026-07-06"), UsSessions.next(LocalDate.parse("2026-07-02")))
    }

    @Test fun reverseUnitsAndVixNoticePolicy() {
        val official = book(d).advance(null, ::cut) { _, _ -> }
        val original = official.state.account
        val scaled = official.resume(official.signal.tqqqClose * 4)
        assertEquals(original.quantity / 4, scaled.account.quantity, 1e-8)
        assertEquals(original.cash, scaled.account.cash, 0.0)
        assertEquals(original.equity(official.signal.tqqqClose),
            scaled.account.equity(official.signal.tqqqClose * 4), 1e-8)
        val at = next.atTime(11, 0).atZone(UsSessions.zone).toInstant().toEpochMilli()
        fun preview(time: Long, v: Print, held: Boolean = false) = book(d).view(official,
            emptyList(), List(3) { Print(50.0, time) } + v, time,
            held = if (held) setOf("^VIX") else emptySet())
        val good = preview(at, Print(46.1, at))
        assertTrue(good.previewNotice)
        val last = preview(at, Print(46.1, at - 301_000))
        assertFalse(last.previewNotice)
        assertEquals(good.preview, last.preview)
        assertFalse(preview(at, Print(46.1, at), true).previewNotice)
        assertTrue(preview(end + 3600_000, Print(45.6, end), true).previewNotice)
        val none = preview(at, Print(Double.NaN, at))
        assertNull(none.display().previewDate)
        assertFalse(none.previewNotice)
    }
}
