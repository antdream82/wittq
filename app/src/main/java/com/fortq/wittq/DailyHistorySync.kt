package com.fortq.wittq

import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.abs

internal fun Long.inNewYork(): ZonedDateTime = Instant.ofEpochMilli(this).atZone(UsSessions.zone)

internal fun MarketData.dailyMap(): Map<LocalDate, Double> {
    require(history.size == timestamps.size)
    return buildMap {
        timestamps.forEachIndexed { i, timestamp ->
            val value = history[i]
            require(value.isFinite() && value > 0)
            put(timestamp.inNewYork().toLocalDate(), value)
        }
    }
}

/** A plan contains only completed sessions. No writes until the entire response is validated. */
internal data class DailyHistorySync(val bars: MarketData, val replace: Boolean) {
    companion object {
        fun firstRequired(through: LocalDate) =
            UsSessions.sessions(through.minusYears(5), through).first()

        suspend fun prepare(
            symbol: String,
            stored: MarketData?,
            start: LocalDate,
            nowMillis: Long,
            fetch: suspend (LocalDate) -> MarketData,
        ): DailyHistorySync {
            val through = UsSessions.latestOfficial(nowMillis.inNewYork())
            val previous = stored?.dailyMap().orEmpty()
            val first = minOf(previous.keys.minOrNull() ?: start, start)
            val last = previous.keys.filter { it <= through }.maxOrNull()
            val completeThrough = last?.takeIf { end -> UsSessions.sessions(first, end).all { it in previous } }
            val from = completeThrough?.minusDays(35)?.coerceAtLeast(first) ?: first

            suspend fun download(begin: LocalDate): MarketData {
                val response = fetch(begin)
                val prices = response.dailyMap()
                val days = UsSessions.sessions(begin, through).toList()
                for (day in days) require(day in prices) { "$symbol 거래일 누락 $day" }
                validateClose(symbol, response, through, prices.getValue(through), nowMillis)
                // A legacy intraday row may be present locally. Never use it as evidence
                // of finality. Only write completed sessions from this fresh request.
                return response.copy(
                    timestamps = days.map { it.atTime(UsSessions.open).atZone(UsSessions.zone).toInstant().toEpochMilli() },
                    history = days.map(prices::getValue),
                )
            }

            val fresh = download(from)
            if (completeThrough == null) return DailyHistorySync(fresh, true)
            val overlap = fresh.dailyMap().filterKeys { it in previous }
            require(overlap.isNotEmpty()) { "$symbol 중복 거래일 없음" }
            // Compare the same dates, not overnight returns. Broad revisions, forward
            // and reverse splits must never be spliced onto the old price scale.
            val ratios = overlap.map { (day, price) -> price / previous.getValue(day) }.sorted()
            val scale = ratios[ratios.size / 2]
            if (abs(scale - 1.0) <= .01) return DailyHistorySync(fresh, false)
            val full = if (from == first) fresh else download(first)
            val replacement = full.dailyMap()
            require(fresh.dailyMap().all { (day, price) ->
                abs(replacement.getValue(day) / price - 1.0) < .0001
            }) { "$symbol 전체 이력과 신규 시세 불일치" }
            // Reject a partially adjusted response even if the recent tail agrees.
            val prefix = previous.keys.filter { it < from && UsSessions.isSession(it) }
            require(prefix.all { day ->
                abs(replacement.getValue(day) / previous.getValue(day) / scale - 1.0) < .01
            }) { "$symbol 과거 가격 단위 불일치" }
            return DailyHistorySync(full, true)
        }

        // Yahoo daily timestamps are session labels, often 09:30, not quote timestamps.
        // The latest session requires a matching regular-market print at/after close.
        // A previous session is historical once the next session has a live quote.
        internal fun validateClose(
            symbol: String, data: MarketData, through: LocalDate, close: Double, nowMillis: Long,
        ) {
            val time = requireNotNull(data.regularMarketTimeMillis) { "$symbol 시세 시각 없음" }
            val quote = time.inNewYork()
            val date = quote.toLocalDate()
            require(time <= nowMillis + 60_000 && data.currentPrice.isFinite() && data.currentPrice > 0) {
                "$symbol 시세 오류"
            }
            val completed = date == through && data.marketState != "REGULAR" &&
                quote.toLocalTime() >= UsSessions.close(through) &&
                abs(data.currentPrice - close) <= .0051
            val newer = date > through && date == nowMillis.inNewYork().toLocalDate() &&
                UsSessions.isSession(date) && (quote.toLocalTime() >= UsSessions.open || symbol == "^VIX")
            require(completed || newer) { "$symbol 종가 미확정 $through" }
        }
    }
}
