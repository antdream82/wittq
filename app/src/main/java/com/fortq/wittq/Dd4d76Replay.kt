package com.fortq.wittq

import java.security.MessageDigest
import java.time.LocalDate

const val STRATEGY_ID = "dd4d76c3ff2b7762528c0b0c08df892eeddfbf51c0ac9f6d7a979c0ff86b3ab4"
internal val actualStart: LocalDate = LocalDate.of(2010, 2, 11)

internal fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

/** 243 previous sessions for SMA200 + 45-day slope, and Wilder state at their first close. */
internal data class Warmup(val history: List<Dd4d76Bar>, val gain: Double, val loss: Double) {
    companion object {
        const val FILE = "dd4d76-v1.seed"
        private const val HASH = "37bba756ddb5ae5537792d87e7e6e0d3cadf04527ac9059e18ba7950b981523d"

        fun parse(bytes: ByteArray): Warmup {
            require(bytes.sha256() == HASH) { "dd4d76 초기 자료 버전 또는 해시 오류" }
            val lines = bytes.decodeToString().trimEnd().lines()
            val (_, gain, loss) = lines.first().split(',')
            val bars = lines.drop(1).map { line ->
                val (date, q, t, s, v) = line.split(',')
                Dd4d76Bar(LocalDate.parse(date), q.toDouble(), t.toDouble(), s.toDouble(), v.toDouble())
            }
            return Warmup(bars, gain.toDouble(), loss.toDouble())
        }
    }

    fun replay(actual: List<Dd4d76Bar>): Dd4d76ReplayResult {
        val first = actual.first()
        val reference = history.last()
        require(first.date.isEqual(actualStart) && first.date.isEqual(reference.date))
        // Normalize prehistory to the device's split units using the common first session.
        val q = first.qqqClose / reference.qqqClose
        val t = first.tqqqClose / reference.tqqqClose
        val s = first.spyClose / reference.spyClose
        val prior = history.dropLast(1).map {
            it.copy(qqqClose = it.qqqClose * q, tqqqClose = it.tqqqClose * t, spyClose = it.spyClose * s)
        }
        return Dd4d76Replay.replay(prior + actual, prior.size, gain * q to loss * q)
    }
}

internal object Dd4d76Replay {
    /** Base indicators use common prehistory. Overlay and account start fresh in each context. */
    fun replay(
        bars: List<Dd4d76Bar>,
        contextStart: Int,
        wilder: Pair<Double, Double>? = null,
    ): Dd4d76ReplayResult {
        require(contextStart == 0 || contextStart >= 243)
        require(bars.size > maxOf(209, contextStart))
        bars.forEachIndexed { i, b ->
            require(i == 0 || bars[i - 1].date < b.date) { "Duplicate or unordered date ${b.date}" }
            require(listOf(b.qqqClose, b.tqqqClose, b.spyClose, b.vixClose).all { it.isFinite() && it > 0 })
        }
        val q = bars.map { it.qqqClose }
        val t = bars.map { it.tqqqClose }
        val indicators = SoftRunner17dIndicators
        val ma3 = indicators.simpleMovingAverage(q, 3)
        val ma161 = indicators.simpleMovingAverage(q, 161)
        val rsi = indicators.rsiWilder(q, 14, wilder)
        val ma200 = indicators.simpleMovingAverage(t, 200)
        val ma210 = indicators.simpleMovingAverage(t, 210)
        val spy200 = indicators.simpleMovingAverage(bars.map { it.spyClose }, 200)
        val rv20 = indicators.rollingReturnVolatility(t, 20)
        val rv40 = indicators.rollingReturnVolatility(t, 40)
        val slope = indicators.rollingLinearSlope(t.indices.map { i -> ma200[i]?.let { t[i] / it * 100 } }, 45)
        val sma130 = indicators.simpleMovingAverage(t.drop(contextStart), 130)
        val start = maxOf(209, contextStart)
        // In Long the 209 not-ready rows only advance the CT hard-clear clock.
        var state = if (contextStart == 0) Dd4d76State(clear = 209, riskEpisode = 1, resetReady = true)
            else Dd4d76State()
        val signals = ArrayList<Dd4d76Signal>(bars.size - start)
        for (i in start until bars.size) {
            val step = Dd4d76Engine.evaluate(state, Dd4d76RowInput(
                bars[i], ma3[i]!!, ma161[i]!!, rsi[i]!!, ma200[i]!!, ma210[i]!!,
                rv20[i]!!, rv40[i]!!, bars[i - 2].vixClose, slope[i], spy200[i]!!, sma130[i - contextStart],
            ))
            state = step.nextState
            signals += step.signal
        }
        return Dd4d76ReplayResult(state, signals)
    }
}
