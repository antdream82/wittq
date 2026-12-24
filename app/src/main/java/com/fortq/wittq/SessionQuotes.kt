package com.fortq.wittq

import java.time.LocalDate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object SessionQuotes {
    const val bucket = 900_000L

    // A delayed, still developing 15:45 bucket is not a 16:00 observation.
    fun cutoff(data: MarketData, day: LocalDate, now: Long): Print {
        val end = UsSessions.cutoff(day)
        require(now >= end && data.regularMarketTimeMillis?.let { it in end..now } == true) {
            "VIX 판단 시세 지연 $day"
        }
        val prices = data.timestamps.mapIndexedNotNull { i, start ->
            if (start == end - bucket) data.history[i] else null
        }.distinct()
        val price = prices.singleOrNull()
        require(price != null && price.isFinite() && price > 0) { "VIX 마감 분봉 누락/충돌 $day" }
        return Print(price, end)
    }

    fun latest(daily: MarketData, minutes: MarketData?, now: Long, held: Print? = null): Print {
        val quotes = listOfNotNull(daily, minutes).mapNotNull { d ->
            d.regularMarketTimeMillis?.takeIf { it <= now && d.currentPrice.isFinite() && d.currentPrice > 0 }
                ?.let { Print(d.currentPrice, it) }
        } + minutes?.timestamps.orEmpty().mapIndexedNotNull { i, t ->
            val price = minutes?.history?.getOrNull(i)
            if (t in 1..now && price != null && price.isFinite() && price > 0) Print(price, t) else null
        }
        return requireNotNull((quotes + listOfNotNull(held)).maxByOrNull { it.at })
    }

    private fun phase(at: Long): Int {
        val ny = at.inNewYork()
        val date = ny.toLocalDate()
        return when {
            ny.hour >= 20 || ny.hour < 4 -> 0
            !UsSessions.isSession(date) -> -1
            ny.toLocalTime() < UsSessions.open -> 1
            ny.toLocalTime() < UsSessions.close(date) -> 2
            else -> 3
        }
    }

    fun recent(quote: Print, now: Long) =
        now - quote.at in 0..300_000L && phase(quote.at) == phase(now)

    fun aligned(quotes: List<Print>): Boolean {
        val stamps = quotes.take(3).map { it.at }
        return stamps.max() - stamps.min() <= 60_000L
    }

    fun valid(quote: Print, now: Long) =
        quote.price.isFinite() && quote.price > 0 && quote.at in 1..now

    fun vixStatus(quote: Print, now: Long, held: Boolean): String = when {
        !valid(quote, now) -> "NO DATA"
        !UsSessions.vixOpen(now.inNewYork()) -> "CLOSED"
        held || now - quote.at > 300_000L || !UsSessions.vixOpen(quote.at.inNewYork()) -> "LAST"
        else -> "ASOF"
    }

    private val fmt = DateTimeFormatter.ofPattern("MM/dd HH:mm")
    private val kst = ZoneId.of("Asia/Seoul")
    fun formatKst(at: Long): String = Instant.ofEpochMilli(at).atZone(kst).format(fmt)
    private fun displayKind(kind: String): String = when (kind) {
        "ASOF" -> "최신"
        "LAST" -> "지연"
        "CLOSED" -> "마감"
        else -> "없음"
    }
    fun describe(quotes: List<Print>, now: Long, held: List<Boolean> = List(4) { false }): String {
        val names = listOf("TQQQ", "QQQ", "SPY", "VIX")
        return quotes.mapIndexed { i, quote ->
            val kind = when {
                i == 3 -> vixStatus(quote, now, held[i])
                held[i] || (i != 3 && !recent(quote, now)) || now - quote.at > 5 * 60_000 -> "LAST"
                else -> "ASOF"
            }
            String.format(Locale.US, "%s %.2f %s %s", names[i], quote.price,
                formatKst(quote.at), displayKind(kind))
        }.joinToString(" · ") + (if (!aligned(quotes)) " · ETF 시각 불일치" else "") + " KST"
    }
}
