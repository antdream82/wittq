package com.fortq.wittq

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class Dd4d76EngineTest {
    private val start = LocalDate.of(2025, 1, 3)
    private fun input(day: Int, close: Double = 105.0, vix: Double = 20.0, ago: Double = 20.0) =
        Dd4d76RowInput(Dd4d76Bar(start.plusDays(day.toLong()), 100.0, close, 100.0, vix),
            100.0, 90.0, 41.0, 100.0, 100.0, .03, .03, ago, .0, 100.0, 100.0)
    private var state = Dd4d76State()
    private fun step(row: Dd4d76RowInput): Dd4d76Signal {
        val result = Dd4d76Engine.evaluate(state, row)
        state = result.nextState
        return result.signal
    }

    @Test fun populationVolatilityAndHardBoundaries() {
        val rv = SoftRunner17dIndicators.rollingReturnVolatility(listOf(10.0, 11.0, 9.9), 2)
        assertEquals(.10, rv.last()!!, 1e-15)
        assertFalse(step(input(0).copy(tqqqVol20 = 5.6 / 100, tqqqVol40 = .055)).volRisk)
        assertTrue(step(input(1).copy(tqqqVol20 = Math.nextUp(5.6 / 100))).volRisk)
        assertTrue(step(input(2).copy(tqqqVol40 = .055001)).volRisk)
        assertTrue(step(input(3).copy(bar = input(3).bar.copy(spyClose = 99.7))).spyRisk)
        assertTrue(step(input(4, vix = 45.5)).hardVixZero)
        assertTrue(step(input(5, vix = 28.5)).hardVixZero)
        assertTrue(step(input(6, vix = 28.6)).hardVixZero)
        for (day in 7..8) assertTrue(step(input(day, vix = 28.5)).hardVixZero)
        assertFalse(step(input(9, vix = 28.5)).hardVixZero)
    }

    @Test fun displayRiskIndicatorsUseExactStrategyThresholdsAndIndividualFlags() {
        fun evaluate(row: Dd4d76RowInput, prior: Dd4d76State = Dd4d76State()) =
            Dd4d76Engine.evaluate(prior, row).signal
        val safe = evaluate(input(0).copy(tqqqVol20 = 5.6 / 100, tqqqVol40 = .055))
        assertTrue(safe.riskIndicators("OFF").primary.all { it.tone == IndicatorTone.NORMAL })
        val rv = evaluate(input(0).copy(tqqqVol20 = .054, tqqqVol40 = .0718))
        val primary = rv.riskIndicators("OFF").primary
        assertEquals(IndicatorLabel("RV20 5.40%"), primary[0])
        assertEquals(IndicatorLabel("RV40 7.18%", IndicatorTone.RISK), primary[1])
        assertEquals(IndicatorTone.NORMAL, primary[2].tone)
        assertEquals(IndicatorTone.NORMAL, primary[3].tone)
        assertEquals(IndicatorTone.RISK, rv.riskIndicators("OFF").gates.last().tone)
        val spy = evaluate(input(0).copy(bar = input(0).bar.copy(spyClose = 99.7)))
        assertEquals(IndicatorTone.RISK, spy.riskIndicators("OFF").primary[2].tone)
        val vix = evaluate(input(0, vix = 45.5))
        assertEquals(IndicatorLabel("VIX 고위험", IndicatorTone.RISK), vix.riskIndicators("OFF").primary[3])
        val locked = evaluate(input(0, vix = 30.0, ago = 30.0), Dd4d76State(vixLock = true))
        assertEquals(IndicatorLabel("VIX 잠금", IndicatorTone.RISK), locked.riskIndicators("OFF").primary[3])
        val r4 = evaluate(input(0, vix = 27.0))
        assertEquals(IndicatorTone.RISK, r4.riskIndicators("OFF").gates[0].tone)
        val ct = evaluate(input(0), Dd4d76State(retryLocked = true))
        assertEquals(IndicatorTone.BLOCKED, ct.riskIndicators("잠금").gates[1].tone)
    }

    @Test fun displayEntryBlocksAreConditionalAndDoNotChangeStrategy() {
        val row = input(1).copy(qqqMa3 = 89.0, qqqRsi14 = 39.99)
        val checks = Dd4d76Engine.evaluate(
            Dd4d76State(hadForceExit = true, lastForceExitDate = start), row).signal
        assertEquals(listOf("QQQ 추세↓", "쿨다운", "RSI<40"), checks.riskIndicators("OFF").otherBlocks.map { it.text })
        assertEquals(0.0, checks.finalTarget, 0.0)
        val noCooldown = Dd4d76Engine.evaluate(Dd4d76State(), input(1).copy(qqqRsi14 = 39.99)).signal
        assertFalse(noCooldown.riskIndicators("OFF").otherBlocks.any { "RSI" in it.text })
        val heat = Dd4d76Engine.evaluate(Dd4d76State(), input(1, 111.0)).signal
        assertEquals(.875 * 100, heat.finalTarget, 0.0)
        assertTrue(heat.riskIndicators("OFF").otherBlocks.any { it.text == "SMA210 과열" })
        val waiting = Dd4d76Engine.evaluate(Dd4d76State(priorBaseActive = true),
            input(1, 90.0).copy(tqqqVol40 = .06)).signal
        assertTrue(waiting.riskIndicators("OFF").dispBlocked)
        val cheap = Dd4d76Engine.evaluate(Dd4d76State(priorBaseActive = true),
            input(1, 86.0).copy(tqqqVol40 = .06)).signal
        assertFalse(cheap.riskIndicators("OFF").dispBlocked)
    }

    @Test fun runnerTriggerReleaseGateAndAnchor() {
        step(input(0))
        assertEquals(RunnerStatus.TRIGGER_CONFIRMING, step(input(1, 101.1)).runnerStatus)
        assertTrue(step(input(2, 101.1)).softRunnerEpisodeStarted)
        for (day in 3..6) assertEquals(15.0, step(input(day, 106.0)).finalTarget, 0.0)
        assertTrue(state.qLatched && state.priceLatched)
        val blocked = step(input(7, 102.0).copy(tqqqMa200 = 103.0))
        assertEquals("SMA200_GATE_BLOCKED", blocked.baseEvent)
        assertTrue(blocked.riskIndicators("OFF").runnerBlocked)
        assertTrue(blocked.riskIndicators("OFF").otherBlocks.any { it.text == "SMA200 해제차단" })
        val release = step(input(8, 107.0))
        assertEquals("ANCHOR_MUTATION_COMPLETE", release.baseEvent)
        assertEquals(106.0, state.softAnchor!!, 0.0)
        assertEquals(15.0, release.finalTarget, 0.0)
        assertEquals(100.0, step(input(9)).finalTarget, 0.0)
    }

    @Test fun runnerMayLiftOverheatResidualAndCooldownUsesCalendarDays() {
        state = Dd4d76State(softAnchor = 160.0, runnerStatus = RunnerStatus.ACTIVE)
        assertEquals(15.0, step(input(0, 145.0)).baseTarget, 0.0)
        state = Dd4d76State(hadForceExit = true, lastForceExitDate = start)
        assertEquals(0.0, step(input(13)).baseTarget, 0.0)
        assertEquals(0.0, Dd4d76Engine.evaluate(state, input(14).copy(qqqRsi14 = 39.99)).signal.baseTarget, 0.0)
        assertEquals(100.0, step(input(14)).baseTarget, 0.0)
    }

    @Test fun panicOverrideConfirmationGraceAndOrdinaryExit() {
        state = Dd4d76State(priorBaseActive = true)
        fun panic(day: Int, p: Double) = step(input(day, p, 46.0, 46.0))
        assertFalse(panic(0, 86.0).contrarianActive)
        assertFalse(panic(1, 85.0).contrarianActive)
        assertEquals(0, panic(2, 87.0).confirmation)
        for (i in 3..4) assertFalse(panic(i, 86.0).contrarianActive)
        assertEquals(100.0, panic(5, 86.0).finalTarget, 0.0)
        for (i in 6..7) assertTrue(panic(i, 87.0).contrarianActive)
        assertTrue(panic(8, 86.0).contrarianActive)
        for (i in 9..10) assertTrue(panic(i, 87.0).contrarianActive)
        val exited = panic(11, 87.0)
        assertEquals("normal", exited.exitReason)
        assertFalse(exited.retryLocked || exited.contrarianActive)
    }

    @Test fun blockedEntryCatchupAndStopUseImplementedMarkThenPolicyA() {
        state = Dd4d76State(priorBaseActive = true)
        fun hard(i: Int, p: Double, v: Double = 20.0) =
            step(input(i, p, v).copy(tqqqVol40 = .06))
        hard(0, 80.0)
        hard(1, 80.0)
        val blocked = hard(2, 80.0, 27.0)
        assertTrue(blocked.contrarianActive && blocked.pending!!.blockBuy)
        val lift = hard(3, 64.0)
        assertTrue(lift.account.deferred && lift.pending!!.catchup)
        assertNull(lift.entryMark)
        assertNull(lift.fill)
        val bought = hard(4, 60.0)
        assertTrue(bought.fill!!.catchup)
        assertEquals(60.0, bought.entryMark!!, 0.0)
        assertTrue(hard(5, 52.51).contrarianActive)
        val stop = hard(6, 52.5)
        assertEquals("stop", stop.exitReason)
        assertEquals(0, stop.confirmation)
        assertEquals(0, state.overlay.grace)
        assertTrue(stop.retryLocked && stop.account.quantity > 0)
        assertEquals(stop.baseTarget, stop.finalTarget, 0.0)
        assertTrue(hard(7, 52.5, 30.0).fill!!.quantity < 0)
        for (i in 8..10) assertTrue(step(input(i)).retryLocked)
        assertTrue(state.resetReady)
        assertTrue(step(input(11, 101.1)).retryLocked)
        val edge = step(input(12, 101.1))
        assertTrue(edge.softRunnerEpisodeStarted)
        assertFalse(edge.retryLocked)
        step(input(13, 100.0).copy(tqqqVol20 = .06))
        step(input(14))
        assertFalse(state.overlay.latched)
    }

    @Test fun catchupCannotSellAndHandoffRequiresCoverage() {
        val account = Account(0.0, 10.0, 98.0, 1.0, true)
        val (held, fill) = account.execute(IntentAtClose(.8, false, true), 100.0)
        assertNull(fill)
        assertEquals(1.0, held.applied, 0.0)
        assertFalse(held.deferred)
        val intent = Dd4d76State(ownerIntent = true, previousFinalTarget = 100.0)
        assertEquals(100.0, held.entryMark(intent, 100.0)!!, 0.0)
        assertNull(held.copy(cash = 10.0).entryMark(intent, 100.0))
        val (sold, reduction) = held.execute(IntentAtClose(.5, true, false), 100.0)
        assertEquals(-5.0, reduction!!.quantity, 0.0)
        assertEquals(98.0, sold.average, 0.0)
    }

    @Test fun nextSessionHolidayGapFractionalCashCapAndDrift() {
        val first = step(input(0))
        assertNull(first.fill)
        assertEquals(100_000.0, first.equity, 0.0)
        val next = step(input(4, 110.0))
        val qty = 100000 / (110.0 * 1.0005 * 1.0005)
        assertEquals(qty, next.account.quantity, 1e-11)
        assertEquals(0.0, next.account.cash, 1e-9)
        assertEquals(110.055, next.fill!!.price, 1e-12)
        assertEquals(qty * 110.055 * .0005, next.fill!!.fee, 1e-10)
        assertEquals(qty * 110, next.equity, 1e-8)
        assertNull(next.pending)
        val trimmed = step(input(5, 115.0))
        assertEquals(qty * 115, trimmed.equity, 1e-8)
        val reduced = step(input(6, 116.0))
        assertEquals(.875, reduced.account.applied, 0.0)
        val drift = step(input(7, 117.0))
        assertNull(drift.fill)
        assertNotEquals(reduced.exposure, drift.exposure, 1e-6)
    }
}
