package com.fortq.wittq

import java.util.Locale

enum class IndicatorTone { NORMAL, RISK, BLOCKED }

data class IndicatorLabel(val text: String, val tone: IndicatorTone = IndicatorTone.NORMAL)

data class RiskIndicators(
    val primary: List<IndicatorLabel>,
    val gates: List<IndicatorLabel>,
    val otherBlocks: List<IndicatorLabel>,
    val dispBlocked: Boolean,
    val runnerBlocked: Boolean,
)

/** The displayed numbers and warning colors come from the same Official signal.
 * Never infer a violation from the rounded UI string or from a PREVIEW quote. */
internal fun Dd4d76Signal.riskIndicators(ct: String): RiskIndicators {
    fun risk(text: String, active: Boolean) =
        IndicatorLabel(text, if (active) IndicatorTone.RISK else IndicatorTone.NORMAL)
    fun block(text: String, active: Boolean) =
        IndicatorLabel(text, if (active) IndicatorTone.BLOCKED else IndicatorTone.NORMAL)
    val primary = listOf(
        risk(String.format(Locale.US, "RV20 %.2f%%", rv20 * 100), rv20 > Dd4d76Engine.RV20_RISK_LIMIT),
        risk(String.format(Locale.US, "RV40 %.2f%%", rv40 * 100), rv40 > Dd4d76Engine.RV40_RISK_LIMIT),
        risk(if (spyRisk) "SPY 위험" else "SPY 정상", spyRisk),
        risk(when {
            vixPanicSell -> "VIX 고위험"
            hardVixZero -> "VIX 잠금"
            else -> "VIX 정상"
        }, vixPanicSell || hardVixZero),
    )
    val gates = listOf(
        if (r4) risk("R4 ${gateLabel()}", true)
        else block("R4 ${gateLabel()}", account.deferred || pending?.catchup == true),
        if (exitReason == "stop") risk("CT1 $ct", true)
        else block("CT1 $ct", retryLocked),
        risk("Hard " + if (hardRisk) "ON" else "OFF", hardRisk),
    )
    val runnerBlocked = baseEvent == "SMA200_GATE_BLOCKED"
    val dispBlocked = contrarianEpisodeLatched && hardRisk && !contrarianActive &&
        !retryLocked && !contrarianCheap && tqqqSma130Ratio != null
    val others = buildList {
        ruleChecks?.let { checks ->
            if (checks.qqqTrendBlocked) add(block("QQQ 추세↓", true))
            if (checks.cooldownBlocked) add(block("쿨다운", true))
            if (checks.cooldownRsiBlocked) add(block("RSI<40", true))
            if (checks.overheatLimited) add(block("SMA210 과열", true))
        }
        if (runnerBlocked) add(block("SMA200 해제차단", true))
        if (dispBlocked) add(block("CT1 Disp>86%", true))
    }
    return RiskIndicators(primary, gates, others, dispBlocked, runnerBlocked)
}
