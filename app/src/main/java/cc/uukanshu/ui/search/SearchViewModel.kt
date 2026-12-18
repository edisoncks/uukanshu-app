package cc.uukanshu.ui.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.util.Log
import cc.uukanshu.core.Display
import cc.uukanshu.data.convert.T2S
import cc.uukanshu.data.parse.Parser
import cc.uukanshu.di.PrefsApi
import cc.uukanshu.di.RepoApi
import cc.uukanshu.core.Errors
import cc.uukanshu.ui.firstOrLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val TAG = "SearchVM"

class SearchViewModel(
    private val repo: RepoApi,
    private val prefs: PrefsApi,
    private val t2s: T2S,
) : ViewModel() {
    /**
     * Sealed states: impossible combinations (loading + error, error +
     * books, spinner-stuck defaults) are unrepresentable. Every `when`
     * over Ui is compiler-checked as exhaustive — adding a state breaks
     * the build until the UI handles it.
     */
    sealed interface Ui {
        val simplified: Boolean
        val totalOrNull: Int?
        data class Idle(override val simplified: Boolean = false) : Ui {
            override val totalOrNull: Int? = null
        }
        data class Loading(
            override val simplified: Boolean,
            override val totalOrNull: Int? = null,
            /** Last results, kept visible under the spinner (stale-while-revalidate). */
            val books: List<Parser.BookItem> = emptyList(),
        ) : Ui
        data class Success(
            val books: List<Parser.BookItem>,
            val total: Int?,
            override val simplified: Boolean,
        ) : Ui {
            override val totalOrNull: Int? = total
        }
        data class Error(
            val message: String,
            override val totalOrNull: Int? = null,
            override val simplified: Boolean,
            /** Last results, kept so the next query can stay stale-while-revalidate. */
            val books: List<Parser.BookItem> = emptyList(),
        ) : Ui
    }

    private fun Ui.withSimplified(v: Boolean): Ui = when (this) {
        is Ui.Idle -> copy(simplified = v)
        is Ui.Loading -> copy(simplified = v)
        is Ui.Success -> copy(simplified = v)
        is Ui.Error -> copy(simplified = v)
    }

    private val _ui = MutableStateFlow<Ui>(Ui.Idle())
    val ui: StateFlow<Ui> = _ui
    // Raw keystrokes, versioned; the pipeline below debounces + cancels superseded
    // searches, so no manual Job/activeQuery guard can be forgotten. The version
    // defeats StateFlow equality conflation: an identical-text retry (e.g. the
    // error-screen button) must refire instead of collapsing into no emission.
    private val queries = MutableStateFlow(0 to "")

    init {
        viewModelScope.launch {
            val simplified = prefs.simplified.firstOrLog(TAG, "simplified", false)
            _ui.update { it.withSimplified(simplified) }
        }
        // Settings owns the toggle now: follow it live so results
        // re-render when the user flips Simplified/Traditional there.
        viewModelScope.launch {
            try {
                prefs.simplified.collect { v -> _ui.update { it.withSimplified(v) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "simplified collect failed", e)
            }
        }
        // flatMapLatest is still experimental; the opt-in sits on this launch so
        // the rest of the class stays on stable API only.
        @OptIn(ExperimentalCoroutinesApi::class)
        viewModelScope.launch {
            queries.flatMapLatest { (_, raw) ->
                flow<Ui> {
                    // The debounce sits INSIDE the swapped-in flow, not upstream of
                    // flatMapLatest. Upstream, a keystroke only reached the swap
                    // after the window elapsed, so the superseded request stayed
                    // live and could paint its results under the new (or cleared)
                    // input. Here the keystroke cancels it at once and the delay
                    // only postpones starting the replacement.
                    delay(SEARCH_DEBOUNCE_MS)
                    val q = raw.trim()
                    if (q.isEmpty()) {
                        emit(Ui.Idle(simplified = _ui.value.simplified))
                        return@flow
                    }
                    val s = _ui.value
                    // Keep stale rows across Error → new query (Error carries
                    // last books, same as Loading/Success) instead of flashing empty.
                    val stale = (s as? Ui.Success)?.books
                        ?: (s as? Ui.Loading)?.books
                        ?: (s as? Ui.Error)?.books
                        ?: emptyList()
                    emit(
                        Ui.Loading(
                            simplified = s.simplified,
                            totalOrNull = s.totalOrNull,
                            books = stale,
                        ),
                    )
                    try {
                        val res = repo.search(q)
                        // No stale-check needed: flatMapLatest cancels the
                        // previous flow at the input event, so a superseded
                        // result is never collected.
                        emit(
                            Ui.Success(
                                books = dedupBooks(res.books), total = res.total,
                                simplified = _ui.value.simplified,
                            ),
                        )
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        // Preserve rows on Error so the next query stays
                        // stale-while-revalidate instead of empty spinner.
                        val prev = _ui.value
                        val prevBooks = (prev as? Ui.Success)?.books
                            ?: (prev as? Ui.Loading)?.books
                            ?: (prev as? Ui.Error)?.books
                            ?: emptyList()
                        emit(
                            Ui.Error(
                                message = Errors.friendly(e),
                                totalOrNull = _ui.value.totalOrNull,
                                simplified = _ui.value.simplified,
                                books = prevBooks,
                            ),
                        )
                    }
                }
            }.collect { _ui.value = it }
        }
    }

    fun display(raw: String): String =
        Display.text(t2s, raw, _ui.value.simplified)

    companion object {
        /** Quiet window before a keystroke becomes a request (see the pipeline above). */
        const val SEARCH_DEBOUNCE_MS = 400L

        /** Drop duplicate cards by stable book id (same live-shift dup source as Home). */
        fun dedupBooks(books: List<Parser.BookItem>): List<Parser.BookItem> =
            books.distinctBy { it.id }
    }

    fun query(q: String) {
        queries.update { (v, _) -> v + 1 to q }
        if (q.isBlank()) {
            // Clear instantly for snappy UX; the debounced pipeline re-emits
            // the same empty state idempotently.
            _ui.value = Ui.Idle(simplified = _ui.value.simplified)
        }
    }
}
