package com.readbook.tv.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingStateRepairTest {

    @Test
    fun `clears daily limit only after its server recheck deadline`() {
        assertTrue(
            ReadingStateRepair.shouldClearStaleDailyLimit(
                state = ReadingGateState.PolicyBlocked(
                    reason = LockReason.DAILY_LIMIT_EXCEEDED,
                    message = "今日阅读时长已达上限",
                    recheckAtEpochMillis = 1L
                ),
                nowEpochMillis = 2L
            )
        )
    }

    @Test
    fun `keeps same day server daily limit regardless of local reading counter`() {
        assertFalse(
            ReadingStateRepair.shouldClearStaleDailyLimit(
                state = ReadingGateState.PolicyBlocked(
                    reason = LockReason.DAILY_LIMIT_EXCEEDED,
                    message = "今日阅读时长已达上限",
                    recheckAtEpochMillis = 200L
                ),
                nowEpochMillis = 100L
            )
        )
    }

    @Test
    fun `ignores non daily limit states`() {
        assertFalse(
            ReadingStateRepair.shouldClearStaleDailyLimit(
                state = ReadingGateState.PolicyBlocked(
                    reason = LockReason.FORBIDDEN_TIME,
                    message = "当前为禁止阅读时段",
                    recheckAtEpochMillis = 1L
                ),
                nowEpochMillis = 2L
            )
        )
    }

    @Test
    fun `unknown server deadline cannot be cleared from local counters`() {
        assertFalse(ReadingStateRepair.shouldClearStaleDailyLimit(
            ReadingGateState.PolicyBlocked(LockReason.DAILY_LIMIT_EXCEEDED, "今日阅读时长已达上限", null),
            nowEpochMillis = 100L
        ))
    }
}
