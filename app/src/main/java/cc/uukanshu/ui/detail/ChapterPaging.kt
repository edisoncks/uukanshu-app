package cc.uukanshu.ui.detail

import cc.uukanshu.data.parse.Parser

/**
 * Pure paging arithmetic for the detail chapter list (100 chapters per page,
 * always in ascending TOC order — the reader, downloads, and export read the
 * same ascending list). The ViewModel owns the raw page state and coerces
 * through [clampPage] on every write path, so a shrinking TOC can never
 * leave a stale page index.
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

    fun slice(
        chapters: List<Parser.ChapterRef>,
        page: Int,
    ): List<Parser.ChapterRef> {
        val from = clampPage(page, chapters.size) * PAGE_SIZE
        return chapters.drop(from).take(PAGE_SIZE)
    }
}
