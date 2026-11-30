/*
 * One place where an outbound call is given a name, a time budget and a single failure type.
 *
 * Pedagogical focus: **a timeout is a cancellation, and cancellation is not failure**.
 * `withTimeout` throws `TimeoutCancellationException`, which *is a* `CancellationException`. Code
 * that treats every cancellation as "the caller went away" would therefore swallow a slow upstream
 * silently, and code that catches `Exception` to mean "the upstream broke" would also catch a
 * browser disconnecting mid-request. `withTimeoutOrNull` separates the two: it returns null only for
 * *its own* deadline, and lets every other cancellation keep propagating.
 *
 * Everything that is not a cancellation leaves as an [UpstreamException] carrying the upstream's
 * name and a short reason — never the original message. Ktor's timeout and connect errors include
 * the full request URL, and the Steam URL carries the API key in its query string.
 */
package dev.michaellamb.tutorial.widgets

import dev.michaellamb.tutorial.plugins.meterRegistry
import dev.michaellamb.tutorial.telemetry.Tracing
import io.micrometer.core.instrument.Timer
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.instrumentation.ktor.v3_0.KtorClientTelemetry
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Duration

/** An upstream call failed. [message] is safe to log: a name and a reason, no URL. */
class UpstreamException(val upstream: String, val reason: String) : Exception("$upstream: $reason")

/** Time budgets for a whole call, retries included. */
internal object Budgets {
    val LETTERBOXD: Duration = Duration.ofSeconds(4)
    val GITHUB: Duration = Duration.ofSeconds(4)
    val STEAM: Duration = Duration.ofSeconds(3)
    val KUMA: Duration = Duration.ofSeconds(3)
    val NOW_STORE: Duration = Duration.ofSeconds(3)
    /**
     * Longer than the rest: homelab-bot answers only after Discord has accepted the message, and
     * the call runs off the request path, so waiting costs the admin nothing. Cutting it short
     * would also close the connection and could cancel the bot's post half-way.
     */
    val BOT_HOOK: Duration = Duration.ofSeconds(10)
    /** A write to the store: allowed longer than a read, because a timeout leaves it unknown whether it landed. */
    val NOW_STORE_WRITE: Duration = Duration.ofSeconds(6)
}

/** Wrapper so a block that legitimately returns null is told apart from a timeout. */
private class Done<T>(val value: T)

/**
 * Runs [block] under [budget]. Returns its value, rethrows cancellation untouched, and turns every
 * other outcome (deadline passed, I/O error, bad status, unparseable body) into [UpstreamException].
 */
internal suspend fun <T> upstream(name: String, budget: Duration, block: suspend () -> T): T {
    val sample = Timer.start(meterRegistry)
    val done = try {
        withTimeoutOrNull(budget.toMillis()) { Done(block()) }
    } catch (e: CancellationException) {
        throw e // not timed: the caller left, which says nothing about the upstream
    } catch (e: UpstreamException) {
        sample.stop(upstreamTimer(name, "failed"))
        throw e
    } catch (e: Exception) {
        sample.stop(upstreamTimer(name, "failed"))
        throw UpstreamException(name, e::class.simpleName ?: "error")
    }
    if (done == null) {
        sample.stop(upstreamTimer(name, "timeout"))
        throw UpstreamException(name, "no answer within ${budget.toMillis()} ms")
    }
    sample.stop(upstreamTimer(name, "ok"))
    return done.value
}

/**
 * `tutorial_upstream_requests_seconds{upstream, outcome}`: how long a whole call took, retry
 * included, and how it ended — `ok`, `failed` (error, bad status, unparseable) or `timeout` (the
 * budget ran out). Tagged with the upstream's *name*, never its URL: names are a short fixed list,
 * URLs are not, and each distinct tag value is a new time series someone pays to store.
 */
private fun upstreamTimer(name: String, outcome: String): Timer =
    Timer.builder("tutorial.upstream.requests").tag("upstream", name).tag("outcome", outcome).register(meterRegistry)

/**
 * The body of a 2xx response, or an [UpstreamException] naming the status.
 *
 * Ktor's client does not throw on 4xx/5xx unless `expectSuccess` is set. Without this check a GitHub
 * rate-limit reply (`{"message": …}`) parses as "no commits" and would replace good cached data.
 */
internal suspend fun HttpResponse.bodyOrFail(name: String): String {
    if (!status.isSuccess()) throw UpstreamException(name, "HTTP ${status.value}")
    return bodyAsText()
}

/**
 * Gives one request the whole of [budget], overriding the client-wide per-attempt timeout below.
 * For the calls that are not retried and are worth waiting for (writes, the bot hook).
 */
internal fun HttpRequestBuilder.allow(budget: Duration) {
    timeout {
        requestTimeoutMillis = budget.toMillis()
        socketTimeoutMillis = budget.toMillis()
    }
}

/** Per-attempt timeouts for reads, shorter than the read budgets above so one retry can still fit. */
private const val REQUEST_TIMEOUT_MS = 2_500L
private const val CONNECT_TIMEOUT_MS = 1_500L
private const val RETRY_DELAY_MS = 250L

private fun Throwable.isTimeout(): Boolean =
    this is HttpRequestTimeoutException || this is ConnectTimeoutException || this is SocketTimeoutException ||
        cause?.let { it !== this && it.isTimeout() } == true

/**
 * Timeouts and one retry for the shared widget client.
 *
 * The retry is deliberately narrow. `HttpRequestRetry` retries every HTTP method by default, and
 * this client also sends the admin form's POST to now-store and the POST/DELETE to homelab-bot — a
 * retried POST there is a duplicate note or a duplicate Discord message. So: GET only, once, on a
 * 5xx or a connection error. Not on a timeout (the budget is already spent) and not on 4xx (a rate
 * limit is not helped by asking again).
 */
fun HttpClientConfig<*>.widgetClientDefaults(openTelemetry: OpenTelemetry = Tracing.openTelemetry) {
    // A span per outbound request, carrying `traceparent` so the service called can join the trace.
    install(KtorClientTelemetry) {
        setOpenTelemetry(openTelemetry)
    }
    install(HttpTimeout) {
        requestTimeoutMillis = REQUEST_TIMEOUT_MS
        connectTimeoutMillis = CONNECT_TIMEOUT_MS
        socketTimeoutMillis = REQUEST_TIMEOUT_MS
    }
    install(HttpRequestRetry) {
        maxRetries = 1
        retryIf { request, response -> request.method == HttpMethod.Get && response.status.value in 500..599 }
        retryOnExceptionIf { request, cause ->
            request.method == HttpMethod.Get && cause !is CancellationException && !cause.isTimeout()
        }
        constantDelay(RETRY_DELAY_MS, randomizationMs = 0, respectRetryAfterHeader = false)
    }
}
