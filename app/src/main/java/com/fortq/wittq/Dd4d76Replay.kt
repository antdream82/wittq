package com.fortq.wittq

const val STRATEGY_ID = "dd4d76c3ff2b7762528c0b0c08df892eeddfbf51c0ac9f6d7a979c0ff86b3ab4"

internal object Dd4d76Replay {
    /** Base indicators use common prehistory. Overlay and account start fresh in each context. */
    fun replay(
        bars: List<Dd4d76Bar>,
        contextStart: Int,
        wilder: Pair<Double, Double>? = null,
        prior: Dd4d76State? = null,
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
        // Resume advances exactly one day. Earlier prices feed only indicators and R4.
        if (prior != null) require(contextStart == 0 && prior.lastProcessedDate == bars[bars.lastIndex - 1].date)
        val start = if (prior != null) bars.lastIndex else maxOf(209, contextStart)
        // In Long the 209 not-ready rows only advance the CT hard-clear clock.
        var state = prior ?: if (contextStart == 0) Dd4d76State(clear = 209, riskEpisode = 1, resetReady = true)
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
