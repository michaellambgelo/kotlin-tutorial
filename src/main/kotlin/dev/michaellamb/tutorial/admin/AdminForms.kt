/*
 * What the two admin forms (AdminRoutes.kt, ProjectsAdminRoutes.kt) share now that htmx updates
 * them in place.
 *
 * Pedagogical focus: the failure a plain form never had. A form POST that hits an expired
 * Cloudflare Access session lands on the sign-in page — ugly, but you can see what happened. The
 * same request made by htmx is a background request: the sign-in redirect is cross-origin and
 * simply fails, and nothing on the page changes. So every admin page carries one hidden message
 * and three `hx-on` attributes on <body> that show it when a request gets no usable answer. What
 * was typed stays where it is, because nothing was swapped.
 *
 * The rule the forms follow: an htmx request POSTs to the same URL as the plain form (`action` and
 * `hx-post` are identical), so one handler, one CSRF check and one validation path serve both. The
 * handler answers htmx with the part of the page that changed and everyone else with the page or a
 * redirect.
 */
package dev.michaellamb.tutorial.admin

import dev.michaellamb.tutorial.htmx.htmxScripts
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import kotlinx.html.BODY
import kotlinx.html.CommonAttributeGroupFacade
import kotlinx.html.FORM
import kotlinx.html.FlowContent
import kotlinx.html.HEAD
import kotlinx.html.div
import kotlinx.html.hidden
import kotlinx.html.id

private const val REQUEST_FAILED_ID = "request-failed"

/** htmx, vendored and served from /assets on this host too (see htmx/Fragments.kt). */
internal fun HEAD.adminHtmx() = htmxScripts()

/**
 * Shows [requestFailedNotice] when an htmx request fails outright (`send-error`: no response, which
 * is what an expired Access session looks like) or comes back with a status htmx will not swap
 * (`response-error`: 403, 500 …), and hides it again when the next request starts.
 */
internal fun BODY.watchForFailedRequests() {
    val show = "document.getElementById('$REQUEST_FAILED_ID').hidden = false"
    attributes["hx-on:htmx:send-error"] = show
    attributes["hx-on:htmx:response-error"] = show
    attributes["hx-on:htmx:before-request"] = "document.getElementById('$REQUEST_FAILED_ID').hidden = true"
}

internal fun FlowContent.requestFailedNotice() {
    div("banner") {
        id = REQUEST_FAILED_ID
        hidden = true
        attributes["role"] = "alert"
        +"No usable answer came back, so this page cannot tell whether that was saved. Your sign-in may have expired. "
        +"Anything you typed is still here: copy it, then reload the page to sign in again and check."
    }
}

/**
 * The htmx half of a form or button that also works without it: same URL as its `action`, the
 * response replaces [target]. A second click while the first is in flight is dropped (`hx-sync`)
 * and the submit button is disabled meanwhile, so one click is one write.
 */
internal fun FORM.htmxPost(url: String, target: String) {
    attributes["hx-post"] = url
    attributes["hx-target"] = target
    attributes["hx-swap"] = "outerHTML"
    attributes["hx-sync"] = "this:drop"
    attributes["hx-disabled-elt"] = "find button"
}

/** A link that htmx follows in place: fetch the same `href`, replace [target]. */
internal fun CommonAttributeGroupFacade.htmxGet(url: String, target: String) {
    attributes["hx-get"] = url
    attributes["hx-target"] = target
    attributes["hx-swap"] = "outerHTML"
}

/**
 * Sends [html] with [status] (null = 200). The same URL answers htmx with a fragment and a browser
 * with a page, so anything in between is told the header matters.
 *
 * The status is set on the response rather than passed to `respondText`: the openApi compiler
 * plugin (Ktor 3.5.2) crashes on a helper that forwards a status parameter from a route handler.
 */
internal suspend fun ApplicationCall.respondAdminHtml(html: String, status: HttpStatusCode? = null) {
    response.header(HttpHeaders.Vary, "HX-Request")
    status?.let { response.status(it) }
    respondText(html, ContentType.Text.Html)
}

/** Rules both admin pages add to their own CSS. */
internal val ADMIN_FORM_CSS = """
[hidden] { display: none !important; }
.notice { background: rgba(60,160,90,0.12); border: 1px solid rgba(60,160,90,0.4); border-radius: 8px; padding: 0.5rem 0.9rem; font-size: 0.85rem; margin-bottom: 1rem; }
.banner { background: rgba(220,80,80,0.12); border: 1px solid rgba(220,80,80,0.4); border-radius: 8px; padding: 0.7rem 0.9rem; font-size: 0.85rem; margin-bottom: 1.25rem; }
/* Stuck to the top of the window: the action that failed may be far down the list, and a message
   above the viewport is the same as no message. Opaque, so the rows scrolling under it don't show through. */
#request-failed { position: sticky; top: 0.5rem; z-index: 5; background-color: Canvas; background-image: linear-gradient(rgba(220,80,80,0.16), rgba(220,80,80,0.16)); }
.field-error { color: #d65050; font-size: 0.8rem; }
[aria-invalid="true"] { border-color: #d65050 !important; }
/* htmx disables the button while its request is in flight (hx-disabled-elt). */
button[disabled] { opacity: 0.45; cursor: default; }
""".trimIndent() + "\n"
