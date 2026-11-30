/*
 * Admin form for the "Recently updated by Michael" feed, served by Ktor at
 * /notes on the admin host (see AdminPaths) and used to
 * create/delete entries in the now-store Worker.
 *
 * Access control is enforced at the EDGE by Cloudflare Access: a self-hosted
 * Access application for `admin.michaellamb.dev` with a One-time-PIN email policy — and again in-app,
 * where Routing.kt mounts these behind the Access token check (see
 * auth/CloudflareAccess.kt). Locally there is neither, so the forms are open for
 * dev. The write/delete calls are proxied to the now-store Worker via NowStore,
 * which presents the Access service-token headers — the browser never holds a
 * credential.
 *
 * Plain same-origin HTML form POSTs, upgraded in place by htmx (see AdminForms.kt): publishing
 * replaces the form and the list, deleting replaces only the list. With JavaScript off the same
 * forms post and the same handlers answer with a redirect or the page.
 *
 * Pedagogical focus: say what happened, and keep what was typed. A refused publish comes back as
 * 422 with the draft still in the form; a confirmed one says "Published." even if re-reading the
 * list then fails — otherwise the natural reaction is to publish it again.
 */
package dev.michaellamb.tutorial.admin

import dev.michaellamb.tutorial.telemetry.traceContext
import dev.michaellamb.tutorial.widgets.NowEntry
import dev.michaellamb.tutorial.widgets.NowStore
import dev.michaellamb.tutorial.widgets.IntegrationConfig
import dev.michaellamb.tutorial.widgets.UpstreamException
import io.ktor.client.HttpClient
import dev.michaellamb.tutorial.htmx.htmlFragment
import dev.michaellamb.tutorial.htmx.isHtmxRequest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import kotlinx.html.FlowContent
import kotlinx.html.id
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import dev.michaellamb.tutorial.plugins.installAdminCsrf
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.head
import kotlinx.html.html
import kotlinx.html.input
import kotlinx.html.meta
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.style
import kotlinx.html.textArea
import kotlinx.html.title
import kotlinx.html.unsafe
import org.slf4j.LoggerFactory
import java.time.Instant

private val VALID_EXPIRY = setOf("today", "day", "week")

/** The `?notice=` values the notes page understands. A fixed set: the query string is never echoed. */
private val NOTICES = mapOf("published" to "Published.", "deleted" to "Deleted.")

private const val PUBLISH_FAILED =
    "The store did not confirm that note, so it may not have been published. Nothing was posted to Discord — check the list below before trying again."
private const val DELETE_FAILED =
    "The store did not confirm that delete, so the note may still be live. Its Discord post was left in place."

private const val PANEL_ID = "notes-admin"
private const val ENTRIES_ID = "entries"

/** What the page should say and keep besides the entries themselves. */
private data class NotesView(
    val draftBody: String = "",
    val draftUrl: String = "",
    val draftExpiry: String = "today",
    val formError: String? = null,
    val listError: String? = null,
    val notice: String? = null,
) {
    val failed: Boolean get() = formError != null || listError != null
}

/** How much of the page a response carries. */
private enum class Part { PAGE, PANEL, ENTRIES }

private val log = LoggerFactory.getLogger("dev.michaellamb.tutorial.admin.AdminRoutes")

/** Runs a best-effort push to homelab-bot, logging a failure instead of losing it. */
private suspend fun bestEffort(what: String, block: suspend () -> Unit) {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("{} failed: {}", what, if (e is UpstreamException) e.message else e::class.simpleName)
    }
}

