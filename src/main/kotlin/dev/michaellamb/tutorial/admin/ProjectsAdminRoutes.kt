/*
 * Admin form for the curated /about "Projects" list, served by Ktor at
 * /projects on the admin host (see AdminPaths) and used to create/edit/delete/reorder the records that
 * /widgets/projects renders.
 *
 * Like AdminRoutes (the "Recently updated" admin), access is enforced at the EDGE
 * by Cloudflare Access — the same Access app covers both layouts — and again
 * in-app by the Access token check (auth/CloudflareAccess.kt). Locally there is
 * neither, so it's open for dev. Writes go straight to the local ProjectRepository (SQLite
 * on the volume); there is no upstream Worker here, unlike the now-store admin.
 *
 * Plain same-origin HTML form POSTs, upgraded in place by htmx (see AdminForms.kt).
 *
 * Pedagogical focus: one renderer, two ways in. `?edit=<id>` renders that row as a form where the
 * row was. A browser without JavaScript follows the Edit link to that URL and gets the whole page;
 * htmx fetches the *same URL* and is given just the list. There are no per-row fragment routes to
 * keep in step. Edit, Cancel, Save, ▲/▼ and Delete all replace the list only, so a half-filled
 * "Add project" form above it survives them; adding replaces both, which is what clears the form.
 *
 * A rejected form comes back as 422 with every typed value kept and a message under each field
 * that needs one (see [ProjectForm]).
 */
package dev.michaellamb.tutorial.admin

import dev.michaellamb.tutorial.projects.Project
import dev.michaellamb.tutorial.projects.ProjectInput
import dev.michaellamb.tutorial.projects.ProjectRepository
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
import io.ktor.http.Parameters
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
import kotlinx.html.hiddenInput
import kotlinx.html.html
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.style
import kotlinx.html.textArea
import kotlinx.html.title
import kotlinx.html.unsafe
import java.util.UUID

private val STATUS_BASE: String =
    System.getenv("UPTIME_KUMA_BASE_URL")?.takeIf { it.isNotBlank() } ?: "https://status.michaellamb.dev"

private const val PANEL_ID = "projects-admin"
private const val LIST_ID = "project-list"

/**
 * A submitted project form exactly as typed. Kept separate from [ProjectInput] so a rejected form
 * can be shown again unchanged — "abc" in the monitor-id box stays "abc" next to its error, where
 * parsing first would have turned it into nothing.
 */
internal data class ProjectForm(
    val name: String = "",
    val url: String = "",
    val description: String = "",
    val tech: String = "",
    val statusMonitorId: String = "",
    val archived: Boolean = false,
) {
    /** Field name -> what is wrong with it. Empty when the form can be saved. */
    val errors: Map<String, String> = buildMap {
        if (name.isBlank()) put("name", "Name is required.")
        when {
            url.isBlank() -> put("url", "URL is required.")
            !url.isWebUrl() -> put("url", "URL must start with http:// or https://.")
        }
        if (statusMonitorId.isNotBlank() && (statusMonitorId.toIntOrNull() ?: -1) < 0) {
            put("statusMonitorId", "Monitor id must be a whole number.")
        }
    }

    fun toInput() = ProjectInput(
        name = name,
        url = url,
        description = description,
        statusMonitorId = statusMonitorId.toIntOrNull(),
        tech = tech.split(",").map { it.trim() }.filter { it.isNotEmpty() },
        archived = archived,
    )

    companion object {
        fun of(project: Project) = ProjectForm(
            name = project.name,
            url = project.url,
            description = project.description,
            tech = project.tech.joinToString(", "),
            statusMonitorId = project.statusMonitorId?.toString().orEmpty(),
            archived = project.archived,
        )

        fun of(params: Parameters) = ProjectForm(
            name = params["name"]?.trim().orEmpty(),
            url = params["url"]?.trim().orEmpty(),
            description = params["description"]?.trim().orEmpty(),
            tech = params["tech"]?.trim().orEmpty(),
            statusMonitorId = params["statusMonitorId"]?.trim().orEmpty(),
            archived = params["archived"] != null, // unchecked checkboxes aren't submitted at all
        )
    }
}

/** What the page shows besides the stored projects. */
private data class ProjectsView(
    /** The "Add project" form's contents — blank unless a rejected add is being shown again. */
    val adding: ProjectForm = ProjectForm(),
    val addRejected: Boolean = false,
    /** The row being edited, and its form: the stored values, or a rejected save's typed ones. */
    val editingId: UUID? = null,
    val editing: ProjectForm? = null,
    val editRejected: Boolean = false,
    val notice: String? = null,
) {
    val failed: Boolean get() = addRejected || editRejected
}

/** How much of the page a response carries. */
private enum class ProjectsPart { PAGE, PANEL, LIST }

