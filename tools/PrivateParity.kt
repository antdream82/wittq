package com.fortq.wittq

import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.zip.GZIPInputStream
import kotlin.math.abs
import kotlin.math.pow

/** Local-only verifier. The pinned CSV files contain no quoted commas. */
fun main(args: Array<String>) {
    val root = File(args[0])
    val manifest = root.resolve("reference_manifest.json").readText()
    check(STRATEGY_ID in manifest)
    fun rows(name: String): List<List<String>> {
        val file = root.resolve("$name.csv.gz")
        val bytes = file.readBytes()
        check("\"${file.name}\": \"${bytes.sha256()}\"" in manifest) { "Checksum: $name" }
        return GZIPInputStream(bytes.inputStream()).bufferedReader().useLines { lines ->
            lines.map { it.split(',') }.toList()
        }
    }
    val bars = rows("frozen_market_inputs").drop(1).map {
        Dd4d76Bar(LocalDate.parse(it[0]), it[1].toDouble(), it[2].toDouble(), it[3].toDouble(), it[4].toDouble())
    }
    val start = bars.indexOfFirst { it.date.isEqual(actualStart) }
    val seed = Warmup.parse(File(args[1]).readBytes())
    for (mode in listOf("long", "actual", "phone")) {
        val context = if (mode == "long") "long" else "actual"
        val signals = when (mode) {
            "phone" -> seed.replay(bars.drop(start))
            "actual" -> Dd4d76Replay.replay(bars, start)
            else -> Dd4d76Replay.replay(bars, 0)
        }.signals
        val daily = rows("${context}_daily_reference")
        val fills = rows("${context}_fill_reference")
        check(signals.size == daily.size - 1)
        if (mode == "phone") {
            val actual = bars.drop(start)
            val ny = ZoneId.of("America/New_York")
            val times = actual.map { it.date.atTime(9, 30).atZone(ny).toInstant().toEpochMilli() }
            fun market(value: (Dd4d76Bar) -> Double) =
                MarketData(Double.NaN, Double.NaN, actual.map(value), times)
            val snapshot = Dd4d76DataSource.calculate(
                market { it.tqqqClose }, market { it.qqqClose }, market { it.spyClose }, market { it.vixClose },
                seed, actual.last().date.atTime(16, 20).atZone(ny).toInstant().toEpochMilli())
            check(!snapshot.stale && snapshot.official == signals.last() && snapshot.preview == snapshot.official)
            check(snapshot.trailingReturn1y == signals.trailingPercent(12))
        }
        var n = 0
        var peak = 0.0
        var mdd = 0.0
        var maxEquityError = 0.0
        fun compare(table: List<List<String>>, row: Int, date: LocalDate, vararg values: Any?) {
            val expected = table[row + 1]
            check(values.size == expected.size)
            values.forEachIndexed { i, value ->
                val ref = expected[i]
                val matches = when (value) {
                    is Double -> abs(value - ref.toDouble()) <= 1e-10 + 1e-12 * abs(ref.toDouble())
                    is Boolean -> ref == if (value) "True" else "False"
                    null -> ref.isEmpty()
                    else -> value.toString() == ref
                }
                check(matches) { "$mode $date row=$row ${table.first()[i]} expected=$ref actual=$value" }
            }
        }
        signals.forEachIndexed { i, s ->
            val a = s.account
            val close = s.tqqqClose
            val target = s.finalTarget / 100
            val raw = if (s.shadowActive) 1.0 else s.baseTarget / 100
            val blocked = s.pending != null && signals.getOrNull(i + 1)?.account?.deferred == true
            val decision = when {
                s.pending == null || i == signals.lastIndex -> ""
                blocked -> "buy_blocked"
                s.pending.catchup -> "catchup_buy"
                else -> "target_change"
            }
            peak = maxOf(peak, s.equity)
            val dd = 1 - s.equity / peak
            mdd = maxOf(mdd, dd)
            maxEquityError = maxOf(maxEquityError, abs(s.equity - daily[i + 1][2].toDouble()))
            compare(daily, i, s.date,
                s.date, close, s.equity, a.cash, a.quantity, a.average, dd, s.exposure, raw, target, a.applied,
                s.r4, !s.r4, s.shadowActive, s.contrarianActive, s.confirmation, false, blocked,
                a.quantity * (close - a.average), decision, s.softRunnerActive || s.softRunnerEpisodeStarted,
                s.contrarianEpisodeLatched, true, s.contrarianRiskSelected, s.tqqqSma130Ratio, s.contrarianEligible,
                s.confirmed, s.contrarianActive, s.confirmation, false, s.entryMark != null, s.retryLocked,
                s.riskEpisode, s.exitReason, s.hardRisk, s.volRisk, s.spyRisk,
                if (s.runnerStatus == RunnerStatus.ACTIVE) "RUNNER" else s.runnerStatus.name, s.releaseStatus,
                s.baseTarget, s.softRunnerEpisodeStarted, s.vixPanicSell, s.hardVixZero, s.rv20,
                blocked || target != raw || s.shadowActive != s.contrarianActive, s.hardVixZero, s.baseTarget)
            s.fill?.let { f ->
                val prev = signals[i - 1]
                compare(fills, n++, s.date, prev.date, s.date, i - 1, i, prev.account.applied,
                    a.applied, close, f.equityBefore, if (f.catchup) "catchup_buy" else "target_change",
                    if (f.quantity > 0) "entry_long" else "close_long", f.quantity, f.price, f.gross, f.fee, a.average)
            }
        }
        check(n == fills.size - 1)
        val last = signals.last()
        val years = ChronoUnit.DAYS.between(signals.first().date, last.date) / 365.25
        val cagr = (last.equity / 100000).pow(1 / years) - 1
        check(last.pending?.target == .15 && last.account.applied == .925)
        println("PASS $mode rows=${signals.size} fills=$n maxEquityError=$maxEquityError " +
            "CAGR=$cagr MDD=$mdd exposure=${last.exposure} final=${last.equity}")
    }
}
