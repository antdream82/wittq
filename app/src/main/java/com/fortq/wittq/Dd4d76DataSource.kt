package com.fortq.wittq

import android.content.Context
import java.time.LocalDate

object Dd4d76DataSource {
    private val symbols = listOf("TQQQ", "QQQ", "SPY", "^VIX")
    private val inception = LocalDate.of(2010, 2, 11)

    suspend fun load(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
    ): Dd4d76AppSnapshot {
        val store = SoftRunner17dHistoryStore.get(context)
        val now = nowMillis.inNewYork()
        val through = UsSessions.latestOfficial(now)
        // Backfill a missing/shorter peer to the longest available strategy history.
        val required = DailyHistorySync.firstRequired(through)
        val oldest = symbols.mapNotNull { store.stats(it).oldestDate }.minOrNull() ?: required
        val start = maxOf(inception, minOf(required, oldest))
        val data = symbols.map { symbol ->
            val sync = DailyHistorySync.prepare(
                symbol, store.read(symbol), start, nowMillis, store.processedSplits(symbol),
            ) { from ->
                requireNotNull(StockApiEngine.fetchMarketDataPeriod(
                    context, symbol, from.atStartOfDay(UsSessions.zone).toEpochSecond(),
                    now.toEpochSecond() + 1,
                )) { "$symbol 일봉 수신 실패" }
            }
            if (sync.replace) {
                store.replaceBootstrap(symbol, sync.bars, "daily-full", nowMillis, sync.bars.history.size)
            } else {
                store.upsert(symbol, sync.bars, "daily-overlap", nowMillis)
            }
            StockApiEngine.publishSyncedQuote(context, symbol, sync.bars, nowMillis)
            requireNotNull(store.read(symbol)).copy(
                currentPrice = sync.bars.currentPrice,
                prevClose = sync.bars.prevClose,
                regularMarketTimeMillis = sync.bars.regularMarketTimeMillis,
            )
        }
        return calculate(data[0], data[1], data[2], data[3], nowMillis)
    }

    internal fun calculate(
        tqqq: MarketData,
        qqq: MarketData,
        spy: MarketData,
        vix: MarketData,
        nowMillis: Long,
    ): Dd4d76AppSnapshot {
        val now = nowMillis.inNewYork()
        val today = now.toLocalDate()
        val through = UsSessions.latestOfficial(now)
        val data = listOf(tqqq, qqq, spy, vix)
        val maps = data.map { it.dailyMap() }
        val first = maps.maxOf { requireNotNull(it.keys.minOrNull()) { "일봉 없음" } }
        require(first <= DailyHistorySync.firstRequired(through)) { "최근 5년 일봉 부족" }
        val sourceDates = symbols.zip(maps.map { it.keys.maxOrNull() }).toMap()
        val officialBars = UsSessions.sessions(maxOf(first, inception), through).map { date ->
            val prices = maps.mapIndexed { i, map ->
                requireNotNull(map[date]) { "${symbols[i]} 거래일 누락 $date" }
            }
            Dd4d76Bar(date = date, tqqqClose = prices[0], qqqClose = prices[1],
                spyClose = prices[2], vixClose = prices[3])
        }.toList()
        val signals = Dd4d76Replay.replay(officialBars, 0).signals
        val official = signals.last()
        val live = UsSessions.isLive(now) && data.all {
                val stamp = it.regularMarketTimeMillis ?: return@all false
                val quote = stamp.inNewYork()
                stamp <= nowMillis + 60_000 && quote.toLocalDate() == today &&
                    quote.toLocalTime() >= UsSessions.open && it.currentPrice.isFinite() && it.currentPrice > 0
            }
        // Preview has no write path into the official account, CT1, chart or returns.
        val preview = if (!live) official else {
            val bar = Dd4d76Bar(date = today, qqqClose = qqq.currentPrice, tqqqClose = tqqq.currentPrice,
                spyClose = spy.currentPrice, vixClose = vix.currentPrice)
            requireNotNull(Dd4d76Replay.replay(officialBars + bar, 0).latest)
        }
        val status = if (live) "LIVE PREVIEW ${preview.date} / OFFICIAL ${official.date}"
            else "OFFICIAL ${official.date}"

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
            stale = false,
            previousR4 = signals[signals.lastIndex - 1].r4,
            statusMessage = status,
        )
    }
}