private const val GONE = "That project no longer exists — it was probably deleted in another tab."

fun Route.projectsAdminRoutes(repo: ProjectRepository, paths: AdminPaths = AdminPaths.PORTAL) {
    suspend fun ApplicationCall.respondProjects(view: ProjectsView, part: ProjectsPart) {
        val projects = repo.list()
        val html = when (part) {
            ProjectsPart.PAGE -> renderProjectsAdmin(projects, view, paths)
            ProjectsPart.PANEL -> htmlFragment { projectsPanel(projects, view, paths) }
            ProjectsPart.LIST -> htmlFragment { projectList(projects, view, paths) }
        }
        respondAdminHtml(html, if (view.failed) HttpStatusCode.UnprocessableEntity else null)
    }

    /** After a row action: htmx gets the list (with [notice], if any); a plain form goes back to the page. */
    suspend fun ApplicationCall.listOrRedirect(notice: String? = null) {
        if (isHtmxRequest) respondProjects(ProjectsView(notice = notice), ProjectsPart.LIST) else respondRedirect(paths.projects)
    }

    route(paths.projects) {
        // Route-scoped: these form POSTs are the CSRF-vulnerable surface, and applying
        // the check application-wide would break the cross-origin POST /notes. See plugins/Csrf.kt.
        installAdminCsrf()

        // The page — or, for htmx, the list. `?edit=<id>` puts that row in edit mode in both.
        get {
            val editId = call.request.queryParameters["edit"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            val project = editId?.let { repo.get(it) }
            val view = ProjectsView(
                editingId = project?.id,
                editing = project?.let(ProjectForm::of),
                notice = GONE.takeIf { editId != null && project == null },
            )
            call.respondProjects(view, if (call.isHtmxRequest) ProjectsPart.LIST else ProjectsPart.PAGE)
        }

        post {
            val form = ProjectForm.of(call.receiveParameters())
            val part = if (call.isHtmxRequest) ProjectsPart.PANEL else ProjectsPart.PAGE
            if (form.errors.isNotEmpty()) {
                return@post call.respondProjects(ProjectsView(adding = form, addRejected = true), part)
            }
            repo.create(form.toInput())
            if (call.isHtmxRequest) call.respondProjects(ProjectsView(notice = "Added."), part) else call.respondRedirect(paths.projects)
        }

        post("/{id}/update") {
            val id = call.idParam()
            val form = ProjectForm.of(call.receiveParameters())
            // Existence first: a rejected form for a row deleted in another tab has no row to reopen.
            if (id == null || repo.get(id) == null) return@post call.listOrRedirect(GONE)
            if (form.errors.isNotEmpty()) {
                val part = if (call.isHtmxRequest) ProjectsPart.LIST else ProjectsPart.PAGE
                return@post call.respondProjects(ProjectsView(editingId = id, editing = form, editRejected = true), part)
            }
            val saved = repo.update(id, form.toInput())
            call.listOrRedirect(if (saved == null) GONE else "Saved.")
        }

        post("/{id}/delete") {
            val deleted = call.idParam()?.let { repo.delete(it) } ?: false
            call.listOrRedirect(if (deleted) "Deleted." else GONE)
        }

        post("/{id}/move") {
            val id = call.idParam()
            val up = call.receiveParameters()["dir"] == "up"
            if (id != null) repo.move(id, up)
            call.listOrRedirect()
        }
    }
}

private fun ApplicationCall.idParam(): UUID? =
    parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }

private fun renderProjectsAdmin(projects: List<Project>, view: ProjectsView, paths: AdminPaths): String =
    "<!DOCTYPE html>\n" + createHTML().html {
        attributes["lang"] = "en"
        head {
            meta(charset = "utf-8")
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            title { +"projects · admin" }
            style { unsafe { +PROJECTS_ADMIN_CSS; +ADMIN_FORM_CSS } }
            adminNavScript()
            adminHtmx()
        }
        body {
            watchForFailedRequests()
            adminNavBar()
            div("wrap") {
                p("nav") { a(href = paths.notes) { +"← Recently updated" } }
                h1 { +"Projects — admin" }
                p("sub") { +"Curate the list shown on the blog's /about page. Order with ▲/▼; archived projects stay here but drop off the page." }
                requestFailedNotice()
                projectsPanel(projects, view, paths)
            }
        }
    }

/** The add form and the list: what adding a project replaces. */
private fun FlowContent.projectsPanel(projects: List<Project>, view: ProjectsView, paths: AdminPaths) {
    div {
        id = PANEL_ID
        h2 { +"Add project" }
        form(action = paths.projects, method = FormMethod.post, classes = "publish") {
            htmxPost(paths.projects, "#$PANEL_ID")
            projectFields(view.adding, showErrors = view.addRejected)
            div("row") {
                button(type = ButtonType.submit) { +"Add project" }
            }
        }
        projectList(projects, view, paths)
    }
}

