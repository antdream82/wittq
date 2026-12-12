package com.fortq.wittq

import android.content.Context
import android.util.Log
import kotlinx.coroutines.delay
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

object Dd4d76DataSource {
    private val newYorkZone: ZoneId = ZoneId.of("America/New_York")
    private val officialCutoff: LocalTime = LocalTime.of(16, 20)

    private const val BOOTSTRAP_SOURCE = "period-2010-daily-v3"
    private const val NORMAL_REFRESH_RANGE = "1mo"
    private const val MIN_BOOTSTRAP_ROWS = 290
    // All four strategy symbols have well over 3,000 daily sessions since 2010.
    // A response below this is not accepted as a canonical full-history rebuild.
    private const val MIN_CANONICAL_BOOTSTRAP_ROWS = 3_000
    private const val BOOTSTRAP_RETRY_DELAY_MS = 900L
    private val bootstrapStartEpochSec: Long = LocalDate.of(2010, 2, 1)
        .atStartOfDay(ZoneOffset.UTC)
        .toEpochSecond()

    suspend fun load(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
    ): Dd4d76AppSnapshot {
        val nowNy = Instant.ofEpochMilli(nowMillis).atZone(newYorkZone)
        val today = nowNy.toLocalDate()
        val store = SoftRunner17dHistoryStore.get(context)

        val freshDates = mutableListOf<Set<LocalDate>>()
        suspend fun loadSymbol(symbol: String): MarketData {
            val before = store.stats(symbol)
            val bootstrapped = store.isBootstrapComplete(symbol) &&
                before.rowCount >= MIN_CANONICAL_BOOTSTRAP_ROWS

            val sourceRange: String
            val network: MarketData?

            if (!bootstrapped) {
                // Canonical rebuild: fetch the entire strategy era with explicit
                // period bounds, validate it, then atomically REPLACE this symbol.
                // Old device-specific rows never survive a successful v3 rebuild.
                val period2 = nowMillis / 1000L + 86_400L
                sourceRange = BOOTSTRAP_SOURCE
                var candidate = StockApiEngine.fetchMarketDataPeriod(
                    context = context,
                    symbol = symbol,
                    period1EpochSec = bootstrapStartEpochSec,
                    period2EpochSec = period2,
                    interval = "1d",
                )

                if (candidate == null || candidate.safeHistory().size < MIN_CANONICAL_BOOTSTRAP_ROWS) {
                    val received = candidate?.safeHistory()?.size ?: 0
                    Log.w(
                        "WITTQ_DB",
                        "$symbol canonical bootstrap returned $received rows; retrying once",
                    )
                    delay(BOOTSTRAP_RETRY_DELAY_MS)
                    candidate = StockApiEngine.fetchMarketDataPeriod(
                        context = context,
                        symbol = symbol,
                        period1EpochSec = bootstrapStartEpochSec,
                        period2EpochSec = period2,
                        interval = "1d",
                    )
                }

                requireNotNull(candidate) {
                    "$symbol canonical bootstrap unavailable; existing database left unchanged"
                }
                require(candidate.safeHistory().size >= MIN_CANONICAL_BOOTSTRAP_ROWS) {
                    "$symbol canonical bootstrap returned only ${candidate.safeHistory().size} rows; " +
                        "$MIN_CANONICAL_BOOTSTRAP_ROWS+ required"
                }

                store.replaceBootstrap(
                    symbol = symbol,
                    data = candidate,
                    sourceRange = sourceRange,
                    fetchedAtMillis = nowMillis,
                    minRows = MIN_CANONICAL_BOOTSTRAP_ROWS,
                )
                network = candidate
            } else {
                sourceRange = chooseIncrementalRange(before.latestDate, today)
                network = StockApiEngine.fetchMarketData(context, symbol, sourceRange)
                if (network != null) {
                    store.upsert(symbol, network, sourceRange, nowMillis)
                }
            }

            if (network != null) freshDates += dailyMap(network).keys
            val after = store.stats(symbol)
            Log.d(
                "WITTQ_DB",
                "$symbol refresh=$sourceRange localRows=${after.rowCount} localLatest=${after.latestDate}",
            )

            val local = store.read(symbol)
            requireNotNull(local) { "$symbol local history unavailable; refresh to retry bootstrap" }
            require(local.history.size >= MIN_BOOTSTRAP_ROWS) {
                "$symbol local history has only ${local.history.size} rows; bootstrap required"
            }

            // Current/previous prices are ephemeral. Historical closes come from SQLite.
            return if (network != null) {
                local.copy(
                    currentPrice = network.currentPrice,
                    prevClose = network.prevClose,
                )
            } else {
                local
            }
        }

        // Deliberately sequential. Each successful symbol replacement is durable,
        // while a failed later symbol leaves the last good snapshot untouched.
        val tqqq = loadSymbol("TQQQ")
        val qqq = loadSymbol("QQQ")
        val spy = loadSymbol("SPY")
        val vix = loadSymbol("^VIX")

        // Keep refreshing the shared history even if the private indicator seed is absent.
        val seed = java.io.File(context.noBackupFilesDir, Warmup.FILE)
        if (!seed.isFile) throw MissingWarmup()
        // A prior intraday SQLite row is not evidence of a final close.
        val latest = dailyMap(tqqq).keys.filter { isClosedDailyDate(it, nowNy) }.maxOrNull()
        require(latest != null && freshDates.size == 4 && freshDates.all { latest in it }) {
            "시세 갱신 미완료"
        }
        return calculate(
            tqqq,
            qqq,
            spy,
            vix,
            Warmup.parse(seed.readBytes()),
            nowMillis,
        )
    }

