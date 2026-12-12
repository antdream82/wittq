package com.fortq.wittq

import java.time.LocalDate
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

    fun latest(daily: MarketData, minutes: MarketData?, now: Long): Print {
        val quotes = listOfNotNull(daily, minutes).mapNotNull { d ->
            d.regularMarketTimeMillis?.takeIf { it <= now && d.currentPrice.isFinite() && d.currentPrice > 0 }
                ?.let { Print(d.currentPrice, it) }
        } + minutes?.timestamps.orEmpty().mapIndexedNotNull { i, t ->
            if (t <= now) Print(requireNotNull(minutes).history[i], t) else null
        }
        return requireNotNull(quotes.maxByOrNull { it.at })
    }

    private val fmt = DateTimeFormatter.ofPattern("MM/dd HH:mm")
    fun describe(quotes: List<Print>, now: Long): String {
        val names = listOf("TQ", "Q", "SPY", "VIX")
        return quotes.mapIndexed { i, quote ->
            val kind = when {
                i == 3 && !UsSessions.vixOpen(now.inNewYork()) -> "CLOSED"
                now - quote.at > 5 * 60_000 -> "LAST"
                else -> "ASOF"
            }
            String.format(Locale.US, "%s %.2f %s %s", names[i], quote.price,
                quote.at.inNewYork().format(fmt), kind)
        }.joinToString(" · ")
    }
}
