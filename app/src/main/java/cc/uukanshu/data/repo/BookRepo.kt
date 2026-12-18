package cc.uukanshu.data.repo

import cc.uukanshu.core.BookDeletedDuringDownloadException
import cc.uukanshu.core.DownloadIncompleteException
import cc.uukanshu.core.EmptyChapterListException
import cc.uukanshu.core.Errors
import cc.uukanshu.core.TocShrunkException
import cc.uukanshu.data.db.AppDb
import cc.uukanshu.data.db.BookEntity
import cc.uukanshu.data.db.ChapterEntity
import cc.uukanshu.data.db.ProgressEntity
import cc.uukanshu.data.net.SiteGateway
import cc.uukanshu.data.net.BulkFetch
import cc.uukanshu.data.parse.Parser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import android.util.Log
import kotlin.random.Random

private const val TAG = "BookRepo"

/** Network-first facade with Room fallback. Raw Traditional cached; T2S at render. */
class BookRepo(
    private val site: SiteGateway,
    private val db: AppDb,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : cc.uukanshu.di.RepoApi {
    /** Serializes TOC replace vs single-row writes so concurrent refreshes can't regress size. */
    private val dbWrite = Mutex()

    /**
     * Bumps shelf order under [dbWrite]. [fetchDetail] reads the whole book row
     * and writes it back via `replaceToc`, so an unlocked touch could be
     * overwritten by that stale read. Progress rows live in another table and
     * do not need the lock.
     */
    private suspend fun touchBook(bookId: String, now: Long) {
        dbWrite.withLock { db.books().touch(bookId, now) }
    }

    override suspend fun category(categoryId: Int, page: Int): List<Parser.BookItem> =
        withContext(ioDispatcher) {
            val html = site.get("${Parser.BASE}/class_${categoryId}_${page}.html")
            Parser.parseCategory(html)
        }

    /**
     * Recently updated, paged: /top/lastupdate_{page}.html uses the same
     * bookbox cards as categories (title/author/words/latest/intro).
     */
    override suspend fun recent(page: Int): List<Parser.BookItem> =
        withContext(ioDispatcher) {
            val html = site.get("${Parser.BASE}/top/lastupdate_${page}.html")
            Parser.parseCategory(html)
        }

    override suspend fun search(keyword: String): Parser.SearchResult =
        withContext(ioDispatcher) {
            val html = site.search(keyword)
            Parser.parseSearch(html)
        }

    data class Detail(val meta: Parser.BookMeta, val chapters: List<Parser.ChapterRef>)

    companion object {
        /** Delegates to [ShelfOrder.lastActivity]. */
        fun lastActivity(bookAt: Long, progressAt: Long?): Long =
            ShelfOrder.lastActivity(bookAt, progressAt)

        /** Delegates to [ShelfOrder.preserve]. */
        fun preserveBookUpdatedAt(
            existing: BookEntity?,
            fresh: BookEntity,
            now: Long,
        ): BookEntity = ShelfOrder.preserve(existing, fresh, now)

        /** Delegates to [ShelfOrder.sort]. */
        fun sortShelf(
            books: List<CachedBook>,
            bookAt: Map<String, Long>,
            progressAt: Map<String, Long>,
        ): List<CachedBook> = ShelfOrder.sort(books, bookAt, progressAt)

        /** Polite crawl delay bounds (ms): random 1-3s between chapter fetches. */
        const val CRAWL_DELAY_MIN_MS = 1000L
        const val CRAWL_DELAY_MAX_MS = 3000L

        /**
         * Bounded re-reads of the live TOC after the main download loop (see
         * [downloadAll]): one pass catches a mid-run shift, the second confirms
         * nothing moved again. Not a retry loop — a list that keeps moving fails.
         */
        const val MAX_TAIL_PASSES = 2

        /** Pure helper for [crawlDelay], testable without sleeping. */
        fun nextCrawlDelayMs(random: Random = Random): Long =
            random.nextLong(CRAWL_DELAY_MIN_MS, CRAWL_DELAY_MAX_MS + 1)

        /** pageId-first; vanished non-zero pageId yields null, never a neighbor. Pre-v4 (pageId 0) falls back to position. */
        fun resolveBookmark(
            chapters: List<Parser.ChapterRef>,
            bookmark: Bookmark?,
        ): Parser.ChapterRef? {
            if (bookmark == null || chapters.isEmpty()) return null
            if (bookmark.pageId != 0L) return chapters.firstOrNull { it.pageId == bookmark.pageId }
            return chapters.firstOrNull { it.position == bookmark.position }
        }

        /** Chapters without cached text, in TOC order. */
        fun missing(
            chapters: List<Parser.ChapterRef>,
            cachedIds: Set<Long>,
        ): List<Parser.ChapterRef> = chapters.filter { it.pageId !in cachedIds }

        /**
         * Visible shelf ids only (cached > 0), oldest-check first, capped.
         * TOC-only skeletons (browsed but never downloaded) are invisible
         * on the shelf — checking them wastes fetches + delays real badges.
         * Rows are tiny stubs (no bodies); filtering in Kotlin keeps the
         * rule pure + JVM-tested instead of a SQL join. Pure.
         */
        fun visibleIds(
            ordered: List<BookEntity>,
            stats: List<cc.uukanshu.data.db.ChapterStats>,
            limit: Int,
        ): List<String> {
            require(limit >= 0) { "limit=$limit" }
            val cachedById = stats.associate { it.bookId to it.cached }
            return ordered.asSequence()
                .filter { (cachedById[it.id] ?: 0) > 0 }
                .take(limit)
                .map { it.id }
                .toList()
        }

        /** True when every chapter already has cached text. */
        fun isDownloadComplete(chapters: List<Parser.ChapterRef>, cachedIds: Set<Long>): Boolean =
            chapters.isNotEmpty() && chapters.all { it.pageId in cachedIds }
    }

    data class Bookmark(val position: Int, val pageId: Long)

    /**
     * Book + TOC reconstructed purely from cache. Null when the book was
     * never opened/downloaded — offline reading depends on this.
     */
    override suspend fun cachedDetail(bookId: String): Detail? = withContext(ioDispatcher) {
        val book = db.books().book(bookId) ?: return@withContext null
        val rows = db.chapters().chapters(bookId)
        if (rows.isEmpty()) return@withContext null
        Detail(
            meta = Parser.BookMeta(
                title = book.title,
                author = book.author,
                words = "",
                category = book.category,
                status = "",
                intro = book.intro,
                latestChapterTitle = book.lastChapterTitle,
                latestChapterUrl = null,
                updatedAt = "",
            ),
            chapters = rows.map { Parser.ChapterRef(it.position, it.pageId, it.title, it.url) },
        )
    }

    /**
     * User-confirmed refresh (Detail 重新同步章節列表): accepts a shrunken fresh TOC
     * the default guard refuses. That guard's baseline is the cached row count and
     * only an accepted fetch can lower it, so a site-side deletion would otherwise
     * stay rejected forever (see SCRAPING.md). Pruning stays [TocDiff]'s, so
     * chapters the site kept keep their downloaded bodies; an empty fresh TOC is
     * still refused, and [detail] stays fail-closed.
     */
    override suspend fun detailAcceptingShrink(bookId: String): Detail =
        fetchDetail(bookId, acceptShrink = true)

    override suspend fun detail(bookId: String): Detail = fetchDetail(bookId, acceptShrink = false)

    private suspend fun fetchDetail(bookId: String, acceptShrink: Boolean): Detail {
        val url = "${Parser.BASE}/book/$bookId/"
        // Single-flight lives inside SiteApi per HTTP attempt; parse + DB
        // merge run outside the gate so a slow transaction never blocks others.
        val html = withContext(ioDispatcher) { site.get(url) }
        return withContext(ioDispatcher) {
            val meta = Parser.parseBookMeta(html, url)
            val chapters = Parser.parseToc(html, bookId)
            // Empty TOC means a block page / layout change, not an empty book:
            // never wipe the cached chapters on nothing. Return fresh (empty)
            // without touching the DB so offline content survives.
            if (chapters.isEmpty()) return@withContext Detail(meta, chapters)
            // Preserve downloads + shelf order via AppDb.replaceToc (single transaction).
            // DB failures propagate to the caller (Stale + offline via TocState)
            // — never silent success with a stale DB.
            // Cancellation propagates out of the Mutex/Room calls untouched.
            // Guard read + replace are atomic under dbWrite (see its KDoc).
            dbWrite.withLock {
                // Shrunken TOC is the same failure shape (truncated parse): fail
                // closed before replaceToc can delete downloaded chapters whose
                // pageIds are absent from the short parse (see SCRAPING.md).
                val cachedCount = db.chapters().countByBook(bookId)
                if (!acceptShrink && !TocRevalidator.shouldAcceptFresh(chapters, cachedCount)) {
                    throw TocShrunkException(cachedCount, chapters.size)
                }
                val existing = db.books().book(bookId)
                val now = System.currentTimeMillis()
                val book = preserveBookUpdatedAt(
                    existing,
                    BookEntity(bookId, meta.title, meta.author, meta.intro, meta.category, meta.latestChapterTitle),
                    now,
                )
                val skeleton = chapters.map {
                    ChapterEntity(bookId, it.position, it.pageId, it.title, it.url, content = "")
                }
                db.replaceToc(book, skeleton)
            }
            Detail(meta, chapters)
        }
    }

    override suspend fun chapter(url: String): Parser.ChapterContent =
        withContext(ioDispatcher) {
            val html = site.get(url)
            Parser.parseChapter(html, url)
        }

    /** Cached text by stable pageId (immune to TOC shifts). */
    override suspend fun cachedChapterContent(bookId: String, pageId: Long): String? =
        withContext(ioDispatcher) {
            db.chapters().chapterContent(bookId, pageId)?.takeIf { it.isNotEmpty() }
        }

    /** Stable ids with downloaded content. */
    override fun cachedPositionsFlow(bookId: String): Flow<Set<Long>> =
        db.chapters().cachedPositionsFlow(bookId).map { it.toSet() }

    /**
     * Chapters with cached text, in display order. Export snapshots this list
     * and reads bodies by stable pageId; the full TOC is deliberately not used.
     */
    override suspend fun cachedChapters(bookId: String): List<Parser.ChapterRef> =
        withContext(ioDispatcher) {
            db.chapters().cachedMeta(bookId).map {
                Parser.ChapterRef(it.position, it.pageId, it.title, it.url)
            }
        }

    /** Content write by stable pageId. */
    override suspend fun saveChapterContent(bookId: String, pageId: Long, content: String) {
        dbWrite.withLock {
            db.chapters().updateContent(bookId, pageId, content)
        }
    }

    /** Auto-bookmark by stable pageId (position = pre-v4 fallback); bumps shelf. */
    override suspend fun saveProgress(bookId: String, position: Int, pageId: Long) {
        withContext(ioDispatcher) {
            val now = System.currentTimeMillis()
            db.progress().upsert(ProgressEntity(bookId, position, pageId, now))
            Errors.suppressExceptCancel { touchBook(bookId, now) }
        }
    }

    /** Live bookmark (position + stable pageId) for continue-reading. */
    override fun bookmarkFlow(bookId: String): Flow<Bookmark?> =
        db.progress().progressFlow(bookId).map { it?.let { e -> Bookmark(e.position, e.pageId) } }

    override suspend fun getBookmark(bookId: String): Bookmark? = withContext(ioDispatcher) {
        db.progress().progress(bookId)?.let { Bookmark(it.position, it.pageId) }
    }

    /** Live bookmarked position for the continue-reading button. */
    override fun progressFlow(bookId: String): Flow<Int?> =
        db.progress().progressFlow(bookId).map { it?.position }

    override suspend fun getProgress(bookId: String): Int? = withContext(ioDispatcher) {
        db.progress().progress(bookId)?.position
    }

    /**
     * Domain view of a cached book row for shelf rows of fresh downloads.
     * Returns [BookInfo] (never the Room [BookEntity]) so `data.db` types
     * cannot leak into `ui/`.
     */
    data class BookInfo(
        val id: String,
        val title: String,
        val author: String = "",
        val intro: String = "",
        val category: String = "",
        val lastChapterTitle: String = "",
        val updatedAt: Long = 0L,
        val newCount: Int = 0,
    )

    /** Cached book meta (TOC skeleton) for shelf rows of fresh downloads. */
    override suspend fun bookEntry(bookId: String): BookInfo? = withContext(ioDispatcher) {
        db.books().book(bookId)?.let {
            BookInfo(it.id, it.title, it.author, it.intro, it.category, it.lastChapterTitle, it.updatedAt, it.newCount)
        }
    }

    override fun bookInfoFlow(bookId: String): Flow<BookInfo?> =
        db.books().bookFlow(bookId).map {
            it?.let { e -> BookInfo(e.id, e.title, e.author, e.intro, e.category, e.lastChapterTitle, e.updatedAt, e.newCount) }
        }

    // -- offline library (milestone 7): sequential, no hard cap ------------

    data class CachedBook(
        val id: String,
        val title: String,
        val author: String,
        val total: Int,
        val cached: Int,
        val bytes: Long,
        val newChapters: Int = 0,
    )

    override suspend fun library(): List<CachedBook> = withContext(ioDispatcher) {
        val rows = db.books().cachedBooks()
        val stats = db.chapters().statsByBook()
        val progressAt = db.progress().all().associate { it.bookId to it.updatedAt }
        // Zero content strings loaded. Books without chapter rows or without
        // cached content stay off the shelf, as before.
        ShelfOrder.assemble(rows, stats, progressAt)
    }

    /**
     * Reactive shelf: books + stats + progress as Flows, assembled by the
     * same pure [ShelfOrder.assemble] as one-shot [library]. The shelf
     * re-renders on read/download bumps without manual refresh; failures
     * are the VM's footer-retry/full-screen split, not an empty list.
     */
    override fun libraryFlow(): Flow<List<CachedBook>> =
        kotlinx.coroutines.flow.combine(
            db.books().cachedBooksFlow(),
            db.chapters().statsByBookFlow(),
            db.progress().allFlow(),
        ) { rows, stats, progress ->
            ShelfOrder.assemble(rows, stats, progress.associate { it.bookId to it.updatedAt })
        }

    /** Polite 1-3s delay between bulk fetches (single taps stay immediate). */
    override suspend fun crawlDelay() {
        kotlinx.coroutines.delay(nextCrawlDelayMs())
    }

    /**
     * Live TOC for the download's coverage passes, or null when there is nothing
     * to compare against (book row present, no chapter rows).
     *
     * A book deleted mid-run must fail here, not read as "nothing left to
     * download": [downloadAll]'s own `exists()` probe runs *before* each fetch,
     * so a deletion during the last fetch would otherwise leave the tail with no
     * rows, no missing ids, and a success verdict for a book that is gone.
     */
    private suspend fun liveTocForCoverage(bookId: String): List<Parser.ChapterRef>? {
        val live = withContext(ioDispatcher) { cachedDetail(bookId)?.chapters }
            ?.takeIf { it.isNotEmpty() }
        if (live != null) return live
        if (!withContext(ioDispatcher) { db.books().exists(bookId) }) {
            throw BookDeletedDuringDownloadException()
        }
        return null
    }

    /** Sequential full download; throwing aborts. See SCRAPING.md politeness. */
    override suspend fun downloadAll(bookId: String, onProgress: (Int, Int) -> Unit) {
        // Empty fresh TOC = block page, fall back to cache; fail loudly on neither.
        val chapters = try {
            val fresh = withContext(ioDispatcher) { detail(bookId).chapters }
            if (fresh.isNotEmpty()) fresh
            else {
                withContext(ioDispatcher) { cachedDetail(bookId)?.chapters }
                    ?.takeIf { it.isNotEmpty() }
                    ?: throw EmptyChapterListException()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            withContext(ioDispatcher) { cachedDetail(bookId)?.chapters } ?: throw e
        }
        if (chapters.isEmpty()) throw EmptyChapterListException()
        // In-memory id set avoids N+1 queries; snapshot so concurrent clear can't fake hits.
        val cachedIds = withContext(ioDispatcher) {
            Errors.runCatchingExceptCancel { db.chapters().cachedPageIds(bookId).toMutableSet() }
                .getOrDefault(mutableSetOf())
        }
        val missingIds = missing(chapters, cachedIds).mapTo(mutableSetOf()) { it.pageId }
        var fetchedAny = false
        try {
            chapters.forEachIndexed { idx, ref ->
                // Abort if the book was deleted mid-download (writes are no-ops on missing rows).
                // Cheap EXISTS probe: the old full-entity load was N point queries per book.
                if (!withContext(ioDispatcher) { db.books().exists(bookId) }) {
                    throw BookDeletedDuringDownloadException()
                }
                if (ref.pageId in missingIds) {
                    if (fetchedAny) crawlDelay()
                    // Bulk timeouts (see BulkFetch); gate is per-attempt so taps interleave.
                    val text = withContext(ioDispatcher + BulkFetch) { chapter(ref.url).text }
                    saveChapterContent(bookId, ref.pageId, text)
                    missingIds.remove(ref.pageId)
                    fetchedAny = true
                }
                onProgress(idx + 1, chapters.size)
            }
            // The TOC can move under the run (a concurrent revalidate merges it),
            // so "finished the list I started with" is not "downloaded the book".
            // Re-read the live TOC from the DB and fetch whatever is still
            // uncached — matched by pageId, never by count: a same-size swap (the
            // site drops one chapter and adds another) leaves the counts equal, so
            // a size compare skips the new chapter and reports a finished download
            // that Detail then clears the badge for. Bounded so a TOC that keeps
            // moving ends in an honest failure instead of looping forever.
            var tailPass = 0
            var coveredByTailPass = false
            while (tailPass < MAX_TAIL_PASSES) {
                val liveChapters = liveTocForCoverage(bookId) ?: break
                val liveCachedIds = withContext(ioDispatcher) {
                    Errors.runCatchingExceptCancel { db.chapters().cachedPageIds(bookId).toSet() }
                        .getOrDefault(emptySet())
                }
                val delta = missing(liveChapters, liveCachedIds)
                if (delta.isEmpty()) {
                    coveredByTailPass = true
                    break
                }
                delta.forEachIndexed { di, ref ->
                    if (!withContext(ioDispatcher) { db.books().exists(bookId) }) {
                        throw BookDeletedDuringDownloadException()
                    }
                    if (fetchedAny) crawlDelay()
                    val text = withContext(ioDispatcher + BulkFetch) { chapter(ref.url).text }
                    saveChapterContent(bookId, ref.pageId, text)
                    fetchedAny = true
                    onProgress(liveChapters.size - delta.size + di + 1, liveChapters.size)
                }
                tailPass++
            }
            // Fail closed if the list kept moving: a success here would clear the
            // 追更 badge for chapters that were never downloaded.
            if (!coveredByTailPass) {
                val live = liveTocForCoverage(bookId)
                if (live != null) {
                    val cachedIds = withContext(ioDispatcher) {
                        Errors.runCatchingExceptCancel {
                            db.chapters().cachedPageIds(bookId).toSet()
                        }.getOrDefault(emptySet())
                    }
                    val stillMissing = missing(live, cachedIds).size
                    if (stillMissing > 0) throw DownloadIncompleteException(stillMissing)
                }
            }
        } finally {
            runCatching {
                withContext(NonCancellable + ioDispatcher) {
                    val cached = db.chapters().cachedCount(bookId)
                    if (cached > 0) touchBook(bookId, System.currentTimeMillis())
                }
            }
        }
    }

    /** Result of one book's 追更 check: badge count when > 0, else no change. */
    sealed interface UpdateCheck {
        data class Ok(val newCount: Int) : UpdateCheck
        data object SkippedEmpty : UpdateCheck
        data object SkippedShrink : UpdateCheck
        data class Failed(val error: Exception) : UpdateCheck
    }

    data class CheckAllResult(
        val checked: Int,
        val newBooks: Int,
        val newChapters: Int,
        val perBook: Map<String, Int> = emptyMap(),
        /** Whole-run init failure (DB down): empty is failure, not success. Default keeps fakes compiling. */
        val failed: Boolean = false,
    )

    /**
     * One book's update check: fresh TOC via detail() (which merges via
     * replaceToc without bumping shelf order), then badge diff vs seenTotal.
     * seenTotal never advances here — only markSeen advances it — so the
     * badge survives until the user opens Detail. First run seeds baseline
     * with no false badge. Empty/shrink never wipes cache (same guard as Detail).
     * Two clocks: per-book lastCheckedAt stamps on every terminal per-book path
     * (Ok/Shrink/Empty, never Failed) so empty books advance past oldest-first
     * instead of starving the queue; global lastBookCheck stamps in UpdateChecker
     * on whole-run success only (see UpdateChecker.checkAll).
     */
    override suspend fun checkUpdate(bookId: String): UpdateCheck {
        if (withContext(ioDispatcher) { db.books().book(bookId) } == null) {
            return UpdateCheck.Failed(java.io.IOException("not cached"))
        }
        val freshSize: Int = try {
            withContext(ioDispatcher) { detail(bookId).chapters.size }
        } catch (e: CancellationException) {
            throw e
        } catch (e: TocShrunkException) {
            withContext(ioDispatcher) {
                dbWrite.withLock {
                    val cur = db.books().book(bookId)
                    if (cur != null) db.books().updateCheckState(bookId, cur.seenTotal, cur.newCount, System.currentTimeMillis())
                }
            }
            return UpdateCheck.SkippedShrink
        } catch (e: Exception) {
            return UpdateCheck.Failed(e)
        }
        return withContext(ioDispatcher) {
            dbWrite.withLock {
                val cur = db.books().book(bookId) ?: return@withLock UpdateCheck.Failed(java.io.IOException("deleted"))
                val now = System.currentTimeMillis()
                if (freshSize == 0) {
                    // Block page / layout change: keep badge + baseline, stamp time
                    // so this book sorts last next run instead of wedging oldest-first.
                    db.books().updateCheckState(bookId, cur.seenTotal, cur.newCount, now)
                    return@withLock UpdateCheck.SkippedEmpty
                }
                if (cur.seenTotal == 0) {
                    // First baseline: no badge, remember current size.
                    // Upgrade tradeoff by design: seed from fresh (no false badge);
                    // pre-upgrade growth is missed once — false positives are worse.
                    db.books().updateCheckState(bookId, freshSize, 0, now)
                    UpdateCheck.Ok(0)
                } else {
                    val n = (freshSize - cur.seenTotal).coerceAtLeast(0)
                    db.books().updateCheckState(bookId, cur.seenTotal, n, now)
                    UpdateCheck.Ok(n)
                }
            }
        }
    }

    /**
     * Bounded background run: visible shelf only (cached > 0), oldest-checked
     * first, at most [limit] books, sequential with crawlDelay between fetches.
     * TOC-only skeletons skip without timestamp bump so they never starve
     * visible badges. Per-book failures are swallowed (skip) so one Cloudflare
     * block never fails the whole run. Init-query failure throws (whole-run
     * failure, not silent success) — callers map it to footer/retry.
     * Cancellation always propagates.
     */
    override suspend fun checkAllUpdates(limit: Int): CheckAllResult = withContext(ioDispatcher) {
        // Init queries throw: empty shelf returns empty success, DB down throws.
        val ordered = db.books().booksByCheckTime()
        val stats = db.chapters().statsByBook()
        val ids = visibleIds(ordered, stats, limit)
        var fetchedAny = false
        val per = mutableMapOf<String, Int>()
        var books = 0
        var chapters = 0
        for (id in ids) {
            // No exists() probe here: checkUpdate() already bails on
            // missing rows ("not cached"/"deleted") without network,
            // so an extra EXISTS per book only doubles DB reads.
            if (fetchedAny) {
                try {
                    crawlDelay()
                } catch (e: CancellationException) {
                    throw e
                }
            }
            val res = try {
                checkUpdate(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                continue
            }
            fetchedAny = true
            if (res is UpdateCheck.Ok && res.newCount > 0) {
                per[id] = res.newCount
                books++
                chapters += res.newCount
            }
        }
        CheckAllResult(checked = ids.size, newBooks = books, newChapters = chapters, perBook = per)
    }

    /**
     * User opened Detail: baseline advances to current TOC, badge clears. Serialized with checks.
     * Reads countByBook (not a caller-passed size) because detail()/replaceToc already flushed
     * fresh chapters under dbWrite before Ready paints; same lock keeps this consistent.
     */
    override suspend fun markSeen(bookId: String) = withContext(ioDispatcher) {
        dbWrite.withLock {
            val total = try {
                db.chapters().countByBook(bookId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "markSeen count failed for $bookId", e)
                return@withLock
            }
            if (total == 0) return@withLock
            val cur = db.books().book(bookId) ?: return@withLock
            // Idempotent: already at baseline with no badge → no UPDATE,
            // so repeat opens don't churn libraryFlow/bookFlow recompose.
            if (cur.seenTotal == total && cur.newCount == 0) return@withLock
            db.books().updateCheckState(bookId, total, 0, cur.lastCheckedAt)
        }
    }

    override suspend fun markSeenIfCovered(bookId: String) = withContext(ioDispatcher) {
        dbWrite.withLock {
            val cur = db.books().book(bookId) ?: return@withLock
            val counts = try {
                db.chapters().countByBook(bookId) to db.chapters().cachedCount(bookId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "markSeenIfCovered count failed for $bookId", e)
                return@withLock
            }
            val (total, cached) = counts
            // Not covered → the badge stays up: that is the whole point of this
            // variant (see RepoApi.markSeenIfCovered).
            if (total == 0 || cached < total) return@withLock
            if (cur.seenTotal == total && cur.newCount == 0) return@withLock
            db.books().updateCheckState(bookId, total, 0, cur.lastCheckedAt)
        }
    }

    override suspend fun deleteBook(bookId: String) = withContext(ioDispatcher) {
        dbWrite.withLock {
            db.deleteBookFull(bookId)
        }
    }

    /** Atomic wipe via [AppDb.clearAllFull]. */
    override suspend fun clearAll() = withContext(ioDispatcher) {
        dbWrite.withLock {
            db.clearAllFull()
        }
    }
}
