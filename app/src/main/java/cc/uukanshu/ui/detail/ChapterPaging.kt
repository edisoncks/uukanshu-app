package cc.uukanshu.ui.detail

import cc.uukanshu.data.parse.Parser

/** Chapter-list display order on the detail screen. Display-only: the reader,
 *  downloads, and export always use the full ascending TOC by position. */
enum class ChapterSort { ASC, DESC }

/**
 * Pure paging arithmetic for the detail chapter list (100 chapters per page).
 * The ViewModel owns the raw page/sort state and coerces through [clampPage]
 * on every write path, so a shrinking TOC can never leave a stale page index.
 */
object ChapterPaging {
    const val PAGE_SIZE = 100

    fun pageCount(total: Int): Int =
        if (total <= 0) 0 else (total + PAGE_SIZE - 1) / PAGE_SIZE

    /** Coerce a 0-based page index into range (0 for an empty list). */
    fun clampPage(page: Int, total: Int): Int {
        val count = pageCount(total)
        return if (count == 0) 0 else page.coerceIn(0, count - 1)
    }

    fun ordered(chapters: List<Parser.ChapterRef>, sort: ChapterSort): List<Parser.ChapterRef> =
        when (sort) {
            ChapterSort.ASC -> chapters
            ChapterSort.DESC -> chapters.sortedByDescending { it.position }
        }

    fun slice(
        chapters: List<Parser.ChapterRef>,
        sort: ChapterSort,
        page: Int,
    ): List<Parser.ChapterRef> {
        val pageItems = ordered(chapters, sort)
        val from = clampPage(page, pageItems.size) * PAGE_SIZE
        return pageItems.drop(from).take(PAGE_SIZE)
    }

    /**
     * 0-based page containing [chapter] under [sort], or null when absent.
     * Matches the ref itself (callers resolve it from the same list), not
     * just its pageId, so a legacy/duplicate pageId cannot alias a neighbor.
     */
    fun pageOfChapter(
        chapters: List<Parser.ChapterRef>,
        sort: ChapterSort,
        chapter: Parser.ChapterRef,
    ): Int? = chapterIndex(chapters, sort, chapter)?.div(PAGE_SIZE)

    /** Index of [chapter] in the ordered list, or null when absent. */
    fun chapterIndex(
        chapters: List<Parser.ChapterRef>,
        sort: ChapterSort,
        chapter: Parser.ChapterRef,
    ): Int? = ordered(chapters, sort).indexOf(chapter).takeIf { it >= 0 }
}
