package cc.uukanshu.ui.detail

import cc.uukanshu.data.repo.BookRepo
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.uukanshu.core.Display
import cc.uukanshu.core.Errors
import cc.uukanshu.data.convert.T2S
import cc.uukanshu.data.download.BookDownloadManager
import cc.uukanshu.data.export.EpubExporter
import cc.uukanshu.data.parse.Parser
import cc.uukanshu.di.RepoApi
import cc.uukanshu.di.PrefsApi
import cc.uukanshu.data.repo.TocSource
import cc.uukanshu.data.repo.TocState
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "DetailVM"

class DetailViewModel(
    private val repo: RepoApi,
    private val prefs: PrefsApi,
    private val t2s: T2S,
    private val bookId: String,
    private val downloads: BookDownloadManager,
    private val exporter: EpubExporter,
) : ViewModel() {
    /** Load split from live overlays (progress/badges/bookmark compose orthogonally). */
    sealed interface Load {
        data object Loading : Load
        data class Failed(val message: String) : Load
        data class Ready(
            val meta: Parser.BookMeta,
            val chapters: List<Parser.ChapterRef>,
            val offline: Boolean = false,
            val refreshing: Boolean = false,
            /**
             * Refresh is stalled on the shrink guard — the one Stale cause no
             * retry can clear (its baseline is the cached row count), so the
             * screen offers the user-confirmed [forceResync] for it. Survives a
             * run that reached no verdict ([canResyncAfter]); only an observed
             * fetch clears it. See [cc.uukanshu.data.repo.TocState.StaleReason].
             */
            val canResync: Boolean = false,
        ) : Load
    }

    /**
     * Export overlay: one VM-scoped job. The screen consumes [Ready] after
     * handing the file to the share sheet; a failure stays until the next tap.
     */
    sealed interface Export {
        data object Idle : Export
        data class Running(val done: Int, val total: Int) : Export
        data class Ready(val file: File) : Export
        data class Failed(val message: String) : Export
    }

    data class Ui(
        val load: Load = Load.Loading,
        val downloading: Boolean = false,
        val done: Int = 0,
        val downloadTotal: Int = 0,
        val downloadError: String? = null,
        val simplified: Boolean = false,
        val cached: Set<Long> = emptySet(),
        val bookmark: BookRepo.Bookmark? = null,
        // 追更 overlay: badge count from Room, cleared by markSeen after paint.
        val newCount: Int = 0,
        val export: Export = Export.Idle,
        // Chapter-list paging (display-only, see ChapterPaging): page is
        // 0-based and coerced against the live TOC on every load emission,
        // so a shrink/resync can never strand the list on a vanished page.
        val chapterSort: ChapterSort = ChapterSort.ASC,
        val chapterPage: Int = 0,
        // In-page row index for the bookmark jump (row 0 = first row of the
        // page); null scrolls to the chapter controls instead of a row.
        val scrollChapterRow: Int? = null,
        // Bumped only by user paging actions; the screen scrolls to the
        // chapter controls on change. Load emissions never bump it, so
        // opening the screen never auto-scrolls past the header.
        val scrollSignal: Int = 0,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui
    // Serialized refresh (last-tapped wins); independent of download jobs.
    // TocSource owns the stale-while-revalidate policy (single cold producer,
    // one terminal emission per run — see TocState); this VM only maps states.
    private var refreshJob: kotlinx.coroutines.Job? = null
    private var exportJob: Job? = null
    private val tocSource = TocSource(repo)

    init {
        viewModelScope.launch {
            _ui.update { it.copy(simplified = prefs.simplified.first()) }
            refresh()
        }
        // Live 追更 badge: Room source of truth, clears via markSeen below.
        viewModelScope.launch {
            try {
                repo.bookInfoFlow(bookId).collect { info ->
                    _ui.update { it.copy(newCount = info?.newCount ?: 0) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "bookInfoFlow failed for $bookId", e)
            }
        }
        // Live badges/bookmark/download re-attach (survive nav).
        // Each collector guards its own flow: a Room throw must log, never kill
        // the child and freeze badges/bookmark with no UI signal (see bookInfoFlow).
        viewModelScope.launch {
            try {
                repo.cachedPositionsFlow(bookId).collect { positions ->
                    _ui.update { it.copy(cached = positions) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "cachedPositionsFlow failed for $bookId", e)
            }
        }
        // Live bookmark by stable pageId: reader auto-saves on every
        // successful open, so the continue button stays correct across
        // TOC shifts (position alone would misdirect after inserts).
        viewModelScope.launch {
            try {
                repo.bookmarkFlow(bookId).collect { bm ->
                    _ui.update { it.copy(bookmark = bm) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "bookmarkFlow failed for $bookId", e)
            }
        }
        // Re-attach to app-scoped download. On successful finish
        // (was downloading, now idle, no error, done>=total) advance the
        // 追更 baseline so the banner clears without leave/re-enter.
        // Cancel/failure keeps the badge (done<total or error!=null).
        viewModelScope.launch {
            var prevDownloading = false
            downloads.observe(bookId).collect { st ->
                if (st == null) return@collect
                val was = prevDownloading
                prevDownloading = st.downloading
                _ui.update {
                    it.copy(
                        downloading = st.downloading,
                        done = st.done,
                        downloadTotal = st.total,
                        downloadError = st.error,
                    )
                }
                if (was && !st.downloading && st.error == null && st.total > 0 && st.done >= st.total) {
                    // Coverage is decided against the live TOC under the repo's
                    // write lock, not against this screen's snapshot: a background
                    // 追更 check can merge a chapter after the download finished,
                    // and a count comparison here would then clear the badge for a
                    // chapter nobody downloaded or saw (see RepoApi.markSeenIfCovered).
                    try {
                        repo.markSeenIfCovered(bookId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "markSeenIfCovered after download failed for $bookId", e)
                    }
                }
            }
        }
    }

    /**
     * Refresh = one producer run (last-tapped wins via refreshJob cancel).
     * Maps TocState emissions to Load — offline/refreshing are derived, never
     * tracked — and clears the 追更 badge exactly on accepted Fresh:
     * failed loads keep the badge signal, as before.
     *
     * [allowShrink] is the user-confirmed 重新同步章節列表 path ([forceResync]);
     * the default keeps the guard on.
     */
    fun refresh(allowShrink: Boolean = false) {
        // Refresh never cancels downloads (independent jobs).
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            tocSource.toc(bookId, allowShrink).collect { st ->
                _ui.update { prev ->
                    when (st) {
                        is TocState.Loading -> prev.copy(load = Load.Loading)
                        is TocState.Ready -> prev.copy(
                            load = Load.Ready(
                                meta = st.meta,
                                chapters = st.chapters,
                                offline = st.phase == TocState.Phase.Stale,
                                refreshing = st.phase == TocState.Phase.Syncing,
                                canResync = canResyncAfter(st, prev.load),
                            ),
                            chapterPage = ChapterPaging.clampPage(prev.chapterPage, st.chapters.size),
                        )
                        is TocState.Failed -> prev.copy(load = Load.Failed(st.message))
                    }
                }
                if (st is TocState.Ready && st.phase == TocState.Phase.Fresh) {
                    try {
                        repo.markSeen(bookId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "markSeen after paint failed for $bookId", e)
                    }
                }
            }
        }
    }

    /**
     * The resync offer only moves on an observed run: a fetch that threw (or is
     * still in flight) learned nothing about the shrink, and the guard's baseline
     * cannot move by itself — dropping the flag there would hide the only way out
     * exactly when a confirmed run failed on the network. [TocState.Phase.Fresh]
     * clears it; so does [TocState.StaleReason.Empty], because an empty fresh TOC
     * is refused on both paths (no confirmation may wipe a chapter list on a
     * block page), i.e. the guard is not the blocker and a later fetch heals it.
     */
    private fun canResyncAfter(st: TocState.Ready, prev: Load): Boolean = when {
        st.phase == TocState.Phase.Fresh -> false
        st.staleReason == TocState.StaleReason.Shrunk -> true
        st.staleReason == TocState.StaleReason.Empty -> false
        // Syncing (no verdict yet) or Stale(Error: the fetch threw): keep the last one.
        else -> (prev as? Load.Ready)?.canResync == true
    }

    /**
     * 重新同步章節列表 — the only way out of a stalled shrink guard ([Load.Ready.canResync]):
     * the user confirms that the online chapter list is the truth, so this run may
     * accept a list shorter than the cache and prune what the site dropped. A run
     * that fails leaves the offer up (that stall is still there; see [canResyncAfter]).
     */
    fun forceResync() = refresh(allowShrink = true)

    /** Manual full-novel download: app-scoped, survives leaving detail. */
    fun downloadAll() {
        if (_ui.value.downloading) return
        // Seed from retained manager progress: a failed done/total stays
        // visible until fresh callbacks arrive instead of flashing 0/0.
        val retained = downloads.states.value[bookId]
        _ui.update {
            it.copy(
                downloading = true,
                done = retained?.done ?: 0,
                downloadTotal = retained?.total ?: 0,
                downloadError = null,
            )
        }
        downloads.start(bookId)
    }

    fun cancelDownload() {
        downloads.cancel(bookId)
        // Manager publishes downloading=false; reflect instantly for snappy UI.
        _ui.update { it.copy(downloading = false) }
    }

    /**
     * One local export at a time. The job is VM-scoped: leaving Detail cancels
     * it, and the exporter deletes the temp file. The cached overlay is a fast
     * guard only; the exporter re-reads the DB and fails typed if it is gone.
     */
    fun exportEpub() {
        if (exportJob?.isActive == true) return
        if (_ui.value.export is Export.Ready) return
        if (_ui.value.cached.isEmpty()) return
        val total = _ui.value.cached.size
        val simplified = _ui.value.simplified
        _ui.update { it.copy(export = Export.Running(0, total)) }
        exportJob = viewModelScope.launch {
            try {
                val file = exporter.export(bookId, simplified) { done, count ->
                    _ui.update { it.copy(export = Export.Running(done, count)) }
                }
                _ui.update { it.copy(export = Export.Ready(file)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update { it.copy(export = Export.Failed(Errors.friendly(e))) }
            }
        }
    }

    /** One-shot handoff: the share sheet owns the file after this call. */
    fun consumeExport() {
        _ui.update { if (it.export is Export.Ready) it.copy(export = Export.Idle) else it }
    }

    /** A share-sheet launch failure is user-visible, never a crash. */
    fun onShareFailed(e: Exception) {
        _ui.update { it.copy(export = Export.Failed(Errors.friendly(e))) }
    }

    fun displayTitle(raw: String): String =
        Display.text(t2s, raw, _ui.value.simplified)

    /** Continue target resolved against the live TOC (pageId first). */
    fun continueChapter(chapters: List<Parser.ChapterRef>): Parser.ChapterRef? =
        BookRepo.resolveBookmark(chapters, _ui.value.bookmark)

    fun isBookmarked(c: Parser.ChapterRef): Boolean {
        val bm = _ui.value.bookmark ?: return false
        if (bm.pageId != 0L) return c.pageId == bm.pageId
        return c.position == bm.position
    }

    /** Total chapters in the painted list (0 while loading/failed). */
    private fun chapterTotal(): Int = (_ui.value.load as? Load.Ready)?.chapters?.size ?: 0

    fun setChapterSort(sort: ChapterSort) {
        if (sort == _ui.value.chapterSort) return
        _ui.update {
            it.copy(
                chapterSort = sort, chapterPage = 0, scrollChapterRow = null,
                scrollSignal = it.scrollSignal + 1,
            )
        }
    }

    /** 0-based step navigation (prev/next buttons). */
    fun setChapterPage(page: Int) {
        val next = ChapterPaging.clampPage(page, chapterTotal())
        if (next == _ui.value.chapterPage) return
        _ui.update {
            it.copy(
                chapterPage = next, scrollChapterRow = null,
                scrollSignal = it.scrollSignal + 1,
            )
        }
    }

    /** 1-based jump (page dialog / first / last buttons); clamps into range. */
    fun goToPage(page1Based: Int) = setChapterPage(page1Based - 1)

    /** Land on the bookmarked chapter's row under the current sort. */
    fun jumpToBookmark() {
        val ready = _ui.value.load as? Load.Ready ?: return
        val target = continueChapter(ready.chapters) ?: return
        val index = ChapterPaging.chapterIndex(ready.chapters, _ui.value.chapterSort, target) ?: return
        _ui.update {
            it.copy(
                chapterPage = index / ChapterPaging.PAGE_SIZE,
                scrollChapterRow = index % ChapterPaging.PAGE_SIZE,
                scrollSignal = it.scrollSignal + 1,
            )
        }
    }

    /** Denominator for the live progress line: manager total when known. */
    fun progressTotal(liveSize: Int): Int =
        when {
            _ui.value.downloadTotal > 0 -> _ui.value.downloadTotal
            else -> liveSize
        }
}
