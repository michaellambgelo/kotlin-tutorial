/*
 * Live /now digest over Server-Sent Events and WebSockets.
 *
 * Pedagogical focus: **cold Flow**, and what "cold" buys you.
 *
 * `digestFlow` is cold — the `flow { }` block does not run until someone calls `collect`, and it
 * runs again, independently, for every collector. That is why one recipe can serve every connected
 * client without them sharing state: each SSE session gets its own execution of the builder, and so
 * each client gets a value immediately on connect rather than waiting for the next tick.
 *
 * It meets a **hot** flow in one place. `WidgetSources.revision` is a `StateFlow`: one counter of
 * "something just changed", shared by every reader and always holding its latest value. Each cold
 * loop waits for *either* its timer *or* the counter to move (`withTimeoutOrNull { revision.first
 * { it != seen } }`), so a note published in the admin form reaches every open screen at once
 * instead of within a minute.
 *
 * Structured concurrency does the cleanup: the flow's `while (true)` loop has no exit condition, but
 * when the browser disconnects Ktor cancels the session's coroutine, the wait throws
 * CancellationException, and the loop unwinds. Nothing here has to notice the disconnect.
 *
 * A client is only sent what changed. The WebSocket uses `distinctUntilChanged()`; the SSE route
 * carries several kinds of event, so it keeps a small per-connection [Outbox] instead.
 */
package dev.michaellamb.tutorial.stream

import dev.michaellamb.tutorial.plugins.meterRegistry
import io.micrometer.core.instrument.Gauge
import java.util.concurrent.atomic.AtomicInteger
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import dev.michaellamb.tutorial.widgets.NowDigest
import dev.michaellamb.tutorial.widgets.buildDigest
import dev.michaellamb.tutorial.widgets.WidgetSources
import dev.michaellamb.tutorial.BuildInfo
import dev.michaellamb.tutorial.signage.signageSections
import io.ktor.server.routing.Route
import io.ktor.server.sse.heartbeat
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import kotlin.time.Duration
import io.ktor.server.sse.sse
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.time.Duration.Companion.seconds

private val json: ObjectMapper = ObjectMapper().registerModule(JavaTimeModule())

/**
 * How often each client's digest is rebuilt. The same period as the widgets' cache TTL, and
 * [buildDigest] reads through that cache — so however many clients are connected, each upstream is
 * fetched at most once a minute. The flow is still cold (one loop per client); what they share is
 * the data underneath it.
 */
private val POLL_INTERVAL = 60.seconds

/**
 * A cold stream of digests: one immediately, then one per [POLL_INTERVAL].
 *
 * A function rather than a `val` only because the recipe closes over [sources]. A cold flow is a
 * *recipe*, so one returned value could still be collected safely by any number of clients.
 */
internal fun digestFlow(sources: WidgetSources, pollInterval: Duration = POLL_INTERVAL): Flow<NowDigest> = flow {
    while (true) {
        // Read the change counter *before* building, so a change made during the build is not lost:
        // the wait below returns at once if the counter has already moved on.
        val seen = sources.revision.value
        emit(buildDigest(sources))
        // Wait out the interval, or less if something changes. Cancellable: a disconnect unwinds
        // the loop here.
        withTimeoutOrNull(pollInterval) { sources.revision.first { it != seen } }
    }
}

/**
 * `tutorial_stream_clients{transport}`: connections open right now. A gauge, not a counter — it
 * goes down as well as up — and `finally` is what makes it honest: a client that disconnects ends
 * the handler by cancellation, which skips everything except `finally`. It can lag a disconnect:
 * the server only learns the client has gone when a write fails, which here is the next heartbeat
 * or the one after (measured: back to 0 within about 30 s).
 */
private val sseClients = AtomicInteger().also { Gauge.builder("tutorial.stream.clients", it) { n -> n.toDouble() }.tag("transport", "sse").register(meterRegistry) }
private val wsClients = AtomicInteger().also { Gauge.builder("tutorial.stream.clients", it) { n -> n.toDouble() }.tag("transport", "ws").register(meterRegistry) }

private suspend fun counted(clients: AtomicInteger, block: suspend () -> Unit) {
    clients.incrementAndGet()
    try {
        block()
    } finally {
        clients.decrementAndGet()
    }
}

/** One event on the SSE stream. */
internal data class StreamEvent(val event: String, val data: String)

/**
 * What one connection has been sent, so it is only sent what changed. One per connection: a new
 * connection has seen nothing, so its first digest goes out whole — which is also what makes a
 * reconnect after a dropped line self-healing, with no `Last-Event-ID` bookkeeping.
 */
internal class Outbox {
    private val lastSent = HashMap<String, Any>()

    private fun changed(event: String, shown: Any): Boolean = lastSent.put(event, shown) != shown

    /**
     * The events [digest] is worth: `digest` (the JSON, for any client that wants data) when the
     * data changed, and each signage section as HTML when what it *shows* changed — see
     * `SignageSection.shown` for why those are not the same test.
     */
    fun eventsFor(digest: NowDigest, now: Instant = Instant.now()): List<StreamEvent> = buildList {
        val payload = json.writeValueAsString(digest)
        if (changed("digest", payload)) add(StreamEvent("digest", payload))
        for (section in signageSections(digest, now)) {
            if (changed(section.event, section.shown)) add(StreamEvent(section.event, section.html()))
        }
    }
}

/** The same stream, rendered to JSON and deduplicated. Shared by both transports below. */
private fun digestJsonFlow(sources: WidgetSources, pollInterval: Duration): Flow<String> =
    digestFlow(sources, pollInterval)
        .map { json.writeValueAsString(it) }
        .distinctUntilChanged() // don't wake a client when nothing actually changed

/**
 * How often a comment line is sent down an otherwise quiet stream. A proxy in the path (Cloudflare,
 * here) closes a connection it believes idle; the digest can go many minutes without changing.
 */
private val HEARTBEAT = 15.seconds

fun Route.digestStreamRoutes(sources: WidgetSources, pollInterval: Duration = POLL_INTERVAL) {
    /*
     * SSE: one-way, server -> client, over a plain HTTP response that stays open. Reconnection is
     * the browser's job (EventSource retries automatically), which makes it the natural fit for a
     * screen like /signage — a TV that must recover on its own after a network blip with nobody in
     * the room. /signage is its consumer (signage/SignageRoutes.kt).
     *
     * Events, in order on every connection: `version` (this process's start id — the page uses it
     * to notice a deploy), then `digest` (JSON) and `updates` / `films` / `games` / `commits`
     * (HTML, one per signage section); afterwards only the ones that changed.
     */
    sse("/stream/now") {
        heartbeat {
            period = HEARTBEAT
            event = ServerSentEvent(comments = "keep-alive")
        }
        send(data = BuildInfo.startId, event = "version")
        val outbox = Outbox()
        counted(sseClients) {
            digestFlow(sources, pollInterval).collect { digest ->
                outbox.eventsFor(digest).forEach { send(data = it.data, event = it.event) }
            }
        }
    }

    /*
     * WebSocket: the duplex sibling. Same data, and the client *could* talk back — but this handler
     * never reads incoming frames, so today it is one-way like the SSE route. Strictly more capable
     * and strictly more work: no automatic reconnect, and a protocol upgrade some proxies mishandle.
     */
    webSocket("/ws/now") {
        counted(wsClients) {
            digestJsonFlow(sources, pollInterval).collect { payload ->
                send(Frame.Text(payload))
            }
        }
    }
}
