package dev.michaellamb.tutorial.widgets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** A clock the test moves by hand, so "61 seconds later" costs nothing. */
class TestClock(private var now: Instant = Instant.parse("2026-11-29T12:00:00Z")) : Clock() {
    fun advance(d: Duration) { now = now.plus(d) }
    override fun instant(): Instant = now
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?): Clock = this
}

class WidgetCacheTest {
    private val clock = TestClock()
    private val cache = WidgetCache(clock)
    private val key = CacheKey<String>("k")
    private val ttl = Duration.ofSeconds(60)
    private var calls = 0

    private suspend fun read(result: () -> String): String = cache.get(key, ttl) { calls++; result() }

    @Test
    fun `a value is fetched once per ttl`() = runBlocking {
        assertEquals("a", read { "a" })
        assertEquals("a", read { "b" })
        assertEquals(1, calls)
        clock.advance(Duration.ofSeconds(61))
        assertEquals("b", read { "b" })
        assertEquals(2, calls)
    }

    @Test
    fun `a failed refresh serves the last good value`() = runBlocking {
        read { "good" }
        clock.advance(Duration.ofSeconds(61))
        assertEquals("good", read { throw UpstreamException("x", "HTTP 500") })
    }

    @Test
    fun `a failure is remembered briefly so callers do not each wait out the timeout`() = runBlocking {
        read { "good" }
        clock.advance(Duration.ofSeconds(61))
        read { throw UpstreamException("x", "HTTP 500") }
        val before = calls
        assertEquals("good", read { "recovered" }) // 0s after the failure: no fetch attempted
        assertEquals(before, calls)
        clock.advance(Duration.ofSeconds(16))
        assertEquals("recovered", read { "recovered" })
    }

    @Test
    fun `with nothing cached a failure is thrown, and thrown again without refetching`() = runBlocking {
        assertFailsWith<UpstreamException> { read { throw UpstreamException("x", "HTTP 500") } }
        assertFailsWith<UpstreamException> { read { "never reached" } }
        assertEquals(1, calls)
        assertNull(cache.getOrNull(key, ttl) { "never reached" })
    }

    @Test
    fun `a stale value stops being served after an hour`() = runBlocking<Unit> {
        read { "good" }
        clock.advance(Duration.ofMinutes(61))
        assertFailsWith<UpstreamException> { read { throw UpstreamException("x", "HTTP 500") } }
    }

    @Test
    fun `cancellation is rethrown and not recorded as a failure`() = runBlocking {
        assertFailsWith<CancellationException> { read { throw CancellationException("client left") } }
        assertEquals("a", read { "a" }) // fetched straight away: no failure was remembered
        assertEquals(2, calls)
    }

    @Test
    fun `a slow fetch for one key does not block another key`() = runBlocking {
        val gate = CompletableDeferred<String>()
        val slow = async { cache.get(CacheKey<String>("slow"), ttl) { gate.await() } }
        // With one lock for the whole cache this would wait on `gate` and time out.
        assertEquals("fast", withTimeout(2_000) { cache.get(CacheKey<String>("fast"), ttl) { "fast" } })
        gate.complete("done")
        assertEquals("done", slow.await())
    }

    @Test
    fun `invalidate forces the next read to fetch`() = runBlocking {
        read { "a" }
        cache.invalidate(key)
        assertEquals("b", read { "b" })
    }

    @Test
    fun `every answer is counted by how it was produced`() = runBlocking {
        val meters = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
        val clock = TestClock()
        val cache = WidgetCache(clock, meters = meters)
        val key = CacheKey<String>("films")
        val ttl = Duration.ofSeconds(60)
        fun count(result: String) = meters.find("tutorial.cache.requests").tags("key", "films", "result", result).counter()?.count()?.toInt() ?: 0

        cache.get(key, ttl) { "a" }                                   // fetched
        cache.get(key, ttl) { error("not called") }                   // hit
        clock.advance(Duration.ofSeconds(61))
        cache.get(key, ttl) { throw UpstreamException("x", "down") }  // stale: the old copy is served
        cache.get(key, ttl) { error("not called") }                   // stale again, without a new attempt
        assertEquals(listOf(1, 1, 2, 0), listOf(count("fetched"), count("hit"), count("stale"), count("failed")))

        val empty = CacheKey<String>("games")
        runCatching { cache.get(empty, ttl) { throw UpstreamException("x", "down") } }
        assertEquals(1, meters.find("tutorial.cache.requests").tags("key", "games", "result", "failed").counter()?.count()?.toInt())
    }
}
