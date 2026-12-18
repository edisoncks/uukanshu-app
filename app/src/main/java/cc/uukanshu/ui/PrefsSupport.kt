package cc.uukanshu.ui

import android.util.Log
import cc.uukanshu.core.Errors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach

/**
 * Guards for preference reads and writes. A DataStore failure is logged and
 * must never escape a check or leave a tap guard stuck (docs/ARCHITECTURE.md
 * § Data layers, Prefs); cancellation still propagates in every helper.
 */

/** One-shot pref read: logs an ordinary failure and falls back to [default]. */
suspend fun <T> Flow<T>.firstOrLog(tag: String, key: String, default: T): T = try {
    first()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w(tag, "$key read failed; using default", e)
    default
}

/** Compose read of a prefs flow: logs an ordinary failure and falls back only before the first value. */
fun <T> Flow<T>.catchOrLog(tag: String, key: String, fallback: T): Flow<T> = flow {
    var emitted = false
    this@catchOrLog
        .onEach { emitted = true }
        .catch { e ->
            // Flow.catch hands upstream cancellation to this handler, so rethrow it
            // explicitly. Match the other guards: only ordinary failures fall back.
            if (e is CancellationException) throw e
            if (e !is Exception) throw e
            Log.w(tag, "$key read failed; using default", e)
            // A value that already reached the UI must stay on screen.
            if (!emitted) emit(fallback)
        }
        .collect { emit(it) }
}

/**
 * Runs a side-effecting write (prefs or DB command) without letting an
 * ordinary failure escape as an uncaught crash. Returns the failure so the
 * caller can surface an error state or gate follow-up work that depends on
 * the write succeeding.
 */
suspend fun <T> writeOrLog(tag: String, what: String, block: suspend () -> T): Result<T> =
    Errors.runCatchingExceptCancel(block).onFailure {
        Log.w(tag, "$what failed", it)
    }
