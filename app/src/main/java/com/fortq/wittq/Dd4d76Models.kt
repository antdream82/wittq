package com.fortq.wittq

import java.time.LocalDate

enum class RunnerStatus(val code: Int) {
    INACTIVE(0),
    TRIGGER_CONFIRMING(1),
    ACTIVE(2),
}

enum class ReleaseStatus(val code: Int) {
    INACTIVE(0),
    PENDING(1),
}

enum class Dd4d76Reason(val code: Int, val label: String) {
    HOLD(0, "HOLD"),
    BASE_TARGET_CHANGE(1, "BASE_TARGET_CHANGE"),
    BASE_NOT_READY(10, "BASE_NOT_READY"),
    BASE_HARD_RISK_TERMINATION(11, "BASE_HARD_RISK_TERMINATION"),
    BASE_TRIGGER_CONFIRMING(12, "BASE_TRIGGER_CONFIRMING"),
    BASE_TRIGGER_COMPLETE(13, "BASE_TRIGGER_COMPLETE"),
    BASE_REACTIVATED_RESET(14, "BASE_REACTIVATED_RESET"),
    BASE_SMA200_GATE_BLOCKED(18, "BASE_SMA200_GATE_BLOCKED"),
    BASE_ANCHOR_NOOP_RETRY(19, "BASE_ANCHOR_NOOP_RETRY"),
    BASE_ANCHOR_MUTATION_COMPLETE(21, "BASE_ANCHOR_MUTATION_COMPLETE"),
    BASE_EXPIRED(22, "BASE_EXPIRED"),
    CONTRARIAN_ENTER(100, "CONTRARIAN_ENTER"),
    CONTRARIAN_ACTIVE_HOLD(101, "CONTRARIAN_ACTIVE_HOLD"),
    CONTRARIAN_PANIC_OVERRIDE_ACTIVE(102, "CONTRARIAN_PANIC_OVERRIDE_ACTIVE"),
    CONTRARIAN_EXIT_RISK_CLEAR(110, "CONTRARIAN_EXIT_RISK_CLEAR"),
    CT1_STOP(111, "CT1_STOP"),
    CONTRARIAN_EXIT_OTHER(119, "CONTRARIAN_EXIT_OTHER"),
}

data class Dd4d76Bar(
    val date: LocalDate,
    val qqqClose: Double,
    val tqqqClose: Double,
    val spyClose: Double,
    val vixClose: Double,
)

data class Dd4d76RowInput(
    val bar: Dd4d76Bar,
    val qqqMa3: Double,
    val qqqMa161: Double,
    val qqqRsi14: Double,
    val tqqqMa200: Double,
    val tqqqMa210: Double,
    val tqqqVol20: Double,
    val tqqqVol40: Double,
    val vixPreviousFinal: Double,
    val tqqqDispSlope45: Double?,
    val spyMa200: Double,
    val tqqqSma130: Double?,
)

data class Dd4d76State(
    var campaignAnchor: Double? = null,
    var softAnchor: Double? = null,
    var previousBaseTarget: Double = 0.0,
    var hadForceExit: Boolean = false,
    var lastForceExitDate: LocalDate? = null,

    var vixLock: Boolean = false,
    var vixCalmDays: Int = 0,

    var trim5Armed: Boolean = false,
    var trim5Hit: Boolean = false,
    var deepArmed: Boolean = false,
    var deepHit: Boolean = false,
    var overheatMaxDisp: Double? = null,

    var campaignId: Int = 0,
    var episodeId: Int = 0,
    var runnerStatus: RunnerStatus = RunnerStatus.INACTIVE,
    var releaseStatus: ReleaseStatus = ReleaseStatus.INACTIVE,
    var triggerCount: Int = 0,
    var qCount: Int = 0,
    var riskClearCount: Int = 0,
    var priceLatched: Boolean = false,
    var qLatched: Boolean = false,
    var pendingAge: Int? = null,
    var releaseCloseSource: Double? = null,
    var overlay: Overlay = Overlay(),
    var shadow: Overlay = Overlay(),
    var account: Account = Account(),
    var pending: IntentAtClose? = null,
    var r4: Boolean = false,
    var ownerIntent: Boolean = false,
    var entryMark: Double? = null,
    var retryLocked: Boolean = false,
    var clear: Int = 0,
    var resetReady: Boolean = false,
    var riskEpisode: Int = 0,
    var priorBaseActive: Boolean = false,
    var previousFinalTarget: Double = 0.0,
    var lastProcessedDate: LocalDate? = null,
)

