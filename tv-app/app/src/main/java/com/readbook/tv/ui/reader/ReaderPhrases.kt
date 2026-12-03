package com.readbook.tv.ui.reader

/** A phrase is one cursor stop. Both native text and XHTML use this matcher. */
class ReaderPhrases(terms: Sequence<String>) {
    private class Node {
        val children = mutableMapOf<String, Node>()
        var terminal = false
    }

    private val root = Node()
    private val separator = Regex("[ \\t\\u00a0]*(?:\\r?\\n)?[ \\t\\u00a0]*")

    init {
        terms.filter { it.isNotBlank() }.forEach { term ->
            var node = root
            for (part in term.split(' ')) node = node.children.getOrPut(part) { Node() }
            node.terminal = true
        }
    }

    fun selectionRanges(text: String, allowSourceNewline: Boolean = false): List<IntRange> {
        val words = ReaderWords.ranges(text)
        val spellings = words.map { text.substring(it).lowercase().replace('’', '\'') }
        val candidates = Array(7) { mutableListOf<Int>() }
        for (start in words.indices) {
            var node = root.children[spellings[start]] ?: continue
            for (end in start + 1 until minOf(start + 6, words.size)) {
                if (words[end].last - words[start].first >= 64) break
                node = node.children[spellings[end]] ?: break
                val gap = text.substring(words[end - 1].last + 1, words[end].first)
                if (gap.isEmpty() || !separator.matches(gap) || (!allowSourceNewline && '\n' in gap)) break
                if (node.terminal) candidates[end - start + 1].add(start)
            }
        }

        // Resolve overlaps once in both directions. "stood in front of" prefers
        // "in front of" over "stood in", including when entering from the right.
        val sizes = IntArray(words.size) { 1 }
        for (size in 6 downTo 2) {
            for (start in candidates[size]) {
                if ((start until start + size).all { sizes[it] == 1 }) {
                    sizes.fill(0, start, start + size)
                    sizes[start] = size
                }
            }
        }
        val result = mutableListOf<IntRange>()
        var i = 0
        while (i < words.size) {
            val size = sizes[i]
            result.add(words[i].first..words[i + size - 1].last)
            i += size
        }
        return result
    }

    fun breakBeforePhrase(text: String, start: Int, cut: Int): Int {
        if (cut == text.length) return cut
        // Only a 64-character term can straddle the cut. Allow another full
        // term on either side for the overlap decision.
        val offset = maxOf(start, cut - 128)
        val window = text.substring(offset, minOf(text.length, cut + 128))
        val relative = cut - offset
        val crossing = selectionRanges(window).firstOrNull { range ->
            range.first < relative && relative <= range.last && range.any { window[it].isWhitespace() }
        }
        return crossing?.let { offset + it.first } ?: cut
    }
}
