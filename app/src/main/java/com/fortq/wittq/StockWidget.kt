package com.fortq.wittq

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.createBitmap
import androidx.glance.*
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.*
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class RefreshSoftRunner17dCallback : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        AutoRefreshScheduler.refreshStockNow(context)
    }
}

class StockWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    @SuppressLint("RestrictedApi")
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val store = Dd4d76SnapshotStore
        if (store.read(context)?.stale != false && store.getError(context) == null) {
            AutoRefreshScheduler.ensureStockNow(context)
        }

        provideContent {
            val revision = store.revision.collectAsState().value
            val snapshot = remember(revision) { store.read(context) }
            if (snapshot == null) {
                val error = store.getError(context)
                val attempt = store.getErrorAt(context)
                ErrorContent(error, attempt)
            } else {
                Dd4d76Content(
                    snapshot = snapshot,
                    chart = remember(snapshot) { drawChart(snapshot.priceHistory, snapshot.sma130History) },
                    refreshDiagnostics = AutoRefreshScheduler.diagnostics(context),
                    size = LocalSize.current,
                )
            }
        }
    }

    private fun drawChart(prices: List<Double>, sma: List<Double?>): Bitmap? {
        if (prices.size < 2) return null

        val width = 600
        val height = 320
        val bitmap = createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val validSma = sma.mapNotNull { it }
        val values = prices + validSma
        val min = values.minOrNull() ?: return null
        val max = values.maxOrNull() ?: return null
        val range = (max - min).coerceAtLeast(0.01)

        val plotLeft = 6f
        val plotRight = width - 6f
        val plotTop = 10f
        val plotBottom = height - 10f
        val plotWidth = plotRight - plotLeft
        val plotHeight = plotBottom - plotTop

        fun y(value: Double): Float =
            plotBottom - ((value - min) / range * plotHeight).toFloat()

        fun x(index: Int, count: Int): Float =
            plotLeft + index.toFloat() * plotWidth / (count - 1).coerceAtLeast(1)

        val priceColor = if (prices.last() >= prices.first()) Color(0xFF30D158) else Color(0xFFFF453A)
        val pricePaint = Paint().apply {
            color = priceColor.toArgb()
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            isAntiAlias = true
        }
        val smaPaint = Paint().apply {
            color = Color(0xFFFFA400).toArgb()
            style = Paint.Style.STROKE
            strokeWidth = 3f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            isAntiAlias = true
        }
        val fillPaint = Paint().apply {
            style = Paint.Style.FILL
            isAntiAlias = true
            shader = LinearGradient(
                0f,
                plotTop,
                0f,
                plotBottom,
                priceColor.toArgb(),
                android.graphics.Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
            alpha = 55
        }

        val pricePath = Path()
        val fillPath = Path()
        prices.forEachIndexed { index, value ->
            val px = x(index, prices.size)
            val py = y(value)
            if (index == 0) {
                pricePath.moveTo(px, py)
                fillPath.moveTo(px, py)
            } else {
                pricePath.lineTo(px, py)
                fillPath.lineTo(px, py)
            }
        }
        fillPath.lineTo(plotRight, plotBottom)
        fillPath.lineTo(plotLeft, plotBottom)
        fillPath.close()
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(pricePath, pricePaint)

        val smaPath = Path()
        var started = false
        sma.forEachIndexed { index, value ->
            if (value != null) {
                val px = x(index, sma.size)
                val py = y(value)
                if (!started) {
                    smaPath.moveTo(px, py)
                    started = true
                } else {
                    smaPath.lineTo(px, py)
                }
            }
        }
        if (started) canvas.drawPath(smaPath, smaPaint)
        return bitmap
    }
}

private data class TargetHeadline(
    val label: String,
    val value: String,
)

