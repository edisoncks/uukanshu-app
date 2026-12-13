package cc.uukanshu

import cc.uukanshu.core.TocShrunkException
import cc.uukanshu.data.convert.T2S
import cc.uukanshu.data.download.BookDownloadManager
import cc.uukanshu.data.export.EpubExporter
import cc.uukanshu.data.repo.BookRepo
import cc.uukanshu.di.RepoApi
import cc.uukanshu.ui.detail.ChapterSort
import cc.uukanshu.ui.detail.DetailViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class DetailViewModelTest {
    @get:Rule val main = MainDispatcherRule()
    @get:Rule val tmp = TemporaryFolder()

    private fun manager(
        scope: CoroutineScope,
        downloadFn: suspend (String, (Int, Int) -> Unit) -> Unit = { _, _ -> },
    ) = BookDownloadManager(downloadFn = downloadFn, scope = scope)

    private fun vm(
        repo: RepoApi,
        downloads: BookDownloadManager,
    ) = DetailViewModel(
        repo, MutableFakePrefs(), T2S(), "1", downloads,
        EpubExporter(repo, T2S(), tmp.newFolder(), main.dispatcher),
    )

    private fun idle() {
        main.dispatcher.scheduler.advanceUntilIdle()
    }

    @Test fun freshPaintsReady() = runTest {
        val repo = MutableFakeRepo(fresh = testDetail(101L, 102L))
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load
        assertTrue(load is DetailViewModel.Load.Ready)
        assertEquals(2, (load as DetailViewModel.Load.Ready).chapters.size)
        assertEquals(false, load.refreshing)
    }

    @Test fun emptyFreshKeepsStaleWithOfflineFlag() = runTest {
        val cached = testDetail(101L)
        val repo = MutableFakeRepo(cached = cached, fresh = testDetail())
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load
        assertTrue(load is DetailViewModel.Load.Ready)
        load as DetailViewModel.Load.Ready
        assertEquals(1, load.chapters.size)
        assertEquals(true, load.offline)
    }

    @Test fun syncingShowsRefreshingThinBar() = runTest {
        // Cache paints instantly with the thin bar while the fetch is in flight;
        // the terminal Fresh clears it and grows the rows.
        val gate = CompletableDeferred<Unit>()
        val base = MutableFakeRepo(cached = testDetail(101L, 102L))
        val repo = object : RepoApi by base {
            override suspend fun detail(bookId: String): BookRepo.Detail {
                gate.await()
                return testDetail(101L, 102L, 103L)
            }
        }
        val vm = vm(repo, manager(this))
        idle() // producer suspended at the gate: Syncing must be painted
        val syncing = vm.ui.value.load
        assertTrue("expected Ready thin-bar mid-flight, got $syncing", syncing is DetailViewModel.Load.Ready)
        syncing as DetailViewModel.Load.Ready
        assertEquals(2, syncing.chapters.size)
        assertEquals(true, syncing.refreshing)
        assertEquals(false, syncing.offline)
        gate.complete(Unit)
        idle()
        val fresh = vm.ui.value.load
        assertTrue(fresh is DetailViewModel.Load.Ready)
        fresh as DetailViewModel.Load.Ready
        assertEquals(3, fresh.chapters.size)
        assertEquals(false, fresh.refreshing)
        assertEquals(false, fresh.offline)
    }

    @Test fun networkFailureWithCacheKeepsStaleOffline() = runTest {
        // Failed refresh never wipes painted cache: rows stay, 離線模式 flags it.
        val repo = MutableFakeRepo(cached = testDetail(101L, 102L), failure = IOException("network down"))
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load
        assertTrue(load is DetailViewModel.Load.Ready)
        load as DetailViewModel.Load.Ready
        assertEquals(2, load.chapters.size)
        assertEquals(true, load.offline)
        assertEquals(false, load.refreshing)
    }

    @Test fun stalledShrinkOffersResyncAndForcedRunClearsIt() = runTest {
        // The shrink guard's baseline is the cached row count, so its Stale state
        // can never clear itself: Detail flags it (canResync), and the confirmed
        // run goes through detailAcceptingShrink, which serves the short list.
        val repo = MutableFakeRepo(
            cached = testDetail(101L, 102L),
            failure = TocShrunkException(2, 1),
            shrinkAccepted = testDetail(101L),
        )
        val vm = vm(repo, manager(this))
        idle()
        var load = vm.ui.value.load as DetailViewModel.Load.Ready
        assertEquals(true, load.offline)
        assertEquals(true, load.canResync)
        assertEquals(2, load.chapters.size)

        vm.forceResync()
        idle()
        load = vm.ui.value.load as DetailViewModel.Load.Ready
        assertEquals(false, load.offline)
        assertEquals(false, load.canResync)
        assertEquals(1, load.chapters.size)
        assertEquals(1, repo.forcedDetailCalls)
    }

    @Test fun plainOfflineStaleIsNotResyncable() = runTest {
        // A network failure heals by itself, and the override is destructive
        // (prunes what the site dropped), so it must stay hidden for it.
        val repo = MutableFakeRepo(cached = testDetail(101L, 102L), failure = IOException("down"))
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load as DetailViewModel.Load.Ready
        assertEquals(true, load.offline)
        assertEquals(false, load.canResync)
    }

    @Test fun failedForcedResyncKeepsTheOffer() = runTest {
        // The confirmed run can fail on the network while the stall stays put:
        // Stale(Error) learned nothing new, and the guard's baseline cannot move
        // by itself — hiding the offer there would be the same dead end again,
        // and exactly when the user had just asked for the override.
        val repo = MutableFakeRepo(
            cached = testDetail(101L, 102L),
            failure = TocShrunkException(2, 1),
            shrinkFailure = IOException("down"),
        )
        val vm = vm(repo, manager(this))
        idle()
        assertEquals(true, (vm.ui.value.load as DetailViewModel.Load.Ready).canResync)

        vm.forceResync()
        idle()
        val load = vm.ui.value.load as DetailViewModel.Load.Ready
        assertEquals(true, load.offline)
        assertEquals(true, load.canResync)
        assertEquals(2, load.chapters.size)
        assertEquals(1, repo.forcedDetailCalls)
    }

    @Test fun observedEmptyStaleClearsTheOffer() = runTest {
        // Stale(Empty) is an observed verdict, not a failed run: an empty fresh
        // TOC is refused on both paths (block page), so the guard is not the
        // blocker and the offer must not linger as if it could help.
        val repo = MutableFakeRepo(
            cached = testDetail(101L, 102L),
            failure = TocShrunkException(2, 1),
            shrinkAccepted = testDetail(),
        )
        val vm = vm(repo, manager(this))
        idle()
        assertEquals(true, (vm.ui.value.load as DetailViewModel.Load.Ready).canResync)

        vm.forceResync()
        idle()
        val load = vm.ui.value.load as DetailViewModel.Load.Ready
        assertEquals(true, load.offline)
        assertEquals(false, load.canResync)
        assertEquals(2, load.chapters.size)
    }

    @Test fun markSeenClearsExactlyOnFresh() = runTest {
        // The 追更 badge clears once per accepted Fresh run (manual retry included).
        val repo = MutableFakeRepo(fresh = testDetail(101L, 102L))
        val vm = vm(repo, manager(this))
        idle()
        assertEquals(listOf("1"), repo.markSeenCalls)
        vm.refresh()
        idle()
        assertEquals(listOf("1", "1"), repo.markSeenCalls)
    }

    @Test fun markSeenKeptOnFailedLoads() = runTest {
        // Empty/shrunken/failed refresh keeps the badge signal: no markSeen.
        val failed = MutableFakeRepo(cached = testDetail(101L), failure = IOException("network down"))
        vm(failed, manager(this))
        idle()
        assertTrue(failed.markSeenCalls.isEmpty())
        val empty = MutableFakeRepo(cached = testDetail(101L), fresh = testDetail())
        vm(empty, manager(this))
        idle()
        assertTrue(empty.markSeenCalls.isEmpty())
    }

    @Test fun failureWithoutCacheShowsFailed() = runTest {
        val repo = MutableFakeRepo(failure = IOException("network down"))
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load
        assertTrue(load is DetailViewModel.Load.Failed)
    }

    @Test fun restartSeedsRetainedManagerProgress() = runTest {
        // A failed 500/1000 must show 500/1000 on restart, never flash 0/0.
        val repo = MutableFakeRepo(fresh = testDetail(101L))
        val downloads = manager(this, downloadFn = { _, _ ->
            kotlinx.coroutines.awaitCancellation()
        })
        downloads.seedForTest(
            "1",
            BookDownloadManager.State(downloading = false, done = 500, total = 1000, error = "boom"),
        )
        val vm = vm(repo, downloads)
        idle()
        vm.downloadAll()
        idle()
        assertTrue(downloads.isDownloading("1"))
        assertEquals(true, vm.ui.value.downloading)
        assertEquals(500, vm.ui.value.done)
        assertEquals(1000, vm.ui.value.downloadTotal)
        assertEquals(null, vm.ui.value.downloadError)
        downloads.cancel("1")
        idle()
    }

    @Test fun completedDownloadClearsTheBadgeThroughTheCoverageVariant() = runTest {
        // The post-download clear must use markSeenIfCovered, never markSeen: a
        // background 追更 check can merge a chapter between the download's last
        // read and this point, and the Fresh-TOC variant would clear the badge
        // for a chapter nobody downloaded or saw.
        val repo = MutableFakeRepo(fresh = testDetail(101L, 102L))
        val downloads = manager(this)
        downloads.seedForTest(
            "1",
            BookDownloadManager.State(downloading = true, done = 0, total = 2),
        )
        val vm = vm(repo, downloads)
        idle()
        // The Fresh-TOC paint has its own markSeen call; only this one exists so far.
        val freshMarkSeen = repo.markSeenCalls.size

        downloads.seedForTest(
            "1",
            BookDownloadManager.State(downloading = false, done = 2, total = 2),
        )
        idle()

        assertEquals(listOf("1"), repo.markSeenIfCoveredCalls)
        assertEquals(
            "the post-download clear must not use the Fresh-TOC variant",
            freshMarkSeen,
            repo.markSeenCalls.size,
        )
        downloads.cancel("1")
        idle()
    }

    @Test fun vanishedBookmarkHidesContinue() = runTest {
        // Deleted chapter: no continue target, never the neighbor at position 1.
        val base = MutableFakeRepo(cached = testDetail(101L, 102L), fresh = testDetail(101L, 102L))
        val repo = object : RepoApi by base {
            override fun bookmarkFlow(bookId: String): Flow<BookRepo.Bookmark?> =
                flowOf(BookRepo.Bookmark(position = 1, pageId = 999L))
        }
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load
        assertTrue(load is DetailViewModel.Load.Ready)
        load as DetailViewModel.Load.Ready
        assertEquals(null, vm.continueChapter(load.chapters))
    }

    @Test fun downloadDelegatesToManager() = runTest {
        val repo = MutableFakeRepo(fresh = testDetail(101L))
        val downloads = manager(this, downloadFn = { _, _ ->
            kotlinx.coroutines.awaitCancellation()
        })
        val vm = vm(repo, downloads)
        idle()
        vm.downloadAll()
        idle()
        assertTrue(downloads.isDownloading("1"))
        vm.cancelDownload()
        idle()
        assertEquals(false, downloads.isDownloading("1"))
    }

    @Test fun badgeAndBookmarkFlowFailuresDoNotKillDetail() = runTest {
        // Room flow throw must be caught+logged per-collector, never crash the
        // VM or freeze Ready content. Why: two collectors used to lack try/catch.
        val base = MutableFakeRepo(fresh = testDetail(101L, 102L))
        val repo = object : RepoApi by base {
            override fun cachedPositionsFlow(bookId: String): Flow<Set<Long>> =
                kotlinx.coroutines.flow.flow { throw IOException("db down") }
            override fun bookmarkFlow(bookId: String): Flow<BookRepo.Bookmark?> =
                kotlinx.coroutines.flow.flow { throw IOException("db down") }
        }
        val vm = vm(repo, manager(this))
        idle()
        val load = vm.ui.value.load
        assertTrue("Ready content must survive flow failures, got $load", load is DetailViewModel.Load.Ready)
        assertEquals(2, (load as DetailViewModel.Load.Ready).chapters.size)
    }

    private fun ids(n: Int): LongArray = (1..n).map { 1000L + it }.toLongArray()

    @Test fun pagingDefaultsAndLoadNeverBumpsScrollSignal() = runTest {
        // Entry must not auto-scroll: only user paging actions bump the signal.
        val repo = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val vm = vm(repo, manager(this))
        idle()
        assertEquals(ChapterSort.ASC, vm.ui.value.chapterSort)
        assertEquals(0, vm.ui.value.chapterPage)
        assertEquals(0, vm.ui.value.scrollSignal)
        vm.refresh()
        idle()
        assertEquals(0, vm.ui.value.scrollSignal)
    }

    @Test fun sortToggleResetsPageAndBumpsSignalOnce() = runTest {
        val repo = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val vm = vm(repo, manager(this))
        idle()
        vm.goToPage(3)
        assertEquals(2, vm.ui.value.chapterPage)
        assertEquals(1, vm.ui.value.scrollSignal)
        vm.setChapterSort(ChapterSort.DESC)
        assertEquals(ChapterSort.DESC, vm.ui.value.chapterSort)
        assertEquals(0, vm.ui.value.chapterPage)
        assertEquals(null, vm.ui.value.scrollChapterRow)
        assertEquals(2, vm.ui.value.scrollSignal)
        vm.setChapterSort(ChapterSort.DESC) // same sort: full no-op
        assertEquals(2, vm.ui.value.scrollSignal)
    }

    @Test fun goToPageClampsAndSamePageIsNoOp() = runTest {
        val repo = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val vm = vm(repo, manager(this))
        idle()
        vm.goToPage(999)
        assertEquals(2, vm.ui.value.chapterPage)
        assertEquals(1, vm.ui.value.scrollSignal)
        vm.goToPage(3) // already on the clamped page
        assertEquals(1, vm.ui.value.scrollSignal)
        vm.goToPage(0) // clamps to page 1 (0-based 0)
        assertEquals(0, vm.ui.value.chapterPage)
        assertEquals(2, vm.ui.value.scrollSignal)
        vm.goToPage(-5) // clamps to the same page 1: no-op
        assertEquals(2, vm.ui.value.scrollSignal)
    }

    @Test fun refreshShrinkClampsThePage() = runTest {
        // On the last page of 250, a resync to 120 chapters must land on the
        // new last page (index 1), never strand on the vanished index 2.
        val repo = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val vm = vm(repo, manager(this))
        idle()
        vm.goToPage(3)
        assertEquals(2, vm.ui.value.chapterPage)
        repo.fresh = testDetail(*ids(120))
        vm.refresh()
        idle()
        val load = vm.ui.value.load as DetailViewModel.Load.Ready
        assertEquals(120, load.chapters.size)
        assertEquals(1, vm.ui.value.chapterPage)
    }

    @Test fun jumpToBookmarkLandsOnItsPageInBothSorts() = runTest {
        // Chapter 150: ASC page 1 (index 149); DESC page 1 (index 100).
        val base = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val repo = object : RepoApi by base {
            override fun bookmarkFlow(bookId: String): Flow<BookRepo.Bookmark?> =
                flowOf(BookRepo.Bookmark(position = 150, pageId = 1150L))
        }
        val vm = vm(repo, manager(this))
        idle()
        vm.jumpToBookmark()
        assertEquals(1, vm.ui.value.chapterPage)
        // Chapter 150 is index 149 ascending: in-page row 49 of page 1.
        assertEquals(49, vm.ui.value.scrollChapterRow)
        assertEquals(1, vm.ui.value.scrollSignal)
        vm.setChapterSort(ChapterSort.DESC)
        assertEquals(0, vm.ui.value.chapterPage)
        assertEquals(null, vm.ui.value.scrollChapterRow)
        vm.jumpToBookmark()
        assertEquals(1, vm.ui.value.chapterPage)
        // Descending index of chapter 150 is 100: first row of page 1.
        assertEquals(0, vm.ui.value.scrollChapterRow)
    }

    @Test fun jumpToBookmarkAlreadyOnPageStillSignalsScroll() = runTest {
        // Already on the bookmark's page: the page stays, but the tap still
        // scrolls back to the chapter controls (signal bumps).
        val base = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val repo = object : RepoApi by base {
            override fun bookmarkFlow(bookId: String): Flow<BookRepo.Bookmark?> =
                flowOf(BookRepo.Bookmark(position = 150, pageId = 1150L))
        }
        val vm = vm(repo, manager(this))
        idle()
        vm.goToPage(2) // chapter 150 lives on 1-based page 2 (index 1)
        assertEquals(1, vm.ui.value.chapterPage)
        assertEquals(1, vm.ui.value.scrollSignal)
        vm.jumpToBookmark()
        assertEquals(1, vm.ui.value.chapterPage)
        assertEquals(49, vm.ui.value.scrollChapterRow)
        assertEquals(2, vm.ui.value.scrollSignal)
    }

    @Test fun jumpToBookmarkVanishedChapterIsNoOp() = runTest {
        val base = MutableFakeRepo(fresh = testDetail(*ids(250)))
        val repo = object : RepoApi by base {
            override fun bookmarkFlow(bookId: String): Flow<BookRepo.Bookmark?> =
                flowOf(BookRepo.Bookmark(position = 1, pageId = 9999L))
        }
        val vm = vm(repo, manager(this))
        idle()
        vm.jumpToBookmark()
        assertEquals(0, vm.ui.value.chapterPage)
        assertEquals(0, vm.ui.value.scrollSignal)
    }
}
