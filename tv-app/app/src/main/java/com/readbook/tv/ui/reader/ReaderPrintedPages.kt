package com.readbook.tv.ui.reader

internal data class ReaderPrintPosition(val page: Int, val part: Int)

/** Each screen starts on a printed page. Repeated entries are continuations of that page. */
internal class ReaderPrintedPages(private val starts: List<Int>) {
    fun positionAt(screen: Int): ReaderPrintPosition? {
        val page = starts.getOrNull(screen) ?: return null
        return ReaderPrintPosition(page, screen - starts.indexOf(page))
    }

    fun screenFor(position: ReaderPrintPosition?): Int? {
        if (position == null || position.page < 0 || starts.isEmpty()) return null
        val last = starts.indexOfLast { it <= position.page }.coerceAtLeast(0)
        val first = starts.indexOf(starts[last])
        return (first + position.part.coerceAtLeast(0)).coerceAtMost(last)
    }
}
