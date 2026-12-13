package cc.uukanshu

import cc.uukanshu.data.parse.Parser
import cc.uukanshu.ui.detail.ChapterPaging
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterPagingTest {
    private fun chapters(n: Int): List<Parser.ChapterRef> =
        (1..n).map { Parser.ChapterRef(it, 1000L + it, "Chapter $it", "https://example.invalid/$it") }

    @Test fun pageCountCeilsAt100AndEmptyIsZero() {
        assertEquals(0, ChapterPaging.pageCount(0))
        assertEquals(1, ChapterPaging.pageCount(1))
        assertEquals(1, ChapterPaging.pageCount(100))
        assertEquals(2, ChapterPaging.pageCount(101))
        assertEquals(3, ChapterPaging.pageCount(250))
    }

    @Test fun clampPageStaysInRange() {
        assertEquals(0, ChapterPaging.clampPage(0, 0))
        assertEquals(0, ChapterPaging.clampPage(5, 0))
        assertEquals(0, ChapterPaging.clampPage(-1, 250))
        assertEquals(2, ChapterPaging.clampPage(99, 250))
        assertEquals(1, ChapterPaging.clampPage(1, 250))
    }

    @Test fun slicesInTocOrder() {
        val all = chapters(250)
        val first = ChapterPaging.slice(all, 0)
        assertEquals(100, first.size)
        assertEquals(1, first.first().position)
        assertEquals(100, first.last().position)
        val last = ChapterPaging.slice(all, 2)
        assertEquals(50, last.size)
        assertEquals(201, last.first().position)
        assertEquals(250, last.last().position)
    }

    @Test fun sliceBeyondEndClampsToLastPage() {
        val all = chapters(250)
        assertEquals(
            ChapterPaging.slice(all, 2),
            ChapterPaging.slice(all, 99),
        )
        assertTrue(ChapterPaging.slice(emptyList(), 3).isEmpty())
    }
}
