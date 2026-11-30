/*
 * Home page (GET /), and the HTML fragments it refreshes itself with (/ui/...).
 *
 * Pedagogical focus: kotlinx.html DSL composing a whole HTML document — head, body,
 * inline <style>, inline <script> — and the *same* DSL functions rendering just a piece of it.
 * `notesPanel()` is called once inside the page and again, alone, by every /ui/notes route:
 * that reuse is the whole trick behind htmx. The page is complete without JavaScript (the notes
 * are in the HTML, the forms are real forms); htmx upgrades the same links and forms to swap a
 * fragment instead of loading a page. See htmx/Fragments.kt.
 *
 * The tour cards' "Run" button still calls the live API via fetch(). The IDE/Darcula palette nods
 * at the fact that this is a Kotlin teaching service.
 *
 * The card data itself lives in catalog/EndpointCatalog.kt, shared with the OpenAPI
 * post-processor so a card's "Docs" link and the spec's operationId are minted together.
 */
package dev.michaellamb.tutorial.home

import dev.michaellamb.tutorial.BuildInfo
import dev.michaellamb.tutorial.catalog.EndpointCard
import dev.michaellamb.tutorial.catalog.WidgetCard
import dev.michaellamb.tutorial.catalog.healthCard
import dev.michaellamb.tutorial.catalog.swaggerHref
import dev.michaellamb.tutorial.catalog.swaggerTagHref
import dev.michaellamb.tutorial.catalog.tourEndpoints
import dev.michaellamb.tutorial.catalog.widgetCards
import dev.michaellamb.tutorial.health.uptimeSeconds
import dev.michaellamb.tutorial.htmx.htmxScripts
import dev.michaellamb.tutorial.htmx.isHtmxRequest
import dev.michaellamb.tutorial.htmx.respondFragment
import dev.michaellamb.tutorial.notes.CreateNoteRequest
import dev.michaellamb.tutorial.notes.Note
import dev.michaellamb.tutorial.notes.NoteRepository
import dev.michaellamb.tutorial.notes.UpdateNoteRequest
import io.ktor.htmx.html.hx
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.htmx.isHtmx
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.openapi.hide
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.util.UUID
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.footer
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.h3
import kotlinx.html.head
import kotlinx.html.header
import kotlinx.html.html
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.lang
import kotlinx.html.li
import kotlinx.html.link
import kotlinx.html.main
import kotlinx.html.meta
import kotlinx.html.nav
import kotlinx.html.p
import kotlinx.html.pre
import kotlinx.html.script
import kotlinx.html.section
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.style
import kotlinx.html.summary
import kotlinx.html.textArea
import kotlinx.html.title
import kotlinx.html.ul
import kotlinx.html.unsafe

/** What the notes panel is showing besides the list: a note being edited, a rejected draft, a message. */
private data class NotesView(
    val editing: Note? = null,
    val draftTitle: String? = null,
    val draftBody: String? = null,
    val error: String? = null,
    val notice: String? = null,
)

@OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)
fun Route.homeRoutes(notes: NoteRepository) {
    get("/") {
        // `?edit=<id>` is how a browser without JavaScript opens a note in the form.
        val editing = call.request.queryParameters["edit"]?.toUuidOrNull()?.let { notes.get(it) }
        call.respondText(renderHome(notes.list(), NotesView(editing = editing)), ContentType.Text.Html)
    }

    // The fragments. Form-encoded in, HTML out — the JSON API at /notes is untouched and is still
    // what Swagger documents. Each mutation answers an htmx request with the re-rendered panel,
    // and anything else with a redirect back to the page (which renders the same panel).
    route("/ui") {
        get("/health") {
            call.respondFragment { healthBadge() }
        }
        get("/notes") {
            val editing = call.request.queryParameters["edit"]?.toUuidOrNull()?.let { notes.get(it) }
            if (!call.request.isHtmx) return@get call.respondRedirect(if (editing != null) "/?edit=${editing.id}#notes" else "/#notes")
            call.respondNotes(notes, NotesView(editing = editing))
        }
        post("/notes") {
            val form = call.receiveParameters()
            val title = form["title"].orEmpty().trim()
            val body = form["body"].orEmpty()
            if (title.isBlank()) {
                return@post call.respondNotes(
                    notes,
                    NotesView(draftTitle = title, draftBody = body, error = "A note needs a title."),
                )
            }
            notes.create(CreateNoteRequest(title, body))
            call.respondNotesOrRedirect(notes, NotesView(notice = "Created."))
        }
        post("/notes/{id}") {
            val id = call.parameters["id"]?.toUuidOrNull()
            val form = call.receiveParameters()
            val title = form["title"].orEmpty().trim()
            val body = form["body"].orEmpty()
            val existing = id?.let { notes.get(it) }
            val view = when {
                // Deleted in another tab: not an error page, just the current list.
                existing == null -> NotesView(notice = "That note no longer exists.")
                title.isBlank() -> return@post call.respondNotes(
                    notes,
                    NotesView(editing = existing, draftTitle = title, draftBody = body, error = "A note needs a title."),
                )
                else -> {
                    notes.update(existing.id, UpdateNoteRequest(title, body))
                    NotesView(notice = "Saved.")
                }
            }
            call.respondNotesOrRedirect(notes, view)
        }
        post("/notes/{id}/delete") {
            val deleted = call.parameters["id"]?.toUuidOrNull()?.let { notes.delete(it) } ?: false
            call.respondNotesOrRedirect(notes, NotesView(notice = if (deleted) "Deleted." else "That note no longer exists."))
        }
    }.hide() // HTML plumbing for this page, not API operations: kept out of the generated spec
}

private fun String.toUuidOrNull(): UUID? = runCatching { UUID.fromString(this) }.getOrNull()

/** The panel alone for htmx; the whole page around it otherwise (a no-JavaScript form post that failed validation). */
@OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)
private suspend fun ApplicationCall.respondNotes(repo: NoteRepository, view: NotesView) {
    val all = repo.list()
    // 422: "I understood the form, and it is not acceptable". The page's htmx config swaps a 422
    // in, so the error appears in the form with what was typed still there.
    //
    // Set on the response rather than passed down as a `status` parameter: the openApi compiler
    // plugin follows handler code into helpers like this one, and (Ktor 3.5.2) crashes the build
    // with "No mapping for symbol: VALUE_PARAMETER status" when a helper forwards one.
    if (view.error != null) response.status(HttpStatusCode.UnprocessableEntity)
    if (isHtmxRequest) {
        respondFragment { notesPanel(all, view) }
    } else {
        respondText(renderHome(all, view), ContentType.Text.Html)
    }
}

/** After a successful write: the panel for htmx, and Post/Redirect/Get for a plain form post. */
@OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)
private suspend fun ApplicationCall.respondNotesOrRedirect(repo: NoteRepository, view: NotesView) {
    if (isHtmxRequest) respondNotes(repo, view) else respondRedirect("/#notes")
}

