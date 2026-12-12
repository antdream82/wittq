package com.fortq.wittq

import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.HttpException
import java.time.Instant
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class YahooBackoffTest {
    @Test fun secondsHttpDateAndMalformedHeadersRespectExponentialFloor() {
        val now = Instant.parse("2026-09-22T20:00:00Z").toEpochMilli()
        fun delay(header: String?, count: Int = 0) = YahooBackoff.delayMillis(header, count, now)
        assertEquals(300_000L, delay(null))
        assertEquals(600_000L, delay("invalid", 1))
        assertEquals(1_200_000L, delay("20", 2))
        assertEquals(1_800_000L, delay("1800"))
        assertEquals(900_000L, delay("Tue, 22 Sep 2026 20:15:00 GMT"))
        assertEquals(300_000L, delay("Tue, 22 Sep 2026 19:00:00 GMT"))
        assertEquals(delay(null, 6), delay("0", 90))
    }

    private fun httpError(code: Int): HttpException {
        val response = okhttp3.Response.Builder()
            .request(Request.Builder().url("https://example.invalid/").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("error")
            .header("Retry-After", "1800").build()
        return HttpException(retrofit2.Response.error<Any>(ResponseBody.create(null, ""), response))
    }

    @Test fun throttlingGuardsEveryRequestAndOnlyOneRepairIsQueued() {
        val context: Context = RuntimeEnvironment.getApplication()
        if (!WorkManager.isInitialized()) WorkManager.initialize(context, Configuration.Builder().build())
        val manager = WorkManager.getInstance(context)
        var attempts = 0
        fun request(code: Int): Unit = runBlocking {
            YahooBackoff.request<Unit>(context) {
                attempts++
                throw httpError(code)
            }
        }
        assertThrows(HttpException::class.java) { request(503) }
        assertEquals(0L, YahooBackoff.remaining(context))
        assertThrows(YahooThrottled::class.java) { request(429) }
        repeat(3) {
            assertThrows(YahooThrottled::class.java) { request(429) }
            StockUpdateWorker.scheduleRepairRetry(context).result.get(10, TimeUnit.SECONDS)
        }
        assertEquals(2, attempts)
        assertTrue(YahooBackoff.remaining(context) in 1_790_000L..1_800_000L)
        val work = manager.getWorkInfosForUniqueWork(StockUpdateWorker.REPAIR_WORK_NAME)
            .get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        assertEquals(1, work.size)
        assertTrue(work.single().initialDelayMillis >= 1_790_000L)
    }
}
