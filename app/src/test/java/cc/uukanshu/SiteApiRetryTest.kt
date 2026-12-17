package cc.uukanshu

import cc.uukanshu.data.net.BulkFetch
import cc.uukanshu.data.net.SiteApi
import cc.uukanshu.data.net.UukanshuGate
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Retry policy: 408/429/5xx + transport errors retry 3x with backoff;
 * deterministic client errors (404 and friends) and Cloudflare blocks fail
 * fast on attempt 1 (a block never clears inside the retry window).
 */
class SiteApiRetryTest {
    private fun clientFor(code: Int, body: String = "", counter: () -> Unit) = OkHttpClient.Builder()
        .addInterceptor(Interceptor { chain ->
            counter()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code).message("status")
                .body(body.toResponseBody(null))
                .build()
        })
        .build()

    @Test fun notFoundFailsFastWithoutRetry() = runBlocking {
        var attempts = 0
        try {
            SiteApi(clientFor(404) { attempts++ }).get("https://uukanshu.cc/book/1/")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("404"))
        }
        assertEquals("404 must not be retried", 1, attempts)
    }

    @Test fun serverErrorRetriesThreeTimes() = runBlocking {
        var attempts = 0
        try {
            SiteApi(clientFor(500) { attempts++ }).get("https://uukanshu.cc/book/1/")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("500"))
        }
        assertEquals(3, attempts)
    }

    @Test fun callTimeoutsBoundLanesAboveLegitimateWorstCase() {
        // Socket-level bound per lane (see SiteApi companion): each sits above
        // its connect+read sum so healthy-but-slow networks never trip it,
        // with bulk strictly tighter than interactive.
        assertTrue(SiteApi.BULK_CALL_TIMEOUT_S > SiteApi.BULK_CONNECT_TIMEOUT_S + SiteApi.BULK_READ_TIMEOUT_S)
        assertTrue(SiteApi.INTERACTIVE_CALL_TIMEOUT_S > 30L + 30L)
        assertTrue(SiteApi.INTERACTIVE_CALL_TIMEOUT_S > SiteApi.BULK_CALL_TIMEOUT_S)
        assertEquals(90_000L, SiteApi.INTERACTIVE_DEADLINE_MS)
        assertEquals(60_000L, SiteApi.BULK_DEADLINE_MS)
    }

    @Test fun cloudflareBlockFailsFastWithoutRetry() = runBlocking {
        var attempts = 0
        val challenge = "<html><head><title>Just a moment...</title></head><body>cf</body></html>"
        try {
            SiteApi(clientFor(200, challenge) { attempts++ }).get("https://uukanshu.cc/book/1/")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Cloudflare"))
        }
        assertEquals("Cloudflare block must not be retried", 1, attempts)
    }

    @Test fun searchNotFoundFailsFastWithoutRetry() = runBlocking {
        var attempts = 0
        try {
            SiteApi(clientFor(404) { attempts++ }).search("whatever")
            fail("expected IOException")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("404"))
        }
        assertEquals("search 404 must not be retried", 1, attempts)
    }

    @Test fun bulkContextRoutesToBulkClient() = runBlocking {
        var mainCalls = 0
        var bulkCalls = 0
        val api = SiteApi(
            clientFor(200, "ok") { mainCalls++ },
            clientFor(200, "ok") { bulkCalls++ },
        )
        api.get("https://uukanshu.cc/book/1/")
        assertEquals(1, mainCalls)
        assertEquals(0, bulkCalls)
        kotlinx.coroutines.withContext(BulkFetch) {
            api.get("https://uukanshu.cc/book/1/")
        }
        assertEquals(1, mainCalls)
        assertEquals(1, bulkCalls)
    }

    @Test fun totalDeadlineBoundsHangingRequestAndReleasesGate() = runBlocking {
        // A dead network must time out as IOException (not cancel) instead of
        // wedging the lane in Loading; the gate must be free afterwards.
        // Why: withTimeout used to surface TimeoutCancellationException, which
        // ViewModels rethrew as cancel and stuck in Loading with no retry.
        val gate = UukanshuGate()
        val hanging = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                java.util.concurrent.CountDownLatch(1).await()
                throw IOException("unreachable")
            })
            .build()
        val stuck = SiteApi(hanging, hanging, gate, interactiveDeadlineMs = 500L)
        try {
            stuck.get("https://uukanshu.cc/book/1/")
            fail("expected timeout")
        } catch (e: kotlinx.coroutines.CancellationException) {
            fail("deadline must not surface as cancel, got $e")
        } catch (e: IOException) {
            assertTrue(
                "timeout must map to network message, got '${cc.uukanshu.core.Errors.friendly(e)}'",
                cc.uukanshu.core.Errors.friendly(e).contains("網路"),
            )
        }
        var fastCalls = 0
        val fast = SiteApi(clientFor(200, "ok") { fastCalls++ }, clientFor(200, "ok") {}, gate)
        fast.get("https://uukanshu.cc/book/1/")
        assertEquals(1, fastCalls)
    }

    @Test fun genuineCancelStillPropagatesAsCancel() = runBlocking {
        // cancelling the outer job must stay CancellationException (silent cancel,
        // no Error). Only the deadline maps to IOException.
        val gate = UukanshuGate()
        val hanging = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                java.util.concurrent.CountDownLatch(1).await()
                throw IOException("unreachable")
            })
            .build()
        val api = SiteApi(hanging, hanging, gate, interactiveDeadlineMs = 10_000L)
        var sawCancel = false
        val job = launch {
            try {
                api.get("https://uukanshu.cc/book/1/")
            } catch (e: kotlinx.coroutines.CancellationException) {
                // TimeoutCancellationException is a CancellationException subclass;
                // genuine cancel must still arrive here, never as IOException.
                if (e !is kotlinx.coroutines.TimeoutCancellationException) sawCancel = true
                throw e
            }
        }
        delay(100)
        job.cancel()
        job.join()
        assertTrue("genuine cancel must propagate as cancel", sawCancel && job.isCancelled)
    }

    @Test fun outerWithTimeoutStaysCancelNotSocketTimeout() = runBlocking {
        // A caller's withTimeout is cancellation from outside this call, not
        // SiteApi's own deadline: send() must not rebrand it as
        // SocketTimeoutException("timed out after <our deadline>ms").
        val gate = UukanshuGate()
        val hanging = OkHttpClient.Builder()
            .addInterceptor(Interceptor {
                java.util.concurrent.CountDownLatch(1).await()
                throw IOException("unreachable")
            })
            .build()
        val api = SiteApi(hanging, hanging, gate, interactiveDeadlineMs = 60_000L)
        val started = System.nanoTime()
        try {
            kotlinx.coroutines.withTimeout(500L) { api.get("https://uukanshu.cc/book/1/") }
            fail("expected the caller's timeout to fire")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertTrue(
                "outer timeout must surface as TimeoutCancellationException, got $e",
                e is kotlinx.coroutines.TimeoutCancellationException,
            )
        } catch (e: IOException) {
            fail("caller timeout must not become a network timeout: $e")
        }
        // The caller's 500ms timeout must be what fired, not SiteApi's 60s
        // deadline: bound the wait so a regression that ignores the outer
        // timeout fails fast with this message instead of after a minute.
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("caller timeout must fire promptly, took ${elapsedMs}ms", elapsedMs < 5_000)
        // The interrupted attempt must release the single-flight gate.
        var fastCalls = 0
        val fast = SiteApi(clientFor(200, "ok") { fastCalls++ }, clientFor(200, "ok") {}, gate)
        fast.get("https://uukanshu.cc/book/1/")
        assertEquals(1, fastCalls)
    }
}
