package com.fortq.wittq

import kotlin.math.abs

data class YahooEvents(val splits: Map<String, YahooSplit>? = null)
data class YahooSplit(
    val date: Long? = null,
    val numerator: Double? = null,
    val denominator: Double? = null,
    val splitRatio: String? = null,
) {
    fun ratio(): Double {
        val parts = splitRatio?.split(':', '/')
        val named = parts?.let {
            require(it.size == 2) { "잘못된 분할 비율" }
            quotient(it[0].trim().toDouble(), it[1].trim().toDouble())
        }
        if (numerator == null && denominator == null) return requireNotNull(named)
        val value = quotient(requireNotNull(numerator), requireNotNull(denominator))
        require(named == null || abs(named / value - 1) < 1e-6) { "분할 비율 불일치" }
        return value
    }

    private fun quotient(n: Double, d: Double): Double {
        require(n > 0 && d > 0 && n.isFinite() && d.isFinite())
        return (n / d).also { require(it.isFinite() && it > 0 && it != 1.0) }
    }
}

// The SQLite record is scoped by symbol. Include the ratio to detect corrected events.
internal fun YahooEvents?.splitIds(): Set<String> {
    val ratios = mutableMapOf<String, Double>()
    for ((key, split) in this?.splits.orEmpty()) {
        val epoch = split.date ?: key.toLong()
        require(epoch > 0)
        val day = Math.multiplyExact(epoch, 1000L).inNewYork().toLocalDate().toString()
        val ratio = split.ratio()
        val prior = ratios.put(day, ratio)
        require(prior == null || prior == ratio) { "분할 이벤트 충돌 $day" }
    }
    return ratios.mapTo(sortedSetOf()) { (date, value) -> "$date=$value" }
}
