package cc.uukanshu

import cc.uukanshu.data.parse.Parser
import cc.uukanshu.ui.detail.ChapterPaging
import cc.uukanshu.ui.detail.ChapterSort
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

    @Test fun ascSlicesInTocOrder() {
        val all = chapters(250)
        val first = ChapterPaging.slice(all, ChapterSort.ASC, 0)
        assertEquals(100, first.size)
        assertEquals(1, first.first().position)
        assertEquals(100, first.last().position)
        val last = ChapterPaging.slice(all, ChapterSort.ASC, 2)
        assertEquals(50, last.size)
        assertEquals(201, last.first().position)
        assertEquals(250, last.last().position)
    }

    @Test fun descPageOneIsTheNewest100() {
        val all = chapters(250)
        val first = ChapterPaging.slice(all, ChapterSort.DESC, 0)
        assertEquals(100, first.size)
        assertEquals(250, first.first().position)
        assertEquals(151, first.last().position)
        val last = ChapterPaging.slice(all, ChapterSort.DESC, 2)
        assertEquals(50, last.size)
        assertEquals(50, last.first().position)
        assertEquals(1, last.last().position)
    }

    @Test fun sliceBeyondEndClampsToLastPage() {
        val all = chapters(250)
        assertEquals(
            ChapterPaging.slice(all, ChapterSort.ASC, 2),
            ChapterPaging.slice(all, ChapterSort.ASC, 99),
        )
        assertEquals(
            ChapterPaging.slice(all, ChapterSort.DESC, 2),
            ChapterPaging.slice(all, ChapterSort.DESC, 99),
        )
        assertTrue(ChapterPaging.slice(emptyList(), ChapterSort.DESC, 3).isEmpty())
    }

    @Test fun pageOfChapterFollowsSortOrder() {
        val all = chapters(250)
        val ch150 = all.first { it.position == 150 }
        val ch250 = all.first { it.position == 250 }
        assertEquals(1, ChapterPaging.pageOfChapter(all, ChapterSort.ASC, ch150))
        assertEquals(1, ChapterPaging.pageOfChapter(all, ChapterSort.DESC, ch150))
        assertEquals(2, ChapterPaging.pageOfChapter(all, ChapterSort.ASC, ch250))
        assertEquals(0, ChapterPaging.pageOfChapter(all, ChapterSort.DESC, ch250))
        assertEquals(
            null,
            ChapterPaging.pageOfChapter(
                all, ChapterSort.ASC,
                Parser.ChapterRef(150, 9999L, "gone", "https://example.invalid/gone"),
            ),
        )
    }
}