private fun renderHome(notes: List<Note>, view: NotesView): String {
    val body = createHTML().html {
        lang = "en"
        head {
            meta(charset = "utf-8")
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            title("kotlin-tutorial — explore the API")
            meta(name = "description", content = "A pedagogical Ktor service. Each route teaches one Kotlin language feature.")
            link(rel = "icon", href = "data:image/svg+xml,<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 100 100'><text y='.9em' font-size='90'>K</text></svg>")
            htmxScripts()
            style { unsafe { +PAGE_CSS } }
        }
        body {
            header("page-header") {
                div("title-row") {
                    h1 { +"kotlin-tutorial" }
                    healthBadge()
                }
                p("blurb") {
                    +"A pedagogical Ktor service. Each route teaches one Kotlin language feature. "
                    +"Click "
                    code { +"Run ▶" }
                    +" on any card to call the live endpoint. "
                    a(href = "https://github.com/michaellambgelo/kotlin-tutorial", target = "_blank") {
                        attributes["rel"] = "noopener"
                        +"Source on GitHub →"
                    }
                }
                nav {
                    a(href = "#notes") { +"Notes" }
                    a(href = "#widgets") { +"Widgets" }
                    a(href = "#tour") { +"Tour" }
                    a(href = "#health") { +"Health" }
                    a(href = "/swagger") { +"Swagger ↗" }
                }
            }
            main {
                section("group") {
                    id = "notes"
                    div("group-head") {
                        h2 { +"Notes (CRUD)" }
                        a(href = swaggerTagHref("Notes"), classes = "docs-link") { +"Docs ↗" }
                    }
                    p("group-blurb") {
                        +"A form over the same notes the JSON API at "
                        code { +"/notes" }
                        +" serves. It posts to "
                        code { +"/ui/notes" }
                        +", which answers with HTML: htmx swaps this panel in place, and without "
                        +"JavaScript the same forms reload the page. Persisted to "
                        code { +"SQLite" }
                        +" via "
                        code { +"Exposed" }
                        +" — it survives restarts."
                    }
                    notesPanel(notes, view)
                }
                section("group") {
                    id = "widgets"
                    h2 { +"Widgets" }
                    p("group-blurb") { +"Server-rendered HTML fragments consumed by the blog. Embedded live below." }
                    div("widget-grid") {
                        widgetCards.forEach { renderWidgetCard(it) }
                    }
                }
                section("group") {
                    id = "tour"
                    h2 { +"Tour" }
                    p("group-blurb") { +"One file per language feature in src/main/kotlin/.../tour/." }
                    div("cards") {
                        tourEndpoints.forEach { renderEndpointCard(it) }
                    }
                }
                section("group") {
                    id = "health"
                    h2 { +"Health" }
                    div("cards") {
                        renderEndpointCard(healthCard)
                    }
                }
            }
            footer("page-footer") {
                p {
                    +"Kotlin 2 · Ktor 3 · JDK 21 · "
                    a(href = "https://github.com/michaellambgelo/kotlin-tutorial") {
                        attributes["rel"] = "noopener"
                        +"github.com/michaellambgelo/kotlin-tutorial"
                    }
                }
            }
            script { unsafe { +PAGE_JS } }
        }
    }
    return "<!DOCTYPE html>\n$body"
}

private fun kotlinx.html.FlowContent.renderEndpointCard(card: EndpointCard) {
    div("card") {
        attributes["data-method"] = card.method
        attributes["data-path"] = card.path
        div("card-head") {
            span("method ${card.method.lowercase()}") { +card.method }
            span("path") { +card.path }
        }
        p("summary") { +card.summary }
        details {
            summary { +"source" }
            pre("kotlin") { code { +card.snippet } }
        }
        if (card.requestBody != null) {
            div("field") {
                label { +"request body" }
                textArea(classes = "request-body") {
                    rows = "3"
                    +card.requestBody
                }
            }
        }
        div("button-row") {
            button(type = ButtonType.button, classes = "primary run") {
                attributes["onclick"] = "runEndpoint(this)"
                +"Run ▶"
            }
            a(href = swaggerHref(card.method, card.path), classes = "docs-link") { +"Docs ↗" }
        }
        pre("result") { +"" }
    }
}