fun Route.adminRoutes(
    client: HttpClient,
    nowStore: NowStore,
    paths: AdminPaths = AdminPaths.PORTAL,
    onEntriesChanged: () -> Unit = {},
    integrations: IntegrationConfig = IntegrationConfig.fromEnv(),
) {
    /**
     * Reads the list and answers with [part] of the page. A failed attempt (see [NotesView.failed])
     * is a 422 either way, so htmx swaps it in and a plain form shows the page again, draft intact.
     */
    suspend fun ApplicationCall.respondNotes(view: NotesView, part: Part) {
        val result = runCatching { nowStore.list() }
        val entries = result.getOrDefault(emptyList())
        val html = when (part) {
            Part.PAGE -> renderAdminPage(entries, result.isFailure, paths, view)
            Part.PANEL -> htmlFragment { notesPanel(entries, result.isFailure, paths, view) }
            Part.ENTRIES -> htmlFragment { entriesList(entries, result.isFailure, paths, view) }
        }
        respondAdminHtml(html, if (view.failed) HttpStatusCode.UnprocessableEntity else null)
    }

    route(paths.notes) {
        // Route-scoped: these form POSTs are the CSRF-vulnerable surface, and applying
        // the check application-wide would break the cross-origin POST /notes. See plugins/Csrf.kt.
        installAdminCsrf()

        get {
            call.respondNotes(NotesView(notice = NOTICES[call.request.queryParameters["notice"]]), Part.PAGE)
        }

        post("/entries") {
            val params = call.receiveParameters()
            val draft = NotesView(
                draftBody = params["body"]?.trim().orEmpty(),
                draftUrl = params["url"]?.trim().orEmpty(),
                draftExpiry = params["expiry"]?.takeIf { it in VALID_EXPIRY } ?: "today",
            )
            val part = if (call.isHtmxRequest) Part.PANEL else Part.PAGE
            val problem = when {
                draft.draftBody.isBlank() -> "Write something before publishing."
                draft.draftUrl.isNotEmpty() && !draft.draftUrl.isWebUrl() -> "The link must start with http:// or https://."
                else -> null
            }
            if (problem != null) return@post call.respondNotes(draft.copy(formError = problem), part)

            val entry = runCatching { nowStore.create(draft.draftBody, draft.draftUrl.takeIf { it.isNotEmpty() }, draft.draftExpiry) }.getOrNull()
                ?: return@post call.respondNotes(draft.copy(formError = PUBLISH_FAILED), part)
            onEntriesChanged()
            // Push the saved note to homelab-bot (#general) without blocking the response or
            // letting a bot-side hiccup fail the publish. Best-effort: no retry, failure logged.
            call.application.launch(traceContext()) { bestEffort("announce to homelab-bot") { NoteHook.announce(client, entry, integrations) } }
            if (call.isHtmxRequest) {
                // A fresh, empty form and the new list. The notice is said here, before the list is
                // re-read, so a list that fails to load cannot make a confirmed publish look lost.
                call.respondNotes(NotesView(notice = NOTICES.getValue("published")), Part.PANEL)
            } else {
                call.respondRedirect("${paths.notes}?notice=published")
            }
        }

        post("/entries/{id}/delete") {
            val id = call.parameters["id"]?.takeIf { it.isNotBlank() }
                ?: return@post call.respondRedirect(paths.notes)
            val part = if (call.isHtmxRequest) Part.ENTRIES else Part.PAGE
            // NowStore.delete throws unless the store confirmed the delete (or the entry was
            // already gone), so the embed is only retracted for a note that is really off the page.
            if (runCatching { nowStore.delete(id) }.isFailure) {
                return@post call.respondNotes(NotesView(listError = DELETE_FAILED), part)
            }
            onEntriesChanged()
            call.application.launch(traceContext()) { bestEffort("retract from homelab-bot") { NoteHook.retract(client, id, integrations) } }
            if (call.isHtmxRequest) {
                call.respondNotes(NotesView(notice = NOTICES.getValue("deleted")), Part.ENTRIES)
            } else {
                call.respondRedirect("${paths.notes}?notice=deleted")
            }
        }
    }
}

/** http(s) only: these links are rendered as `href`s on public pages. */
internal fun String.isWebUrl(): Boolean = startsWith("http://") || startsWith("https://")

private fun relativeUntil(epochSeconds: Long): String {
    val secs = epochSeconds - Instant.now().epochSecond
    return when {
        secs <= 0 -> "now"
        secs < 3600 -> "in ${secs / 60}m"
        secs < 86400 -> "in ${secs / 3600}h"
        else -> "in ${secs / 86400}d"
    }
}

private fun renderAdminPage(entries: List<NowEntry>, loadFailed: Boolean, paths: AdminPaths, view: NotesView): String =
    "<!DOCTYPE html>\n" + createHTML().html {
        attributes["lang"] = "en"
        head {
            meta(charset = "utf-8")
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            title { +"now · admin" }
            style { unsafe { +ADMIN_CSS; +ADMIN_FORM_CSS } }
            adminNavScript()
            adminHtmx()
        }
        body {
            watchForFailedRequests()
            adminNavBar()
            div("wrap") {
                p("nav") { a(href = paths.projects) { +"Projects →" } }
                h1 { +"Recently updated — admin" }
                p("sub") { +"Publish a short blurb to the /now page. Entries expire automatically." }
                requestFailedNotice()
                notesPanel(entries, loadFailed, paths, view)
            }
        }
    }

