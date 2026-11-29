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
}
