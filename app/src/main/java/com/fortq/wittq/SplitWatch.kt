package com.fortq.wittq

import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.math.ln

/** Yahoo chart split dates are market-effective dates. No record/payment dates. */
internal fun String.effective(): LocalDate = LocalDate.parse(substringBefore('='))
internal fun String.shareRatio(): Double = substringAfter('=').toDouble()

internal class SplitWatch(
    private val store: SoftRunner17dHistoryStore,
    private val now: ZonedDateTime,
    private val through: LocalDate,
) {
    private val day = UsSessions.next(through)
    private val evening = day.minusDays(1).atTime(20, 0).atZone(UsSessions.zone)
    private val clock = now.toInstant().toEpochMilli()

    private fun earliest(symbol: String): Long {
        // Nasdaq's halt cross is a floor, never evidence of an actual trade.
        val hour = if (symbol != "SPY" && !day.isBefore(LocalDate.of(2026, 12, 7))) 8 else 4
        return day.atTime(hour, 0).atZone(UsSessions.zone).toInstant().toEpochMilli()
    }

    fun remember(symbol: String, feed: MarketData) {
        if (symbol == "^VIX") return
        store.recordEvents(symbol, feed.splitIds.filter { UsSessions.isSession(it.effective()) })
    }

    // Include scheduled events even if the next Yahoo response omits them.
    fun events(symbol: String, until: LocalDate) =
        store.events(symbol).filterTo(sortedSetOf()) { it.effective() <= until }

    /** Reject unadjusted/partly adjusted history before committing a new version.
     * Compare SAME dates only. A large one-day return is not a split ratio. */
    fun verify(symbol: String, old: MarketData?, plan: DailyHistorySync, until: LocalDate) {
        if (symbol == "^VIX") return
        val prices = plan.bars.dailyMap()
        val oldPrices = old?.dailyMap().orEmpty()
        val known = store.processedSplits(symbol).orEmpty()
        for (id in events(symbol, until)) {
            val date = id.effective()
            if (date in oldPrices && id in known) continue
            val current = prices[date] ?: continue
            val previous = prices[UsSessions.previous(date)] ?: continue
            // Reject a newly introduced raw split jump, including late first installs.
            val move = ln(current / previous)
            require(abs(move) < abs(move + ln(id.shareRatio()))) {
                "SPLIT SYNC $symbol · 효력일 가격 단위 대기"
            }
        }
        if (old == null || !plan.replace) return
        val prior = oldPrices
        val last = prior.keys.maxOrNull() ?: return
        val unseen = (events(symbol, until) - store.processedSplits(symbol).orEmpty())
            .filterNot { store.matchesScale(symbol, it.effective(), it.shareRatio()) }
        val factor = unseen.filter { it.effective() > last }.fold(1.0) { f, id -> f / id.shareRatio() }
        if (factor == 1.0 && known.none { it.effective() > last }) return
        val ratios = overlap(prior, prices)
        require(DailyHistorySync.canAppend(ratios.map { it / factor })) {
            "SPLIT SYNC $symbol · 일봉 조정 대기"
        }
    }

    private fun overlap(old: Map<LocalDate, Double>, fresh: Map<LocalDate, Double>) =
        old.keys.sorted().takeLast(20).mapNotNull { d -> fresh[d]?.let { it / old.getValue(d) } }

    /** A short daily audit at 20 ET and on the first resumed quote also covers
     * missed alarms, weekends and long absences. Only a verified change rebuilds. */
    suspend fun check(
        symbol: String, daily: MarketData, minutes: MarketData?,
        probe: suspend (LocalDate, Long) -> MarketData?,
        rebuild: suspend (LocalDate, Map<LocalDate, Double>) -> MarketData?,
    ): MarketData? {
        if (minutes != null) remember(symbol, minutes)
        if (now < evening) return daily
        val prices = daily.dailyMap()
        val prior = prices.getValue(through)
        val quote = minutes?.let { SessionQuotes.latest(daily, it, clock, Print(prior, UsSessions.cutoff(through))) }
        val resumed = quote != null && quote.at >= earliest(symbol)
        val slot = "$day/" + if (resumed) "trade" else "night"
        val known = store.processedSplits(symbol).orEmpty()
        val pending = events(symbol, day) - known
        val action = (pending + known).firstOrNull { it.effective() == day }
        val jump = quote != null && abs(ln(quote.price / prior)) >= ln(1.25)
        val checked = store.checkedSlot(symbol)
        val witness = minutes?.prevClose?.takeIf { it.isFinite() && it > 0 &&
            minutes.regularMarketTimeMillis?.inNewYork()?.toLocalDate() == day }
        val disagreement = witness != null && abs(witness / prior - 1) > .01
        if (action != null && !resumed) {
            // Still perform the evening check once if an earlier feed announced it.
            if (checked == slot || now.toLocalDate() == day) return null
        }
        if (checked == slot && pending.isEmpty() && !disagreement) {
            if (action != null && !consistent(quote, prior, action.shareRatio())) return null
            if (!jump || witness != null) return daily
        }
        if (checked == "$day/trade" && !resumed && pending.isEmpty() && action == null) return daily
        // A failed or conflicting recheck must not inherit an earlier success.
        if (checked != "$day/pending") store.markChecked(symbol, "$day/pending")
        val begin = prices.keys.sorted().takeLast(20).first()
        val audit = probe(begin, day.plusDays(1).atStartOfDay(UsSessions.zone).toEpochSecond()) ?: return null
        remember(symbol, audit)
        val event = events(symbol, day).firstOrNull { it.effective() == day }
        val fresh = audit.dailyMap()
        val anchor = fresh[through] ?: return null
        val ratios = overlap(prices, fresh)
        if (ratios.size < 10) return null
        val changed = !DailyHistorySync.canAppend(ratios)
        if (event != null || changed) {
            if (!resumed) {
                if (event != null) store.markChecked(symbol, slot)
                return null
            }
            if (witness != null && abs(witness / anchor - 1) > .01) return null
            val scale = prior / anchor
            if (event != null && event !in known && abs(scale / event.shareRatio() - 1) > .005 &&
                !store.matchesScale(symbol, day, event.shareRatio())) return null
            if ((event != null || scale != 1.0) && !consistent(quote, anchor, event?.shareRatio() ?: scale)) return null
        } else if (disagreement || jump && witness == null) {
            // Ambiguous movement alone warrants holding the preview, never a conversion.
            return null
        }
        if (!changed && event != null && event !in known && store.matchesScale(symbol, day, event.shareRatio())) {
            // A late notice identifies a version already rebuilt from the overlap.
            store.identifyScale(symbol, event)
        }
        val result = if (changed || (events(symbol, day) - store.processedSplits(symbol).orEmpty()).isNotEmpty()) {
            rebuild(day, fresh) ?: return null
        } else daily
        store.markChecked(symbol, slot)
        return result
    }

    private fun consistent(quote: Print?, adjusted: Double, ratio: Double): Boolean {
        if (quote == null || ratio == 1.0) return false
        val move = ln(quote.price / adjusted)
        return abs(move) < abs(move - ln(ratio))
    }
}