/** The list alone: what every row action replaces. */
private fun FlowContent.projectList(projects: List<Project>, view: ProjectsView, paths: AdminPaths) {
    div {
        id = LIST_ID
        h2 { +"Current projects" }
        if (view.notice != null) {
            div("notice") {
                attributes["role"] = "status"
                +view.notice
            }
        }
        if (projects.isEmpty()) {
            p("empty") { +"No projects yet." }
        }
        val lastIndex = projects.size - 1
        projects.forEachIndexed { index, prj ->
            if (prj.id == view.editingId && view.editing != null) {
                editRow(prj, view.editing, view.editRejected, paths)
            } else {
                viewRow(prj, isFirst = index == 0, isLast = index == lastIndex, paths = paths)
            }
        }
    }
}

private fun FlowContent.viewRow(prj: Project, isFirst: Boolean, isLast: Boolean, paths: AdminPaths) {
    div(if (prj.archived) "entry archived" else "entry") {
        div("info") {
            div("title-row") {
                a(href = prj.url, target = "_blank") {
                    attributes["rel"] = "noopener"
                    +prj.name
                }
                if (prj.archived) span("tag") { +"archived" }
                prj.statusMonitorId?.let { id ->
                    img(alt = "status", src = "$STATUS_BASE/api/badge/$id/status", classes = "badge")
                }
            }
            if (prj.description.isNotBlank()) div("desc") { +prj.description }
            if (prj.tech.isNotEmpty()) div("tech") { +prj.tech.joinToString(" · ") }
        }
        div("actions") {
            moveForm(prj.id, up = true, disabled = isFirst, paths = paths)
            moveForm(prj.id, up = false, disabled = isLast, paths = paths)
            val editUrl = "${paths.projects}?edit=${prj.id}"
            a(href = editUrl, classes = "btn") {
                htmxGet(editUrl, "#$LIST_ID")
                +"Edit"
            }
            form(action = "${paths.projects}/${prj.id}/delete", method = FormMethod.post, classes = "del") {
                htmxPost("${paths.projects}/${prj.id}/delete", "#$LIST_ID")
                button(type = ButtonType.submit, classes = "danger") { +"Delete" }
            }
        }
    }
}

/** A row in edit mode: the same fields as the add form, in the row's place. */
private fun FlowContent.editRow(prj: Project, form: ProjectForm, rejected: Boolean, paths: AdminPaths) {
    div("entry editing") {
        val action = "${paths.projects}/${prj.id}/update"
        form(action = action, method = FormMethod.post, classes = "publish") {
            htmxPost(action, "#$LIST_ID")
            projectFields(form, showErrors = rejected, focusName = true)
            div("row") {
                button(type = ButtonType.submit) { +"Save changes" }
                a(href = paths.projects, classes = "cancel") {
                    htmxGet(paths.projects, "#$LIST_ID")
                    +"Cancel"
                }
            }
        }
    }
}

/** The six fields, filled from [form]; with [showErrors], each invalid one is marked and explained. */
private fun FlowContent.projectFields(form: ProjectForm, showErrors: Boolean, focusName: Boolean = false) {
    val errors = if (showErrors) form.errors else emptyMap()
    fun kotlinx.html.LABEL.problem(field: String) {
        errors[field]?.let { message -> span("field-error") { +message } }
    }
    fun kotlinx.html.INPUT.mark(field: String) {
        if (field in errors) attributes["aria-invalid"] = "true"
    }
    label {
        +"Name"
        input(type = InputType.text, name = "name") {
            attributes["required"] = "required"
            attributes["placeholder"] = "example.michaellamb.dev"
            if (focusName) attributes["autofocus"] = "autofocus"
            value = form.name
            mark("name")
        }
        problem("name")
    }
    label {
        +"URL"
        input(type = InputType.url, name = "url") {
            attributes["required"] = "required"
            attributes["placeholder"] = "https://…"
            value = form.url
            mark("url")
        }
        problem("url")
    }
    label {
        +"Description"
        textArea {
            name = "description"
            attributes["rows"] = "2"
            attributes["placeholder"] = "One line about the project"
            +form.description
        }
    }
    label {
        +"Tech (comma-separated)"
        input(type = InputType.text, name = "tech") {
            attributes["placeholder"] = "Kotlin, Ktor"
            value = form.tech
        }
    }
    label {
        +"Uptime Kuma monitor id (optional)"
        input(type = InputType.number, name = "statusMonitorId") {
            attributes["min"] = "0"
            attributes["placeholder"] = "e.g. 11"
            value = form.statusMonitorId
            mark("statusMonitorId")
        }
        problem("statusMonitorId")
    }
    label("check") {
        input(type = InputType.checkBox, name = "archived") {
            checked = form.archived
        }
        +"Archived (hidden from the page)"
    }
}

