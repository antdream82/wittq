package com.fortq.wittq

import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.ln

internal fun Long.inNewYork(): ZonedDateTime = Instant.ofEpochMilli(this).atZone(UsSessions.zone)

internal fun MarketData.dailyMap(): Map<LocalDate, Double> {
    require(history.size == timestamps.size)
    return buildMap {
        timestamps.forEachIndexed { i, timestamp ->
            val value = history[i]
            require(value.isFinite() && value > 0)
            val day = timestamp.inNewYork().toLocalDate()
            val prior = get(day)
            require(prior == null || prior == value) { "동일 거래일 가격 충돌 $day" }
            put(day, value)
        }
    }
}

/** A plan contains only completed sessions. No writes until the entire response is validated. */
internal data class DailyHistorySync(val bars: MarketData, val replace: Boolean) {
    companion object {
        private const val MIN_OVERLAP = 10
        private const val TARGET_OVERLAP = 20
        private const val TOLERANCE = .005

        // A near-unity median can hide a second price scale. Allow isolated small
        // revisions, but never treat a split-sized outlier or a second cluster as noise.
        internal fun canAppend(ratios: List<Double>): Boolean {
            if (ratios.size < MIN_OVERLAP || ratios.any { !it.isFinite() || it <= 0 }) return false
            val sorted = ratios.sorted()
            val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
            if (!median.isFinite() || abs(median - 1) > .01 + 1e-12) return false
            val outliers = sorted.filter { abs(it / median - 1) > TOLERANCE + 1e-12 }
            if (outliers.size * 10 > ratios.size) return false
            if (outliers.any { abs(it / median - 1) > .02 + 1e-12 }) return false
            return outliers.zipWithNext().none { (a, b) -> abs(b / a - 1) <= TOLERANCE }
        }

        fun firstRequired(through: LocalDate) =
            UsSessions.sessions(through.minusYears(5), through).first()

        suspend fun prepare(
            symbol: String,
            stored: MarketData?,
            start: LocalDate,
            nowMillis: Long,
            processedSplits: Set<String>? = emptySet(),
            // A resumed ETF can have a newly adjusted prior close before today's
            // regular quote metadata changes. Still require same-day overlap proof.
            resumedDay: LocalDate? = null,
            forceFull: Boolean = false,
            // Freeze the completed-session cutoff at cycle start, but validate a
            // network quote against the time its response was actually received.
            receivedAt: () -> Long = { nowMillis },
            fetch: suspend (LocalDate) -> MarketData,
        ): DailyHistorySync {
            val expected = UsSessions.latestOfficial(nowMillis.inNewYork())
            // VIX only enters daily history when finalized. The cut is an Official input.
            val through = if (symbol == "^VIX" && nowMillis < UsSessions.cutoff(expected) + 900_000)
                UsSessions.previous(expected) else expected
            val previous = stored?.dailyMap().orEmpty()
            val first = minOf(previous.keys.minOrNull() ?: start, start)
            val last = previous.keys.filter { it <= through }.maxOrNull()
            // Audit legacy databases once, including splits older than the overlap.
            // A short/gapped history also needs a complete request, never a blind append.
            val retained = if (last == null || processedSplits == null) emptyList()
                else UsSessions.sessions(first, last).toList()
            val incremental = !forceFull && retained.size >= MIN_OVERLAP && retained.all { it in previous }
            val from = if (incremental) retained.takeLast(TARGET_OVERLAP).first() else first

            suspend fun download(begin: LocalDate): MarketData {
                val response = fetch(begin)
                val observedAt = receivedAt()
                val prices = response.dailyMap()
                val end = if (symbol == "^VIX" && !vixFinal(response, through, observedAt))
                    UsSessions.previous(through) else through
                val days = UsSessions.sessions(begin, end).toList()
                for (day in days) require(day in prices) { "$symbol 거래일 누락 $day" }
                if (resumedDay == null || symbol == "^VIX") {
                    validateClose(symbol, response, end, prices.getValue(end), observedAt)
                } else {
                    require(resumedDay == UsSessions.next(end) && resumedDay == nowMillis.inNewYork().toLocalDate())
                    require(response.regularMarketTimeMillis?.let { it in UsSessions.cutoff(end)..observedAt } == true) {
                        "$symbol 재개 시세 시각 오류"
                    }
                }
                val quoteDate = requireNotNull(response.regularMarketTimeMillis).inNewYork().toLocalDate()
                // A legacy intraday row may be present locally. Never use it as evidence
                // of finality. Only write completed sessions from this fresh request.
                return response.copy(
                    splitIds = response.splitIds.filterTo(sortedSetOf()) {
                        symbol != "^VIX" && it.effective() in begin..(resumedDay ?: minOf(through, quoteDate))
                    },
                    timestamps = days.map { it.atTime(UsSessions.open).atZone(UsSessions.zone).toInstant().toEpochMilli() },
                    history = days.map(prices::getValue),
                )
            }

            val fresh = download(from)
            val recent = fresh.dailyMap()
            val ratios = recent.mapNotNull { (day, price) -> previous[day]?.let { price / it } }
            val unseen = fresh.splitIds - processedSplits.orEmpty()
            if (incremental && unseen.isEmpty() && canAppend(ratios)) return DailyHistorySync(fresh, false)

            val full = if (from == first) fresh else download(first)
            require(full.splitIds.containsAll(fresh.splitIds)) { "$symbol 분할 이벤트 불일치" }
            val replacement = full.dailyMap()
            require(recent.all { (day, price) ->
                replacement.getValue(day) == price
            }) { "$symbol 전체 이력과 신규 시세 불일치" }

            // A partially adjusted DB can have both 1x and split-adjusted sections.
            // At a material scale boundary, the replacement must remove a jump,
            // never introduce one into a previously continuous history.
            replacement.keys.zipWithNext().forEach { (a, b) ->
                val oldA = previous[a] ?: return@forEach
                val oldB = previous[b] ?: return@forEach
                val priorMove = ln(oldB / oldA)
                val newMove = ln(replacement.getValue(b) / replacement.getValue(a))
                if (abs(newMove - priorMove) > ln(1.02) + 1e-12) {
                    require(abs(newMove) < abs(priorMove)) { "$symbol 과거 가격 단위 불일치 $b" }
                }
            }
            // Keep old events if a later response omits them. A corrected ratio on
            // the same date supersedes the earlier identity.
            val history = (processedSplits.orEmpty() + full.splitIds)
                .associateBy { it.substringBefore('=') }.values.toSet()
            return DailyHistorySync(full.copy(splitIds = history), true)
        }

        private fun vixFinal(data: MarketData, day: LocalDate, now: Long): Boolean {
            val stamp = data.regularMarketTimeMillis ?: return false
            if (stamp > now) return false
            return stamp.inNewYork().toLocalDate() > day ||
                (stamp >= UsSessions.cutoff(day) + 900_000 && data.marketState != "REGULAR" &&
                    data.dailyMap()[day]?.let { abs(it - data.currentPrice) <= .0051 } == true)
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
            require(time <= nowMillis) { "$symbol 시세 시각 오류 +${time - nowMillis}ms" }
            require(data.currentPrice.isFinite() && data.currentPrice > 0) { "$symbol 시세 가격 오류" }
            val completed = date == through && data.marketState != "REGULAR" &&
                (if (symbol == "^VIX") vixFinal(data, through, nowMillis)
                else time in UsSessions.cutoff(through)..UsSessions.cutoff(through) + 59_999) &&
                abs(data.currentPrice - close) <= .0051
            val newer = date > through && date <= nowMillis.inNewYork().toLocalDate() &&
                (symbol == "^VIX" || (UsSessions.isSession(date) && quote.toLocalTime() >= UsSessions.open))
            require(completed || newer) { "$symbol 종가 미확정 $through" }
        }
    }
}
