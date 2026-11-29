package com.readbook.tv.service

object ReadingStateRepair {
    fun shouldClearStaleDailyLimit(
        state: ReadingGateState,
        nowEpochMillis: Long
    ): Boolean {
        if (state !is ReadingGateState.PolicyBlocked || state.reason != LockReason.DAILY_LIMIT_EXCEEDED) {
            return false
        }

        // Local counters cover this device only. They cannot overturn a server
        // denial that accounts for all devices and sessions on the same day.
        val recheckAt = state.recheckAtEpochMillis ?: return false
        return recheckAt <= nowEpochMillis
    }
}
