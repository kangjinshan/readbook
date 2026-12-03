package com.readbook.tv.data.repository

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.readbook.tv.data.api.ApiClient
import com.readbook.tv.data.api.BookData
import com.readbook.tv.data.api.ProgressData
import com.readbook.tv.data.local.AppDatabase
import com.readbook.tv.data.model.ReadingProgress
import com.readbook.tv.data.model.SyncStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ShelfOrderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun book(id: Long, date: String?, page: Int = 1) = BookData(
        id, "Book $id", null, null, "TXT", 20, 1, ProgressData(page, date), emptyList()
    )

    @Test fun recentReadsSurviveRefreshAndOfflineReopen() = runBlocking {
        val name = "shelf-order-test.db"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        fun repository(db: AppDatabase) = BookRepository(db, db.bookDao(), db.chapterDao(),
            db.progressDao(), db.bookmarkDao(), ApiClient.tvApi)
        val older = "2024-06-02 00:01:00"
        val equal = "2024-06-02T08:01:00+08:00"
        val latest = "2024-06-02T00:01:00.250Z"
        val books = listOf(book(5, latest), book(4, equal), book(3, null), book(2, older, 2), book(1, "bad"))
        var db = open()
        try {
            var repo = repository(db)
            suspend fun ids() = repo.getShelfBooks().first().map { it.book.id }
            repo.saveBooks(books)
            // A previous app version cached the time of sync as the last read.
            db.progressDao().insertProgress(ReadingProgress(bookId = 3, lastReadAt = System.currentTimeMillis()))
            repo.saveBooks(books.reversed())
            assertEquals(listOf(5L, 2L, 4L, 1L, 3L), ids())
            assertTrue(repo.getShelfBooks().first().first().hasProgress)
            assertEquals(0, repo.getShelfBooks().first().last().progressPercent)

            repo.updateCurrentPage(3, 1)
            val read = repo.getProgress(3)!!
            assertEquals(3L, ids().first())
            repo.saveBooks(books)
            assertEquals(read, repo.getProgress(3))

            db.close()
            db = open()
            repo = repository(db)
            assertEquals(listOf(3L, 5L, 2L, 4L, 1L), ids())

            repo.updateCurrentPage(2, 7)
            repo.saveBooks(books)
            assertEquals(listOf(2L, 3L, 5L, 4L, 1L), ids())
            assertEquals(7, repo.getProgress(2)!!.currentPage)

            val newerRemote = Instant.ofEpochMilli(repo.getProgress(2)!!.lastReadAt + 1000).toString()
            repo.saveBooks(books.map { if (it.id == 3L) book(3, newerRemote, 8) else it })
            assertEquals(3L, ids().first())
            assertEquals(8, repo.getProgress(3)!!.currentPage)
            assertEquals(SyncStatus.SYNCED, repo.getProgress(3)!!.syncStatus)

            // A server-side book reparse explicitly clears even pending progress.
            repo.saveBooks(books.map { if (it.id == 2L) it.copy(progress = ProgressData(1, null, reset = true)) else it })
            assertEquals(0L, repo.getProgress(2)!!.lastReadAt)
            assertEquals(1, repo.getProgress(2)!!.currentPage)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
