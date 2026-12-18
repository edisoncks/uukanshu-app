package cc.uukanshu

import cc.uukanshu.data.convert.T2S
import cc.uukanshu.data.download.BookDownloadManager
import cc.uukanshu.data.prefs.Prefs
import cc.uukanshu.data.repo.BookRepo
import cc.uukanshu.di.PrefsApi
import cc.uukanshu.ui.home.HomeViewModel
import cc.uukanshu.ui.library.LibraryViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class LibraryViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private fun idle() {
        main.dispatcher.scheduler.advanceUntilIdle()
    }

    private fun book(id: String) = BookRepo.CachedBook(id, id, "Au", total = 2, cached = 2, bytes = 10L)

    @Test fun shelfRendersRows() = runTest {
        val repo = MutableFakeRepo(libraryFlowRows = listOf(book("a"), book("b")))
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        val load = vm.ui.value.load
        assertTrue(load is LibraryViewModel.Load.Shelf)
        assertEquals(listOf("a", "b"), (load as LibraryViewModel.Load.Shelf).books.map { it.id })
    }

    @Test fun deleteDelegatesAndForgets() = runTest {
        val repo = MutableFakeRepo(
            libraryRows = listOf(book("a")),
            libraryFlowRows = listOf(book("a")),
        )
        val downloads = BookDownloadManager({ _, _ -> }, this)
        downloads.seedForTest("a", BookDownloadManager.State(downloading = false, done = 2, total = 2))
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), downloads)
        idle()
        vm.delete("a")
        idle()
        assertEquals(listOf("a"), repo.deleted)
        assertNull(downloads.states.value["a"])
    }

    @Test fun refreshClearsFooterErrorWithoutQuery() = runTest {
        // Single owner: rows come from libraryFlow only. refresh() clears a
        // stale footer error and never queries repo.library() (the old one-shot
        // query raced the flow and clobbered newer emissions with stale results).
        val repo = MutableFakeRepo(
            libraryFlowRows = listOf(book("a")),
            libraryRows = listOf(book("stale")),
        )
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        val libBefore = repo.libraryCalls
        vm.refresh()
        idle()
        assertEquals("refresh must not query", libBefore, repo.libraryCalls)
        val load = vm.ui.value.load
        assertTrue(load is LibraryViewModel.Load.Shelf)
        assertEquals(listOf("a"), (load as LibraryViewModel.Load.Shelf).books.map { it.id })
    }

    @Test fun checkUpdatesFailedShowsRealCause() = runTest {
        // Whole-run init failure must surface the real cause, not generic.
        val repo = MutableFakeRepo(
            libraryFlowRows = listOf(book("a")),
            checkAllFailure = IOException("db down"),
        )
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        vm.checkUpdates(auto = false)
        idle()
        val load = vm.ui.value.load
        assertTrue(load is LibraryViewModel.Load.Shelf)
        load as LibraryViewModel.Load.Shelf
        assertTrue((load.error ?: "").contains("db down"))
        assertEquals(false, vm.ui.value.checking)
    }

    @Test fun checkUpdatesAutoSuppressesFooter() = runTest {
        val repo = MutableFakeRepo(
            libraryFlowRows = listOf(book("a")),
            checkAllFailure = IOException("db down"),
        )
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        vm.checkUpdates(auto = true)
        idle()
        val load = vm.ui.value.load
        assertTrue(load is LibraryViewModel.Load.Shelf)
        load as LibraryViewModel.Load.Shelf
        assertEquals(null, load.error)
    }

    @Test fun doubleTapRunsOnce() = runTest {
        // Single Main-guard: two synchronous taps before idle run once.
        val repo = MutableFakeRepo(libraryFlowRows = listOf(book("a")))
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        vm.checkUpdates()
        vm.checkUpdates()
        // Guard is synchronous (checking=true) even though the repo call
        // runs in viewModelScope after idle.
        assertEquals(true, vm.ui.value.checking)
        idle()
        assertEquals(1, repo.checkAllCalls)
        assertEquals(false, vm.ui.value.checking)
        vm.checkUpdates()
        idle()
        assertEquals(2, repo.checkAllCalls)
    }

    @Test fun onOpenThrottledSkipsCheck() = runTest {
        // Recent check → no query (rows come from flow), no network.
        val repo = MutableFakeRepo(
            libraryRows = listOf(book("a")),
            libraryFlowRows = listOf(book("a")),
        )
        val prefs = MutableFakePrefs(bookCheck = System.currentTimeMillis())
        val vm = LibraryViewModel(repo, prefs, T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        val libBefore = repo.libraryCalls
        vm.onOpen()
        idle()
        assertEquals("rows come from flow, no one-shot query", libBefore, repo.libraryCalls)
        assertEquals(0, repo.checkAllCalls)
    }

    @Test fun onOpenColdRunsCheck() = runTest {
        // Never checked → refresh + silent check, stamp written.
        val repo = MutableFakeRepo(
            libraryRows = listOf(book("a")),
            libraryFlowRows = listOf(book("a")),
        )
        val prefs = MutableFakePrefs(bookCheck = 0L)
        val vm = LibraryViewModel(repo, prefs, T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        vm.onOpen()
        idle()
        assertEquals(1, repo.checkAllCalls)
        assertEquals(false, vm.ui.value.checking)
    }

    @Test fun onOpenAutoDisabledSkipsCheck() = runTest {
        // Automatic 追更 off: shelf open never hits the network automatically
        // (manual check remains available). Rows come from the flow.
        val repo = MutableFakeRepo(
            libraryRows = listOf(book("a")),
            libraryFlowRows = listOf(book("a")),
        )
        val prefs = MutableFakePrefs(bookCheck = 0L, autoBookEnabled = false)
        val vm = LibraryViewModel(repo, prefs, T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        vm.onOpen()
        idle()
        assertEquals(0, repo.checkAllCalls)
        assertEquals(0, repo.libraryCalls)
    }

    @Test fun manualCheckRunsWhenAutoDisabled() = runTest {
        // The 追更 switch promises manual 檢查更新 always works even when
        // automatic checking is off. Pin that promise.
        val repo = MutableFakeRepo(
            libraryRows = listOf(book("a")),
            libraryFlowRows = listOf(book("a")),
        )
        val prefs = MutableFakePrefs(bookCheck = 0L, autoBookEnabled = false)
        val vm = LibraryViewModel(repo, prefs, T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        vm.checkUpdates(auto = false)
        idle()
        assertEquals(1, repo.checkAllCalls)
        assertTrue((prefs.lastBookCheckSet ?: 0L) > 0L)
    }

    @Test fun prefReadFailureStillRendersShelf() = runTest {
        val repo = MutableFakeRepo(libraryFlowRows = listOf(book("a")))
        val prefs = ThrowingPrefs(failingReads = setOf("simplified"))
        val vm = LibraryViewModel(repo, prefs, T2S(), BookDownloadManager({ _, _ -> }, this))
        idle()
        val load = vm.ui.value.load
        assertTrue("expected Shelf despite pref failure, got $load", load is LibraryViewModel.Load.Shelf)
        assertEquals(listOf("a"), (load as LibraryViewModel.Load.Shelf).books.map { it.id })
        assertEquals(false, vm.ui.value.simplified)
    }

    @Test fun deleteFailureSurfacesErrorAndStillForgets() = runTest {
        val repo = MutableFakeRepo(
            libraryFlowRows = listOf(book("a")),
            deleteFailure = IOException("db down"),
        )
        val downloads = BookDownloadManager({ _, _ -> }, this)
        downloads.seedForTest("a", BookDownloadManager.State(downloading = false, done = 2, total = 2))
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), downloads)
        idle()
        vm.delete("a")
        idle()
        val load = vm.ui.value.load
        assertTrue(load is LibraryViewModel.Load.Shelf)
        load as LibraryViewModel.Load.Shelf
        assertTrue((load.error ?: "").contains("db down"))
        assertNull("follow-up forget must still run after a failed delete", downloads.states.value["a"])
        assertTrue(repo.deleted.isEmpty())
    }

    @Test fun clearFailureSurfacesErrorAndStillForgets() = runTest {
        val repo = MutableFakeRepo(
            libraryFlowRows = listOf(book("a")),
            clearFailure = IOException("db down"),
        )
        val downloads = BookDownloadManager({ _, _ -> }, this)
        downloads.seedForTest("a", BookDownloadManager.State(downloading = false, done = 2, total = 2))
        val vm = LibraryViewModel(repo, MutableFakePrefs(), T2S(), downloads)
        idle()
        vm.clearAll()
        idle()
        val load = vm.ui.value.load as LibraryViewModel.Load.Shelf
        assertTrue((load.error ?: "").contains("db down"))
        assertNull(downloads.states.value["a"])
        assertEquals(0, repo.cleared)
    }
}

class HomeViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    @Test fun sameKeyReturnsSameFlow() {
        val vm = HomeViewModel(MutableFakeRepo(), MutableFakePrefs(), T2S())
        assertSame(vm.pagingFor(0, 1), vm.pagingFor(0, 1))
    }

    @Test fun differentKeysDiffer() {
        val vm = HomeViewModel(MutableFakeRepo(), MutableFakePrefs(), T2S())
        assertNotSame(vm.pagingFor(0, 1), vm.pagingFor(1, 2))
    }

    @Test fun evictsBeyondMaxPagers() {
        val vm = HomeViewModel(MutableFakeRepo(), MutableFakePrefs(), T2S())
        // Fill recent + 10 categories (11 max), then one more forces eviction.
        vm.pagingFor(0, 1)
        for (id in 1..10) vm.pagingFor(1, id)
        assertEquals(HomeViewModel.MAX_PAGERS, vm.pagerCountForTest())
        vm.pagingFor(1, 99)
        assertEquals(HomeViewModel.MAX_PAGERS, vm.pagerCountForTest())
    }

    @Test fun evictionVictimIsDeterministic() {
        // Sorted-first victim among {recent, cat-1..cat-10} is always cat-1,
        // never a random live pager per run (ConcurrentHashMap order).
        val vm = HomeViewModel(MutableFakeRepo(), MutableFakePrefs(), T2S())
        val cat1 = vm.pagingFor(1, 1)
        val recent = vm.pagingFor(0, 1)
        for (id in 2..10) vm.pagingFor(1, id)
        assertEquals(HomeViewModel.MAX_PAGERS, vm.pagerCountForTest())
        vm.pagingFor(1, 99)
        assertEquals(HomeViewModel.MAX_PAGERS, vm.pagerCountForTest())
        assertNotSame(cat1, vm.pagingFor(1, 1))
        assertSame(recent, vm.pagingFor(0, 1))
    }

    @Test fun selectTabMarksPendingTop() {
        val vm = HomeViewModel(MutableFakeRepo(), MutableFakePrefs(), T2S())
        vm.selectTab(1)
        assertEquals(true, vm.consumePendingTop(vm.listKey(1, 1)))
        assertEquals(false, vm.consumePendingTop(vm.listKey(1, 1)))
    }

    @Test fun prefReadFailureDoesNotCrashOrWedge() = runTest {
        val prefs = ThrowingPrefs(failingReads = setOf("simplified", "theme"))
        val vm = HomeViewModel(MutableFakeRepo(), prefs, T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        assertEquals(false, vm.ui.value.simplified)
        assertEquals(Prefs.SYSTEM, vm.ui.value.theme)
    }

    @Test fun liveSimplifiedToggleSurvivesSlowThemeRead() = runTest {
        val base = MutableFakePrefs()
        val themeGate = CompletableDeferred<Unit>()
        val prefs = object : PrefsApi by base {
            override val theme: Flow<String> = flow {
                themeGate.await()
                emit(Prefs.DARK)
            }
        }
        val vm = HomeViewModel(MutableFakeRepo(), prefs, T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        // Simplified changes while the theme flow is still gated.
        base.setSimplified(true)
        main.dispatcher.scheduler.advanceUntilIdle()
        themeGate.complete(Unit)
        main.dispatcher.scheduler.advanceUntilIdle()
        assertEquals(true, vm.ui.value.simplified)
        assertEquals(Prefs.DARK, vm.ui.value.theme)
    }
}
