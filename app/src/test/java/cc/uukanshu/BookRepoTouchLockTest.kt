package cc.uukanshu

import androidx.room.DatabaseConfiguration
import androidx.room.InvalidationTracker
import androidx.sqlite.db.SupportSQLiteOpenHelper
import cc.uukanshu.data.db.AppDb
import cc.uukanshu.data.db.BookDao
import cc.uukanshu.data.db.BookEntity
import cc.uukanshu.data.db.ChapterDao
import cc.uukanshu.data.db.ChapterEntity
import cc.uukanshu.data.db.ChapterMetaRef
import cc.uukanshu.data.db.ChapterStats
import cc.uukanshu.data.db.ProgressDao
import cc.uukanshu.data.db.ProgressEntity
import cc.uukanshu.data.net.SiteGateway
import cc.uukanshu.data.repo.BookRepo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shelf-order touches serialize with TOC replacement: `fetchDetail` reads the
 * whole book row and writes it back, so an unlocked touch landing during that
 * refresh would be overwritten by the stale `updatedAt`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BookRepoTouchLockTest {
    private fun tocHtml(): String = buildString {
        append("<html><body><h1 class=\"booktitle\">T</h1>")
        append("<a href=\"/book/1/1.html\">c1</a>")
        append("<a href=\"/book/1/2.html\">c2</a>")
        append("</body></html>")
    }

    @Test fun progressTouchDuringTocReplaceIsNotOverwritten() = runTest {
        val db = FakeAppDb()
        db.bookDao.row = BookEntity("1", "T", "A", "", "", "", updatedAt = 500L)
        val replaceEntered = CompletableDeferred<Unit>()
        val releaseReplace = CompletableDeferred<Unit>()
        db.onReplaceToc = {
            replaceEntered.complete(Unit)
            releaseReplace.await()
        }
        val html = tocHtml()
        val site = object : SiteGateway {
            override suspend fun get(url: String): String = html
            override suspend fun search(keyword: String): String = ""
        }
        val repo = BookRepo(site, db, ioDispatcher = StandardTestDispatcher(testScheduler))

        val detailJob = launch { repo.detail("1") }
        replaceEntered.await()
        val saveJob = launch { repo.saveProgress("1", 2, 202L) }
        // Let saveProgress run to its touch: with the lock it waits here,
        // without the lock it writes the fresh timestamp before the stale upsert.
        testScheduler.advanceUntilIdle()
        releaseReplace.complete(Unit)
        testScheduler.advanceUntilIdle()
        detailJob.join()
        saveJob.join()

        val updatedAt = db.bookDao.row?.updatedAt ?: 0L
        assertTrue("progress touch was overwritten by stale TOC replace: updatedAt=$updatedAt", updatedAt > 500L)
    }

    @Test fun downloadCleanupTouchDuringTocReplaceIsNotOverwritten() = runTest {
        val db = FakeAppDb()
        db.bookDao.row = BookEntity("1", "T", "A", "", "", "", updatedAt = 500L)
        db.chapterDao.chapterRows = listOf(
            ChapterEntity("1", 1, 1L, "c1", "https://uukanshu.cc/book/1/1.html", content = "x"),
            ChapterEntity("1", 2, 2L, "c2", "https://uukanshu.cc/book/1/2.html", content = "y"),
        )
        db.chapterDao.cachedIds = listOf(1L, 2L)
        db.chapterDao.cachedCountValue = 2
        val cachedCountEntered = CompletableDeferred<Unit>()
        val releaseCachedCount = CompletableDeferred<Unit>()
        db.chapterDao.onCachedCount = {
            cachedCountEntered.complete(Unit)
            releaseCachedCount.await()
        }
        val replaceEntered = CompletableDeferred<Unit>()
        val releaseReplace = CompletableDeferred<Unit>()
        var replaceCalls = 0
        db.onReplaceToc = {
            replaceCalls++
            if (replaceCalls == 2) {
                replaceEntered.complete(Unit)
                releaseReplace.await()
            }
        }
        val html = tocHtml()
        val site = object : SiteGateway {
            override suspend fun get(url: String): String = html
            override suspend fun search(keyword: String): String = ""
        }
        val repo = BookRepo(site, db, ioDispatcher = StandardTestDispatcher(testScheduler))

        val downloadJob = launch { repo.downloadAll("1") { _, _ -> } }
        cachedCountEntered.await()
        val detailJob = launch { repo.detail("1") }
        replaceEntered.await()
        // Let the cleanup touch run: with the lock it waits for the refresh,
        // without the lock it writes before the stale replace overwrites it.
        releaseCachedCount.complete(Unit)
        testScheduler.advanceUntilIdle()
        releaseReplace.complete(Unit)
        testScheduler.advanceUntilIdle()
        downloadJob.join()
        detailJob.join()

        val updatedAt = db.bookDao.row?.updatedAt ?: 0L
        assertTrue("cleanup touch was overwritten by stale TOC replace: updatedAt=$updatedAt", updatedAt > 500L)
    }
}

