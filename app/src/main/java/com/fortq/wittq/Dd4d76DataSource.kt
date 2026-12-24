package com.fortq.wittq

import android.content.Context
import java.time.LocalDate

private val symbols = listOf("TQQQ", "QQQ", "SPY", "^VIX")
private val inception = LocalDate.of(2010, 2, 11)

object Dd4d76DataSource {
    internal suspend fun load(
        context: Context,
        nowMillis: Long = System.currentTimeMillis(),
        fetch: suspend (String, Long, Long, String) -> MarketData? = { symbol, from, until, interval ->
            StockApiEngine.fetchMarketDataPeriod(context, symbol, from, until, interval)
        },
        receivedAt: () -> Long = { nowMillis },
        publishOfficial: suspend (Dd4d76AppSnapshot) -> Unit,
    ): Dd4d76AppSnapshot {
        val store = SoftRunner17dHistoryStore.get(context)
        val ledger = OfficialLedger(store.writableDatabase)
        val now = nowMillis.inNewYork()
        val through = UsSessions.latestOfficial(now)
        val prior = ledger.last()
        val due = prior?.day != through
        val required = DailyHistorySync.firstRequired(through)
        val initialStats = symbols.associateWith(store::stats)
        val oldest = initialStats.values.mapNotNull { it.oldestDate }.minOrNull() ?: required
        val start = maxOf(inception, minOf(required, oldest))
        val until = now.toEpochSecond() + 1
        val cache = context.getSharedPreferences("dd4d76_last_quotes", Context.MODE_PRIVATE)
        val vix = symbols.last()
        val finalAt = UsSessions.cutoff(through) + SessionQuotes.bucket

        val watch = SplitWatch(store, now, through)
        suspend fun syncDaily(
            symbol: String, resumedDay: LocalDate? = null, audited: Map<LocalDate, Double>? = null,
        ): MarketData {
            val old = store.read(symbol)
            val end = resumedDay ?: through
            val sync = DailyHistorySync.prepare(
                symbol, old, start, nowMillis, store.processedSplits(symbol), resumedDay,
                forceFull = !store.isBootstrapComplete(symbol),
                receivedAt = receivedAt,
            ) { from ->
                val feed = requireNotNull(fetch(symbol, from.atStartOfDay(UsSessions.zone).toEpochSecond(), until, "1d")) {
                    "$symbol 일봉 수신 실패"
                }
                watch.remember(symbol, feed)
                feed.copy(splitIds = watch.events(symbol, end))
            }
            if (audited != null) {
                val replacement = sync.bars.dailyMap()
                require(audited.filterKeys { it <= through }.all { (date, price) -> replacement[date] == price }) {
                    "SPLIT SYNC $symbol · 중첩 시세 변경"
                }
            }
            watch.verify(symbol, old, sync, end)
            if (sync.replace) {
                val prior = old?.dailyMap()
                val last = prior?.keys?.maxOrNull()
                val scaleId = last?.let { d ->
                    val adjusted = sync.bars.dailyMap()[d] ?: return@let null
                    val ratio = prior.getValue(d) / adjusted
                    if (kotlin.math.abs(ratio - 1) > .01) "${UsSessions.next(d)}=$ratio" else null
                }
                store.replaceBootstrap(symbol, sync.bars, "daily-full", nowMillis, sync.bars.history.size, scaleId)
            } else {
                store.upsert(symbol, sync.bars, "daily-overlap", nowMillis)
            }
            if (resumedDay != null) return requireNotNull(store.read(symbol))
            StockApiEngine.publishSyncedQuote(context, symbol, sync.bars, nowMillis)
            // A retry can reuse validated peers even if another feed was delayed.
            val marker = if (symbol == vix) "final" else "daily-$symbol"
            cache.edit().putString(marker, sync.bars.dailyMap().keys.maxOrNull().toString()).apply()
            return requireNotNull(store.read(symbol)).copy(
                currentPrice = sync.bars.currentPrice,
                prevClose = sync.bars.prevClose,
                regularMarketTimeMillis = sync.bars.regularMarketTimeMillis,
            )
        }

        val data = symbols.map { symbol ->
            val stored = store.read(symbol)
            val requiredDay = if (symbol == vix) UsSessions.previous(through) else through
            val stats = initialStats.getValue(symbol)
            val missing = stored == null || !store.isBootstrapComplete(symbol) ||
                stats.latestDate == null || stats.latestDate < requiredDay ||
                stats.oldestDate == null || stats.oldestDate > start
            val marker = if (symbol == vix) "final" else "daily-$symbol"
            val validated = cache.getString(marker, null)?.let(LocalDate::parse)
            if (missing || due && (validated == null || validated < requiredDay))
                syncDaily(symbol) else requireNotNull(stored)
        }.toMutableList()
        var book = SessionBook(data, through)
        if (due) {
            val next = prior?.let { UsSessions.next(it.day) } ?: through
            val minutes = requireNotNull(fetch(vix,
                (UsSessions.cutoff(next) - SessionQuotes.bucket) / 1000, until, "15m")) {
                "VIX 판단 분봉 대기 $next"
            }
            book.advance(prior, { SessionQuotes.cutoff(minutes, it, nowMillis) }, ledger::append)
        }
        val official = requireNotNull(ledger.last())
        val marks = ledger.marks()
        val close = official.input
        fun quotes(ticks: List<MarketData?>): List<Print> {
            val update = cache.edit()
            val result = data.mapIndexed { i, daily ->
                val key = symbols[i]
                val splits = store.unitVersion(key).toString()
                val local = Print(Double.fromBits(cache.getLong("$key-price", 0)), cache.getLong(key, 0))
                val basis = Print(if (i == 3) close.vixClose else daily.history.last(), official.decisionAt)
                val held = if (local.at in basis.at..nowMillis && local.price.isFinite() && local.price > 0 &&
                    cache.getString("$key-splits", null) == splits) local else basis
                val quote = SessionQuotes.latest(daily, ticks[i], nowMillis, held)
                update.putLong(key, quote.at).putLong("$key-price", quote.price.toBits())
                    .putString("$key-splits", splits)
                quote
            }
            update.apply()
            return result
        }

        // Also bridges process death between the SQLite commit and UI/notification delivery.
        val ticks = MutableList<MarketData?>(4) { null }
        val saved = quotes(ticks)
        if (due || Dd4d76SnapshotStore.read(context)?.let {
                it.officialDate != through.toString() || it.stale
            } != false || !Dd4d76Notifier.hasProcessed(context, through.toString())) {
            publishOfficial(book.view(official, marks, saved, nowMillis, held = symbols.toSet(),
                pause = "시세 확인 중"))
        }

        var throttled = YahooBackoff.remaining(context) > 0
        suspend fun optional(network: Boolean = true, request: suspend () -> MarketData?): MarketData? {
            if (network && throttled) return null
            return try {
                request()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: YahooThrottled) {
                throttled = true
                null
            } catch (_: Exception) {
                null
            }
        }

        // The final VIX revision belongs only to market history. Never replay the decision.
        val missingFinal = nowMillis >= finalAt && cache.getString("final", null) != through.toString()
        if (missingFinal && data.last().regularMarketTimeMillis == null) {
            optional { syncDaily(vix) }?.let { data[3] = it; book = SessionBook(data, through) }
        }
        val held = mutableSetOf<String>()
        val poll = MarketRefreshSchedule.quoteWindow(now)
        for ((i, symbol) in symbols.withIndex()) {
            val active = if (i == 3) UsSessions.vixOpen(now) else poll
            if (active) {
                val last = cache.getLong("poll-$symbol", 0)
                if (nowMillis - last in 0 until 60_000L) continue
                // Bridge an opening gap once, then fetch only the latest minutes.
                val seconds = if (nowMillis - saved[i].at > 3600_000L) 86400 else 3600
                ticks[i] = optional { fetch(symbol, until - seconds, until, "1m") }
                ticks[i]?.let { quote ->
                    cache.edit().putLong("poll-$symbol", nowMillis).apply()
                    // Keep secondary widgets on regular-market metadata only.
                    if (quote.currentPrice.isFinite() && quote.currentPrice > 0 &&
                        quote.regularMarketTimeMillis?.let { it in 1..nowMillis } == true) {
                        StockApiEngine.publishSyncedQuote(context, symbol, data[i].copy(
                            currentPrice = quote.currentPrice, regularMarketTimeMillis = quote.regularMarketTimeMillis,
                        ), nowMillis)
                    }
                }
            }
            if (ticks[i] == null) held += symbol
        }
        var splitSync = false
        for (i in 0..2) {
            val key = symbols[i]
            val checked = optional(network = false) {
                watch.check(key, data[i], ticks[i], { from, to ->
                    optional { fetch(key, from.atStartOfDay(UsSessions.zone).toEpochSecond(), to, "1d") }
                }, { day, audit -> optional { syncDaily(key, day, audit) } })
            }
            if (checked == null) {
                splitSync = true
                ticks[i] = null
            } else if (checked !== data[i]) {
                data[i] = checked
                book = SessionBook(data, through)
            }
        }
        val updated = quotes(ticks)
        val finalPending = nowMillis >= finalAt && cache.getString("final", null) != through.toString()
        return book.view(official, marks, updated, nowMillis, throttled, held, finalPending,
            if (splitSync) "SPLIT SYNC" else null)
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
                bars.last().vixClose, state?.r4 ?: result.signals.dropLast(1).last().r4)
            save(value, result.signals.dropLast(1).takeLast(299).map { Mark(it.date, it.equity) })
            last = value
        }
        return requireNotNull(last)
    }

    fun view(
        committed: Official, marks: List<Mark>, quotes: List<Print>, now: Long, throttled: Boolean = false,
        held: Set<String> = emptySet(), finalPending: Boolean = false, pause: String? = null,
    ): Dd4d76AppSnapshot {
        require(committed.day == through && through == UsSessions.latestOfficial(now.inNewYork()))
        val date = UsSessions.next(through)
        // R4 uses the last completed daily VIX close, never the earlier decision print.
        val denominatorPending = now < UsSessions.cutoff(through) + SessionQuotes.bucket ||
            finalPending || maps[3][through] == null
        val history = dates.map { d -> if (d == through && denominatorPending) row(d, committed.input.vixClose) else row(d) }
        val preview = Dd4d76Bar(date, quotes[1].price, quotes[0].price, quotes[2].price, quotes[3].price)
        val state = committed.resume(history.last().tqqqClose)
        val vixStatus = SessionQuotes.vixStatus(quotes[3], now, "^VIX" in held)
        val blocked = pause ?: when {
            denominatorPending -> "VIX FINAL 대기"
            vixStatus == "NO DATA" -> "VIX NO DATA"
            else -> null
        }
        val signal = if (blocked == null) Dd4d76Replay.replay(history + preview, 0, prior = state).signals.single()
            else committed.signal
        val prices = history.map { it.tqqqClose }
        val detail = SessionQuotes.describe(quotes, now, symbols.map { it in held })
        val warning = when {
            throttled -> " · 429 LAST"
            finalPending -> " · VIX FINAL 대기"
            else -> ""
        }
        return Dd4d76AppSnapshot(
            committed.signal, signal, through, if (blocked == null) date else through,
            prices.takeLast(120), SoftRunner17dIndicators.simpleMovingAverage(prices, 130).takeLast(120),
            marks.performance(12), marks.performance(6), marks.performance(3),
            symbols.zip(maps.map { it.keys.maxOrNull() }).toMap(), now, false,
            "OFFICIAL $through ET · VIX ${committed.input.vixClose} @${SessionQuotes.formatKst(committed.decisionAt)} KST" +
                (blocked?.let { "\n$it$warning" } ?: "\nPREVIEW $date ET$warning\n$detail"), committed.previousR4,
            previewNotice = blocked == null && vixStatus != "LAST" && !throttled && symbols.take(3).none { it in held } &&
                SessionQuotes.aligned(quotes) && quotes.take(3).all { SessionQuotes.recent(it, now) },
            finalPending = denominatorPending,
        )
    }
}
