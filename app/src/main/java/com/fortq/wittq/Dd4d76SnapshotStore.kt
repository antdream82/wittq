package com.fortq.wittq

import android.content.Context
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.Locale

/** Derived display only. No serialized preview account, fills or lifecycle state. */
data class Dd4d76WidgetSnapshot(
    val strategy: String,
    val officialDate: String,
    val officialTarget: Double,
    val previewDate: String?,
    val previewTarget: Double,
    val reason: String,
    val runnerStatus: String,
    val releaseStatus: String,
    val contrarianActive: Boolean,
    val hardRisk: Boolean,
    val ctStatus: String,
    val gate: String,
    val execution: String,
    val holdings: String,
    val volatility: String,
    val tqqqClose: Double,
    val tqqqSma130: Double?,
    val tqqqSma130Ratio: Double?,
    val priceHistory: List<Double>,
    val sma130History: List<Double?>,
    val trailingReturn1y: Double?,
    val trailingReturn6m: Double?,
    val trailingReturn3m: Double?,
    val statusMessage: String,
    val stale: Boolean,
    val updatedAtMillis: Long,
    val indicators: RiskIndicators? = null,
)

internal fun Dd4d76Signal.gateLabel() = when {
    pending?.catchup == true -> "추가 매수 대기"
    account.deferred -> "매수 지연"
    r4 -> "매수 차단"
    else -> "허용"
}

internal fun Dd4d76AppSnapshot.display(): Dd4d76WidgetSnapshot = with(official) {
    val ct = when {
        exitReason == "stop" -> "손절·잠금"
        retryLocked -> "잠금"
        entryMark != null -> "보유"
        contrarianActive -> "진입 대기"
        else -> "OFF"
    }
    val trade = when {
        fill?.catchup == true -> "추가 매수 체결"
        fill != null -> if (fill.quantity > 0) "매수 체결" else "매도 체결"
        account.deferred -> "매수 보류"
        else -> "체결 없음"
    }
    val next = when {
        pending == null -> "유지"
        pending.catchup -> "추가 매수"
        pending.blockBuy -> "매도만 허용"
        else -> "목표 변경"
    }
    Dd4d76WidgetSnapshot(
        STRATEGY_ID, date.toString(), finalTarget,
        previewDate.takeIf { it > date }?.toString(), preview.finalTarget,
        reason.name, runnerStatus.name, releaseStatus.name, contrarianActive, hardRisk,
        ct, gateLabel(), "$trade · 다음 종가 $next",
        String.format(Locale.US, "적용 %.2f%% · 실노출 %.3f%%", account.applied * 100, exposure * 100),
        String.format(Locale.US, "RV20 %.2f%% · RV40 %.2f%% · 위험 %s", rv20 * 100, rv40 * 100,
            if (volRisk) "ON" else "OFF"),
        priceHistory.lastOrNull() ?: tqqqClose, sma130History.lastOrNull() ?: tqqqSma130,
        tqqqSma130Ratio, priceHistory, sma130History,
        trailingReturn1y, trailingReturn6m, trailingReturn3m, statusMessage, stale, updatedAtMillis,
        riskIndicators(ct),
    )
}

object Dd4d76SnapshotStore {
    private const val PREFS = "SoftRunner17dSnapshot"
    private const val LEGACY_SNAPSHOT = "snapshot_v5_$STRATEGY_ID"
    internal const val KEY_SNAPSHOT = "snapshot_v6_$STRATEGY_ID"
    private const val KEY_ERROR = "sync_error_$STRATEGY_ID"
    private const val KEY_ERROR_AT = "sync_error_at_$STRATEGY_ID"
    private val gson = Gson()

    // A Glance session can outlive several updateAll calls. Keep the durable state in
    // preferences, but invalidate both active views whenever the worker publishes.
    private val changes = MutableStateFlow(0L)
    internal val revision = changes.asStateFlow()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun decode(raw: String, now: ZonedDateTime, error: String?): Dd4d76WidgetSnapshot? = runCatching {
        val parsed = gson.fromJson(raw, Dd4d76WidgetSnapshot::class.java)
        // Older cached quote text was formatted in ET without an explicit suffix.
        // Never relabel it KST; the immediate upgrade refresh will replace it.
        val cached = if (parsed.previewDate != null &&
            !parsed.statusMessage.endsWith(" KST") && !parsed.statusMessage.endsWith(" ET")) {
            parsed.copy(statusMessage = parsed.statusMessage + " ET")
        } else parsed
        if (cached.strategy != STRATEGY_ID) return null
        val date = LocalDate.parse(cached.officialDate)
        val stale = cached.stale || error != null || date != UsSessions.latestOfficial(now)
        if (stale || cached.previewDate != null && cached.previewDate != UsSessions.next(date).toString()) {
            cached.copy(stale = stale, previewDate = null, previewTarget = cached.officialTarget,
                statusMessage = if (stale) "STALE $date" + (error?.let { " · $it" } ?: "") else "OFFICIAL $date")
        } else if (now.toInstant().toEpochMilli() - cached.updatedAtMillis > 20 * 60_000) {
            cached.copy(statusMessage = "지연 · " + cached.statusMessage.replace("ASOF", "LAST").replace("최신", "지연"))
        } else cached
    }.getOrNull()

    fun save(context: Context, snapshot: Dd4d76AppSnapshot) {
        val previous = read(context)
        require(previous == null || snapshot.officialDate.toString() >= previous.officialDate) {
            "공식일 역행"
        }
        check(prefs(context).edit().putString(KEY_SNAPSHOT, gson.toJson(snapshot.display()))
            .remove(LEGACY_SNAPSHOT).remove(KEY_ERROR).remove(KEY_ERROR_AT).commit())
        changes.update { it + 1 }
    }

    fun read(context: Context): Dd4d76WidgetSnapshot? {
        val prefs = prefs(context)
        val raw = prefs.getString(KEY_SNAPSHOT, null)
        val cached = raw ?: prefs.getString(LEGACY_SNAPSHOT, null) ?: return null
        val error = getError(context) ?: if (raw == null) "첫 갱신 대기" else null
        return decode(cached, ZonedDateTime.now(UsSessions.zone), error)
    }

    fun setError(context: Context, message: String, atMillis: Long = System.currentTimeMillis()) {
        prefs(context).edit().putString(KEY_ERROR, message.take(180)).putLong(KEY_ERROR_AT, atMillis).apply()
        changes.update { it + 1 }
    }

    fun getError(context: Context): String? = prefs(context).getString(KEY_ERROR, null)
    fun getErrorAt(context: Context): Long = prefs(context).getLong(KEY_ERROR_AT, 0L)
}
