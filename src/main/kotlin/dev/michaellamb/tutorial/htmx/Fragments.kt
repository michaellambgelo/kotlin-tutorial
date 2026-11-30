/*
 * The two things every htmx-driven page here shares: how the library is loaded, and how a handler
 * answers with a piece of a page instead of a document.
 *
 * Pedagogical focus: htmx as *progressive enhancement*. Nothing in this file is needed for a page
 * to work — every link and form these pages render does its job with JavaScript off. htmx is the
 * layer that turns "follow the link, load a whole page" into "fetch a fragment, swap it in".
 *
 * Kotlin note: both helpers are extension functions on a receiver they do not own (`HEAD`,
 * `ApplicationCall`) — see /tour/extensions.
 */
package dev.michaellamb.tutorial.htmx

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import kotlinx.html.FlowContent
import kotlinx.html.HEAD
import kotlinx.html.div
import kotlinx.html.meta
import kotlinx.html.script
import kotlinx.html.stream.createHTML
import java.security.MessageDigest

/** Vendored and pinned: served from this service (`/assets`), so no page depends on a CDN. */
const val HTMX_SCRIPT = "/assets/js/htmx-2.0.11.min.js"

/**
 * htmx's `responseHandling` list decides what happens per status code; the first match wins, and
 * setting it replaces the default list. This is the default plus one line: a 422 is swapped in like
 * a success, which is how a form shows its validation error in place. Every other 4xx/5xx still
 * leaves the page as it was.
 */
private const val HTMX_CONFIG =
    """{"responseHandling":[{"code":"204","swap":false},{"code":"[23]..","swap":true},""" +
        """{"code":"422","swap":true},{"code":"[45]..","swap":false,"error":true}]}"""

/** htmx's Server-Sent Events extension, vendored at an exact version like htmx itself. */
const val HTMX_SSE_SCRIPT = "/assets/js/htmx-ext-sse-2.2.4.js"

private const val TOUR_RUN_RESOURCE = "static/js/tour-run.js"

/**
 * The tour cards' htmx extension — see the comment at the top of the file itself.
 *
 * Its name carries no version, so its URL carries a hash of its content: edit the file and every
 * page links to a new URL. The origin already answers `no-cache` (plugins/Http.kt), but Cloudflare
 * rewrites that to a four-hour browser cache on the public site, so the header alone is not enough.
 *
 * Kotlin note: `by lazy` (see /tour/property-delegates) — hashed once, on first use.
 */
val TOUR_RUN_SCRIPT: String by lazy {
    val bytes = checkNotNull(object {}.javaClass.classLoader.getResourceAsStream(TOUR_RUN_RESOURCE)) {
        "$TOUR_RUN_RESOURCE is missing from the classpath"
    }.use { it.readBytes() }
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    "/assets/js/tour-run.js?v=${hash.take(10)}"
}

/**
 * [tourCards] adds the extension the tour cards' Run controls need. `defer` on both: deferred
 * scripts run in document order, so the extension finds `htmx` already defined.
 */
fun HEAD.htmxScripts(tourCards: Boolean = false, sse: Boolean = false) {
    script(src = HTMX_SCRIPT) { defer = true }
    if (sse) script(src = HTMX_SSE_SCRIPT) { defer = true }
    if (tourCards) script(src = TOUR_RUN_SCRIPT) { defer = true }
    meta(name = "htmx-config", content = HTMX_CONFIG)
}

/**
 * Did htmx make this request? Ktor's own `request.isHtmx` (ktor-server-htmx) reads the same header
 * but is defined on `RoutingRequest`, so it is only reachable inside a route handler; this one works
 * from a helper that has just an `ApplicationCall`.
 */
val ApplicationCall.isHtmxRequest: Boolean get() = request.headers["HX-Request"] == "true"

/** A bare fragment, not a document: htmx splices it into the page, so anything more would be discarded. */
fun htmlFragment(block: FlowContent.() -> Unit): String =
    createHTML(prettyPrint = false).div { block() }.removeSurrounding("<div>", "</div>")

/** [status] null leaves whatever the handler already set on the response (200 if nothing). */
suspend fun ApplicationCall.respondFragment(
    status: HttpStatusCode? = null,
    block: FlowContent.() -> Unit,
) = respondText(htmlFragment(block), ContentType.Text.Html, status)
