package com.fortq.wittq

import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.max

/** Frozen D-base, followed by the R4 execution gate and CT1 policy A overlay. */
object Dd4d76Engine {
    internal const val RV20_RISK_LIMIT = 5.6 / 100 // Preserve Python percent-to-fraction rounding
    internal const val RV40_RISK_LIMIT = .055
    private const val SPY_RISK_RATIO = .997
    private const val LOW_EXPOSURE = 66.67
    private const val ENTRY100_DISP = 101.0
    private const val SPECIAL_SLOPE = 0.11
    private const val SPECIAL_DISP_MAX = 98.8
    private const val SPECIAL_VOL_MAX = 0.06
    private const val TRIM_MID1_DISP = 110.5
    private const val TRIM_MID2_DISP = 140.0
    private const val TRIM5_ARM_DISP = 143.5
    private const val EXIT_DISP = 156.5
    private const val TRIM_MID1_EXPOSURE = 87.5
    private const val TRIM_MID2_EXPOSURE = 5.0
    private const val DISP_TRAIL_GIVEBACK = 4.5
    private const val FINAL_TRAIL_EXPOSURE = 2.5
    private const val PROFIT_TRIM_RATIO = 1.18
    private const val PROFIT_TRIM_EXPOSURE = 75.0
    private const val VIX_LOCK_TRIGGER = 45.5
    private const val VIX_UNLOCK_LEVEL = 28.5
    private const val VIX_UNLOCK_DAYS = 3
    private const val COOLDOWN_DAYS = 14L
    private const val COOLDOWN_RSI = 40.0

    private const val D_STOP_RATIO = .965
    private const val D_RUNNER_EXPOSURE = 15.0
    private const val D_TRIGGER_ROWS = 2
    private const val D_RECLAIM_GAP = 0.03
    private const val D_QUALIFYING_TARGET = 66.67
    private const val D_RELEASE_CONFIRMATION = 4
    private const val D_RISK_CLEAR_ROWS = 5
    private const val D_PENDING_EXPIRY = 60
    private const val D_RELEASE_SMA200_DISP = 100.5

    private const val EPS = 1e-12