/** The publish form and the list: what a publish replaces. */
private fun FlowContent.notesPanel(entries: List<NowEntry>, loadFailed: Boolean, paths: AdminPaths, view: NotesView) {
    div {
        id = PANEL_ID
        if (view.formError != null) {
            div("banner") {
                attributes["role"] = "alert"
                +view.formError
            }
        }
        form(action = "${paths.notes}/entries", method = FormMethod.post, classes = "publish") {
            htmxPost("${paths.notes}/entries", "#$PANEL_ID")
            textArea {
                name = "body"
                attributes["required"] = "required"
                attributes["rows"] = "3"
                attributes["maxlength"] = "600"
                attributes["placeholder"] = "What did you ship or update?"
                +view.draftBody
            }
            input(type = InputType.url, name = "url") {
                attributes["placeholder"] = "https://… (optional link)"
                value = view.draftUrl
            }
            div("row") {
                select {
                    name = "expiry"
                    listOf("today" to "Tonight (midnight Central)", "day" to "+1 day", "week" to "+1 week").forEach { (key, label) ->
                        option {
                            value = key
                            selected = key == view.draftExpiry
                            +label
                        }
                    }
                }
                button(type = ButtonType.submit) { +"Publish" }
            }
        }
        entriesList(entries, loadFailed, paths, view)
    }
}

/** The list alone: what a delete replaces, so a half-written note in the form above survives it. */
private fun FlowContent.entriesList(entries: List<NowEntry>, loadFailed: Boolean, paths: AdminPaths, view: NotesView) {
    div {
        id = ENTRIES_ID
        h2 { +"Current entries" }
        if (view.notice != null) {
            div("notice") {
                attributes["role"] = "status"
                +view.notice
            }
        }
        if (view.listError != null) {
            div("banner") {
                attributes["role"] = "alert"
                +view.listError
            }
        }
        if (loadFailed) {
            div("banner") {
                +"Couldn't load current entries from the store — check NOW_STORE_URL and the Access service-token credentials."
            }
        } else if (entries.isEmpty()) {
            p("empty") { +"No entries right now." }
        }
        entries.forEach { e ->
            div("entry") {
                div("body") { +e.body }
                div("meta") {
                    if (!e.url.isNullOrBlank()) {
                        a(href = e.url, target = "_blank") {
                            attributes["rel"] = "noopener"
                            +e.url
                        }
                    }
                    span("time") { +"expires ${relativeUntil(e.expiresAt)}" }
                }
                form(action = "${paths.notes}/entries/${e.id}/delete", method = FormMethod.post, classes = "del") {
                    htmxPost("${paths.notes}/entries/${e.id}/delete", "#$ENTRIES_ID")
                    button(type = ButtonType.submit, classes = "danger") {
                        +"Delete"
                    }
                }
            }
        }
    }
}

private val ADMIN_CSS = """
:root { color-scheme: light dark; }
* { box-sizing: border-box; }
body { font-family: -apple-system, BlinkMacSystemFont, "Inter", system-ui, sans-serif; margin: 0; padding: 2rem 1rem; line-height: 1.5; }
.wrap { max-width: 640px; margin: 0 auto; }
.nav { margin: 0 0 1rem; font-size: 0.85rem; }
.nav a { color: inherit; opacity: 0.7; text-decoration: none; }
.nav a:hover { text-decoration: underline; }
h1 { font-size: 1.4rem; margin: 0 0 0.25rem; }
h2 { font-size: 1.05rem; margin: 2rem 0 0.5rem; }
.sub { opacity: 0.6; margin: 0 0 1.5rem; font-size: 0.9rem; }
.publish { display: flex; flex-direction: column; gap: 0.6rem; }
.publish textarea, .publish input { width: 100%; font: inherit; padding: 0.6rem 0.7rem; border-radius: 8px; border: 1px solid rgba(127,127,127,0.4); background: transparent; color: inherit; }
.publish textarea { resize: vertical; }
.publish .row { display: flex; gap: 0.6rem; align-items: center; }
.publish select { flex: 1; font: inherit; padding: 0.55rem 0.6rem; border-radius: 8px; border: 1px solid rgba(127,127,127,0.4); background: transparent; color: inherit; }
button { font: inherit; padding: 0.55rem 1.1rem; border-radius: 999px; border: none; background: #1d6fe0; color: #fff; cursor: pointer; }
button:hover { background: #1860c4; }
button.danger { background: transparent; color: #d65050; border: 1px solid rgba(214,80,80,0.5); padding: 0.3rem 0.8rem; font-size: 0.8rem; }
button.danger:hover { background: rgba(214,80,80,0.12); }
.entry { padding: 0.8rem 0; border-bottom: 1px solid rgba(127,127,127,0.18); }
.entry:last-child { border-bottom: none; }
.entry .body { white-space: pre-wrap; }
.entry .meta { margin: 0.3rem 0 0.5rem; font-size: 0.8rem; opacity: 0.6; display: flex; gap: 0.75rem; flex-wrap: wrap; align-items: center; }
.entry .meta a { color: inherit; }
.empty { opacity: 0.6; font-style: italic; }
""".trimIndent()
