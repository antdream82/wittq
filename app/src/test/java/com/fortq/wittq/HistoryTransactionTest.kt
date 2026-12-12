package com.fortq.wittq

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
class HistoryTransactionTest {
    private val days = UsSessions.sessions(LocalDate.parse("2025-01-02"), LocalDate.parse("2025-12-31")).toList()
    private fun bars(price: Double, event: String) = MarketData(
        price, price, days.map { price }, days.map { SoftRunner17dHistoryStore.timestampForDate(it) },
        splitIds = setOf(event),
    )

    @Test fun failuresDuringWritesAndAfterAllBarsRollbackPricesAndEventHistory() {
        val store = SoftRunner17dHistoryStore.get(RuntimeEnvironment.getApplication())
        val db = store.writableDatabase
        val symbol = "TQQQ"
        val old = bars(50.0, "2025-02-03=2.0")
        val next = bars(25.0, "2025-12-22=2.0")
        fun replace(data: MarketData) = store.replaceBootstrap(symbol, data, "full", minRows = days.size)
        fun unchanged() {
            assertEquals(old.dailyMap(), store.read(symbol)!!.dailyMap())
            assertEquals(old.splitIds, store.processedSplits(symbol))
            assertEquals(1L, store.unitVersion(symbol))
            assertTrue(store.isBootstrapComplete(symbol))
            assertFalse(db.inTransaction())
        }
        store.clearSymbol(symbol)
        assertNull(store.processedSplits(symbol))
        replace(old)
        db.execSQL("""
            CREATE TRIGGER fail_bar BEFORE INSERT ON daily_bars
            WHEN NEW.trading_date = '${days[100]}'
            BEGIN SELECT RAISE(ABORT, 'stop mid-write'); END
        """.trimIndent())
        assertThrows(RuntimeException::class.java) { replace(next) }
        unchanged()
        assertThrows(RuntimeException::class.java) { store.upsert(symbol, next, "overlap") }
        unchanged()
        db.execSQL("DROP TRIGGER fail_bar")
        db.execSQL("""
            CREATE TRIGGER fail_event BEFORE INSERT ON metadata
            WHEN NEW.meta_key = 'splits_v1_TQQQ'
            BEGIN SELECT RAISE(ABORT, 'stop before event commit'); END
        """.trimIndent())
        assertThrows(RuntimeException::class.java) { replace(next) }
        unchanged()
        db.execSQL("DROP TRIGGER fail_event")
        db.execSQL("""
            CREATE TRIGGER fail_units BEFORE INSERT ON metadata
            WHEN NEW.meta_key = 'units_TQQQ'
            BEGIN SELECT RAISE(ABORT, 'stop before version commit'); END
        """.trimIndent())
        assertThrows(RuntimeException::class.java) { replace(next) }
        unchanged()
        db.execSQL("DROP TRIGGER fail_units")
        val duplicate = next.copy(timestamps = next.timestamps + next.timestamps.last(),
            history = next.history + 15.0)
        assertThrows(IllegalArgumentException::class.java) { store.upsert(symbol, duplicate, "overlap") }
        unchanged()
        replace(next)
        assertEquals(next.dailyMap(), store.read(symbol)!!.dailyMap())
        assertEquals(next.splitIds, store.processedSplits(symbol))
        assertEquals(2L, store.unitVersion(symbol))
        assertNull(store.processedSplits("SPY"))
        store.clearSymbol(symbol)
        assertNull(store.processedSplits(symbol))
    }
}
