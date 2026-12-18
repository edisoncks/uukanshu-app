package cc.uukanshu

import cc.uukanshu.data.convert.T2S

import cc.uukanshu.data.parse.Parser
import cc.uukanshu.di.RepoApi
import cc.uukanshu.ui.search.SearchViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

class SearchViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private fun advanceSearch() {
        // debounce(400) + flatMapLatest collection, all on Main.
        main.dispatcher.scheduler.advanceTimeBy(600)
        main.dispatcher.scheduler.advanceUntilIdle()
    }

    @Test fun blankQueryStaysIdle() = runTest {
        val vm = SearchViewModel(MutableFakeRepo(), MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("   ")
        main.dispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Idle)
    }

    @Test fun successDedupsById() = runTest {
        val books = listOf(
            Parser.BookItem(id = "1", title = "A"),
            Parser.BookItem(id = "1", title = "A-dup"),
            Parser.BookItem(id = "2", title = "B"),
        )
        val repo = MutableFakeRepo(searchResult = Parser.SearchResult(3, books))
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("key")
        advanceSearch()
        val ui = vm.ui.value
        assertTrue(ui is SearchViewModel.Ui.Success)
        assertEquals(listOf("1", "2"), (ui as SearchViewModel.Ui.Success).books.map { it.id })
    }

    @Test fun retryAfterErrorRefiresSearch() = runTest {
        // Identical-text retry must refire, not conflate away in the query flow.
        val books = listOf(Parser.BookItem(id = "1", title = "A"))
        val base = MutableFakeRepo(searchResult = Parser.SearchResult(1, books))
        var calls = 0
        var failNext = true
        val repo = object : RepoApi by base {
            override suspend fun search(keyword: String): Parser.SearchResult {
                calls++
                if (failNext) {
                    failNext = false
                    throw IOException("offline")
                }
                return base.search(keyword)
            }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("key")
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Error)
        assertEquals(1, calls)
        vm.query("key")
        advanceSearch()
        assertEquals(2, calls)
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
    }

    @Test fun failureShowsError() = runTest {
        val repo = MutableFakeRepo(searchFailure = IOException("offline"))
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("key")
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Error)
    }

    @Test fun errorRetainsRowsAndNextLoadingKeepsThem() = runTest {
        // Success → Error → new query: Error carries last books, Loading picks
        // them up instead of flashing empty spinner.
        // Why: old Error had no books, Error→Loading dropped stale rows.
        val books = listOf(Parser.BookItem(id = "1", title = "A"))
        val base = MutableFakeRepo(searchResult = Parser.SearchResult(1, books))
        var calls = 0
        val secondGate = CompletableDeferred<Unit>()
        val repo = object : RepoApi by base {
            override suspend fun search(keyword: String): Parser.SearchResult {
                if (++calls == 2) throw IOException("offline")
                if (calls == 3) secondGate.await()
                return base.search(keyword)
            }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("first")
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
        vm.query("second")
        advanceSearch()
        val err = vm.ui.value
        assertTrue("expected Error, got $err", err is SearchViewModel.Ui.Error)
        assertEquals(listOf("1"), (err as SearchViewModel.Ui.Error).books.map { it.id })
        vm.query("third")
        main.dispatcher.scheduler.advanceTimeBy(500)
        main.dispatcher.scheduler.runCurrent()
        val loading = vm.ui.value
        assertTrue("expected Loading, got $loading", loading is SearchViewModel.Ui.Loading)
        assertEquals(listOf("1"), (loading as SearchViewModel.Ui.Loading).books.map { it.id })
        secondGate.complete(Unit)
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
    }

    @Test fun loadingKeepsStaleResults() = runTest {
        // New query with results on screen: Loading carries the old books
        // (screen keeps them under a bar) instead of blanking the list.
        val books = listOf(Parser.BookItem(id = "1", title = "A"))
        val base = MutableFakeRepo(searchResult = Parser.SearchResult(1, books))
        val gate = CompletableDeferred<Unit>()
        var searchCalls = 0
        val repo = object : RepoApi by base {
            override suspend fun search(keyword: String): Parser.SearchResult {
                if (++searchCalls == 2) gate.await()
                return base.search(keyword)
            }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("first")
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
        vm.query("second")
        // Past debounce, second search hanging: Loading with stale books.
        main.dispatcher.scheduler.advanceTimeBy(500)
        main.dispatcher.scheduler.runCurrent()
        val loading = vm.ui.value
        assertTrue("expected Loading, got $loading", loading is SearchViewModel.Ui.Loading)
        assertEquals(listOf("1"), (loading as SearchViewModel.Ui.Loading).books.map { it.id })
        gate.complete(Unit)
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
    }

    @Test fun initialLoadingHasNoStaleResults() = runTest {
        val books = listOf(Parser.BookItem(id = "1", title = "A"))
        val base = MutableFakeRepo(searchResult = Parser.SearchResult(1, books))
        val gate = CompletableDeferred<Unit>()
        val repo = object : RepoApi by base {
            override suspend fun search(keyword: String): Parser.SearchResult {
                gate.await()
                return base.search(keyword)
            }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("key")
        main.dispatcher.scheduler.advanceTimeBy(500)
        main.dispatcher.scheduler.runCurrent()
        val loading = vm.ui.value
        assertTrue("expected Loading, got $loading", loading is SearchViewModel.Ui.Loading)
        assertTrue((loading as SearchViewModel.Ui.Loading).books.isEmpty())
        gate.complete(Unit)
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
    }

    @Test fun loadingKeepsStaleResultsAcrossConsecutiveQueries() = runTest {
        // A third query while the second search is still in flight must not
        // blank the stale rows: the previous Loading already carries them.
        val books = listOf(Parser.BookItem(id = "1", title = "A"))
        val base = MutableFakeRepo(searchResult = Parser.SearchResult(1, books))
        val gate = CompletableDeferred<Unit>()
        var searchCalls = 0
        val repo = object : RepoApi by base {
            override suspend fun search(keyword: String): Parser.SearchResult {
                if (++searchCalls >= 2) gate.await()
                return base.search(keyword)
            }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("first")
        advanceSearch()
        assertTrue(vm.ui.value is SearchViewModel.Ui.Success)
        vm.query("second")
        main.dispatcher.scheduler.advanceTimeBy(500)
        main.dispatcher.scheduler.runCurrent()
        val second = vm.ui.value
        assertTrue("expected Loading, got $second", second is SearchViewModel.Ui.Loading)
        assertEquals(listOf("1"), (second as SearchViewModel.Ui.Loading).books.map { it.id })
        // Third query while the second search is still hanging.
        vm.query("third")
        main.dispatcher.scheduler.advanceTimeBy(500)
        main.dispatcher.scheduler.runCurrent()
        val third = vm.ui.value
        assertTrue("expected Loading, got $third", third is SearchViewModel.Ui.Loading)
        assertEquals(
            "consecutive in-flight query must keep the stale rows",
            listOf("1"),
            (third as SearchViewModel.Ui.Loading).books.map { it.id },
        )
        gate.complete(Unit)
        advanceSearch()
    }

    @Test fun clearedQueryIsNotRepaintedByTheInFlightRequest() = runTest {
        // A keystroke must invalidate the in-flight request at once. With the
        // debounce upstream of flatMapLatest the old request stayed live for the
        // whole window, so results for the previous text could be painted under
        // an empty field (ARCHITECTURE.md § Search).
        val gate = CompletableDeferred<Unit>()
        val books = listOf(Parser.BookItem(id = "1", title = "A"))
        val repo = object : RepoApi by MutableFakeRepo() {
            override suspend fun search(keyword: String): Parser.SearchResult {
                gate.await()
                return Parser.SearchResult(1, books)
            }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()

        vm.query("abc")
        main.dispatcher.scheduler.advanceTimeBy(600)
        main.dispatcher.scheduler.advanceUntilIdle()

        vm.query("")
        assertTrue(vm.ui.value is SearchViewModel.Ui.Idle)

        gate.complete(Unit)
        // Past the resume, not past the next debounce: the bug is the stale
        // paint itself, which a later Idle emission would simply overwrite.
        main.dispatcher.scheduler.advanceTimeBy(100)
        assertTrue(
            "results for 'abc' must not appear under an empty field, got ${vm.ui.value}",
            vm.ui.value is SearchViewModel.Ui.Idle,
        )
    }

    @Test fun retypedQueryCannotBeRepaintedByThePreviousRequest() = runTest {
        // The retype path needs its own proof: with distinct payloads, the old
        // request's result is identifiable. Asserting only "two calls happened,
        // final result is the second" passes with the debounce upstream too,
        // because the second request renders the same payload either way.
        val firstGate = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        val repo = object : RepoApi by MutableFakeRepo() {
            override suspend fun search(keyword: String): Parser.SearchResult =
                if (calls.incrementAndGet() == 1) {
                    firstGate.await()
                    Parser.SearchResult(1, listOf(Parser.BookItem(id = "old", title = "OLD")))
                } else {
                    Parser.SearchResult(1, listOf(Parser.BookItem(id = "new", title = "NEW")))
                }
        }
        val vm = SearchViewModel(repo, MutableFakePrefs(), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()

        vm.query("abc")
        main.dispatcher.scheduler.advanceTimeBy(600)
        main.dispatcher.scheduler.advanceUntilIdle() // request 1 parked on the gate

        vm.query("abcd")
        firstGate.complete(Unit) // request 1 answers AFTER the keystroke
        // Past the resume, before the replacement's debounce has elapsed.
        main.dispatcher.scheduler.advanceTimeBy(100)

        val mid = vm.ui.value
        assertTrue(
            "the superseded query must not paint, got $mid",
            mid !is SearchViewModel.Ui.Success || mid.books.none { it.id == "old" },
        )

        advanceSearch()
        val ui = vm.ui.value
        assertTrue("expected the second query's success, got $ui", ui is SearchViewModel.Ui.Success)
        assertEquals(listOf("new"), (ui as SearchViewModel.Ui.Success).books.map { it.id })
        assertEquals(2, calls.get())
    }

    @Test fun prefReadFailureDoesNotCrashOrBlockSearch() = runTest {
        val repo = MutableFakeRepo(
            searchResult = Parser.SearchResult(1, listOf(Parser.BookItem(id = "1", title = "A"))),
        )
        val vm = SearchViewModel(repo, ThrowingPrefs(failingReads = setOf("simplified")), T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        vm.query("key")
        advanceSearch()
        val ui = vm.ui.value
        assertTrue("expected Success despite pref failure, got $ui", ui is SearchViewModel.Ui.Success)
        assertEquals(false, ui.simplified)
    }

    @Test fun liveSimplifiedCollectorFollowsStoredAndToggledValue() = runTest {
        val prefs = MutableFakePrefs(simplified = true)
        val vm = SearchViewModel(MutableFakeRepo(), prefs, T2S())
        main.dispatcher.scheduler.advanceUntilIdle()
        assertEquals(true, vm.ui.value.simplified)
        prefs.setSimplified(false)
        main.dispatcher.scheduler.advanceUntilIdle()
        assertEquals(false, vm.ui.value.simplified)
    }
}
