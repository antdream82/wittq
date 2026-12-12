package com.fortq.wittq

import org.junit.Assert.*
import org.junit.Test

class Dd4d76UpgradeTest {

    @Test fun pendingIsDistinctFromNetworkFailure() {
        val pending = refreshPrompt(null)
        val failed = refreshPrompt("종목별 확정일 불일치")
        assertNotEquals(pending.title, failed.title)
        assertEquals("종목별 확정일 불일치", failed.message)
        assertTrue(failed.action.contains("다시 시도"))
    }
}
