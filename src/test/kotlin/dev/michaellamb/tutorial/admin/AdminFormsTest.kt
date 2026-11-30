package dev.michaellamb.tutorial.admin

import dev.michaellamb.tutorial.plugins.configureAuthentication
import dev.michaellamb.tutorial.plugins.configureCors
import dev.michaellamb.tutorial.plugins.configureDependencies
import dev.michaellamb.tutorial.plugins.configureHttp
import dev.michaellamb.tutorial.plugins.configureRouting
import dev.michaellamb.tutorial.plugins.configureSerialization
import dev.michaellamb.tutorial.plugins.configureStatusPages
import dev.michaellamb.tutorial.plugins.configureStreaming
import dev.michaellamb.tutorial.widgets.IntegrationConfig
import dev.michaellamb.tutorial.widgets.widgetClientDefaults
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The two admin forms, driven the way a browser drives them: as plain form posts and as htmx
 * requests to the same URLs. The now-store and the bot are an in-memory fake; nothing leaves the JVM.
 */
class AdminFormsTest {

    @TempDir
    lateinit var tmp: File

    @BeforeTest
    fun setDbPaths() {
        System.setProperty("projects.db.path", File(tmp, "projects-${UUID.randomUUID()}.db").absolutePath)
        System.setProperty("notes.db.path", File(tmp, "notes-${UUID.randomUUID()}.db").absolutePath)
    }

    @AfterTest
    fun clearDbPaths() {
        System.clearProperty("projects.db.path")
        System.clearProperty("notes.db.path")
    }

    // ---- the fake store ----

    private val stored = mutableListOf("old" to "An older note")
    private val seen = mutableListOf<String>()
    private var refuseWrites = false
    private var listFails = false

    private fun entryJson(id: String, body: String) =
        """{"id":"$id","body":"$body","createdAt":"2026-06-28T12:00:00Z","expiresAt":4102444800}"""

