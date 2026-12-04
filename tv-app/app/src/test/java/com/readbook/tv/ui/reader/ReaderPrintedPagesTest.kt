package com.readbook.tv.ui.reader

import org.junit.Assert.*
import org.junit.Test

class ReaderPrintedPagesTest {
    @Test fun changingTypeSizeKeepsThePrintedPageAcrossSpreadsAndContinuations() {
        val medium = ReaderPrintedPages(listOf(0, 2, 4, 5, 5, 6))
        val large = ReaderPrintedPages(listOf(0, 1, 2, 3, 4, 5, 5, 5, 6, 7))
        assertEquals(2, large.screenFor(medium.positionAt(1)))
        assertEquals(1, medium.screenFor(large.positionAt(3)))
        assertEquals(4, medium.screenFor(large.positionAt(7)))
        assertEquals(6, large.screenFor(medium.positionAt(4)))
        assertNull(ReaderPrintedPages(emptyList()).screenFor(large.positionAt(2)))
    }
}
