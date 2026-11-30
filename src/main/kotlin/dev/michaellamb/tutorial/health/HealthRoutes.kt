/*
 * Three probes that answer three different questions.
 *
 * Pedagogical focus: **liveness is not readiness**. `/health` says the process is up, and nothing
 * more — Docker's HEALTHCHECK restarts a container that fails it, and a restart only fixes a stuck
 * process. `/ready` says the service can do its own work: here, that both SQLite files answer. It
 * deliberately does not ask homelab-bot or any other upstream. Two services that each wait for the
 * other to be ready never start; and an upstream being down is already handled per widget
 * (widgets/WidgetCache.kt), so it is not a reason to call this service unready.
 *
 * `/metrics` is the third: numbers for a scraper, answered only on the LAN (see [isLanAddress]).
 */
package dev.michaellamb.tutorial.health

import dev.michaellamb.tutorial.BuildInfo
import dev.michaellamb.tutorial.plugins.meterRegistry
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.host
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import java.lang.management.ManagementFactory

private val startTimeMillis: Long = ManagementFactory.getRuntimeMXBean().startTime

@Serializable
data class HealthResponse(
    val status: String,
    val uptimeSeconds: Long,
    val version: String,
)

@Serializable
data class ReadyResponse(
    val status: String,
    val checks: Map<String, String>,
)

/** Seconds since the JVM started; shared with the home page's badge. */
internal fun uptimeSeconds(): Long = (System.currentTimeMillis() - startTimeMillis) / 1000

/** Named checks; each returns true when that dependency is usable. A check that throws counts as failed. */
class Readiness(private val checks: Map<String, suspend () -> Boolean>) {
    suspend fun evaluate(): Map<String, Boolean> = checks.mapValues { (_, check) ->
        try {
            check()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }
}

fun Route.healthRoutes(readiness: Readiness = Readiness(emptyMap())) {
    get("/health") {
        val uptime = uptimeSeconds()
        call.respond(HealthResponse(status = "ok", uptimeSeconds = uptime, version = BuildInfo.version))
    }

    get("/ready") {
        val results = readiness.evaluate()
        val ready = results.values.all { it }
        call.response.status(if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable)
        call.respond(
            ReadyResponse(
                status = if (ready) "ready" else "not ready",
                checks = results.mapValues { (_, ok) -> if (ok) "ok" else "failing" },
            ),
        )
    }

    // Prometheus scrape target. MicrometerMetrics (plugins/Monitoring.kt) records the request
    // timings; this is the only place that renders them.
    get("/metrics") {
        if (!isLanAddress(call.request.host())) {
            // Not found rather than forbidden: the public hostnames are not told there is
            // something here to be allowed into.
            call.response.status(HttpStatusCode.NotFound)
            call.respondText("Not Found", ContentType.Text.Plain)
            return@get
        }
        call.respondText(meterRegistry.scrape(), ContentType.Text.Plain)
    }
}

/**
 * True when [host] (the request's Host header, without the port) is `localhost` or a loopback or
 * private IPv4 address written as numbers.
 *
 * An allow-list of what the LAN looks like, not a deny-list of public names: this service answers
 * to two public hostnames today (the site and the admin portal) and a deny-list would silently miss
 * the third. And the Host header rather than the caller's address, because behind Docker's bridge
 * and behind the tunnel alike every caller appears as a private address. What a public route cannot
 * do is arrive under a bare private IP — it arrives under its hostname. `ForwardedHeaders` is not
 * installed, so `host()` is the Host header as sent.
 */
internal fun isLanAddress(host: String): Boolean {
    if (host.equals("localhost", ignoreCase = true)) return true
    val parts = host.split('.')
    if (parts.size != 4) return false
    val n = parts.map { it.toIntOrNull()?.takeIf { v -> v in 0..255 && it.length <= 3 } ?: return false }
    return n[0] == 127 || n[0] == 10 || (n[0] == 192 && n[1] == 168) || (n[0] == 172 && n[1] in 16..31)
}