    private fun ApplicationTestBuilder.mount() {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            seen += "${req.method.value} ${req.url.host}${req.url.encodedPath}"
            when {
                req.url.host == "bot.test" -> respond("", HttpStatusCode.Accepted)
                req.method == HttpMethod.Get ->
                    if (listFails) respond("nope", HttpStatusCode.BadGateway)
                    else respond(stored.joinToString(",", "[", "]") { (id, body) -> entryJson(id, body) }, HttpStatusCode.OK, json)
                refuseWrites -> respond("""{"error":"nope"}""", HttpStatusCode.Forbidden, json)
                req.method == HttpMethod.Post -> {
                    stored += "new" to "Shipped it"
                    respond(entryJson("new", "Shipped it"), HttpStatusCode.Created, json)
                }
                else -> {
                    stored.removeAll { it.first == req.url.encodedPath.substringAfterLast('/') }
                    respond("", HttpStatusCode.NoContent)
                }
            }
        }
        application {
            dependencies {
                provide<HttpClient> { HttpClient(engine) { widgetClientDefaults() } }
                provide<IntegrationConfig> {
                    IntegrationConfig(nowStoreUrl = "https://store.test", noteHookUrl = "http://bot.test/hooks/now-entry", noteHookSecret = "s3cret")
                }
            }
            configureDependencies()
            configureStatusPages()
            configureSerialization()
            configureHttp(adminHost = ADMIN)
            configureCors(adminHost = ADMIN)
            configureAuthentication(null)
            configureStreaming()
            configureRouting(null, adminHost = ADMIN)
        }
    }

    private fun writes(method: String) = seen.count { it.startsWith("$method store.test") }
    private fun hookCalls() = seen.count { " bot.test/" in it }

    // ---- request helpers ----

    private suspend fun ApplicationTestBuilder.post(
        path: String,
        vararg fields: Pair<String, String>,
        htmx: Boolean,
        origin: String = "https://$ADMIN",
    ): HttpResponse = createClient { followRedirects = false }.submitForm(path, parameters { fields.forEach { (k, v) -> append(k, v) } }) {
        header(HttpHeaders.Host, ADMIN)
        header(HttpHeaders.Origin, origin)
        if (htmx) header("HX-Request", "true")
    }

    private suspend fun ApplicationTestBuilder.fetch(path: String, htmx: Boolean = false): HttpResponse = client.get(path) {
        header(HttpHeaders.Host, ADMIN)
        if (htmx) header("HX-Request", "true")
    }

    /** A fragment's single root element; fails if the response is a whole document. */
    private suspend fun HttpResponse.fragment(): Element {
        val text = bodyAsText()
        assertFalse("<html" in text, "expected a fragment, got a page")
        val roots = Jsoup.parseBodyFragment(text).body().children()
        assertEquals(1, roots.size, "a fragment is one element, so outerHTML swaps it whole")
        return roots.single()
    }

    private suspend fun HttpResponse.page() = Jsoup.parse(bodyAsText()).also { assertNotNull(it.selectFirst("admin-nav")) }

    // ---- both pages ----

    @Test
    fun `both pages load htmx from this host and every form posts where its action points`() = testApplication {
        mount()
        for (path in listOf("/notes", "/projects")) {
            val doc = fetch(path).page()
            assertContains(doc.select("script[src]").eachAttr("src"), "/assets/js/htmx-2.0.11.min.js")
            assertTrue(doc.select("script:not([src])").isEmpty(), "$path carries an inline script")
            val forms = doc.select("form")
            assertTrue(forms.isNotEmpty())
            forms.forEach { form ->
                assertEquals("post", form.attr("method"))
                assertEquals(form.attr("action"), form.attr("hx-post"), "one URL, so one handler and one CSRF rule")
                assertEquals("this:drop", form.attr("hx-sync"), "a second click must not be a second write")
                assertEquals("find button", form.attr("hx-disabled-elt"))
                assertNotNull(doc.selectFirst(form.attr("hx-target")), "target ${form.attr("hx-target")} exists")
            }
            // The message for a request that never gets an answer (an expired sign-in) is in the
            // page, hidden, with the three attributes that show and hide it.
            assertTrue(doc.selectFirst("#request-failed")!!.hasAttr("hidden"))
            val body = doc.body()
            assertContains(body.attr("hx-on:htmx:send-error"), "request-failed")
            assertContains(body.attr("hx-on:htmx:response-error"), "request-failed")
            assertContains(body.attr("hx-on:htmx:before-request"), "hidden = true")
        }
        assertEquals(HttpStatusCode.OK, fetch("/assets/js/htmx-2.0.11.min.js").status)
    }

    @Test
    fun `htmx posts pass the CSRF check from the portal's own origin and fail from another`() = testApplication {
        mount()
        for ((path, fields) in listOf("/notes/entries" to arrayOf("body" to "x"), "/projects" to arrayOf("name" to "x", "url" to "https://x.test"))) {
            assertEquals(HttpStatusCode.OK, post(path, *fields, htmx = true).status, path)
            assertEquals(HttpStatusCode.Forbidden, post(path, *fields, htmx = true, origin = "https://evil.test").status, path)
        }
        assertEquals(1, writes("POST"), "the refused note never reached the store")
    }

    // ---- notes ----

    @Test
    fun `an htmx publish returns the panel - empty form, confirmation, the new note - and announces once`() = testApplication {
        mount()
        val response = post("/notes/entries", "body" to "Shipped it", "url" to "https://x.test/p", "expiry" to "week", htmx = true)
        assertEquals(HttpStatusCode.OK, response.status)
        assertContains(response.headers.getAll(HttpHeaders.Vary).orEmpty().joinToString(","), "HX-Request")
        assertContains(response.headers[HttpHeaders.CacheControl].orEmpty(), "no-store")
        val panel = response.fragment()
        assertEquals("notes-admin", panel.id())
        assertEquals("", panel.selectFirst("textarea[name=body]")!!.text())
        assertEquals("", panel.selectFirst("input[name=url]")!!.attr("value"))
        assertEquals("Published.", panel.selectFirst("[role=status]")!!.text())
        assertEquals(listOf("An older note", "Shipped it"), panel.select("#entries .entry .body").eachText())
        assertEquals(1, writes("POST"))
        withTimeout(3_000) { while (hookCalls() == 0) delay(10) }
        delay(200)
        assertEquals(1, hookCalls())
    }

    @Test
    fun `a plain publish redirects with a notice the next page shows`() = testApplication {
        mount()
        val response = post("/notes/entries", "body" to "Shipped it", htmx = false)
        assertEquals(HttpStatusCode.Found, response.status)
        assertEquals("/notes?notice=published", response.headers[HttpHeaders.Location])
        assertEquals("Published.", fetch("/notes?notice=published").page().selectFirst("[role=status]")!!.text())
        assertNull(fetch("/notes").page().selectFirst("[role=status]"))
    }

    @Test
    fun `a note the form refuses comes back as 422 with everything typed, and is never sent`() = testApplication {
        mount()
        // The browser's own `required` and `type=url` checks would stop these; a server must not rely on that.
        val blank = post("/notes/entries", "body" to "   ", "url" to "https://x.test", "expiry" to "day", htmx = true)
        assertEquals(HttpStatusCode.UnprocessableEntity, blank.status)
        val panel = blank.fragment()
        assertEquals("Write something before publishing.", panel.selectFirst("[role=alert]")!!.text())
        assertEquals("https://x.test", panel.selectFirst("input[name=url]")!!.attr("value"))
        assertEquals("day", panel.selectFirst("option[selected]")!!.attr("value"))

        val badLink = post("/notes/entries", "body" to "Half a thought", "url" to "ftp://x.test/file", htmx = false)
        assertEquals(HttpStatusCode.UnprocessableEntity, badLink.status)
        val page = badLink.page()
        assertContains(page.selectFirst("[role=alert]:not([hidden])")!!.text(), "http:// or https://")
        assertEquals("Half a thought", page.selectFirst("textarea[name=body]")!!.text())
        assertEquals("ftp://x.test/file", page.selectFirst("input[name=url]")!!.attr("value"))
        assertEquals(0, writes("POST"))
    }

    @Test
    fun `a publish the store refuses keeps the draft, says so, and announces nothing`() = testApplication {
        mount()
        refuseWrites = true
        for (htmx in listOf(true, false)) {
            val response = post("/notes/entries", "body" to "Shipped it", htmx = htmx)
            assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
            val root = if (htmx) response.fragment() else response.page().selectFirst("#notes-admin")!!
            assertContains(root.selectFirst("[role=alert]")!!.text(), "may not have been published")
            assertEquals("Shipped it", root.selectFirst("textarea[name=body]")!!.text())
            assertNull(root.selectFirst("[role=status]"))
        }
        assertEquals(2, writes("POST"), "one attempt each, never retried")
        delay(200)
        assertEquals(0, hookCalls())
    }

    @Test
    fun `a confirmed publish still says so when the list cannot be re-read`() = testApplication {
        mount()
        // Otherwise the page looks as if the note was lost, and the natural reaction is to publish again.
        listFails = true
        val panel = post("/notes/entries", "body" to "Shipped it", htmx = true).also {
            assertEquals(HttpStatusCode.OK, it.status)
        }.fragment()
        assertEquals("Published.", panel.selectFirst("[role=status]")!!.text())
        assertContains(panel.text(), "Couldn't load current entries")
        assertEquals("", panel.selectFirst("textarea[name=body]")!!.text())
    }

    @Test
    fun `an htmx delete returns only the list, so a half-written note above it survives`() = testApplication {
        mount()
        val response = post("/notes/entries/old/delete", htmx = true)
        assertEquals(HttpStatusCode.OK, response.status)
        val list = response.fragment()
        assertEquals("entries", list.id())
        assertNull(list.selectFirst("textarea"), "the publish form is not part of what a delete replaces")
        assertEquals("Deleted.", list.selectFirst("[role=status]")!!.text())
        assertTrue(list.select(".entry").isEmpty())
        withTimeout(3_000) { while ("DELETE bot.test/hooks/now-entry/old" !in seen) delay(10) }

        assertEquals("/notes?notice=deleted", post("/notes/entries/gone/delete", htmx = false).headers[HttpHeaders.Location])
    }

    @Test
    fun `a delete the store refuses is reported in the list and retracts nothing`() = testApplication {
        mount()
        refuseWrites = true
        val response = post("/notes/entries/old/delete", htmx = true)
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        val list = response.fragment()
        assertContains(list.selectFirst("[role=alert]")!!.text(), "did not confirm that delete")
        assertEquals(listOf("An older note"), list.select(".entry .body").eachText())
        delay(200)
        assertEquals(0, hookCalls())
    }

    // ---- projects ----

    private suspend fun ApplicationTestBuilder.names() = fetch("/projects", htmx = true).fragment().select(".entry .title-row a").eachText()

    /** Adds a project and returns its id, read from the row's own edit link. */
    private suspend fun ApplicationTestBuilder.add(name: String): String {
        val panel = post("/projects", "name" to name, "url" to "https://$name.test", htmx = true).fragment()
        return panel.select(".entry").single { it.selectFirst(".title-row a")!!.text() == name }
            .selectFirst("a.btn")!!.attr("href").substringAfter("?edit=")
    }

    @Test
    fun `the edit link's URL serves the page to a browser and the list to htmx, with that row as a form`() = testApplication {
        mount()
        val id = add("alpha")
        val row = fetch("/projects", htmx = true).fragment().select(".entry").last()!!
        val edit = row.selectFirst("a.btn")!!
        assertEquals("/projects?edit=$id", edit.attr("href"))
        assertEquals(edit.attr("href"), edit.attr("hx-get"), "htmx fetches the same URL the link points at")
        assertEquals("#project-list", edit.attr("hx-target"))

        val page = fetch("/projects?edit=$id").page()
        val list = fetch("/projects?edit=$id", htmx = true).fragment()
        assertEquals("project-list", list.id())
        assertNull(list.selectFirst("form[action=/projects]"), "the add form is not part of the list")
        for (root in listOf(page.selectFirst("#project-list")!!, list)) {
            val form = root.selectFirst(".entry.editing form")!!
            assertEquals("/projects/$id/update", form.attr("action"))
            assertEquals("alpha", form.selectFirst("input[name=name]")!!.attr("value"))
            assertTrue(form.selectFirst("input[name=name]")!!.hasAttr("autofocus"))
            assertEquals("https://alpha.test", form.selectFirst("input[name=url]")!!.attr("value"))
            val cancel = form.selectFirst("a.cancel")!!
            assertEquals("/projects", cancel.attr("href"))
            assertEquals("/projects", cancel.attr("hx-get"))
            assertEquals(1, root.select(".entry.editing").size)
        }
        // The add form on the page is untouched by a row being edited.
        assertEquals("", page.selectFirst("form[action=/projects] input[name=name]")!!.attr("value"))
        // A row that no longer exists: the list, and a line saying so.
        assertContains(fetch("/projects?edit=${UUID.randomUUID()}", htmx = true).fragment().selectFirst("[role=status]")!!.text(), "no longer exists")
    }

    @Test
    fun `saving a row returns the list with the change, or 422 with the row still open and each field explained`() = testApplication {
        mount()
        val id = add("alpha")
        val bad = post(
            "/projects/$id/update",
            "name" to "   ", "url" to "ftp://alpha.test", "statusMonitorId" to "abc", "description" to "typed", "tech" to "Kotlin, Ktor", "archived" to "on",
            htmx = true,
        )
        assertEquals(HttpStatusCode.UnprocessableEntity, bad.status)
        val form = bad.fragment().selectFirst(".entry.editing form")!!
        assertEquals(
            listOf("Name is required.", "URL must start with http:// or https://.", "Monitor id must be a whole number."),
            form.select(".field-error").eachText(),
        )
        assertEquals(listOf("name", "url", "statusMonitorId"), form.select("[aria-invalid=true]").eachAttr("name"))
        // Everything typed is still there, including the value that could not be parsed.
        assertEquals("ftp://alpha.test", form.selectFirst("input[name=url]")!!.attr("value"))
        assertEquals("abc", form.selectFirst("input[name=statusMonitorId]")!!.attr("value"))
        assertEquals("typed", form.selectFirst("textarea[name=description]")!!.text())
        assertEquals("Kotlin, Ktor", form.selectFirst("input[name=tech]")!!.attr("value"))
        assertTrue(form.selectFirst("input[name=archived]")!!.hasAttr("checked"))
        assertContains(names(), "alpha", "nothing was saved")

        // The same rejection without htmx is the whole page, same status, same open row.
        val plain = post("/projects/$id/update", "name" to "", "url" to "https://alpha.test", htmx = false)
        assertEquals(HttpStatusCode.UnprocessableEntity, plain.status)
        assertEquals("Name is required.", plain.page().selectFirst(".entry.editing .field-error")!!.text())

        val saved = post("/projects/$id/update", "name" to "beta", "url" to "https://beta.test", "tech" to "Kotlin", htmx = true)
        assertEquals(HttpStatusCode.OK, saved.status)
        val list = saved.fragment()
        assertEquals("Saved.", list.selectFirst("[role=status]")!!.text())
        assertTrue(list.select(".entry.editing").isEmpty())
        assertContains(list.select(".title-row a").eachText(), "beta")
        assertEquals("/projects", post("/projects/$id/update", "name" to "beta", "url" to "https://beta.test", htmx = false).headers[HttpHeaders.Location])
    }

    @Test
    fun `adding returns the panel with a cleared form, or 422 with the typed values, and creates nothing when refused`() = testApplication {
        mount()
        val before = names()
        val bad = post("/projects", "name" to "gamma", "url" to "javascript:alert(1)", "description" to "typed", htmx = true)
        assertEquals(HttpStatusCode.UnprocessableEntity, bad.status)
        val panel = bad.fragment()
        assertEquals("projects-admin", panel.id())
        val form = panel.selectFirst("form[action=/projects]")!!
        assertEquals("gamma", form.selectFirst("input[name=name]")!!.attr("value"))
        assertEquals("typed", form.selectFirst("textarea[name=description]")!!.text())
        assertEquals(listOf("URL must start with http:// or https://."), form.select(".field-error").eachText())
        assertEquals(before, names())

        val ok = post("/projects", "name" to "gamma", "url" to "https://gamma.test", htmx = true).fragment()
        assertEquals("", ok.selectFirst("form[action=/projects] input[name=name]")!!.attr("value"))
        assertEquals("Added.", ok.selectFirst("[role=status]")!!.text())
        assertEquals(before + "gamma", names())
    }

    @Test
    fun `moving and deleting return the list in its new order`() = testApplication {
        mount()
        add("alpha")
        val id = add("beta")
        val before = names()
        assertEquals(listOf("alpha", "beta"), before.takeLast(2))

        val moved = post("/projects/$id/move", "dir" to "up", htmx = true)
        assertEquals(HttpStatusCode.OK, moved.status)
        val list = moved.fragment()
        assertEquals("project-list", list.id())
        assertEquals(listOf("beta", "alpha"), list.select(".title-row a").eachText().takeLast(2))
        // The ends of the list cannot move further, and say so by being disabled.
        assertTrue(list.select(".entry").first()!!.selectFirst("form.move button")!!.hasAttr("disabled"))
        assertEquals("/projects", post("/projects/$id/move", "dir" to "down", htmx = false).headers[HttpHeaders.Location])

        val deleted = post("/projects/$id/delete", htmx = true).fragment()
        assertEquals("Deleted.", deleted.selectFirst("[role=status]")!!.text())
        assertFalse("beta" in deleted.select(".title-row a").eachText())
        // A second click on a row that is already gone is answered, not an error.
        assertContains(post("/projects/$id/delete", htmx = true).fragment().selectFirst("[role=status]")!!.text(), "no longer exists")
        // So is saving it from a tab that still had it open — even with a form that would be refused.
        val late = post("/projects/$id/update", "name" to "", "url" to "nope", htmx = true)
        assertEquals(HttpStatusCode.OK, late.status)
        assertContains(late.fragment().selectFirst("[role=status]")!!.text(), "no longer exists")
    }

    private companion object {
        const val ADMIN = "admin.test"
    }
}
