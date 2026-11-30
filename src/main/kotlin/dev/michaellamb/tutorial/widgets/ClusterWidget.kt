/*
 * Homelab cluster status widget (sourced from Uptime Kuma).
 *
 * Pedagogical focus: structured concurrency — `coroutineScope` + `async` +
 * `await()` run two Uptime Kuma calls in parallel (the status-page metadata
 * and the heartbeat snapshot) and combine the results.
 */
package dev.michaellamb.tutorial.widgets

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.html.div
import kotlinx.html.h4
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import kotlinx.html.unsafe

internal val CLUSTER = CacheKey<List<ServiceGroup>>("cluster")
private val mapper = jacksonObjectMapper()

data class ServiceStatus(val name: String, val ok: Boolean, val pingMs: Int?)
data class ServiceGroup(val name: String, val services: List<ServiceStatus>)

fun Route.clusterWidget(sources: WidgetSources) {
    get("/cluster") {
        if (sources.config.kumaSlug == null) {
            call.respondText(unconfiguredFragment(), ContentType.Text.Html)
            return@get
        }
        call.respondWidget(sources.cluster()?.let(::renderCluster), "cluster-widget", "Cluster status is unavailable right now.")
    }
}

internal suspend fun fetchKumaStatus(client: HttpClient, config: IntegrationConfig): List<ServiceGroup> =
    upstream("uptime-kuma", Budgets.KUMA) { fetchKumaPages(client, config.kumaBaseUrl, config.kumaSlug) }

private suspend fun fetchKumaPages(client: HttpClient, kumaBase: String, kumaSlug: String?): List<ServiceGroup> = coroutineScope {
    val pageDeferred = async {
        mapper.readTree(client.get("$kumaBase/api/status-page/$kumaSlug").bodyOrFail("uptime-kuma"))
    }
    val heartbeatDeferred = async {
        mapper.readTree(client.get("$kumaBase/api/status-page/heartbeat/$kumaSlug").bodyOrFail("uptime-kuma"))
    }
    val page = pageDeferred.await()
    val heartbeats = heartbeatDeferred.await().path("heartbeatList")

    page.path("publicGroupList").map { group ->
        val services = group.path("monitorList").map { monitor ->
            val id = monitor.path("id").asText()
            val latest = heartbeats.path(id).lastOrNull()
            ServiceStatus(
                name = monitor.path("name").asText(),
                ok = latest?.path("status")?.asInt() == 1,
                pingMs = latest?.path("ping")?.takeIf { !it.isNull }?.asInt(),
            )
        }
        ServiceGroup(group.path("name").asText(), services)
    }
}

private fun JsonNode.lastOrNull(): JsonNode? = if (isArray && size() > 0) get(size() - 1) else null

private fun renderCluster(groups: List<ServiceGroup>): String = createHTML().div("widget cluster-widget") {
    style { unsafe { +CLUSTER_CSS } }
    groups.forEach { group ->
        h4("group-name") { +group.name }
        table {
            thead {
                tr {
                    th { +"Service" }
                    th(classes = "col-status") { +"Status" }
                    th(classes = "col-ping") { +"Ping" }
                }
            }
            tbody {
                group.services.forEach { s ->
                    tr {
                        td("name") { +s.name }
                        td("status ${if (s.ok) "ok" else "down"}") {
                            span("dot") { +(if (s.ok) "●" else "○") }
                            +(if (s.ok) " Up" else " Down")
                        }
                        td("ping") { +(s.pingMs?.let { "${it}ms" } ?: "—") }
                    }
                }
            }
        }
    }
}

private fun unconfiguredFragment(): String = createHTML().div("widget cluster-widget unconfigured") {
    style { unsafe { +CLUSTER_CSS } }
    span { +"Cluster widget not configured (set UPTIME_KUMA_STATUS_SLUG)." }
}

private val CLUSTER_CSS = """
.cluster-widget { font-family: inherit; }
.cluster-widget .group-name { margin: 1.25rem 0 0.5rem; font-size: 1rem; opacity: 0.6; text-transform: uppercase; letter-spacing: 0.05em; }
.cluster-widget table { width: 100%; table-layout: fixed; border-collapse: collapse; }
.cluster-widget th { text-align: left; padding: 0.5rem 0.75rem; font-weight: 500; font-size: 0.85rem; opacity: 0.5; border-bottom: 1px solid rgba(255,255,255,0.15); }
.cluster-widget td { padding: 0.6rem 0.75rem; border-bottom: 1px solid rgba(255,255,255,0.08); }
.cluster-widget tr:last-child td { border-bottom: none; }
.cluster-widget .col-status { width: 5.5rem; }
.cluster-widget .col-ping { width: 4.5rem; }
.cluster-widget .status .dot { margin-right: 0.35rem; }
.cluster-widget .status.ok { color: #5fb573; }
.cluster-widget .status.down { color: #e57373; }
.cluster-widget .ping { font-variant-numeric: tabular-nums; opacity: 0.75; }
.cluster-widget .name { font-weight: 500; overflow-wrap: anywhere; }
""".trimIndent()
