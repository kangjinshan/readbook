package com.readbook.tv.ui.reader

import com.readbook.tv.data.api.*
import org.junit.Assert.*
import org.junit.Test

class ReaderNarrationTimelineTest {
    private val hash = "a".repeat(64)
    private val data = BookNarrationData(true, 1, 74, "api/tv/books/74/narration/audio/$hash", hash, 20000,
        listOf(NarrationChapter(10, "source", listOf(
            NarrationCue(0,1000,1500), NarrationCue(1,1600,2000), NarrationCue(2,2100,2600),
            NarrationCue(3,2600,2900), NarrationCue(4,3000,3500)), listOf(NarrationImageCue(0,5000,7000)))))

    @Test fun `spread uses source words from both pages and stops before the next page`() {
        val page=NarrationPage(listOf(NarrationKey(10,1),NarrationKey(10,2)), emptyList())
        assertEquals(NarrationRange(1520,2600),ReaderNarrationTimeline.range(data,page,mapOf(10 to "source")))
    }
    @Test fun `changed layout and unrecorded pages cannot play unrelated audio`() {
        val page=NarrationPage(listOf(NarrationKey(10,1)), emptyList())
        assertNull(ReaderNarrationTimeline.range(data,page,mapOf(10 to "different")))
        assertNull(ReaderNarrationTimeline.range(data,NarrationPage(emptyList(),emptyList()),mapOf(10 to "source")))
    }
    @Test fun `narrated illustration can supply its own interval`() {
        assertEquals(NarrationRange(4920,7120),ReaderNarrationTimeline.range(data,
            NarrationPage(emptyList(),listOf(NarrationKey(10,0))),mapOf(10 to "source")))
    }
    @Test fun `audio credentials are restricted to the exact book asset route`() {
        assertEquals("https://books.test/api/tv/books/74/narration/audio/$hash",ReaderNarrationTimeline.audioUrl("https://books.test/",74,data))
        for(url in listOf("https://other.test/$hash","//other.test/$hash","api/tv/books/75/narration/audio/$hash","../audio/$hash"))
            assertNull(ReaderNarrationTimeline.audioUrl("https://books.test/",74,data.copy(audioUrl=url)))
        assertNull(ReaderNarrationTimeline.audioUrl("https://books.test/",75,data))
    }

    @Test fun `page timeline resolves active sentence and word with gap bridging`() {
        val page = NarrationPage(
            words = listOf(NarrationKey(10, 0), NarrationKey(10, 1), NarrationKey(10, 2), NarrationKey(10, 3), NarrationKey(10, 4)),
            images = emptyList(),
            sentences = listOf(
                NarrationSentence(0, listOf(NarrationKey(10, 0), NarrationKey(10, 1))),
                NarrationSentence(1, listOf(NarrationKey(10, 2), NarrationKey(10, 3), NarrationKey(10, 4)))
            )
        )
        val timeline = ReaderNarrationTimeline.pageTimeline(data, page, mapOf(10 to "source"))!!
        assertEquals(2, timeline.sentences.size)
        assertEquals(1000L, timeline.sentences[0].startMs)
        assertEquals(2000L, timeline.sentences[0].endMs)
        assertEquals(2100L, timeline.sentences[1].startMs)
        assertEquals(3500L, timeline.sentences[1].endMs)

        assertEquals(
            NarrationHighlight(sentenceId = 0, words = listOf(NarrationKey(10, 0))),
            ReaderNarrationTimeline.highlightAt(timeline, 1100L, leadMs = 0L)
        )
        // Short inter-word gap holds the just-spoken word inside the active sentence.
        assertEquals(
            NarrationHighlight(sentenceId = 0, words = listOf(NarrationKey(10, 0))),
            ReaderNarrationTimeline.highlightAt(timeline, 1540L, leadMs = 0L)
        )
        // Within 35ms of the next word, transition smoothly to the next word.
        assertEquals(
            NarrationHighlight(sentenceId = 0, words = listOf(NarrationKey(10, 1))),
            ReaderNarrationTimeline.highlightAt(timeline, 1580L, leadMs = 0L)
        )
        // Second sentence and its words resolve cleanly.
        assertEquals(
            NarrationHighlight(sentenceId = 1, words = listOf(NarrationKey(10, 3))),
            ReaderNarrationTimeline.highlightAt(timeline, 2700L, leadMs = 0L)
        )
    }

    @Test fun `split drop cap shares timestamp and highlights together`() {
        val dropCapData = BookNarrationData(
            true, 1, 74, "api/tv/books/74/narration/audio/$hash", hash, 10000,
            listOf(
                NarrationChapter(
                    10, "source",
                    listOf(
                        NarrationCue(0, 1000, 1400),
                        NarrationCue(1, 1000, 1400),
                        NarrationCue(2, 1500, 1900)
                    ),
                    emptyList()
                )
            )
        )
        val page = NarrationPage(
            words = listOf(NarrationKey(10, 0), NarrationKey(10, 1), NarrationKey(10, 2)),
            images = emptyList(),
            sentences = listOf(NarrationSentence(0, listOf(NarrationKey(10, 0), NarrationKey(10, 1), NarrationKey(10, 2))))
        )
        val timeline = ReaderNarrationTimeline.pageTimeline(dropCapData, page, mapOf(10 to "source"))!!
        assertEquals(
            NarrationHighlight(sentenceId = 0, words = listOf(NarrationKey(10, 0), NarrationKey(10, 1))),
            ReaderNarrationTimeline.highlightAt(timeline, 1200L, leadMs = 0L)
        )
    }