// Widget cards mirror the endpoint card's head, but mount a live HTML fragment instead of a Run
// button. The mount starts as a plain link to the widget (what a browser without JavaScript gets);
// htmx replaces it with the widget itself the first time the card scrolls into view.
@OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)
private fun kotlinx.html.FlowContent.renderWidgetCard(card: WidgetCard) {
    div("widget-card") {
        div("card-head") {
            span("method get") { +"GET" }
            span("path") { +card.path }
        }
        h3("widget-name") { +card.name }
        p("summary") { +card.summary }
        div("widget-mount") {
            attributes.hx {
                get = card.path
                trigger = "revealed" // fetched when scrolled to, not all six at page load
                swap = "innerHTML" // the literal, not HxSwap.innerHtml — see htmx/HtmxDemo.kt
            }
            a(href = card.path) { +"open ${card.path} →" }
        }
        div("button-row") {
            a(href = swaggerHref("GET", card.path), classes = "docs-link") { +"Docs ↗" }
        }
    }
}

/**
 * The badge in the header. Rendered into the page (so it is right without JavaScript) and then
 * re-fetched from /ui/health every 30s. /health itself stays JSON: it is the Docker HEALTHCHECK's
 * contract. If a poll fails htmx leaves the last badge in place — the frozen "up Ns" is the tell.
 */
@OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)
private fun kotlinx.html.FlowContent.healthBadge() {
    span("health-badge ok") {
        id = "health-badge"
        attributes.hx {
            get = "/ui/health"
            trigger = "every 30s"
            swap = "outerHTML"
        }
        +"ok · v${BuildInfo.version} · up ${uptimeSeconds()}s"
    }
}

/**
 * The notes form and list. One function, three callers: the page, every /ui/notes response, and
 * the no-JavaScript error page. Each form is a real form (`action` + `method`) that htmx upgrades
 * with the *same* URL, so there is one handler per operation and nothing to keep in sync.
 */
@OptIn(io.ktor.utils.io.ExperimentalKtorApi::class)
private fun kotlinx.html.FlowContent.notesPanel(notes: List<Note>, view: NotesView) {
    val editing = view.editing
    // Every request from inside the panel replaces the whole panel.
    fun kotlinx.html.CommonAttributeGroupFacade.swapsPanel() {
        attributes["hx-target"] = "#notes-app"
        attributes["hx-swap"] = "outerHTML"
    }
    div("notes-app") {
        id = "notes-app"
        val action = if (editing != null) "/ui/notes/${editing.id}" else "/ui/notes"
        form(action = action, method = FormMethod.post, classes = "notes-form") {
            attributes["hx-post"] = action
            swapsPanel()
            h3 { +(if (editing != null) "Edit note · ${editing.id.toString().take(8)}" else "Create note") }
            view.error?.let { p("form-error") { attributes["role"] = "alert"; +it } }
            div("field") {
                label { htmlFor = "note-title"; +"Title" }
                input(type = kotlinx.html.InputType.text, name = "title") {
                    id = "note-title"
                    placeholder = "shopping list"
                    value = view.draftTitle ?: editing?.title.orEmpty()
                }
            }
            div("field") {
                label { htmlFor = "note-body"; +"Body" }
                textArea {
                    id = "note-body"
                    name = "body"
                    rows = "3"
                    placeholder = "milk, eggs, kotlin"
                    +(view.draftBody ?: editing?.body.orEmpty())
                }
            }
            div("button-row") {
                button(type = ButtonType.submit, classes = "primary") { +(if (editing != null) "Save" else "Create") }
                if (editing != null) {
                    a(href = "/#notes", classes = "button ghost") {
                        attributes["hx-get"] = "/ui/notes"
                        swapsPanel()
                        +"Cancel"
                    }
                }
            }
        }
        div("notes-list-wrap") {
            div("button-row") {
                a(href = "/#notes", classes = "button ghost") {
                    attributes["hx-get"] = "/ui/notes"
                    swapsPanel()
                    +"Refresh list"
                }
                view.notice?.let { span("notes-notice") { attributes["role"] = "status"; +it } }
            }
            ul("notes-list") {
                id = "notes-list"
                if (notes.isEmpty()) li("empty") { +"(no notes yet — create one)" }
                // Anyone can POST /notes, and this list is rendered on every page load: show the
                // newest few and say so, rather than let the page grow without bound.
                notes.take(NOTES_SHOWN).forEach { n ->
                    li {
                        span("note-title") { +n.title }
                        span("note-id") { +n.id.toString().take(8) }
                        a(href = "/?edit=${n.id}#notes", classes = "button ghost") {
                            attributes["hx-get"] = "/ui/notes?edit=${n.id}"
                            swapsPanel()
                            +"edit"
                        }
                        form(action = "/ui/notes/${n.id}/delete", method = FormMethod.post) {
                            attributes["hx-post"] = "/ui/notes/${n.id}/delete"
                            swapsPanel()
                            button(type = ButtonType.submit, classes = "ghost danger") { +"delete" }
                        }
                    }
                }
                if (notes.size > NOTES_SHOWN) {
                    li("empty") { +"(showing the newest $NOTES_SHOWN of ${notes.size} — GET /notes has them all)" }
                }
            }
        }
    }
}

