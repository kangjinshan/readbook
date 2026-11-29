package com.readbook.tv.ui.reader

import org.junit.Assert.*
import org.junit.Test

class ReaderImageSizeTest {
    @Test fun `portrait book illustration fits completely on a landscape television`() {
        val (width, height) = ReaderImageSize.fit(504, 700, 1920, 1070)
        assertEquals(963, height)
        assertEquals(504.0 / 700, width.toDouble() / height, 0.002)
        assertTrue(width < 1920 && height < 1070)
    }

    @Test fun `wide illustration keeps aspect ratio and requested width`() {
        val (width, height) = ReaderImageSize.fit(2000, 400, 1920, 1070, 50f)
        assertEquals(960, width)
        assertEquals(192, height)
    }

    @Test fun `unknown dimensions and invalid metadata cannot exceed the screen`() {
        for ((w, h) in listOf(null to null, 0 to -1, 1 to 100000)) {
            for (viewport in listOf(1920 to 1070, 1 to 1)) {
                val (width, height) = ReaderImageSize.fit(w, h, viewport.first, viewport.second, Float.NaN)
                assertTrue(width in 1..viewport.first)
                assertTrue(height in 1..viewport.second)
            }
        }
    }
}
