package com.fortq.wittq

import android.content.Context
import java.time.LocalDate

private val symbols = listOf("TQQQ", "QQQ", "SPY", "^VIX")
private val inception = LocalDate.of(2010, 2, 11)

object Dd4d76DataSource {
    suspend fun load(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
    ): Dd4d76AppSnapshot {
        val store = SoftRunner17dHistoryStore.get(context)
        val ledger = OfficialLedger(store.writableDatabase)
        val now = nowMillis.inNewYork()
        val through = UsSessions.latestOfficial(now)
        val required = DailyHistorySync.firstRequired(through)
        val oldest = symbols.mapNotNull { store.stats(it).oldestDate }.minOrNull() ?: required
        val start = maxOf(inception, minOf(required, oldest))
        val until = now.toEpochSecond() + 1
        val data = symbols.map { symbol ->
            val sync = DailyHistorySync.prepare(
                symbol, store.read(symbol), start, nowMillis, store.processedSplits(symbol),
            ) { from ->
                requireNotNull(StockApiEngine.fetchMarketDataPeriod(
                    context, symbol, from.atStartOfDay(UsSessions.zone).toEpochSecond(), until,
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
        val book = SessionBook(data, through)
        val prior = ledger.last()
        val next = prior?.let { UsSessions.next(it.day) } ?: through
        if (next <= through) {
            val minutes = requireNotNull(StockApiEngine.fetchMarketDataPeriod(context, "^VIX",
                (UsSessions.cutoff(next) - SessionQuotes.bucket) / 1000, until, "15m")) {
                "VIX 판단 분봉 대기 $next"
            }
            book.advance(prior, { SessionQuotes.cutoff(minutes, it, nowMillis) }, ledger::append)
        }
        val official = requireNotNull(ledger.last())
        // Optional extended quotes cannot delay or undo a completed Official.
        var throttled = false
        val lastQuotes = context.getSharedPreferences("dd4d76_last_quotes", Context.MODE_PRIVATE)
        val update = lastQuotes.edit()
        val quotes = data.mapIndexed { i, daily ->
            val ticks = if (i == 3 || throttled) null else try {
                StockApiEngine.fetchMarketDataPeriod(context, symbols[i], until - 86400, until, "1m")
            } catch (_: YahooThrottled) {
                throttled = true
                null
            }
            val key = symbols[i]
            val latest = SessionQuotes.latest(daily, ticks, nowMillis)
            // Keep a single last print per symbol across weekend outages. It has
            // no path to the regular bars, the Official input or the R4 denominator.
            val at = lastQuotes.getLong(key, 0)
            val price = Double.fromBits(lastQuotes.getLong("$key-price", 0))
            val keep = at in (latest.at + 1)..nowMillis && price.isFinite() && price > 0 &&
                lastQuotes.getString("$key-splits", null) == store.processedSplits(key).toString()
            val quote = if (keep) Print(price, at) else latest
            update.putLong(key, quote.at).putLong("$key-price", quote.price.toBits())
                .putString("$key-splits", store.processedSplits(key).toString())
            quote
        }
        update.apply()
        return book.view(official, ledger.marks(), quotes, nowMillis, throttled)
    }
}

/** Market rows are inputs, never the source of past Official choices. */
internal class SessionBook(data: List<MarketData>, private val through: LocalDate) {
    private val maps = data.map { it.dailyMap() }
    private val first = maps.maxOf { requireNotNull(it.keys.minOrNull()) { "일봉 없음" } }
    private val dates = UsSessions.sessions(maxOf(first, inception), through).toList()

    init {
        require(first <= DailyHistorySync.firstRequired(through)) { "최근 5년 일봉 부족" }
        maps.forEachIndexed { i, map ->
            for (day in dates) {
                if (i == 3 && day == through) continue // pending own VIX close
                require(day in map) { "${symbols[i]} 거래일 누락 $day" }
            }
        }
    }

    private fun row(d: LocalDate, vix: Double = maps[3].getValue(d)) =
        Dd4d76Bar(d, maps[1].getValue(d), maps[0].getValue(d), maps[2].getValue(d), vix)

    fun advance(
        prior: Official?,
        cut: (LocalDate) -> Print,
        save: (Official, List<Mark>) -> Unit,
    ): Official {
        var last = prior
        require(last == null || last.day in dates)
        val start = if (prior == null) through else UsSessions.next(prior.day)
        for (day in UsSessions.sessions(start, through)) {
            val quote = cut(day)
            require(quote.at == UsSessions.cutoff(day))
            val bars = dates.takeWhile { it < day }.map { row(it) }
            val current = row(day, quote.price)
            // Legacy daily history warms up only the first checkpoint. Never replay
            // a committed day from its subsequently revised VIX daily close.
            val state = last?.resume(bars.last().tqqqClose)
            val result = Dd4d76Replay.replay(bars + current, 0, prior = state)
            val value = Official(result.finalState, result.signals.last(), current, quote.at,
                bars[bars.lastIndex - 1].vixClose, state?.r4 ?: result.signals.dropLast(1).last().r4)
            save(value, result.signals.dropLast(1).takeLast(299).map { Mark(it.date, it.equity) })
            last = value
        }
        return requireNotNull(last)
    }

    fun view(
        committed: Official, marks: List<Mark>, quotes: List<Print>, now: Long, throttled: Boolean = false,
    ): Dd4d76AppSnapshot {
        require(committed.day == through && through == UsSessions.latestOfficial(now.inNewYork()))
        val date = UsSessions.next(through)
        // The last VIX close is never a denominator for this virtual bar.
        val history = dates.map { d -> if (d == through) row(d, committed.input.vixClose) else row(d) }
        val preview = Dd4d76Bar(date, quotes[1].price, quotes[0].price, quotes[2].price, quotes[3].price)
        val state = committed.resume(history.last().tqqqClose)
        val signal = Dd4d76Replay.replay(history + preview, 0, prior = state).signals.single()
        val prices = history.map { it.tqqqClose }
        val detail = SessionQuotes.describe(quotes, now)
        val warning = if (throttled) " · 429 LAST" else ""
        return Dd4d76AppSnapshot(
            committed.signal, signal, through, date,
            prices.takeLast(120), SoftRunner17dIndicators.simpleMovingAverage(prices, 130).takeLast(120),
            marks.performance(12), marks.performance(6), marks.performance(3),
            symbols.zip(maps.map { it.keys.maxOrNull() }).toMap(), now, false,
            "OFFICIAL $through · VIX ${committed.input.vixClose} @${UsSessions.close(through)} ET" +
                "\nPREVIEW $date ET$warning\n$detail", committed.previousR4,
            previewNotice = !throttled && quotes.take(3).all { now - it.at in 0..300_000L },
        )
    }
}
