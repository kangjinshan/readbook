package com.readbook.tv.ui.reader

import org.junit.Assert.*
import org.junit.Test

class ReaderWordsTest {
    @Test fun phrasesAreSingleStopsInBothDirectionsWithExactSourceOffsets() {
        val phrases = ReaderPhrases(sequenceOf("stood in", "in front", "in front of", "ice cream", "took off"))
        val text = "📚 stood in front\u00a0of ICE cream. Took off! ice, cream. in\n\nfront of"
        val ranges = phrases.selectionRanges(text)
        val expected = listOf("stood", "in front\u00a0of", "ICE cream", "Took off", "ice", "cream", "in", "front", "of")
        assertEquals(expected, ranges.map { text.substring(it) })
        assertEquals(expected.reversed(), ranges.reversed().map { text.substring(it) })
        val selected = ReaderWords.selection(text, ranges[1])
        assertTrue(ReaderWords.validTerm(selected.word))
        assertEquals("in front of", ReaderWords.display(selected.word))
        assertEquals(selected.word, selected.context.substring(selected.selectionStart, selected.selectionStart + selected.word.length))
    }

    @Test fun punctuationNamesAndContractionsPreserveOriginalCase() {
        val text = "Harry’s well-known dog can't fly. 中文"
        assertEquals(listOf("Harry’s", "well-known", "dog", "can't", "fly"),
            ReaderWords.ranges(text).map { text.substring(it) })
        assertNull(ReaderWords.at(text, text.indexOf('.')))
        assertNull(ReaderWords.at(text, text.indexOf('中')))
    }

    @Test fun nativeBreaksBeforeAPhraseAndPreservesExplicitParagraphBoundaries() {
        val phrases = ReaderPhrases(sequenceOf("ice cream"))
        val text = "My ice cream melted."
        assertEquals(3, phrases.breakBeforePhrase(text, 0, text.indexOf("cream")))
        assertEquals(0, phrases.breakBeforePhrase("ice cream", 0, 4))
        assertEquals(text.length, phrases.breakBeforePhrase(text, 0, text.length))
        assertEquals(2, phrases.selectionRanges("ice\ncream").size)
        assertEquals(listOf(0..8), phrases.selectionRanges("ice\ncream", allowSourceNewline = true))
    }

    @Test fun boundedContextAlwaysPointsAtTheClickedOccurrence() {
        val text = "word ".repeat(70) + "Will said, ‘will you come?’ " + "end ".repeat(80)
        val offset = text.indexOf("will you")
        val selection = ReaderWords.at(text, offset)!!
        assertEquals("will", selection.word)
        assertTrue(selection.context.length <= 424)
        assertEquals(selection.word, selection.context.substring(selection.selectionStart,
            selection.selectionStart + selection.word.length))
    }

    @Test fun emojiOffsetsStayUtf16AndLongTokensAreIgnored() {
        val selected = ReaderWords.at("😀 apple", 3)!!
        assertEquals(3, selected.selectionStart)
        assertEquals("apple", selected.word)
        assertTrue(ReaderWords.ranges("a".repeat(65)).isEmpty())
    }
}
