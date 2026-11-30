package dev.michaellamb.tutorial.widgets

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class UpstreamTest {
    private val secretUrl = "https://api.example.test/games?key=SECRET-KEY"

    @Test
    fun `a blown budget becomes an UpstreamException`() = runBlocking {
        val e = assertFailsWith<UpstreamException> { upstream("steam", Duration.ofMillis(50)) { delay(5_000) } }
        assertEquals("steam", e.upstream)
    }

    @Test
    fun `the caller's own cancellation is not mistaken for an upstream failure`() = runBlocking<Unit> {
        // The outer deadline (the "caller") fires first. It must surface as the cancellation it is.
        assertFailsWith<TimeoutCancellationException> {
            withTimeout(50) { upstream("steam", Duration.ofSeconds(5)) { delay(5_000) } }
        }
    }

    @Test
    fun `a client error's message, which quotes the URL, never leaves`() = runBlocking {
        val client = HttpClient(MockEngine { throw IOException("connect failed: $secretUrl") })
        val e = assertFailsWith<UpstreamException> { upstream("steam", Duration.ofSeconds(1)) { client.get(secretUrl) } }
        assertFalse("SECRET-KEY" in e.message.orEmpty(), e.message)
        assertEquals("steam: IOException", e.message)
    }

    @Test
    fun `a non-2xx reply is a failure even when its body is JSON`() = runBlocking {
        val client = HttpClient(MockEngine { respond("""{"message":"API rate limit exceeded"}""", HttpStatusCode.Forbidden) })
        val e = assertFailsWith<UpstreamException> { client.get("https://api.example.test/").bodyOrFail("github") }
        assertEquals("github: HTTP 403", e.message)
    }

    // ---- widgetClientDefaults(): one retry, GET only ----

    private fun counting(answer: (attempt: Int) -> HttpStatusCode): Pair<HttpClient, () -> Int> {
        var attempts = 0
        val client = HttpClient(MockEngine { attempts++; respondError(answer(attempts)) }) { widgetClientDefaults() }
        return client to { attempts }
    }

    @Test
    fun `a GET that gets a 5xx is retried once`() = runBlocking {
        val (client, attempts) = counting { if (it == 1) HttpStatusCode.BadGateway else HttpStatusCode.OK }
        assertEquals(HttpStatusCode.OK, client.get("https://x.test/").status)
        assertEquals(2, attempts())

        val (alwaysDown, downAttempts) = counting { HttpStatusCode.BadGateway }
        assertEquals(HttpStatusCode.BadGateway, alwaysDown.get("https://x.test/").status)
        assertEquals(2, downAttempts(), "one retry, not more")
    }

    @Test
    fun `a POST is never retried`() = runBlocking {
        // A retried POST to now-store is a duplicate note; to homelab-bot, a duplicate Discord post.
        val (client, attempts) = counting { HttpStatusCode.BadGateway }
        client.post("https://x.test/entries")
        assertEquals(1, attempts())
    }

    @Test
    fun `a 4xx is not retried`() = runBlocking {
        val (client, attempts) = counting { HttpStatusCode.TooManyRequests }
        client.get("https://x.test/")
        assertEquals(1, attempts())
    }

    @Test
    fun `a connection error on GET is retried once, on POST not at all`() = runBlocking {
        var attempts = 0
        val client = HttpClient(MockEngine { attempts++; throw IOException("reset") }) { widgetClientDefaults() }
        assertFailsWith<IOException> { client.get("https://x.test/") }
        assertEquals(2, attempts)
        attempts = 0
        assertFailsWith<IOException> { client.post("https://x.test/") }
        assertEquals(1, attempts)
    }
}
