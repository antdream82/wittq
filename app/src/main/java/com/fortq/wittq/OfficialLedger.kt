package com.fortq.wittq

import android.database.sqlite.SQLiteDatabase
import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.time.LocalDate
import kotlin.math.abs

/** at is the right edge of a completed intrabar, never the start of a later bucket. */
internal data class Print(val price: Double, val at: Long)

internal data class Official(
    val state: Dd4d76State,
    val signal: Dd4d76Signal,
    val input: Dd4d76Bar,
    val decisionAt: Long,
    val denominator: Double,
    val previousR4: Boolean,
    val strategy: String = STRATEGY_ID,
) {
    val day get() = signal.date

    fun validate() {
        require(strategy == STRATEGY_ID && state.lastProcessedDate == day && input.date == day)
        require(decisionAt == UsSessions.cutoff(day) && input.vixClose == signal.vixClose)
        require(state.account == signal.account && state.pending == signal.pending && denominator > 0)
    }

    // The archived decision is always in its original units. Only the working copy
    // changes units. Use the validated replacement close, including eventless splits.
    fun resume(adjustedClose: Double): Dd4d76State {
        val factor = adjustedClose / signal.tqqqClose
        require(factor.isFinite() && factor > 0)
        if (abs(factor - 1) <= .01) return state.copy()
        return state.copy(
            account = state.account.copy(quantity = state.account.quantity / factor,
                average = state.account.average * factor),
            campaignAnchor = state.campaignAnchor?.times(factor),
            softAnchor = state.softAnchor?.times(factor),
            releaseCloseSource = state.releaseCloseSource?.times(factor),
            entryMark = state.entryMark?.times(factor),
        )
    }
}

internal data class Mark(val date: LocalDate, val equity: Double)
internal fun List<Mark>.performance(months: Long): Double? {
    val end = lastOrNull() ?: return null
    val start = lastOrNull { it.date <= end.date.minusMonths(months) } ?: return null
    return (end.equity / start.equity - 1) * 100
}

internal class OfficialLedger(private val db: SQLiteDatabase) {
    companion object {
        private val codec = GsonBuilder().registerTypeAdapter(LocalDate::class.java,
            object : TypeAdapter<LocalDate>() {
                override fun read(reader: JsonReader): LocalDate = LocalDate.parse(reader.nextString())
                override fun write(writer: JsonWriter, value: LocalDate) { writer.value(value.toString()) }
            }.nullSafe()).create()

        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE official_5ad83a_v1 (day TEXT PRIMARY KEY NOT NULL, record TEXT NOT NULL)")
            // Pre-contract history contributes returns only, never historical Official claims.
            db.execSQL("CREATE TABLE marks_5ad83a_v1 (day TEXT PRIMARY KEY NOT NULL, equity REAL NOT NULL)")
        }
    }

    fun last(): Official? = db.rawQuery(
        "SELECT day,record FROM official_5ad83a_v1 ORDER BY day DESC LIMIT 1", null,
    ).use { c ->
        if (!c.moveToFirst()) null else codec.fromJson(c.getString(1), Official::class.java).also {
            it.validate()
            check(it.day.toString() == c.getString(0))
        }
    }

    fun marks() = db.rawQuery("SELECT day,equity FROM marks_5ad83a_v1 ORDER BY day DESC LIMIT 300", null).use { c ->
        buildList { while (c.moveToNext()) add(Mark(LocalDate.parse(c.getString(0)), c.getDouble(1))) }.reversed()
    }

    fun append(value: Official, warmup: List<Mark> = emptyList()) {
        value.validate()
        db.beginTransaction()
        try {
            val prior = last()
            if (prior != null) require(warmup.isEmpty() && UsSessions.next(prior.day) == value.day)
            db.execSQL("INSERT INTO official_5ad83a_v1 VALUES (?,?)", arrayOf(value.day.toString(), codec.toJson(value)))
            for (m in warmup + Mark(value.day, value.signal.equity)) {
                db.execSQL("INSERT INTO marks_5ad83a_v1 VALUES (?,?)", arrayOf<Any>(m.date.toString(), m.equity))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
