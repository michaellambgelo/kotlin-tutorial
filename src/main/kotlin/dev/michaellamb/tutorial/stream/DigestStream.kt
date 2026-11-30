/*
 * Live /now digest over Server-Sent Events and WebSockets.
 *
 * Pedagogical focus: **cold Flow**, and what "cold" buys you.
 *
 * `digestFlow` is cold — the `flow { }` block does not run until someone calls `collect`, and it
 * runs again, independently, for every collector. That is why one recipe can serve every connected
 * client without them sharing state: each SSE session gets its own execution of the builder. (A hot
 * `SharedFlow` would be the opposite trade: one execution, many subscribers. The right choice here
 * is cold, because each client should get a value immediately on connect rather than waiting for the
 * next tick.)
 *
 * Structured concurrency does the cleanup: the flow's `while (true)` loop has no exit condition, but
 * when the browser disconnects Ktor cancels the session's coroutine, `delay` throws
 * CancellationException, and the loop unwinds. Nothing here has to notice the disconnect.
 *
 * `distinctUntilChanged()` is the operator that makes this cheap — the digest is rebuilt on a timer,
 * but a client is only woken when the content actually differs from what it last saw.
 */
package dev.michaellamb.tutorial.stream

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import dev.michaellamb.tutorial.widgets.NowDigest
import dev.michaellamb.tutorial.widgets.buildDigest
import dev.michaellamb.tutorial.widgets.WidgetSources
import io.ktor.server.routing.Route
import io.ktor.server.sse.sse
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import kotlinx.coroutines.delay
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
internal fun digestFlow(sources: WidgetSources): Flow<NowDigest> = flow {
    while (true) {
        emit(buildDigest(sources))
        delay(POLL_INTERVAL) // cancellable: a disconnect unwinds the loop here
    }
}

/** The same stream, rendered to JSON and deduplicated. Shared by both transports below. */
private fun digestJsonFlow(sources: WidgetSources): Flow<String> =
    digestFlow(sources)
        .map { json.writeValueAsString(it) }
        .distinctUntilChanged() // don't wake a client when nothing actually changed

fun Route.digestStreamRoutes(sources: WidgetSources) {
    /*
     * SSE: one-way, server -> client, over a plain HTTP response that stays open. Reconnection is
     * the browser's job (EventSource retries automatically), which makes it the natural fit for a
     * screen like /signage — a TV that must recover on its own after a network blip with nobody in
     * the room. Not wired up yet: /signage still uses a meta refresh, and nothing in this repo
     * consumes this stream.
     */
    sse("/stream/now") {
        digestJsonFlow(sources).collect { payload ->
            send(data = payload, event = "digest")
        }
    }

    /*
     * WebSocket: the duplex sibling. Same data, and the client *could* talk back — but this handler
     * never reads incoming frames, so today it is one-way like the SSE route. Strictly more capable
     * and strictly more work: no automatic reconnect, and a protocol upgrade some proxies mishandle.
     */
    webSocket("/ws/now") {
        digestJsonFlow(sources).collect { payload ->
            send(Frame.Text(payload))
        }
    }
}