private const val NOTES_SHOWN = 50

private val PAGE_CSS = """
:root {
  --bg: #1e1f22;
  --bg-elev: #2b2d30;
  --bg-elev-2: #313438;
  --border: #3a3d41;
  --text: #bcbec4;
  --text-dim: #868a91;
  --kw: #cf8e6d;
  --str: #6aab73;
  --num: #2aacb8;
  --com: #7a7e85;
  --get: #6aab73;
  --post: #cf8e6d;
  --put: #6897bb;
  --delete: #c75450;
  --accent: #5394ec;
}
* { box-sizing: border-box; }
html, body { margin: 0; padding: 0; }
body {
  background: var(--bg);
  color: var(--text);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 14px;
  line-height: 1.55;
}
a { color: var(--accent); text-decoration: none; }
a:hover { text-decoration: underline; }
code { font-family: inherit; background: var(--bg-elev); padding: 1px 5px; border-radius: 3px; }

.page-header {
  border-bottom: 1px solid var(--border);
  padding: 24px 32px 16px;
  position: sticky;
  top: 0;
  background: var(--bg);
  z-index: 10;
}
.title-row { display: flex; align-items: center; gap: 16px; }
.page-header h1 { margin: 0; font-size: 22px; color: #e6e6e6; font-weight: 600; }
.health-badge {
  font-size: 12px;
  padding: 3px 10px;
  border-radius: 999px;
  background: var(--bg-elev);
  border: 1px solid var(--border);
  color: var(--text-dim);
}
.health-badge.ok { color: var(--get); border-color: var(--get); }
.health-badge.err { color: var(--delete); border-color: var(--delete); }
.blurb { color: var(--text-dim); margin: 8px 0 12px; max-width: 80ch; }
nav { display: flex; gap: 16px; font-size: 13px; }
nav a { color: var(--text-dim); }
nav a:hover { color: var(--accent); }

main { padding: 24px 32px 64px; max-width: 1200px; margin: 0 auto; }
.group { margin-top: 32px; scroll-margin-top: 170px; } /* clears the sticky .page-header */
.group h2 { font-size: 16px; color: #e6e6e6; margin: 0 0 4px; font-weight: 600; }
.group-head { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; margin: 0 0 4px; }
.group-head h2 { margin: 0; }
.group-blurb { color: var(--text-dim); margin: 0 0 16px; }

.cards { display: grid; grid-template-columns: repeat(auto-fill, minmax(360px, 1fr)); gap: 16px; }
.card {
  background: var(--bg-elev);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.card-head { display: flex; align-items: center; gap: 10px; }
.method {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 8px;
  border-radius: 3px;
  letter-spacing: 0.5px;
}
.method.get { background: rgba(106,171,115,0.15); color: var(--get); }
.method.post { background: rgba(207,142,109,0.15); color: var(--post); }
.method.put { background: rgba(104,151,187,0.15); color: var(--put); }
.method.delete { background: rgba(199,84,80,0.15); color: var(--delete); }
.path { color: #e6e6e6; word-break: break-all; }
.summary { color: var(--text-dim); margin: 0; font-size: 13px; }

details { background: var(--bg-elev-2); border-radius: 4px; padding: 6px 10px; }
details summary { cursor: pointer; color: var(--text-dim); font-size: 12px; user-select: none; }
details[open] summary { margin-bottom: 6px; }
pre.kotlin {
  margin: 0;
  padding: 10px;
  background: #181a1d;
  border-radius: 4px;
  overflow-x: auto;
  font-size: 12.5px;
  line-height: 1.5;
}
pre.kotlin .kw { color: var(--kw); }
pre.kotlin .str { color: var(--str); }
pre.kotlin .num { color: var(--num); }
pre.kotlin .com { color: var(--com); font-style: italic; }

.field { display: flex; flex-direction: column; gap: 4px; }
.field label { font-size: 11px; color: var(--text-dim); text-transform: uppercase; letter-spacing: 0.5px; }
textarea, input[type=text] {
  font-family: inherit;
  font-size: 13px;
  background: #181a1d;
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 4px;
  padding: 8px 10px;
  resize: vertical;
}
textarea:focus, input[type=text]:focus { outline: none; border-color: var(--accent); }

.button-row { display: flex; gap: 8px; flex-wrap: wrap; }
button {
  font-family: inherit;
  font-size: 13px;
  padding: 6px 14px;
  border-radius: 4px;
  cursor: pointer;
  border: 1px solid var(--border);
  background: var(--bg-elev-2);
  color: var(--text);
}
button:hover { border-color: var(--accent); color: #fff; }
button.primary { background: var(--accent); border-color: var(--accent); color: #fff; }
button.primary:hover { background: #6aa3f0; }
button.ghost { background: transparent; }
.docs-link {
  font-size: 12px;
  align-self: center;
  color: var(--text-dim);
  text-decoration: none;
  border-bottom: 1px dotted var(--border);
}
.docs-link:hover { color: var(--accent); border-bottom-color: var(--accent); }
button.danger { color: var(--delete); border-color: var(--delete); }
/* A link that sits in a button row: same box as a button, still a link without JavaScript. */
a.button { font-size: 13px; padding: 6px 14px; border-radius: 4px; border: 1px solid var(--border); color: var(--text); }
a.button:hover { border-color: var(--accent); color: #fff; text-decoration: none; }
.notes-list form { margin: 0; }
.form-error { margin: 0; color: var(--delete); font-size: 13px; }
.notes-notice { align-self: center; color: var(--get); font-size: 12px; }

pre.result {
  margin: 0;
  padding: 10px;
  background: #181a1d;
  border-radius: 4px;
  overflow-x: auto;
  font-size: 12.5px;
  min-height: 0;
  color: var(--text);
  white-space: pre-wrap;
  word-break: break-word;
}
pre.result:empty { display: none; }
pre.result.err { color: var(--delete); }

.widget-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 16px; }
.widget-card {
  background: var(--bg-elev);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.widget-name { font-size: 14px; color: #e6e6e6; margin: 0; font-weight: 600; }
/* Bounded preview, not a full render: /widgets/cluster is ~1640px tall on its own and grid stretches
   its entire row to match, which pushed the Tour section ~3000px down the page. */
.widget-mount { background: #181a1d; border-radius: 4px; padding: 10px; min-height: 100px; max-height: 220px; color: var(--text-dim); overflow: auto; }

.notes-app { display: grid; grid-template-columns: minmax(280px, 1fr) 2fr; gap: 16px; }
@media (max-width: 720px) { .notes-app { grid-template-columns: 1fr; } }
.notes-form, .notes-list-wrap {
  background: var(--bg-elev);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.notes-form h3 { margin: 0; font-size: 14px; color: #e6e6e6; font-weight: 600; }
.notes-list { list-style: none; padding: 0; margin: 0; display: flex; flex-direction: column; gap: 6px; }
.notes-list li {
  background: var(--bg-elev-2);
  padding: 8px 10px;
  border-radius: 4px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.notes-list li.empty { color: var(--text-dim); background: transparent; padding: 4px 0; }
.notes-list .note-title { flex: 1; color: #e6e6e6; }
.notes-list .note-id { color: var(--text-dim); font-size: 11px; }

.page-footer {
  border-top: 1px solid var(--border);
  padding: 16px 32px;
  color: var(--text-dim);
  font-size: 12px;
  text-align: center;
}
""".trimIndent()

