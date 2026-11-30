/*
 * Per-key cache for upstream data, with stale-if-error.
 *
 * Pedagogical focus: **one `Mutex` per key, not one for the cache**. A single lock held across the
 * fetch (what this file used to do) means a slow Letterboxd feed delays the Steam widget, which
 * never needed it. Each key gets its own `Mutex` from a `ConcurrentHashMap`; the map hands out the
 * lock without blocking, and only callers that want the *same* data wait for each other.
 *
 * What is stored is the parsed data, not rendered HTML, so the HTML widgets, `/widgets/now.json`,
 * `/signage` and the live streams all share one fetch per upstream per [ttl]. [CacheKey] carries
 * the value type, which is what makes the single unchecked cast below safe.
 *
 * Failure handling:
 *  - a failed fetch serves the last good value for up to [staleFor] (stale-if-error);
 *  - the failure itself is remembered for [retryAfter], so during an outage callers get an answer
 *    at once instead of queueing on the lock to each wait out the full timeout;
 *  - cancellation is never recorded as a failure — the caller left, the upstream did not break.
 */
package dev.michaellamb.tutorial.widgets

import dev.michaellamb.tutorial.plugins.meterRegistry
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** A cache slot. The type parameter is the type of the value stored under [name]. */
class CacheKey<T : Any>(val name: String)

class WidgetCache(
    private val clock: Clock = Clock.systemUTC(),
    private val staleFor: Duration = Duration.ofHours(1),
    private val retryAfter: Duration = Duration.ofSeconds(15),
    private val meters: MeterRegistry = meterRegistry,
) {
    private class Slot {
        val mutex = Mutex()
        @Volatile var value: Any? = null
        @Volatile var fetchedAt: Instant = Instant.MIN
        @Volatile var failure: Exception? = null
        @Volatile var failedAt: Instant = Instant.MIN
    }

    private val slots = ConcurrentHashMap<String, Slot>()
    private val log = LoggerFactory.getLogger(WidgetCache::class.java)

    /**
     * The value for [key]: fresh if younger than [ttl], otherwise fetched; if the fetch fails, the
     * last good value while it is younger than [staleFor]; otherwise the fetch's exception.
     */
    suspend fun <T : Any> get(key: CacheKey<T>, ttl: Duration, fetch: suspend () -> T): T {
        val slot = slots.computeIfAbsent(key.name) { Slot() }
        return slot.mutex.withLock {
            val now = clock.instant()
            @Suppress("UNCHECKED_CAST")
            val cached = slot.value as T?
            if (cached != null && now.isBefore(slot.fetchedAt.plus(ttl))) return@withLock cached.also { count(key, "hit") }

            val stale = cached?.takeIf { now.isBefore(slot.fetchedAt.plus(staleFor)) }
            slot.failure?.let { recent ->
                if (now.isBefore(slot.failedAt.plus(retryAfter))) {
                    count(key, if (stale != null) "stale" else "failed")
                    return@withLock stale ?: throw recent
                }
            }

            try {
                fetch().also {
                    slot.value = it
                    slot.fetchedAt = clock.instant()
                    slot.failure = null
                    count(key, "fetched")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                slot.failure = e
                slot.failedAt = clock.instant()
                // UpstreamException's message is a name and a reason; anything else gets its class
                // only, because client exception messages can contain a URL with a key in it.
                val why = if (e is UpstreamException) e.message else e::class.simpleName
                log.warn("cache '{}': fetch failed ({}); serving {}", key.name, why, if (stale != null) "stale copy" else "nothing")
                count(key, if (stale != null) "stale" else "failed")
                stale ?: throw e
            }
        }
    }

    /**
     * `tutorial_cache_requests_total{key, result}`: `hit` (fresh copy), `fetched` (went upstream and
     * got it), `stale` (upstream failing, old copy served) or `failed` (nothing to serve). The hit
     * ratio is hit / total; a rising `stale` is an outage the visitors did not see.
     */
    private fun count(key: CacheKey<*>, result: String) {
        Counter.builder("tutorial.cache.requests").tag("key", key.name).tag("result", result).register(meters).increment()
    }

    /** [get], with a failure that has no stale copy to fall back on returned as null. */
    suspend fun <T : Any> getOrNull(key: CacheKey<T>, ttl: Duration, fetch: suspend () -> T): T? =
        try {
            get(key, ttl, fetch)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * Forget [key] entirely — value, stale copy and any remembered failure — so the next read
     * fetches. Called after the admin form changes the data, when the old copy is known to be wrong.
     */
    fun invalidate(key: CacheKey<*>) {
        slots.remove(key.name)
    }
}