private class FakeAppDb : AppDb() {
    val bookDao = FakeBookDao()
    val chapterDao = FakeChapterDao()
    val progressDao = FakeProgressDao()
    var onReplaceToc: suspend () -> Unit = {}

    override fun books(): BookDao = bookDao
    override fun chapters(): ChapterDao = chapterDao
    override fun progress(): ProgressDao = progressDao

    override suspend fun replaceToc(book: BookEntity, skeleton: List<ChapterEntity>) {
        onReplaceToc()
        bookDao.upsert(book)
    }

    override fun createOpenHelper(config: DatabaseConfiguration): SupportSQLiteOpenHelper =
        error("unused")

    override fun createInvalidationTracker(): InvalidationTracker = InvalidationTracker(this)

    override fun clearAllTables() = error("unused")
}

private class FakeBookDao : BookDao {
    var row: BookEntity? = null

    override suspend fun book(id: String): BookEntity? = row?.takeIf { it.id == id }

    override suspend fun upsert(book: BookEntity) {
        row = book
    }

    override suspend fun touch(id: String, now: Long) {
        row?.takeIf { it.id == id }?.let { row = it.copy(updatedAt = now) }
    }

    override suspend fun deleteBook(id: String) = error("unused")

    override suspend fun cachedBooks(): List<BookEntity> = listOfNotNull(row)

    override fun cachedBooksFlow(): Flow<List<BookEntity>> = flowOf(listOfNotNull(row))

    override fun bookFlow(id: String): Flow<BookEntity?> = flowOf(row?.takeIf { it.id == id })

    override suspend fun booksByCheckTime(): List<BookEntity> = error("unused")

    override suspend fun updateCheckState(id: String, seenTotal: Int, newCount: Int, checkedAt: Long) =
        error("unused")

    override suspend fun exists(id: String): Boolean = row?.id == id

    override suspend fun clearAll() = error("unused")
}

private class FakeChapterDao : ChapterDao {
    var chapterRows: List<ChapterEntity> = emptyList()
    var cachedIds: List<Long> = emptyList()
    var cachedCountValue: Int = 0
    var onCachedCount: suspend () -> Unit = {}

    override suspend fun countByBook(bookId: String): Int = 2

    override suspend fun chapters(bookId: String): List<ChapterEntity> =
        chapterRows.filter { it.bookId == bookId }

    override fun cachedPositionsFlow(bookId: String): Flow<List<Long>> = flowOf(emptyList())

    override suspend fun upsertAll(chapters: List<ChapterEntity>) = error("unused")

    override suspend fun deleteBook(bookId: String) = error("unused")

    override suspend fun clearAll() = error("unused")

    override suspend fun chapterContent(bookId: String, pageId: Long): String? = error("unused")

    override suspend fun updateContent(bookId: String, pageId: Long, content: String) =
        error("unused")

    override suspend fun cachedCount(bookId: String): Int {
        onCachedCount()
        return cachedCountValue
    }

    override suspend fun metas(bookId: String): List<ChapterMetaRef> = error("unused")

    override suspend fun updateMeta(
        bookId: String,
        pageId: Long,
        position: Int,
        title: String,
        url: String,
    ) = error("unused")

    override suspend fun deleteByPageIds(bookId: String, pageIds: List<Long>) = error("unused")

    override suspend fun cachedPageIds(bookId: String): List<Long> = cachedIds

    override suspend fun cachedMeta(bookId: String): List<ChapterMetaRef> = error("unused")

    override suspend fun statsByBook(): List<ChapterStats> = error("unused")

    override fun statsByBookFlow(): Flow<List<ChapterStats>> = flowOf(emptyList())
}

private class FakeProgressDao : ProgressDao {
    var saved: ProgressEntity? = null

    override suspend fun upsert(progress: ProgressEntity) {
        saved = progress
    }

    override suspend fun progress(bookId: String): ProgressEntity? = error("unused")

    override fun progressFlow(bookId: String): Flow<ProgressEntity?> = flowOf(null)

    override suspend fun all(): List<ProgressEntity> = error("unused")

    override fun allFlow(): Flow<List<ProgressEntity>> = flowOf(emptyList())

    override suspend fun deleteBook(bookId: String) = error("unused")

    override suspend fun clearAll() = error("unused")
}