@SuppressLint("RestrictedApi")
@Composable
private fun Dd4d76Content(
    snapshot: Dd4d76WidgetSnapshot,
    chart: Bitmap?,
    refreshDiagnostics: RefreshDiagnostics,
    size: DpSize,
) {
    // Keep typography primarily width-driven so moving from 4x3 to 4x2 does not
    // shrink the footer just because the launcher reports less vertical space.
    val widthFactor = (size.width.value / 380f).coerceIn(0.92f, 1.12f)
    val factor = minOf(widthFactor, size.height.value / 210f).coerceIn(0.88f, 1.12f)
    val footerFactor = widthFactor.coerceIn(0.98f, 1.08f)
    val rightWidth = (size.width.value * 0.31f).coerceIn(104f, 138f)

    // Reserve vertical space for the individual warning rows on compact launchers.
    val extraRows = if (snapshot.indicators == null) 0 else
        1 + if (snapshot.indicators.otherBlocks.isNotEmpty()) 1 else 0
    val chartReserve = if (size.height.value < 240f) 10f * extraRows else 0f
    val topHeight = ((size.height.value * 0.34f).coerceIn(72f, 100f) - chartReserve).coerceAtLeast(52f)

    val previewDiffers = abs(snapshot.previewTarget - snapshot.officialTarget) >= 0.01
    val officialBaseColor = targetColor(snapshot.officialTarget)
    val previewBaseColor = if (previewDiffers) targetColor(snapshot.previewTarget) else officialBaseColor
    // OFFICIAL stays vivid; PREVIEW uses a related but visibly shifted companion hue.
    val officialColor = blendColor(officialBaseColor, Color.Black, 0.08f)
    val previewColor = when {
        snapshot.previewTarget <= 0.01 -> blendColor(previewBaseColor, Color(0xFFD97A72), 0.62f)
        snapshot.previewTarget < 50.0 -> blendColor(previewBaseColor, Color(0xFFD4B45F), 0.68f)
        snapshot.previewTarget < 90.0 -> blendColor(previewBaseColor, Color(0xFF69A6C7), 0.62f)
        else -> blendColor(previewBaseColor, Color(0xFF69B88B), 0.62f)
    }
    val officialHeadline = targetHeadline("OFFICIAL 다음 목표", snapshot.officialTarget)
    val previewHeadline = if (snapshot.previewDate != null) targetHeadline("PREVIEW ${snapshot.previewDate.takeLast(5)}", snapshot.previewTarget)
        else TargetHeadline("PREVIEW", if ("SPLIT SYNC" in snapshot.statusMessage) "SPLIT SYNC" else "—")
    val statusColor = if (snapshot.stale) Color(0xFFFF453A) else Color(0xFFB0B0B5)
    val indicators = snapshot.indicators
    val metricNormal = Color(0xFFB0B0B5)

    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(Color(0xFF1C1C1E))
            .cornerRadius(28.dp)
            .padding(horizontal = (16 * factor).dp, vertical = (8 * factor).dp),
    ) {
        Column(modifier = GlanceModifier.fillMaxSize()) {
            Text(
                "153333bdb19b · ${snapshot.officialDate}${if (snapshot.stale) " · STALE" else ""}",
                style = TextStyle(
                    color = ColorProvider(statusColor),
                    fontSize = (12f * factor).sp,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Spacer(GlanceModifier.height((2 * factor).dp))

            Row(modifier = GlanceModifier.fillMaxWidth().height(topHeight.dp)) {
                if (chart != null) {
                    Image(
                        provider = ImageProvider(chart),
                        contentDescription = "TQQQ and SMA130 chart",
                        contentScale = ContentScale.FillBounds,
                        modifier = GlanceModifier.defaultWeight().fillMaxHeight(),
                    )
                } else {
                    Spacer(GlanceModifier.defaultWeight())
                }

                Spacer(GlanceModifier.width((9 * factor).dp))

                Column(
                    modifier = GlanceModifier.width(rightWidth.dp).fillMaxHeight(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        officialHeadline.label,
                        style = TextStyle(
                            color = ColorProvider(officialColor),
                            fontSize = (10.4f * factor).sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Text(
                        officialHeadline.value,
                        style = TextStyle(
                            color = ColorProvider(officialColor),
                            fontSize = (14.0f * factor).sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Spacer(GlanceModifier.height((2 * factor).dp))
                    Text(
                        previewHeadline.label,
                        style = TextStyle(
                            color = ColorProvider(previewColor),
                            fontSize = (9.8f * factor).sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    Text(
                        previewHeadline.value,
                        style = TextStyle(
                            color = ColorProvider(previewColor),
                            fontSize = (11.8f * factor).sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }

            Spacer(GlanceModifier.height((7 * footerFactor).dp))

            // Keep the footer nested so both outer and inner Glance containers stay
            // well below the 10-direct-child app-widget limit.
            Column(modifier = GlanceModifier.fillMaxWidth()) {
                Text(
                    "${snapshot.holdings} · ${snapshot.execution}",
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .padding(bottom = (0.9f * footerFactor).dp),
                    style = TextStyle(
                        color = ColorProvider(Color(0xFFB8B8BD)),
                        fontSize = (8.8f * footerFactor).sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )

                Row(
                    modifier = GlanceModifier.fillMaxWidth().padding(bottom = (0.9f * footerFactor).dp),
                ) {
                    Text(
                        "TQQQ ${money(snapshot.tqqqClose)} · SMA130 ${snapshot.tqqqSma130?.let(::money) ?: "-"} · ",
                        style = TextStyle(color = ColorProvider(Color.White),
                            fontSize = (9.4f * footerFactor).sp, fontWeight = FontWeight.Bold),
                    )
                    Text(
                        "Disp ${formatDisp(snapshot.tqqqSma130Ratio)}",
                        style = TextStyle(
                            color = ColorProvider(if (indicators?.dispBlocked == true) Color(0xFFFF9F0A) else Color.White),
                            fontSize = (9.4f * footerFactor).sp, fontWeight = FontWeight.Bold),
                    )
                }

                Text(
                    "1Y ${formatReturn(snapshot.trailingReturn1y)} · 6M ${formatReturn(snapshot.trailingReturn6m)} · 3M ${formatReturn(snapshot.trailingReturn3m)}",
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .padding(bottom = (0.9f * footerFactor).dp),
                    style = TextStyle(
                        color = ColorProvider(Color.White),
                        fontSize = (9.4f * footerFactor).sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )

                if (indicators != null) {
                    MetricRow(indicators.primary, metricNormal, 8.8f * footerFactor)
                    MetricRow(indicators.gates, metricNormal, 8.6f * footerFactor)
                } else {
                    // Older display snapshots carry no individual risk flags.
                    Text("${snapshot.volatility} · R4 ${snapshot.gate} · CT1 ${snapshot.ctStatus}",
                        style = TextStyle(color = ColorProvider(statusColor),
                            fontSize = (8.8f * footerFactor).sp, fontWeight = FontWeight.Bold))
                }

                val runner = "Runner ${runnerStatusLabel(snapshot.runnerStatus)} · ${releaseStatusLabel(snapshot.releaseStatus)}"
                val remainder = "Contra ${onOff(snapshot.contrarianActive)}" +
                    (if (indicators == null) " · Hard ${onOff(snapshot.hardRisk)}" else "") +
                    " · ${compactReason(snapshot.reason)}"
                MetricRow(listOf(
                    IndicatorLabel(runner, if (indicators?.runnerBlocked == true) IndicatorTone.BLOCKED else IndicatorTone.NORMAL),
                    IndicatorLabel(remainder),
                ), metricNormal, 8.6f * footerFactor, bold = false)
                if (indicators?.otherBlocks?.isNotEmpty() == true) {
                    Text(indicators.otherBlocks.joinToString(" · ") { it.text },
                        modifier = GlanceModifier.fillMaxWidth(),
                        style = TextStyle(color = ColorProvider(Color(0xFFFF9F0A)),
                            fontSize = (8.6f * footerFactor).sp, fontWeight = FontWeight.Bold))
                }
                if (snapshot.previewDate != null) Text(
                    snapshot.statusMessage.substringAfterLast("\n"),
                    style = TextStyle(color = ColorProvider(statusColor), fontSize = (8.6f * footerFactor).sp),
                )
                val wake = if (refreshDiagnostics.lastTriggerSource == AutoRefreshScheduler.TRIGGER_EXACT_ALARM) {
                    shortTime(refreshDiagnostics.lastAlarmFiredAtMillis)
                } else {
                    "-"
                }
                Text(
                    "Plan ${shortTime(refreshDiagnostics.nextPlannedAtMillis)} · Wake $wake · Work ${shortTime(refreshDiagnostics.lastWorkerStartAtMillis)} · ${refreshDiagnostics.lastWorkKind.ifBlank { "-" }}/${refreshDiagnostics.schedulerMode.ifBlank { "-" }}",
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .padding(bottom = (0.5f * footerFactor).dp),
                    style = TextStyle(
                        color = ColorProvider(Color(0xFF8E8E93)),
                        fontSize = (7.8f * footerFactor).sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )

                Text(
                    "Data ${shortTime(refreshDiagnostics.lastNetworkFetchAtMillis)} · Calc ${shortTime(refreshDiagnostics.lastCalcCompleteAtMillis)} · UI ${shortTime(refreshDiagnostics.lastWidgetUpdateAtMillis)} · Exact ${if (refreshDiagnostics.exactAlarmAllowed) "Y" else "N"} · Δ ${wakeDrift(refreshDiagnostics)}",
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .padding(end = (22 * footerFactor).dp),
                    style = TextStyle(
                        color = ColorProvider(Color(0xFF8E8E93)),
                        fontSize = (7.8f * footerFactor).sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }

        Box(
            modifier = GlanceModifier.fillMaxSize(),
            contentAlignment = Alignment.BottomEnd,
        ) {
            Image(
                provider = ImageProvider(R.drawable.ic_refresh),
                contentDescription = "Refresh 153333",
                modifier = GlanceModifier
                    .size((12 * factor).dp)
                    .clickable(actionRunCallback<RefreshSoftRunner17dCallback>()),
            )
        }
    }
}

@SuppressLint("RestrictedApi")
@Composable
private fun ErrorContent(error: String?, attempt: Long) {
    val prompt = refreshPrompt(error)
    Box(
        modifier = GlanceModifier.fillMaxSize()
            .background(Color(0xFF1C1C1E))
            .clickable(actionRunCallback<RefreshSoftRunner17dCallback>()),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(prompt.title, style = TextStyle(color = ColorProvider(Color.White), fontSize = 15.sp))
            Text(prompt.message, style = TextStyle(color = ColorProvider(
                if (error != null) Color(0xFFFF7268) else Color.LightGray), fontSize = 11.sp))
            if (attempt > 0) {
                Text("최근 오류 ${shortTime(attempt)}", style = TextStyle(color = ColorProvider(Color.LightGray), fontSize = 10.sp))
            }
            Text(prompt.action, style = TextStyle(color = ColorProvider(Color(0xFF75BDFF)), fontSize = 12.sp))
        }
    }
}

internal data class RefreshPrompt(val title: String, val message: String, val action: String)

internal fun refreshPrompt(error: String?) = when {
    error != null -> RefreshPrompt("153333 · 갱신 실패", error.take(150), "눌러서 다시 시도")
    else -> RefreshPrompt("153333 · 첫 갱신 대기", "네트워크 연결과 시세를 확인 중입니다", "눌러서 다시 시도")
}

private fun targetHeadline(prefix: String, target: Double): TargetHeadline {
    val label = Dd4d76Notifier.ratioLabel(target)
    return when {
        label.startsWith("TQQQ ") -> TargetHeadline(prefix, label.removePrefix("TQQQ "))
        label == "CASH" -> TargetHeadline(prefix, "CASH")
        else -> TargetHeadline(prefix, label)
    }
}

private fun compactReason(reason: String): String = when (reason) {
    "HOLD" -> "HOLD"
    "BASE_TARGET_CHANGE" -> "BASE CHANGE"
    "BASE_TRIGGER_CONFIRMING" -> "RUNNER CONFIRM"
    "BASE_TRIGGER_COMPLETE" -> "RUNNER ON"
    "BASE_HARD_RISK_TERMINATION" -> "HARD EXIT"
    "BASE_ANCHOR_MUTATION_COMPLETE" -> "RELEASE DONE"
    "CONTRARIAN_ENTER" -> "CONTRA ENTER"
    "CONTRARIAN_ACTIVE_HOLD" -> "CONTRA HOLD"
    "CONTRARIAN_PANIC_OVERRIDE_ACTIVE" -> "PANIC OVERRIDE"
    else -> reason.replace('_', ' ').take(18)
}

private fun runnerStatusLabel(status: String): String = when (status) {
    "ACTIVE" -> "15% ON"
    "TRIGGER_CONFIRMING" -> "CONFIRM"
    else -> "OFF"
}

private fun releaseStatusLabel(status: String): String = when (status) {
    "PENDING" -> "PENDING"
    else -> "NONE"
}

private fun formatReturn(value: Double?): String = when {
    value == null || !value.isFinite() -> "-"
    else -> String.format(Locale.US, "%+.1f%%", value)
}

private fun formatDisp(value: Double?): String = when {
    value == null || !value.isFinite() -> "-"
    else -> String.format(Locale.US, "%.1f%%", value * 100)
}

@Composable
private fun MetricRow(labels: List<IndicatorLabel>, normal: Color, fontSize: Float, bold: Boolean = true) {
    Row(modifier = GlanceModifier.fillMaxWidth()) {
        labels.forEachIndexed { i, label ->
            val color = when (label.tone) {
                IndicatorTone.RISK -> Color(0xFFFF453A)
                IndicatorTone.BLOCKED -> Color(0xFFFF9F0A)
                IndicatorTone.NORMAL -> normal
            }
            Text(label.text + if (i < labels.lastIndex) " · " else "",
                style = TextStyle(color = ColorProvider(color), fontSize = fontSize.sp,
                    fontWeight = if (bold || label.tone != IndicatorTone.NORMAL) FontWeight.Bold else FontWeight.Normal))
        }
    }
}

private fun shortTime(value: Long): String = when {
    value <= 0L -> "-"
    else -> SimpleDateFormat("HH:mm", Locale.getDefault()).apply {
        timeZone = java.util.TimeZone.getTimeZone("Asia/Seoul")
    }.format(Date(value))
}

private fun wakeDrift(value: RefreshDiagnostics): String {
    if (value.lastTriggerSource != AutoRefreshScheduler.TRIGGER_EXACT_ALARM) return "-"
    if (value.lastAlarmPlannedAtMillis <= 0L || value.lastAlarmFiredAtMillis <= 0L) return "-"
    val minutes = (value.lastAlarmFiredAtMillis - value.lastAlarmPlannedAtMillis) / 60_000.0
    return String.format(Locale.US, "%+.1fm", minutes)
}

private fun money(value: Double): String = String.format(Locale.US, "\$%.2f", value)
private fun onOff(value: Boolean): String = if (value) "ON" else "OFF"

private fun blendColor(from: Color, to: Color, amount: Float): Color {
    val t = amount.coerceIn(0f, 1f)
    return Color(
        red = from.red + (to.red - from.red) * t,
        green = from.green + (to.green - from.green) * t,
        blue = from.blue + (to.blue - from.blue) * t,
        alpha = from.alpha + (to.alpha - from.alpha) * t,
    )
}

private fun targetColor(target: Double): Color = when {
    target <= 0.01 -> Color(0xFFFF453A)
    target < 50.0 -> Color(0xFFFFA400)
    target < 90.0 -> Color(0xFF0A84FF)
    else -> Color(0xFF30D158)
}