    fun evaluate(
        priorState: Dd4d76State,
        input: Dd4d76RowInput,
    ): Dd4d76Step {
        val s = priorState.copy()
        val date = input.bar.date
        val tClose = input.bar.tqqqClose
        val spyClose = input.bar.spyClose
        val vixClose = input.bar.vixClose

        require(s.lastProcessedDate?.let { date > it } != false)
        val (account, fill) = s.account.execute(s.pending, tClose)
        s.account = account
        s.entryMark = account.entryMark(priorState, tClose)
        val r4 = vixClose / input.vixPreviousFinal - 1.0 > .30

        val qMa3 = input.qqqMa3
        val qMa161 = input.qqqMa161
        val qRsi = input.qqqRsi14
        val tMa200 = input.tqqqMa200
        val tMa210 = input.tqqqMa210
        val tVol = input.tqqqVol20
        val dispSlope = input.tqqqDispSlope45
        val spyMa200 = input.spyMa200
        val tSma130 = input.tqqqSma130

        val disp = if (tMa200 > 0.0) tClose / tMa200 * 100.0 else Double.NaN
        val overheatDisp = if (tMa210 > 0.0) tClose / tMa210 * 100.0 else Double.NaN
        val contrarianRatio = tSma130?.takeIf { it > 0.0 }?.let { tClose / it }
        val qqqBull = qMa3 > qMa161
        val volRisk = tVol > RV20_RISK_LIMIT || input.tqqqVol40 > RV40_RISK_LIMIT
        val spyRisk = spyMa200 > 0.0 && spyClose / spyMa200 <= SPY_RISK_RATIO

        if (vixClose >= VIX_LOCK_TRIGGER) {
            s.vixLock = true
            s.vixCalmDays = 0
        } else if (s.vixLock) {
            s.vixCalmDays = if (vixClose <= VIX_UNLOCK_LEVEL) s.vixCalmDays + 1 else 0
            if (s.vixCalmDays >= VIX_UNLOCK_DAYS) {
                s.vixLock = false
                s.vixCalmDays = 0
            }
        }

        val vixPanicSell = vixClose >= VIX_LOCK_TRIGGER
        val hardVixZero = s.vixLock
        val hardRisk = volRisk || spyRisk || vixPanicSell || hardVixZero

        val daysSinceForceExit = s.lastForceExitDate?.let { ChronoUnit.DAYS.between(it, date) }
        val coolingActive = s.hadForceExit && daysSinceForceExit != null && daysSinceForceExit < COOLDOWN_DAYS
        val absPass = !coolingActive
        val rsiPass = qRsi >= COOLDOWN_RSI
        val canEnter = if (s.hadForceExit) absPass && rsiPass else true
        val cooldownRsiBlocked = s.hadForceExit && !rsiPass

        val overheatMaxDispPre = s.overheatMaxDisp
        val trim5ArmedPre = s.trim5Armed
        val trim5HitPre = s.trim5Hit
        val deepArmedPre = s.deepArmed
        val deepHitPre = s.deepHit

        var overheatLimited = false
        var shadowTarget = 0.0
        if (!hardRisk && canEnter) {
            val entry100 = disp >= ENTRY100_DISP && qqqBull
            val entryLow = qqqBull && tClose < tMa200
            val specialEntry = dispSlope != null && dispSlope >= SPECIAL_SLOPE && disp <= SPECIAL_DISP_MAX && tVol <= SPECIAL_VOL_MAX
            shadowTarget = when {
                entry100 -> 100.0
                entryLow && specialEntry -> 100.0
                entryLow -> LOW_EXPOSURE
                else -> 0.0
            }

            if (almostEqual(shadowTarget, 100.0)) {
                if (overheatDisp >= TRIM_MID2_DISP) {
                    s.overheatMaxDisp = s.overheatMaxDisp?.let { max(it, overheatDisp) } ?: overheatDisp
                    s.deepArmed = true
                    s.deepHit = true
                    if (overheatDisp >= TRIM5_ARM_DISP) s.trim5Armed = true
                    if (s.trim5Armed && s.overheatMaxDisp != null &&
                        overheatDisp <= s.overheatMaxDisp!! - DISP_TRAIL_GIVEBACK
                    ) {
                        s.trim5Hit = true
                    }
                } else if (overheatDisp < TRIM_MID1_DISP) {
                    s.overheatMaxDisp = null
                    s.trim5Armed = false
                    s.trim5Hit = false
                    s.deepArmed = false
                    s.deepHit = false
                }

                overheatLimited = overheatDisp >= TRIM_MID1_DISP || s.trim5Hit
                val profitHit = s.campaignAnchor?.let { tClose >= it * PROFIT_TRIM_RATIO } ?: false
                shadowTarget = when {
                    overheatDisp >= EXIT_DISP -> 0.0
                    s.trim5Hit -> FINAL_TRAIL_EXPOSURE
                    overheatDisp >= TRIM_MID2_DISP -> TRIM_MID2_EXPOSURE
                    overheatDisp >= TRIM_MID1_DISP -> TRIM_MID1_EXPOSURE
                    profitHit -> PROFIT_TRIM_EXPOSURE
                    else -> 100.0
                }
            }
        }

        // 153333: Runner dominates cooldown and may lift an overheat residual (residual_to_R_allowed).
        val runnerTarget = D_RUNNER_EXPOSURE
        val softAnchorPre = s.softAnchor
        val rawDrawdown = softAnchorPre != null && softAnchorPre > 0.0 &&
            tClose <= softAnchorPre * D_STOP_RATIO
        val releaseGatePass = disp.isFinite() && disp >= D_RELEASE_SMA200_DISP

        val preActive = s.runnerStatus == RunnerStatus.ACTIVE || s.releaseStatus == ReleaseStatus.PENDING
        var episodeStarted = false
        var completion = false
        var expired = false
        var reactivated = false
        var anchorAttempt = false
        var anchorNoop = false
        var gateBlocked = false
        var anchorNew: Double? = null
        var baseEvent = ""
        var baseTarget: Double

        when {
            hardRisk -> {
                terminateLifecycle(s)
                baseTarget = 0.0
                baseEvent = "HARD_RISK_TERMINATION"
            }

            rawDrawdown -> {
                if (s.releaseStatus == ReleaseStatus.PENDING) {
                    clearReleaseConfirmation(s, retainReleaseClose = false)
                    s.episodeId += 1
                    s.runnerStatus = RunnerStatus.ACTIVE
                    s.releaseStatus = ReleaseStatus.INACTIVE
                    s.triggerCount = D_TRIGGER_ROWS
                    s.pendingAge = null
                    reactivated = true
                    baseEvent = "REACTIVATED_RESET"
                } else if (!preActive) {
                    s.triggerCount += 1
                    if (s.triggerCount >= D_TRIGGER_ROWS) {
                        s.episodeId += 1
                        s.runnerStatus = RunnerStatus.ACTIVE
                        episodeStarted = true
                        baseEvent = "TRIGGER_COMPLETE"
                    } else {
                        s.runnerStatus = RunnerStatus.TRIGGER_CONFIRMING
                        baseEvent = "TRIGGER_CONFIRMING"
                    }
                }
                baseTarget = if (s.runnerStatus == RunnerStatus.ACTIVE) runnerTarget else shadowTarget
            }

            else -> {
                if (s.runnerStatus == RunnerStatus.TRIGGER_CONFIRMING) {
                    s.runnerStatus = RunnerStatus.INACTIVE
                    s.triggerCount = 0
                }

                if (preActive) {
                    baseTarget = runnerTarget
                    s.pendingAge = (s.pendingAge ?: 0) + 1
                    if (s.releaseStatus != ReleaseStatus.PENDING) {
                        s.releaseCloseSource = tClose
                        s.runnerStatus = RunnerStatus.ACTIVE
                        s.releaseStatus = ReleaseStatus.PENDING
                    }

                    s.riskClearCount = minOf(D_RISK_CLEAR_ROWS, s.riskClearCount + 1)

                    val qPass = shadowTarget >= D_QUALIFYING_TARGET
                    if (!s.qLatched) s.qCount = if (qPass) s.qCount + 1 else 0

                    val releaseLine = requireNotNull(softAnchorPre) * (D_STOP_RATIO + D_RECLAIM_GAP)
                    if (!s.priceLatched && tClose > releaseLine) s.priceLatched = true
                    if (!s.qLatched && s.qCount >= D_RELEASE_CONFIRMATION) s.qLatched = true

                    val basePredicate = s.qLatched &&
                        s.riskClearCount >= D_RISK_CLEAR_ROWS && s.priceLatched
                    gateBlocked = basePredicate && !releaseGatePass
                    if (gateBlocked) baseEvent = "SMA200_GATE_BLOCKED"

                    if (basePredicate && releaseGatePass) {
                        anchorAttempt = true
                        anchorNew = max(softAnchorPre, s.releaseCloseSource ?: tClose)
                        anchorNoop = abs(anchorNew - softAnchorPre) <= EPS
                        if (anchorNoop) {
                            clearReleaseConfirmation(s, retainReleaseClose = true)
                            s.runnerStatus = RunnerStatus.ACTIVE
                            s.releaseStatus = ReleaseStatus.PENDING
                            baseEvent = "ANCHOR_NOOP_RETRY"
                        } else {
                            clearReleaseConfirmation(s, retainReleaseClose = false)
                            s.runnerStatus = RunnerStatus.INACTIVE
                            s.releaseStatus = ReleaseStatus.INACTIVE
                            s.triggerCount = 0
                            s.pendingAge = null
                            completion = true
                            baseEvent = "ANCHOR_MUTATION_COMPLETE"
                        }
                    }

                    if (!completion && s.pendingAge != null && s.pendingAge!! >= D_PENDING_EXPIRY) {
                        clearReleaseConfirmation(s, retainReleaseClose = false)
                        s.runnerStatus = RunnerStatus.INACTIVE
                        s.releaseStatus = ReleaseStatus.INACTIVE
                        s.triggerCount = 0
                        s.pendingAge = null
                        expired = true
                        baseEvent = "EXPIRED"
                    }
                } else {
                    baseTarget = shadowTarget
                }
            }
        }

        val runnerOverlayRow =
            (rawDrawdown && (preActive || episodeStarted || reactivated)) ||
                (!rawDrawdown && preActive) || gateBlocked
        if (runnerOverlayRow) {
            s.overheatMaxDisp = overheatMaxDispPre
            s.trim5Armed = trim5ArmedPre
            s.trim5Hit = trim5HitPre
            s.deepArmed = deepArmedPre
            s.deepHit = deepHitPre
        }

        if (hardRisk) baseTarget = 0.0

        val priorBasePosition = s.previousBaseTarget
        val enteredAny = almostEqual(priorBasePosition, 0.0) && baseTarget > 0.0
        val exitedToCash = priorBasePosition > 0.0 && almostEqual(baseTarget, 0.0)
        val meaningfulReduce =
            (priorBasePosition >= 80.0 && almostEqual(baseTarget, LOW_EXPOSURE)) ||
                (almostEqual(priorBasePosition, LOW_EXPOSURE) && almostEqual(baseTarget, 0.0)) ||
                (priorBasePosition >= 80.0 && almostEqual(baseTarget, 0.0))
        val forceExitNow = exitedToCash && (hardRisk || rawDrawdown)
        val cooldownTrigger = meaningfulReduce || forceExitNow
        val cooldownDone = s.hadForceExit && absPass && rsiPass
        var productionAnchorCleared = false

        when {
            enteredAny -> {
                s.campaignAnchor = tClose
                s.softAnchor = tClose
                s.campaignId += 1
                s.hadForceExit = false
                s.lastForceExitDate = null
                if (overheatDisp < TRIM_MID1_DISP) resetOverheat(s)
            }

            cooldownTrigger -> {
                s.hadForceExit = true
                s.lastForceExitDate = date
            }

            cooldownDone -> {
                s.hadForceExit = false
                s.lastForceExitDate = null
            }

            almostEqual(baseTarget, 0.0) && !s.hadForceExit -> {
                s.campaignAnchor = null
                s.softAnchor = null
                productionAnchorCleared = true
            }
        }

        if (anchorAttempt && !anchorNoop && !productionAnchorCleared) s.softAnchor = anchorNew

        if (exitedToCash || productionAnchorCleared) terminateLifecycle(s)
        if (almostEqual(baseTarget, 0.0)) resetOverheat(s)

        val baseActive = s.runnerStatus == RunnerStatus.ACTIVE ||
            s.releaseStatus == ReleaseStatus.PENDING || episodeStarted
        // Clear streak is evaluated before the rising edge, and before today's stop.
        s.clear = if (hardRisk) 0 else s.clear + 1
        if (s.clear == 3) {
            s.riskEpisode++
            s.resetReady = true
        }
        if (s.resetReady && baseActive && !s.priorBaseActive) {
            s.retryLocked = false
            s.resetReady = false
        }
        val cheap = contrarianRatio != null && contrarianRatio <= .86
        val latch = baseActive || s.priorBaseActive || s.overlay.latched
        val common = latch && hardRisk
        val eligible = common && cheap && (!s.retryLocked || s.overlay.active)
        val wasActive = s.overlay.active
        val next = s.overlay.advance(latch, common, cheap, eligible)
        val shadow = s.shadow.advance(latch, common, cheap, common && cheap)
        val stopped = s.entryMark?.let { (next.active || wasActive) && tClose / it <= 1 - .125 } == true
        if (stopped) {
            s.retryLocked = true
            s.resetReady = false
        }
        val branch = if (stopped) Overlay(latched = latch) else next
        val finalTarget = if (branch.active) max(baseTarget, 100.0) else baseTarget
        s.ownerIntent = branch.active && finalTarget > baseTarget
        s.pending = account.schedule(s.previousFinalTarget / 100, finalTarget / 100, s.r4, r4)
        s.r4 = r4
        val reason = when {
            stopped -> Dd4d76Reason.CT1_STOP
            branch.active && !wasActive -> Dd4d76Reason.CONTRARIAN_ENTER
            wasActive && !branch.active && !hardRisk -> Dd4d76Reason.CONTRARIAN_EXIT_RISK_CLEAR
            wasActive && !branch.active -> Dd4d76Reason.CONTRARIAN_EXIT_OTHER
            branch.active && hardVixZero -> Dd4d76Reason.CONTRARIAN_PANIC_OVERRIDE_ACTIVE
            branch.active -> Dd4d76Reason.CONTRARIAN_ACTIVE_HOLD
            baseEvent.isNotEmpty() -> baseReason(baseEvent)
            finalTarget != s.previousFinalTarget -> Dd4d76Reason.BASE_TARGET_CHANGE
            else -> Dd4d76Reason.HOLD
        }

        val signal = Dd4d76Signal(
            date = date,
            baseShadowTarget = shadowTarget,
            baseTarget = baseTarget,
            finalTarget = finalTarget,
            previousFinalTarget = s.previousFinalTarget,
            reason = reason,
            baseEvent = baseEvent,
            runnerStatus = s.runnerStatus,
            releaseStatus = s.releaseStatus,
            softRunnerActive = s.runnerStatus == RunnerStatus.ACTIVE || s.releaseStatus == ReleaseStatus.PENDING,
            softRunnerEpisodeStarted = episodeStarted,
            volRisk = volRisk,
            spyRisk = spyRisk,
            vixPanicSell = vixPanicSell,
            hardVixZero = hardVixZero,
            hardRisk = hardRisk,
            contrarianEpisodeLatched = latch,
            contrarianRiskSelected = hardRisk,
            contrarianCheap = cheap,
            contrarianEligible = eligible,
            contrarianActive = branch.active,
            confirmation = branch.count,
            confirmed = next.count >= 3,
            shadowActive = shadow.active,
            r4 = r4,
            account = account,
            pending = s.pending,
            fill = fill,
            entryMark = s.entryMark,
            retryLocked = s.retryLocked,
            riskEpisode = s.riskEpisode,
            exitReason = when {
                stopped -> "stop"
                wasActive && !branch.active -> "normal"
                else -> ""
            },
            rv20 = tVol,
            rv40 = input.tqqqVol40,
            tqqqClose = tClose,
            tqqqSma130 = tSma130,
            tqqqSma130Ratio = contrarianRatio,
            tqqqMa200 = input.tqqqMa200,
            vixClose = vixClose,
            ruleChecks = RuleChecks(
                qqqTrendBlocked = !qqqBull,
                cooldownBlocked = coolingActive,
                cooldownRsiBlocked = cooldownRsiBlocked,
                overheatLimited = overheatLimited && !runnerOverlayRow,
            ),
        )

        s.previousBaseTarget = baseTarget
        s.previousFinalTarget = finalTarget
        val reset = (completion || expired || !hardRisk) && !baseActive
        s.overlay = if (reset) Overlay() else branch
        s.shadow = if (reset) Overlay() else shadow
        s.priorBaseActive = baseActive
        s.lastProcessedDate = date

        return Dd4d76Step(s, signal)
    }

