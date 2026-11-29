package com.readbook.tv.ui.reader

import kotlin.math.roundToInt

object ReaderImageSize {
    fun fit(
        sourceWidth: Int?,
        sourceHeight: Int?,
        viewportWidth: Int,
        viewportHeight: Int,
        widthPercent: Float? = null,
    ): Pair<Int, Int> {
        val maxWidth = viewportWidth.coerceAtLeast(1)
        val maxHeight = (viewportHeight * 0.9).roundToInt().coerceAtLeast(1)
        val fraction = (widthPercent?.takeIf { it.isFinite() } ?: 95f).coerceIn(20f, 100f) / 100.0
        val preferredWidth = (maxWidth * fraction).coerceAtLeast(1.0)
        val aspectRatio = if (sourceWidth != null && sourceHeight != null && sourceWidth > 0 && sourceHeight > 0) {
            sourceWidth.toDouble() / sourceHeight
        } else {
            1.0 / 0.68
        }
        val width = minOf(preferredWidth, maxHeight * aspectRatio)
        return width.roundToInt().coerceIn(1, maxWidth) to
            (width / aspectRatio).roundToInt().coerceIn(1, maxHeight)
    }
}
