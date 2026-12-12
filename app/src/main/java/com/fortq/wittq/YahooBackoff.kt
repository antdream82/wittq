package com.fortq.wittq

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

internal class YahooThrottled : IllegalStateException("Yahoo HTTP 429 · 시세 재시도 대기")

/** One durable cooldown for the history worker and secondary widget requests. */
internal object YahooBackoff {
    private const val UNTIL = "until"
    private const val FAILURES = "failures"
    private val network = Mutex()
    val baseDelay = TimeUnit.MINUTES.toMillis(5)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("YahooBackoff", Context.MODE_PRIVATE)

    internal fun delayMillis(header: String?, failures: Int, now: Long): Long {
        val backoff = baseDelay shl failures.coerceIn(0, 6)
        val value = header?.trim() ?: return backoff
        val requested = value.toLongOrNull()?.takeIf { it >= 0 }?.let(TimeUnit.SECONDS::toMillis)
            ?: runCatching {
                ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli() - now
            }.getOrNull() ?: 0L
        return maxOf(backoff, requested).coerceAtMost(Long.MAX_VALUE - now)
    }

    fun remaining(context: Context, now: Long = System.currentTimeMillis()) =
        (prefs(context).getLong(UNTIL, 0L) - now).coerceAtLeast(0L)

    suspend fun <T> request(context: Context, fetch: suspend () -> T): T = network.withLock {
        if (remaining(context) > 0) throw YahooThrottled()
        try {
            fetch()
        } catch (e: HttpException) {
            if (e.code() != 429) throw e
            val prefs = prefs(context)
            val failures = prefs.getInt(FAILURES, 0)
            val now = System.currentTimeMillis()
            val wait = delayMillis(e.response()?.headers()?.get("Retry-After"), failures, now)
            check(prefs.edit().putLong(UNTIL, now + wait)
                .putInt(FAILURES, minOf(6, failures + 1)).commit())
            throw YahooThrottled()
        }
    }

    // A successful first symbol must not reset a series of failures on later symbols.
    suspend fun syncCompleted(context: Context) = network.withLock {
        if (remaining(context) == 0L) prefs(context).edit().clear().apply()
    }
}
