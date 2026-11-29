package com.readbook.tv.data.repository

import com.readbook.tv.data.api.*
import com.readbook.tv.data.local.*
import com.readbook.tv.data.model.Chapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import java.io.IOException

class ChapterRefreshTest {
    private val api = mock(TvApi::class.java)
    private val chapters = mock(ChapterDao::class.java)
    private val repository = BookRepository(mock(AppDatabase::class.java), mock(BookDao::class.java),
        chapters, mock(ProgressDao::class.java), mock(BookmarkDao::class.java), api)
    private val cached = Chapter(74, 74, 10, "Story", 13, 66, content="Old text", downloaded=true)

    @Test fun `opening a cached chapter receives its corrected publisher layout`() = runBlocking {
        `when`(chapters.getChapterByIndex(74, 10)).thenReturn(cached)
        `when`(api.getChapterContent(74, 10)).thenReturn(ApiResponse(0,
            ChapterContentData(10, "Story", 13, 66, "Old text", emptyList(), "xhtml",
                "https://example.test/storage/parsed/74/", "<p>Publisher layout</p>", listOf("p { color: black; }")), null))
        val refreshed = repository.getChapterContent(74, 10)!!
        assertEquals("<p>Publisher layout</p>", refreshed.renderHtml)
        assertEquals(cached.startPage, refreshed.startPage)
        assertEquals(cached.endPage, refreshed.endPage)
    }

    @Test fun `network outage retains downloaded chapter`() = runBlocking {
        `when`(chapters.getChapterByIndex(74, 10)).thenReturn(cached)
        `when`(api.getChapterContent(74, 10)).thenAnswer { throw IOException("offline") }
        assertEquals(cached, repository.getChapterContent(74, 10))
    }

    @Test fun `explicit access denial does not fall back to cached content`() = runBlocking {
        `when`(chapters.getChapterByIndex(74, 10)).thenReturn(cached)
        `when`(api.getChapterContent(74, 10)).thenReturn(ApiResponse(3005, null, "无权访问此书籍"))
        assertNull(repository.getChapterContent(74, 10))
    }

    @Test(expected = CancellationException::class)
    fun `leaving reader cancels the refresh instead of displaying stale content`() = runBlocking {
        `when`(chapters.getChapterByIndex(74, 10)).thenReturn(cached)
        `when`(api.getChapterContent(74, 10)).thenAnswer { throw CancellationException() }
        repository.getChapterContent(74, 10)
        Unit
    }
}
