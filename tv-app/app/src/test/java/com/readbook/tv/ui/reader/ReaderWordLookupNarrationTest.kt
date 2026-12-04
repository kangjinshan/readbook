package com.readbook.tv.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderWordLookupNarrationTest {

    @Test
    fun `holds narration during word selection or definition popup`() {
        assertFalse(ReaderWordLookupNarration.shouldHoldNarration(selectingWords = false, lookupPopupVisible = false))
        assertTrue(ReaderWordLookupNarration.shouldHoldNarration(selectingWords = true, lookupPopupVisible = false))
        assertTrue(ReaderWordLookupNarration.shouldHoldNarration(selectingWords = false, lookupPopupVisible = true))
        assertTrue(ReaderWordLookupNarration.shouldHoldNarration(selectingWords = true, lookupPopupVisible = true))
        assertTrue(ReaderWordLookupNarration.shouldHoldNarration(selectingWords = false, lookupPopupVisible = false, homeConfirmVisible = true))
    }

    @Test
    fun `resumes narration only when both word selection and lookup popup have exited`() {
        // Closing popup while still selecting words keeps narration paused.
        assertFalse(
            ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = true,
                selectingWords = true,
                lookupPopupVisible = false,
                allowResume = true
            )
        )
        // Exiting word selection resumes narration.
        assertTrue(
            ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = true,
                selectingWords = false,
                lookupPopupVisible = false,
                allowResume = true
            )
        )
        // Page turns explicitly suppress resume.
        assertFalse(
            ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = true,
                selectingWords = false,
                lookupPopupVisible = false,
                allowResume = false
            )
        )
        // No-op stop/dismiss when not active does not trigger resume.
        assertFalse(
            ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = false,
                selectingWords = false,
                lookupPopupVisible = false,
                allowResume = true
            )
        )
        // Canceling home confirm during word selection keeps narration paused.
        assertFalse(
            ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = true,
                selectingWords = true,
                lookupPopupVisible = false,
                allowResume = true,
                homeConfirmVisible = false
            )
        )
        // Canceling home confirm during normal reading resumes narration.
        assertTrue(
            ReaderWordLookupNarration.shouldResumeAfterExit(
                wasActive = true,
                selectingWords = false,
                lookupPopupVisible = false,
                allowResume = true,
                homeConfirmVisible = false
            )
        )
    }

    @Test
    fun `preserves resume position across repeated pauses and completed pages`() {
        val range = NarrationRange(startMs = 10_000L, endMs = 25_000L)

        // Pausing active playback captures clamped current position.
        assertEquals(
            15_200L,
            ReaderWordLookupNarration.nextResumePositionMs(
                range = range,
                currentPositionMs = 15_200L,
                existingResumeMs = null,
                isActivelyRunning = true,
                isComplete = false
            )
        )

        // Second pause while already paused (e.g. opening popup after entering selection) keeps saved position.
        assertEquals(
            15_200L,
            ReaderWordLookupNarration.nextResumePositionMs(
                range = range,
                currentPositionMs = -1L,
                existingResumeMs = 15_200L,
                isActivelyRunning = false,
                isComplete = false
            )
        )

        // Completed page stays at range.endMs so exiting lookup does not replay from the start.
        assertEquals(
            25_000L,
            ReaderWordLookupNarration.nextResumePositionMs(
                range = range,
                currentPositionMs = 10_000L,
                existingResumeMs = null,
                isActivelyRunning = false,
                isComplete = true
            )
        )

        // Missing or uninitialized player position falls back to range start.
        assertEquals(
            10_000L,
            ReaderWordLookupNarration.nextResumePositionMs(
                range = range,
                currentPositionMs = -1L,
                existingResumeMs = null,
                isActivelyRunning = true,
                isComplete = false
            )
        )
    }
}
