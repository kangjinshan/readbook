package com.readbook.tv.ui.shelf

import com.readbook.tv.data.model.Book
import com.readbook.tv.data.model.ReadingProgress

/**
 * 书架展示模型
 */
data class ShelfBookItem(
    val book: Book,
    val progress: ReadingProgress?
) {
    val currentPage: Int
        get() = progress?.currentPage?.coerceIn(1, book.totalPages.coerceAtLeast(1)) ?: 1

    val progressPercent: Int
        get() {
            if (!hasProgress || book.totalPages <= 0) return 0
            val rawPercent = ((currentPage * 100f) / book.totalPages).toInt().coerceIn(0, 100)
            return rawPercent.coerceAtLeast(1)
        }

    val hasProgress: Boolean
        get() = progress != null && (progress.lastReadAt > 0 || progress.currentPage > 1)
}
