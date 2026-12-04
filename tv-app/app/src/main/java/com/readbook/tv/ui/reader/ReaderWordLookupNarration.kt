package com.readbook.tv.ui.reader

/**
 * 查词（选词光标、释义浮窗）及返回桌面确认弹窗与随页朗读之间的暂停/续播状态规则。
 */
object ReaderWordLookupNarration {
    fun shouldHoldNarration(
        selectingWords: Boolean,
        lookupPopupVisible: Boolean,
        homeConfirmVisible: Boolean = false
    ): Boolean = selectingWords || lookupPopupVisible || homeConfirmVisible

    fun shouldResumeAfterExit(
        wasActive: Boolean,
        selectingWords: Boolean,
        lookupPopupVisible: Boolean,
        allowResume: Boolean,
        homeConfirmVisible: Boolean = false
    ): Boolean = allowResume && wasActive && !shouldHoldNarration(
        selectingWords = selectingWords,
        lookupPopupVisible = lookupPopupVisible,
        homeConfirmVisible = homeConfirmVisible
    )

    fun nextResumePositionMs(
        range: NarrationRange,
        currentPositionMs: Long?,
        existingResumeMs: Long?,
        isActivelyRunning: Boolean,
        isComplete: Boolean
    ): Long {
        if (isComplete) return range.endMs
        if (!isActivelyRunning && existingResumeMs != null) {
            return existingResumeMs.coerceIn(range.startMs, range.endMs)
        }
        val position = currentPositionMs?.takeIf { it >= 0L } ?: range.startMs
        return position.coerceIn(range.startMs, range.endMs)
    }
}