private val PAGE_JS = """
const KW = /\b(fun|val|var|if|else|when|is|return|sealed|data|class|object|interface|suspend|coroutineScope|async|await|listOf|mapOf|with|let|run|apply|also|true|false|null|in|for|while|inline|reified|out|override|infix|by|runCatching|generateSequence)\b/g;
const STR = /"(?:[^"\\]|\\.)*"/g;
const NUM = /\b\d+(?:\.\d+)?\b/g;
const COM = /\/\/[^\n]*/g;

function escapeHtml(s) {
  return s.replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
}

function highlight(code) {
  // Tokenise once into a flat list to avoid double-substitution.
  const tokens = [];
  const pattern = /(\/\/[^\n]*)|("(?:[^"\\]|\\.)*")|(\b\d+(?:\.\d+)?\b)|(\b(?:fun|val|var|if|else|when|is|return|sealed|data|class|object|interface|suspend|coroutineScope|async|await|listOf|mapOf|with|let|run|apply|also|true|false|null|in|for|while|inline|reified|out|override|infix|by|runCatching|generateSequence)\b)/g;
  let last = 0, m;
  let out = '';
  while ((m = pattern.exec(code)) !== null) {
    out += escapeHtml(code.slice(last, m.index));
    if (m[1]) out += '<span class="com">' + escapeHtml(m[1]) + '</span>';
    else if (m[2]) out += '<span class="str">' + escapeHtml(m[2]) + '</span>';
    else if (m[3]) out += '<span class="num">' + escapeHtml(m[3]) + '</span>';
    else if (m[4]) out += '<span class="kw">' + escapeHtml(m[4]) + '</span>';
    last = m.index + m[0].length;
  }
  out += escapeHtml(code.slice(last));
  return out;
}

function highlightAll() {
  document.querySelectorAll('pre.kotlin code').forEach(el => {
    el.innerHTML = highlight(el.textContent);
  });
}

async function runEndpoint(btn) {
  const card = btn.closest('.card');
  const method = card.dataset.method;
  const path = card.dataset.path;
  const result = card.querySelector('pre.result');
  const bodyEl = card.querySelector('textarea.request-body');
  result.classList.remove('err');
  result.textContent = 'loading…';
  try {
    const init = { method, headers: {} };
    if (bodyEl) {
      init.headers['Content-Type'] = 'application/json';
      init.body = bodyEl.value;
    }
    const t0 = performance.now();
    const res = await fetch(path, init);
    const ms = Math.round(performance.now() - t0);
    const ct = res.headers.get('content-type') || '';
    let bodyText;
    if (ct.includes('application/json')) {
      bodyText = JSON.stringify(await res.json(), null, 2);
    } else {
      bodyText = await res.text();
    }
    result.textContent = '// ' + res.status + ' ' + res.statusText + ' · ' + ms + 'ms\n' + bodyText;
    if (!res.ok) result.classList.add('err');
  } catch (err) {
    result.classList.add('err');
    result.textContent = 'fetch failed: ' + err.message;
  }
}

document.addEventListener('DOMContentLoaded', () => {
  highlightAll();
});
""".trimIndent()
