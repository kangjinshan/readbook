package com.readbook.tv.ui.reader

import com.readbook.tv.data.model.Chapter
import org.junit.Assert.*
import org.junit.Test

class ReaderChapterPrefetcherTest {

    private fun chapter(index: Int, startPage: Int, endPage: Int, title: String = "Ch $index") = Chapter(
        id = index.toLong(),
        bookId = 74L,
        chapterIndex = index,
        title = title,
        startPage = startPage,
        endPage = endPage
    )

    @Test
    fun `front matter prefetches immediate next chapter and first heavy main story chapter`() {
        val chapters = listOf(
            chapter(1, 1, 1, "Cover"),
            chapter(2, 2, 4, "Other Books"),
            chapter(3, 5, 5, "Front"),
            chapter(4, 6, 6, "Title"),
            chapter(5, 7, 8, "Copyright"),
            chapter(6, 9, 9, "Contents"),
            chapter(7, 10, 63, "First Page"),
            chapter(8, 64, 110, "Activities")
        )

        val targets = ReaderChapterPrefetcher.selectChaptersToPrefetch(chapters, currentChapterIndex = 1)
        assertEquals(listOf(2, 7, 3), targets.map { it.chapterIndex })
    }

    @Test
    fun `deduplicates when immediate next chapter is already heavy`() {
        val chapters = listOf(
            chapter(8, 11, 11, "Contents"),
            chapter(9, 12, 57, "First Page"),
            chapter(10, 58, 104, "Activities"),
            chapter(11, 105, 106, "About")
        )

        val targets = ReaderChapterPrefetcher.selectChaptersToPrefetch(chapters, currentChapterIndex = 8)
        assertEquals(listOf(9, 10), targets.map { it.chapterIndex })
    }

    @Test
    fun `extracts fonts before images and blocks cross-origin or cross-book paths`() {
        val baseUrl = "https://readbook.test/storage/parsed/74/"
        val css = listOf(
            """
            @font-face { src: url("assets/CharisSILR.ttf"); }
            @font-face { src: url('assets/CharisSILB.ttf'); }
            .bg { background-image: url(assets/bg.jpg); }
            .evil1 { background-image: url(https://evil.test/storage/parsed/74/assets/x.jpg); }
            .evil2 { background-image: url(../../narration/74/audio.mp3); }
            .evil3 { background-image: url(../75/assets/other.jpg); }
            """.trimIndent()
        )
        val html = """
            <div>
              <img src="assets/pic1.jpg" alt="" />
              <img src="assets/pic2.jpg" />
              <img src="assets/pic1.jpg" />
              <img src="data:image/png;base64,AAAA" />
              <img src="https://other.test/a.jpg" />
            </div>
        """.trimIndent()

        val urls = ReaderChapterPrefetcher.extractAssetUrls(
            baseUrl = baseUrl,
            html = html,
            cssTexts = css,
            allowedBaseUrl = "https://readbook.test/"
        )

        assertEquals(
            listOf(
                "https://readbook.test/storage/parsed/74/assets/CharisSILR.ttf",
                "https://readbook.test/storage/parsed/74/assets/CharisSILB.ttf",
                "https://readbook.test/storage/parsed/74/assets/bg.jpg",
                "https://readbook.test/storage/parsed/74/assets/pic1.jpg",
                "https://readbook.test/storage/parsed/74/assets/pic2.jpg"
            ),
            urls
        )
    }

    @Test
    fun `leaves small chapters untouched and defers images when count exceeds threshold`() {
        val small = """<p><img src="assets/1.jpg"/><img src="assets/2.jpg"/></p>"""
        assertEquals(small, ReaderChapterPrefetcher.deferImagesInHtml(small, threshold = 4))

        val many = (1..6).joinToString("") { i -> """<div class="dis_img"><img alt="" src="assets/p$i.jpg"/></div>""" } +
            """<img src="data:image/gif;base64,R0lGODlh"/>"""
        val deferred = ReaderChapterPrefetcher.deferImagesInHtml(many, threshold = 4)

        assertFalse(Regex("""(?<![\w-])src="assets/p1\.jpg"""").containsMatchIn(deferred))
        assertTrue(deferred.contains("""data-readbook-src="assets/p1.jpg" decoding="async""""))
        assertTrue(deferred.contains("""data-readbook-src="assets/p6.jpg" decoding="async""""))
        assertTrue(deferred.contains("""src="data:image/gif;base64,R0lGODlh""""))
    }

    @Test
    fun `does not rewrite data-src attributes when deferring images`() {
        val html = (1..5).joinToString("") { i -> """<img data-src="keep$i.jpg" src="assets/p$i.jpg"/>""" }
        val deferred = ReaderChapterPrefetcher.deferImagesInHtml(html, threshold = 4)
        assertTrue(deferred.contains("""data-src="keep1.jpg" data-readbook-src="assets/p1.jpg" decoding="async""""))
    }

    @Test
    fun `guesses mime types for fonts and images when server omits content type`() {
        assertEquals("image/jpeg", ReaderChapterPrefetcher.guessMimeType("https://readbook.test/a.jpg"))
        assertEquals("font/ttf", ReaderChapterPrefetcher.guessMimeType("https://readbook.test/Charis.ttf"))
        assertEquals("font/otf", ReaderChapterPrefetcher.guessMimeType("https://readbook.test/Garamond.otf"))
        assertEquals("image/png", ReaderChapterPrefetcher.guessMimeType("https://readbook.test/b.png?v=1"))
    }
}