    private fun terminateLifecycle(s: Dd4d76State) {
        s.runnerStatus = RunnerStatus.INACTIVE
        s.releaseStatus = ReleaseStatus.INACTIVE
        s.triggerCount = 0
        s.qCount = 0
        s.riskClearCount = 0
        s.priceLatched = false
        s.qLatched = false
        s.pendingAge = null
        s.releaseCloseSource = null
    }

    private fun clearReleaseConfirmation(s: Dd4d76State, retainReleaseClose: Boolean) {
        s.qCount = 0
        s.riskClearCount = 0
        s.priceLatched = false
        s.qLatched = false
        if (!retainReleaseClose) s.releaseCloseSource = null
    }

    private fun resetOverheat(s: Dd4d76State) {
        s.overheatMaxDisp = null
        s.trim5Armed = false
        s.trim5Hit = false
        s.deepArmed = false
        s.deepHit = false
    }

    private fun baseReason(event: String): Dd4d76Reason = when (event) {
        "NOT_READY" -> Dd4d76Reason.BASE_NOT_READY
        "HARD_RISK_TERMINATION" -> Dd4d76Reason.BASE_HARD_RISK_TERMINATION
        "TRIGGER_CONFIRMING" -> Dd4d76Reason.BASE_TRIGGER_CONFIRMING
        "TRIGGER_COMPLETE" -> Dd4d76Reason.BASE_TRIGGER_COMPLETE
        "REACTIVATED_RESET" -> Dd4d76Reason.BASE_REACTIVATED_RESET
        "SMA200_GATE_BLOCKED" -> Dd4d76Reason.BASE_SMA200_GATE_BLOCKED
        "ANCHOR_NOOP_RETRY" -> Dd4d76Reason.BASE_ANCHOR_NOOP_RETRY
        "ANCHOR_MUTATION_COMPLETE" -> Dd4d76Reason.BASE_ANCHOR_MUTATION_COMPLETE
        "EXPIRED" -> Dd4d76Reason.BASE_EXPIRED
        else -> Dd4d76Reason.HOLD
    }

    private fun almostEqual(a: Double, b: Double): Boolean = abs(a - b) <= EPS
}