// Optional display diagnostics only: old immutable Official records lack these fields.
data class RuleChecks(
    val qqqTrendBlocked: Boolean,
    val cooldownBlocked: Boolean,
    val cooldownRsiBlocked: Boolean,
    val overheatLimited: Boolean,
)

data class Dd4d76Signal(
    val date: LocalDate,

    val baseShadowTarget: Double,
    val baseTarget: Double,
    val finalTarget: Double,
    val previousFinalTarget: Double,
    val reason: Dd4d76Reason,
    val baseEvent: String,

    val runnerStatus: RunnerStatus,
    val releaseStatus: ReleaseStatus,
    val softRunnerActive: Boolean,
    val softRunnerEpisodeStarted: Boolean,

    val volRisk: Boolean,
    val spyRisk: Boolean,
    val vixPanicSell: Boolean,
    val hardVixZero: Boolean,
    val hardRisk: Boolean,

    val contrarianEpisodeLatched: Boolean,
    val contrarianRiskSelected: Boolean,
    val contrarianCheap: Boolean,
    val confirmation: Int,
    val confirmed: Boolean,
    val shadowActive: Boolean,
    val r4: Boolean,
    val account: Account,
    val pending: IntentAtClose?,
    val fill: Fill?,
    val entryMark: Double?,
    val retryLocked: Boolean,
    val riskEpisode: Int,
    val exitReason: String,
    val rv20: Double,
    val rv40: Double,
    val contrarianEligible: Boolean,
    val contrarianActive: Boolean,

    val tqqqClose: Double,
    val tqqqSma130: Double?,
    val tqqqSma130Ratio: Double?,
    val tqqqMa200: Double,
    val vixClose: Double,
    val ruleChecks: RuleChecks? = null,
) {
    val equity get() = account.equity(tqqqClose)
    val exposure get() = account.exposure(tqqqClose)
}

data class Dd4d76Step(
    val nextState: Dd4d76State,
    val signal: Dd4d76Signal,
)

data class Dd4d76ReplayResult(
    val finalState: Dd4d76State,
    val signals: List<Dd4d76Signal>,
) {
    val latest: Dd4d76Signal? get() = signals.lastOrNull()
}

data class Dd4d76AppSnapshot(
    val official: Dd4d76Signal,
    val preview: Dd4d76Signal,
    val officialDate: LocalDate,
    val previewDate: LocalDate,
    val priceHistory: List<Double>,
    val sma130History: List<Double?>,
    val trailingReturn1y: Double?,
    val trailingReturn6m: Double?,
    val trailingReturn3m: Double?,
    val sourceLatestDates: Map<String, LocalDate?>,
    val updatedAtMillis: Long,
    val stale: Boolean,
    val statusMessage: String,
    val previousR4: Boolean,
    val previewNotice: Boolean = true,
    val finalPending: Boolean = false,
)

data class Overlay(
    val latched: Boolean = false,
    val active: Boolean = false,
    val count: Int = 0,
    val grace: Int = 0,
) {
    fun advance(latch: Boolean, common: Boolean, cheap: Boolean, eligible: Boolean): Overlay {
        val streak = if (eligible) count + 1 else 0
        val age = if (active && common && !cheap) grace + 1 else 0
        return Overlay(latch, if (active) common && age <= 2 else streak >= 3, streak, age)
    }
}