    /**
     * Chooses the smallest Yahoo range expected to overlap retained local history.
     * Normal use is 1mo. A device left unused for months/years expands only enough
     * to bridge the gap. Fresh installs never come through here; they use explicit
     * period1/period2 bootstrap above.
     */
    internal fun chooseIncrementalRange(latestLocalDate: LocalDate?, today: LocalDate): String {
        if (latestLocalDate == null) return "5y"
        val days = ChronoUnit.DAYS.between(latestLocalDate, today).coerceAtLeast(0)
        return when {
            days <= 20 -> NORMAL_REFRESH_RANGE
            days <= 80 -> "3mo"
            days <= 170 -> "6mo"
            days <= 350 -> "1y"
            days <= 700 -> "2y"
            else -> "5y"
        }
    }

    internal fun calculate(
        tqqq: MarketData,
        qqq: MarketData,
        spy: MarketData,
        vix: MarketData,
        warmup: Warmup,
        nowMillis: Long = System.currentTimeMillis(),
    ): Dd4d76AppSnapshot {
        val nowNy = Instant.ofEpochMilli(nowMillis).atZone(newYorkZone)
        val today = nowNy.toLocalDate()

        val tqMap = dailyMap(tqqq)
        val qMap = dailyMap(qqq)
        val spyMap = dailyMap(spy)
        val vixMap = dailyMap(vix)
        require(tqMap.isNotEmpty() && qMap.isNotEmpty() && spyMap.isNotEmpty() && vixMap.isNotEmpty()) {
            "One or more Yahoo/local histories are empty"
        }

        val sourceDates = linkedMapOf(
            "TQQQ" to tqMap.keys.maxOrNull(),
            "QQQ" to qMap.keys.maxOrNull(),
            "SPY" to spyMap.keys.maxOrNull(),
            "VIX" to vixMap.keys.maxOrNull(),
        )

        val maps = listOf(tqMap, qMap, spyMap, vixMap)
        val officialDates = tqMap.keys.filter { it >= actualStart && isClosedDailyDate(it, nowNy) }.sorted()
        require(officialDates.size >= MIN_BOOTSTRAP_ROWS && officialDates.first() == actualStart) {
            "2010-02-11부터 일별 시세 필요"
        }
        val dates = officialDates.toSet()
        // VIX can have additional dates when equities do not trade.
        require(maps.all { it.keys.containsAll(dates) } &&
            maps.take(3).all { series ->
                series.keys.none { it >= actualStart && isClosedDailyDate(it, nowNy) && it !in dates }
            }) { "종목별 확정일 불일치" }
        validateCalendar(officialDates)

        val officialBars = officialDates.map { date ->
            Dd4d76Bar(
                date = date,
                qqqClose = qMap.getValue(date),
                tqqqClose = tqMap.getValue(date),
                spyClose = spyMap.getValue(date),
                vixClose = vixMap.getValue(date),
            )
        }
        val officialReplay = warmup.replay(officialBars)
        val official = requireNotNull(officialReplay.latest)
        val ageDays = ChronoUnit.DAYS.between(official.date, today)
        val stale = ageDays > 4 || (isClosedDailyDate(today, nowNy) && official.date < today)
        val signals = officialReplay.signals

        val currentPricesValid = listOf(
            tqqq.currentPrice,
            qqq.currentPrice,
            spy.currentPrice,
            vix.currentPrice,
        ).all { it.isFinite() && it > 0.0 }
        val previewWindow = isWeekday(today) &&
            !nowNy.toLocalTime().isBefore(LocalTime.of(9, 30)) &&
            nowNy.toLocalTime().isBefore(LocalTime.of(17, 20))
        val previewBar = if (
            !stale && official.date < today && previewWindow &&
            sourceDates.values.all { it == today } &&
            currentPricesValid
        ) {
            Dd4d76Bar(
                date = today,
                qqqClose = qqq.currentPrice,
                tqqqClose = tqqq.currentPrice,
                spyClose = spy.currentPrice,
                vixClose = vix.currentPrice,
            )
        } else {
            null
        }

        // Preview has no write path into the official account, CT1, chart or returns.
        val preview = if (previewBar == null) official else
            requireNotNull(warmup.replay(officialBars + previewBar).latest)
        val status = when {
            stale -> "STALE: official ${official.date}"
            preview.date > official.date -> "LIVE PREVIEW ${preview.date} / OFFICIAL ${official.date}"
            else -> "OFFICIAL ${official.date}"
        }

        return Dd4d76AppSnapshot(
            official = official,
            preview = preview,
            officialDate = official.date,
            previewDate = preview.date,
            priceHistory = signals.takeLast(120).map { it.tqqqClose },
            sma130History = signals.takeLast(120).map { it.tqqqSma130 },
            trailingReturn1y = signals.trailingPercent(12),
            trailingReturn6m = signals.trailingPercent(6),
            trailingReturn3m = signals.trailingPercent(3),
            sourceLatestDates = sourceDates,
            updatedAtMillis = nowMillis,
            stale = stale,
            statusMessage = status,
        )
    }

