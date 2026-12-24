package com.fortq.wittq

import android.content.Context
import android.util.Log
import androidx.glance.appwidget.updateAll
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.util.concurrent.TimeUnit

class StockUpdateWorker(
    private val context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = marketSyncMutex.withLock {
        val workKind = inputData.getString(AutoRefreshScheduler.KEY_WORK_KIND)
            ?: AutoRefreshScheduler.WORK_KIND_MANUAL
        val triggerSource = inputData.getString(AutoRefreshScheduler.KEY_TRIGGER_SOURCE)
            ?: when (workKind) {
                AutoRefreshScheduler.WORK_KIND_REPAIR -> AutoRefreshScheduler.TRIGGER_REPAIR
                AutoRefreshScheduler.WORK_KIND_AUTO -> AutoRefreshScheduler.TRIGGER_WORK_FALLBACK
                else -> AutoRefreshScheduler.TRIGGER_MANUAL
            }
        AutoRefreshScheduler.recordWorkerStart(context, workKind, triggerSource)
        var autoSuccessorScheduled = false

        try {
            val loaded = Dd4d76DataSource.load(context, receivedAt = System::currentTimeMillis) { official ->
                Dd4d76SnapshotStore.save(context, official)
                Dd4d76Notifier.process(context, official)
                StockWidget().updateAll(context)
            }
            YahooBackoff.syncCompleted(context)
            val cooldown = YahooBackoff.remaining(context) > 0
            if (cooldown || loaded.finalPending) {
                if (workKind != AutoRefreshScheduler.WORK_KIND_REPAIR) scheduleRepairRetry(context)
            } else if (workKind != AutoRefreshScheduler.WORK_KIND_REPAIR) {
                WorkManager.getInstance(context).cancelUniqueWork(REPAIR_WORK_NAME)
            }
            AutoRefreshScheduler.recordCalcComplete(context)
            Dd4d76SnapshotStore.save(context, loaded)
            Dd4d76Notifier.process(context, loaded)

            if (workKind == AutoRefreshScheduler.WORK_KIND_AUTO) {
                val todayNy = LocalDate.now(MarketRefreshSchedule.newYorkZone)
                AutoRefreshScheduler.scheduleStock(
                    context = context,
                    append = true,
                    closeFinalized = loaded.officialDate == todayNy,
                )
                autoSuccessorScheduled = true
            }

            // Record before updateAll so this render can display the current UI
            // refresh request time rather than the previous cycle's value.
            AutoRefreshScheduler.recordWidgetUpdate(context)
            StockWidget().updateAll(context)
            AGTQWidget().updateAll(context)
            SnowWidget().updateAll(context)
            if ((cooldown || loaded.finalPending) && workKind == AutoRefreshScheduler.WORK_KIND_REPAIR) Result.retry() else Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val primary = e.message
                ?: StockApiEngine.getLastError(context)
                ?: "shared market refresh failed"
            val yahoo = StockApiEngine.getLastError(context)
            val diagnostic = marketDiagnostics(context)
            val detail = buildString {
                append(primary)
                if (!yahoo.isNullOrBlank() && yahoo != primary) {
                    append(" | ")
                    append(yahoo)
                }
                append(" | ")
                append(diagnostic)
            }.take(180)

            Dd4d76SnapshotStore.setError(context, detail)
            Log.e("WITTQ_WORKER", "Shared market refresh failed: $detail", e)

            if (workKind == AutoRefreshScheduler.WORK_KIND_AUTO && !autoSuccessorScheduled) {
                AutoRefreshScheduler.scheduleStock(
                    context = context,
                    append = true,
                    closeFinalized = false,
                )
                autoSuccessorScheduled = true
            }

            val repairing = workKind == AutoRefreshScheduler.WORK_KIND_REPAIR
            val now = java.time.ZonedDateTime.now(UsSessions.zone)
            val atClose = workKind == AutoRefreshScheduler.WORK_KIND_AUTO &&
                UsSessions.isSession(now.toLocalDate()) && now.toLocalTime().let {
                    val close = UsSessions.close(now.toLocalDate())
                    it >= close && it < close.plusMinutes(15)
                }
            // The automatic one-minute close slot already owns this retry.
            if (!repairing && (!atClose || e is YahooThrottled)) scheduleRepairRetry(context)
            AutoRefreshScheduler.recordWidgetUpdate(context)
            StockWidget().updateAll(context)
            AGTQWidget().updateAll(context)
            SnowWidget().updateAll(context)
            // Retry this WorkSpec in place. KEEP alone would swallow a repair's own successor.
            if (repairing) Result.retry() else Result.success()
        }
    }

    private fun marketDiagnostics(context: Context): String {
        val store = SoftRunner17dHistoryStore.get(context)
        return listOf(
            "TQ" to "TQQQ",
            "Q" to "QQQ",
            "S" to "SPY",
            "V" to "^VIX",
        ).joinToString(" ") { (label, symbol) ->
            val stats = store.stats(symbol)
            val cadence = if (store.hasDailyCadence(symbol)) "d" else "x"
            val canonical = if (store.isBootstrapComplete(symbol)) "✓" else "!"
            "$label=${stats.rowCount}$cadence$canonical"
        }
    }

    companion object {
        internal const val REPAIR_WORK_NAME = "stock_canonical_repair_retry_v5"
        private val marketSyncMutex = Mutex()

        internal fun scheduleRepairRetry(context: Context): Operation {
            val delay = maxOf(YahooBackoff.baseDelay, YahooBackoff.remaining(context))
            val request = OneTimeWorkRequestBuilder<StockUpdateWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, YahooBackoff.baseDelay, TimeUnit.MILLISECONDS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setInputData(
                    workDataOf(
                        AutoRefreshScheduler.KEY_WORK_KIND to AutoRefreshScheduler.WORK_KIND_REPAIR,
                        AutoRefreshScheduler.KEY_TRIGGER_SOURCE to AutoRefreshScheduler.TRIGGER_REPAIR,
                    )
                )
                .build()

            return WorkManager.getInstance(context).enqueueUniqueWork(
                REPAIR_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun enqueue(context: Context) {
            AutoRefreshScheduler.scheduleStock(context, append = false)
        }
    }
}
