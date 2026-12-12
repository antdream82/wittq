package com.fortq.wittq

import android.content.Context
import com.google.gson.Gson
import java.time.LocalDate
import java.time.ZoneId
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
        tqqqClose, tqqqSma130, tqqqSma130Ratio, priceHistory, sma130History,
        trailingReturn1y, trailingReturn6m, trailingReturn3m, statusMessage, stale, updatedAtMillis,
    )
}

object Dd4d76SnapshotStore {
    private const val PREFS = "SoftRunner17dSnapshot"
    internal const val KEY_SNAPSHOT = "snapshot_v4_$STRATEGY_ID"
    private const val KEY_ERROR = "error_$STRATEGY_ID"
    private const val KEY_ERROR_AT = "error_at_$STRATEGY_ID"
    private val gson = Gson()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun decode(raw: String, today: LocalDate, error: String?): Dd4d76WidgetSnapshot? = runCatching {
        val cached = gson.fromJson(raw, Dd4d76WidgetSnapshot::class.java)
        if (cached.strategy != STRATEGY_ID) return null
        val date = LocalDate.parse(cached.officialDate)
        val stale = cached.stale || error != null || date < today.minusDays(4)
        if (stale || cached.previewDate != null && cached.previewDate != today.toString()) {
            cached.copy(stale = stale, previewDate = null, previewTarget = cached.officialTarget,
                statusMessage = error ?: if (stale) "STALE $date" else "OFFICIAL $date")
        } else cached
    }.getOrNull()

    fun save(context: Context, snapshot: Dd4d76AppSnapshot) {
        val previous = read(context)
        require(previous == null || snapshot.officialDate.toString() >= previous.officialDate) {
            "공식일 역행"
        }
        check(prefs(context).edit().putString(KEY_SNAPSHOT, gson.toJson(snapshot.display()))
            .remove(KEY_ERROR).remove(KEY_ERROR_AT).commit())
    }

    fun read(context: Context): Dd4d76WidgetSnapshot? {
        val raw = prefs(context).getString(KEY_SNAPSHOT, null) ?: return null
        return decode(raw, LocalDate.now(ZoneId.of("America/New_York")), getError(context))
    }

    fun setError(context: Context, message: String, atMillis: Long = System.currentTimeMillis()) {
        prefs(context).edit().putString(KEY_ERROR, message.take(180)).putLong(KEY_ERROR_AT, atMillis).apply()
    }

    fun getError(context: Context): String? = prefs(context).getString(KEY_ERROR, null)
    fun getErrorAt(context: Context): Long = prefs(context).getLong(KEY_ERROR_AT, 0L)
}