    internal fun validateCalendar(dates: List<LocalDate>) {
        require(dates.zipWithNext().all { (a, b) -> ChronoUnit.DAYS.between(a, b) in 1..5 }) {
            "일별 시세 공백"
        }
        val cutoff = LocalDate.of(2026, 8, 20)
        if (dates.last() >= cutoff) {
            val frozenDates = dates.takeWhile { it <= cutoff }.joinToString("\n")
            require(frozenDates.toByteArray().sha256() ==
                "8c6995634279d9a2b2458b2e646bba734ce8d3c44e980747b43fea12638ae180") {
                "기준 거래일 누락 또는 불일치"
            }
        }
    }

    private fun dailyMap(data: MarketData): Map<LocalDate, Double> {
        require(data.safeTimestamps().size == data.safeHistory().size)
        val result = linkedMapOf<LocalDate, Double>()
        data.safeTimestamps().zip(data.safeHistory()).forEach { (timestamp, close) ->
            if (close.isFinite() && close > 0.0) {
                val date = Instant.ofEpochMilli(timestamp).atZone(newYorkZone).toLocalDate()
                result[date] = close
            }
        }
        return result
    }

    private fun isClosedDailyDate(date: LocalDate, nowNy: ZonedDateTime): Boolean = when {
        date.isBefore(nowNy.toLocalDate()) -> true
        date.isAfter(nowNy.toLocalDate()) -> false
        !isWeekday(date) -> false
        else -> !nowNy.toLocalTime().isBefore(officialCutoff)
    }

    private fun isWeekday(date: LocalDate): Boolean =
        date.dayOfWeek != DayOfWeek.SATURDAY && date.dayOfWeek != DayOfWeek.SUNDAY
}

internal class MissingWarmup : IllegalStateException("앱에서 dd4d76-v1.seed 초기 자료를 불러오세요")