private fun FlowContent.moveForm(id: UUID, up: Boolean, disabled: Boolean, paths: AdminPaths) {
    form(action = "${paths.projects}/$id/move", method = FormMethod.post, classes = "move") {
        htmxPost("${paths.projects}/$id/move", "#$LIST_ID")
        hiddenInput(name = "dir") { value = if (up) "up" else "down" }
        button(type = ButtonType.submit, classes = "icon") {
            if (disabled) attributes["disabled"] = "disabled"
            +if (up) "▲" else "▼"
        }
    }
}

private val PROJECTS_ADMIN_CSS = """
:root { color-scheme: light dark; }
* { box-sizing: border-box; }
body { font-family: -apple-system, BlinkMacSystemFont, "Inter", system-ui, sans-serif; margin: 0; padding: 2rem 1rem; line-height: 1.5; }
.wrap { max-width: 680px; margin: 0 auto; }
.nav { margin: 0 0 1rem; font-size: 0.85rem; }
.nav a { color: inherit; opacity: 0.7; text-decoration: none; }
.nav a:hover { text-decoration: underline; }
h1 { font-size: 1.4rem; margin: 0 0 0.25rem; }
h2 { font-size: 1.05rem; margin: 2rem 0 0.5rem; }
.sub { opacity: 0.6; margin: 0 0 1.5rem; font-size: 0.9rem; }
.publish { display: flex; flex-direction: column; gap: 0.7rem; }
.publish label { display: flex; flex-direction: column; gap: 0.3rem; font-size: 0.8rem; opacity: 0.85; }
.publish label.check { flex-direction: row; align-items: center; gap: 0.5rem; opacity: 1; }
.publish input, .publish textarea { width: 100%; font: inherit; padding: 0.55rem 0.7rem; border-radius: 8px; border: 1px solid rgba(127,127,127,0.4); background: transparent; color: inherit; }
.publish label.check input { width: auto; }
.publish textarea { resize: vertical; }
.publish .row { display: flex; gap: 0.8rem; align-items: center; margin-top: 0.3rem; }
button { font: inherit; padding: 0.55rem 1.1rem; border-radius: 999px; border: none; background: #1d6fe0; color: #fff; cursor: pointer; }
button:hover { background: #1860c4; }
.cancel { font-size: 0.85rem; color: inherit; opacity: 0.7; }
.entry { display: flex; gap: 1rem; justify-content: space-between; align-items: flex-start; padding: 0.8rem 0; border-bottom: 1px solid rgba(127,127,127,0.18); }
.entry:last-child { border-bottom: none; }
.entry.archived { opacity: 0.55; }
.entry .title-row { display: flex; align-items: center; gap: 0.5rem; flex-wrap: wrap; }
.entry .title-row a { color: inherit; font-weight: 600; }
.entry .badge { height: 1.1em; }
.entry .tag { font-size: 0.68rem; text-transform: uppercase; letter-spacing: 0.04em; border: 1px solid rgba(127,127,127,0.4); border-radius: 999px; padding: 0.1rem 0.45rem; opacity: 0.8; }
.entry .desc { font-size: 0.88rem; opacity: 0.75; margin-top: 0.2rem; }
.entry .tech { font-size: 0.78rem; opacity: 0.6; margin-top: 0.2rem; }
.entry .actions { display: flex; gap: 0.35rem; align-items: center; flex-shrink: 0; }
.entry .actions .btn, .entry .actions a.btn { font-size: 0.8rem; padding: 0.3rem 0.7rem; border-radius: 999px; border: 1px solid rgba(127,127,127,0.4); background: transparent; color: inherit; cursor: pointer; text-decoration: none; }
.entry .actions .btn:hover { background: rgba(127,127,127,0.12); }
button.icon { padding: 0.25rem 0.5rem; background: transparent; color: inherit; border: 1px solid rgba(127,127,127,0.4); font-size: 0.8rem; }
button.icon:hover:not([disabled]) { background: rgba(127,127,127,0.12); }
button.icon[disabled] { opacity: 0.3; cursor: default; }
button.danger { background: transparent; color: #d65050; border: 1px solid rgba(214,80,80,0.5); padding: 0.3rem 0.8rem; font-size: 0.8rem; }
button.danger:hover { background: rgba(214,80,80,0.12); }
.move { display: inline; }
.del { display: inline; }
/* Phone width: the action row drops below the project instead of pushing the page sideways. */
@media (max-width: 480px) { .entry { flex-wrap: wrap; } .entry .info { flex-basis: 100%; min-width: 0; } }
.empty { opacity: 0.6; font-style: italic; }
.entry.editing { display: block; }
""".trimIndent()
