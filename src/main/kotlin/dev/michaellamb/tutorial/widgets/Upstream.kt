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

import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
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
    val BOT_HOOK: Duration = Duration.ofSeconds(2)
}

/** Wrapper so a block that legitimately returns null is told apart from a timeout. */
private class Done<T>(val value: T)

/**
 * Runs [block] under [budget]. Returns its value, rethrows cancellation untouched, and turns every
 * other outcome (deadline passed, I/O error, bad status, unparseable body) into [UpstreamException].
 */
internal suspend fun <T> upstream(name: String, budget: Duration, block: suspend () -> T): T {
    val done = try {
        withTimeoutOrNull(budget.toMillis()) { Done(block()) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: UpstreamException) {
        throw e
    } catch (e: Exception) {
        throw UpstreamException(name, e::class.simpleName ?: "error")
    }
    return (done ?: throw UpstreamException(name, "no answer within ${budget.toMillis()} ms")).value
}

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

/** Per-attempt timeouts, shorter than every budget above so one retry can still fit. */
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
fun HttpClientConfig<*>.widgetClientDefaults() {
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