    @Test fun `narrated image highlights when audio enters image cue`() {
        val page = NarrationPage(
            words = listOf(NarrationKey(10, 0)),
            images = listOf(NarrationKey(10, 0)),
            sentences = listOf(NarrationSentence(0, listOf(NarrationKey(10, 0))))
        )
        val timeline = ReaderNarrationTimeline.pageTimeline(data, page, mapOf(10 to "source"))!!
        assertEquals(
            NarrationHighlight(image = NarrationKey(10, 0)),
            ReaderNarrationTimeline.highlightAt(timeline, 5500L, leadMs = 0L)
        )
    }

    @Test fun `longer inter-sentence pause lingers briefly and pre-lights next sentence`() {
        val pausedData = BookNarrationData(
            true, 1, 74, "api/tv/books/74/narration/audio/$hash", hash, 10000,
            listOf(
                NarrationChapter(
                    10, "source",
                    listOf(
                        NarrationCue(0, 1000, 1500),
                        NarrationCue(1, 3000, 3500)
                    ),
                    emptyList()
                )
            )
        )
        val page = NarrationPage(
            words = listOf(NarrationKey(10, 0), NarrationKey(10, 1)),
            images = emptyList(),
            sentences = listOf(
                NarrationSentence(0, listOf(NarrationKey(10, 0))),
                NarrationSentence(1, listOf(NarrationKey(10, 1)))
            )
        )
        val timeline = ReaderNarrationTimeline.pageTimeline(pausedData, page, mapOf(10 to "source"))!!
        assertEquals(0, ReaderNarrationTimeline.highlightAt(timeline, 1700L, leadMs = 0L)?.sentenceId)
        assertNull(ReaderNarrationTimeline.highlightAt(timeline, 2200L, leadMs = 0L))
        assertEquals(1, ReaderNarrationTimeline.highlightAt(timeline, 2850L, leadMs = 0L)?.sentenceId)
    }

    @Test fun `selectionAnchorWord chooses most recently finished word during active playback`() {
        val page = NarrationPage(
            words = listOf(NarrationKey(10, 0), NarrationKey(10, 1), NarrationKey(10, 2), NarrationKey(10, 3), NarrationKey(10, 4)),
            images = emptyList(),
            sentences = listOf(
                NarrationSentence(0, listOf(NarrationKey(10, 0), NarrationKey(10, 1))),
                NarrationSentence(1, listOf(NarrationKey(10, 2), NarrationKey(10, 3), NarrationKey(10, 4)))
            )
        )
        val timeline = ReaderNarrationTimeline.pageTimeline(data, page, mapOf(10 to "source"))!!

        // Before the first word starts: no anchor (caller falls back to word 0).
        assertNull(ReaderNarrationTimeline.selectionAnchorWord(timeline, 950L))
        // While the very first word is still being spoken (none finished yet): fall back to word 0.
        assertEquals(
            NarrationWordSpan(0, listOf(NarrationKey(10, 0)), 1000L, 1500L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 1200L)
        )
        // In the gap right after word 0 finishes.
        assertEquals(
            NarrationWordSpan(0, listOf(NarrationKey(10, 0)), 1000L, 1500L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 1540L)
        )
        // Mid word 1: still anchors to word 0 because word 0 just finished.
        assertEquals(
            NarrationWordSpan(0, listOf(NarrationKey(10, 0)), 1000L, 1500L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 1800L)
        )
        // Exact end boundary of word 1.
        assertEquals(
            NarrationWordSpan(0, listOf(NarrationKey(10, 1)), 1600L, 2000L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 2000L)
        )
        // Just across sentence boundary into word 2 (sentence 1): anchors to word 1 (sentence 0).
        assertEquals(
            NarrationWordSpan(0, listOf(NarrationKey(10, 1)), 1600L, 2000L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 2350L)
        )
        // Mid word 3 right after word 2 ends at 2600ms.
        assertEquals(
            NarrationWordSpan(1, listOf(NarrationKey(10, 2)), 2100L, 2600L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 2650L)
        )
        // Just after last word ends.
        assertEquals(
            NarrationWordSpan(1, listOf(NarrationKey(10, 4)), 3000L, 3500L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 3550L)
        )
        // Out of range returns null.
        assertNull(ReaderNarrationTimeline.selectionAnchorWord(timeline, 5000L))
    }

    @Test fun `selectionAnchorWord preserves split drop cap keys`() {
        val dropCapData = BookNarrationData(
            true, 1, 74, "api/tv/books/74/narration/audio/$hash", hash, 10000,
            listOf(
                NarrationChapter(
                    10, "source",
                    listOf(
                        NarrationCue(0, 1000, 1400),
                        NarrationCue(1, 1000, 1400),
                        NarrationCue(2, 1500, 1900)
                    ),
                    emptyList()
                )
            )
        )
        val page = NarrationPage(
            words = listOf(NarrationKey(10, 0), NarrationKey(10, 1), NarrationKey(10, 2)),
            images = emptyList(),
            sentences = listOf(NarrationSentence(0, listOf(NarrationKey(10, 0), NarrationKey(10, 1), NarrationKey(10, 2))))
        )
        val timeline = ReaderNarrationTimeline.pageTimeline(dropCapData, page, mapOf(10 to "source"))!!
        assertEquals(
            NarrationWordSpan(0, listOf(NarrationKey(10, 0), NarrationKey(10, 1)), 1000L, 1400L),
            ReaderNarrationTimeline.selectionAnchorWord(timeline, 1650L)
        )
    }
}
