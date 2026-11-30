package dev.michaellamb.tutorial.home

import dev.michaellamb.tutorial.module
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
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
import kotlin.test.assertTrue

/**
 * The home page as a browser without JavaScript sees it, and the same routes as htmx calls them.
 * Each interaction is asserted twice — that pairing is what "progressive enhancement" means here.
 */
class HomeHtmxTest {

    @TempDir
    lateinit var tmp: File

    @BeforeTest
    fun isolateDatabases() {
        System.setProperty("notes.db.path", File(tmp, "notes-${UUID.randomUUID()}.db").absolutePath)
        System.setProperty("projects.db.path", File(tmp, "projects-${UUID.randomUUID()}.db").absolutePath)
    }

    @AfterTest
    fun clear() {
        System.clearProperty("notes.db.path")
        System.clearProperty("projects.db.path")
    }

    private fun ApplicationTestBuilder.browser(): HttpClient = createClient { followRedirects = false }

    private suspend fun HttpClient.post(path: String, htmx: Boolean, vararg fields: Pair<String, String>, configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {}): HttpResponse =
        submitForm(path, parameters { fields.forEach { (k, v) -> append(k, v) } }) {
            if (htmx) header("HX-Request", "true")
            configure()
        }

    private suspend fun HttpClient.fragment(path: String): Element =
        Jsoup.parseBodyFragment(get(path) { header("HX-Request", "true") }.bodyAsText()).body()

    private suspend fun HttpClient.page(path: String = "/") = Jsoup.parse(get(path).bodyAsText())

    @Test
    fun `htmx is served by this service and nothing on either page comes from another origin`() = testApplication {
        application { module() }
        val script = client.get("/assets/js/htmx-2.0.11.min.js")
        assertEquals(HttpStatusCode.OK, script.status)
        assertContains(script.headers[HttpHeaders.ContentType].orEmpty(), "javascript")
        assertContains(script.headers[HttpHeaders.CacheControl].orEmpty(), "max-age=86400")
        assertContains(script.bodyAsText(), "version:\"2.0.11\"")
        // A missing file must not be cached for a day.
        val missing = client.get("/assets/js/nope.js")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        assertFalse("max-age" in missing.headers[HttpHeaders.CacheControl].orEmpty())
        for (path in listOf("/", "/htmx")) {
            val doc = client.page(path)
            assertEquals(listOf("/assets/js/htmx-2.0.11.min.js"), doc.select("script[src]").eachAttr("src"), path)
            assertTrue(doc.select("link[href^=http], script[src^=http], img[src^=http]").isEmpty(), "$path loads something from another origin")
            assertContains(doc.selectFirst("meta[name=htmx-config]")!!.attr("content"), "\"422\"")
        }
        // A file server, not an API operation.
        val specPaths = Json.parseToJsonElement(client.get("/swagger/documentation.yaml").bodyAsText())
            .jsonObject.getValue("paths").jsonObject.keys
        assertTrue(specPaths.none { it.startsWith("/assets") || it.startsWith("/ui") }, "in the spec: $specPaths")
    }

    @Test
    fun `the page is complete without javascript - notes, badge and widget links are in the html`() = testApplication {
        application { module() }
        val client = browser()
        client.post("/ui/notes", htmx = false, "title" to "from a plain form", "body" to "b")

        val doc = client.page()
        assertEquals(listOf("from a plain form"), doc.select("#notes-list .note-title").eachText())
        val badge = doc.selectFirst("#health-badge")!!
        assertTrue(Regex("""ok · v\S+ · up \d+s""").matches(badge.text()), badge.text())
        assertEquals("/ui/health", badge.attr("hx-get"))
        assertEquals("every 30s", badge.attr("hx-trigger"))

        val mounts = doc.select(".widget-mount")
        assertEquals(6, mounts.size, "projects included")
        mounts.forEach { mount ->
            val link = mount.selectFirst("a")!!.attr("href")
            assertTrue(link.startsWith("/widgets/"))
            assertEquals(link, mount.attr("hx-get"), "htmx fetches the same URL the link points at")
            assertEquals("revealed", mount.attr("hx-trigger"))
            assertEquals("innerHTML", mount.attr("hx-swap"), "the literal; Ktor's HxSwap.innerHtml is miscased")
        }
        assertTrue(mounts.any { it.attr("hx-get") == "/widgets/projects" })

        // The hand-written loaders are gone; the two that remain belong to the tour cards (T3).
        val js = doc.select("script:not([src])").html()
        for (gone in listOf("loadHealth", "loadWidgets", "notesRefresh", "notesSubmit", "notesDelete", "confirm(")) {
            assertFalse(gone in js, "$gone should be deleted")
        }
        assertTrue(doc.select("[onclick*=notes], [oninput]").isEmpty())
        assertContains(js, "runEndpoint")
    }

    @Test
    fun `creating a note - htmx gets the panel, a plain form gets a redirect`() = testApplication {
        application { module() }
        val client = browser()

        val form = client.page().selectFirst("form.notes-form")!!
        assertEquals("post", form.attr("method"))
        assertEquals("/ui/notes", form.attr("action"))
        assertEquals(form.attr("action"), form.attr("hx-post"), "one URL for both paths")
        assertEquals("#notes-app", form.attr("hx-target"))
        assertEquals("outerHTML", form.attr("hx-swap"))

        val htmx = client.post("/ui/notes", htmx = true, "title" to "  <b>one</b>  ", "body" to "x")
        assertEquals(HttpStatusCode.OK, htmx.status)
        assertEquals("no-store", htmx.headers[HttpHeaders.CacheControl])
        val text = htmx.bodyAsText()
        assertFalse("<html" in text || "<b>one</b>" in text, "a fragment, with the title escaped")
        val panel = Jsoup.parseBodyFragment(text).body()
        assertEquals(1, panel.children().size)
        assertEquals("notes-app", panel.child(0).id(), "the swap is outerHTML, so the fragment must be the panel itself")
        assertEquals(listOf("<b>one</b>"), panel.select(".note-title").eachText(), "trimmed")
        assertEquals("Created.", panel.selectFirst(".notes-notice")!!.text())
        assertEquals("", panel.selectFirst("input[name=title]")!!.attr("value"), "the form is empty again")

        val plain = client.post("/ui/notes", htmx = false, "title" to "two", "body" to "")
        assertEquals(HttpStatusCode.Found, plain.status)
        assertEquals("/#notes", plain.headers[HttpHeaders.Location])
        // Both went through the same repository the JSON API reads.
        assertContains(client.get("/notes").bodyAsText(), "\"two\"")
    }

    @Test
    fun `a blank title is a 422 that keeps what was typed, for both callers`() = testApplication {
        application { module() }
        val client = browser()

        val htmx = client.post("/ui/notes", htmx = true, "title" to "   ", "body" to "kept body")
        assertEquals(HttpStatusCode.UnprocessableEntity, htmx.status, "the status the page's htmx config swaps in")
        val panel = Jsoup.parseBodyFragment(htmx.bodyAsText()).body()
        assertEquals("A note needs a title.", panel.selectFirst(".form-error")!!.text())
        assertEquals("kept body", panel.selectFirst("textarea[name=body]")!!.text())

        val plain = client.post("/ui/notes", htmx = false, "title" to "", "body" to "kept body")
        assertEquals(HttpStatusCode.UnprocessableEntity, plain.status)
        val doc = Jsoup.parse(plain.bodyAsText())
        assertNotNull(doc.selectFirst("header.page-header"), "the whole page, not a bare fragment")
        assertEquals("A note needs a title.", doc.selectFirst(".form-error")!!.text())
        assertEquals("kept body", doc.selectFirst("textarea[name=body]")!!.text())
        assertEquals("[ ]", client.get("/notes").bodyAsText().trim(), "nothing was created")
    }

    @Test
    fun `edit, save, cancel and delete each work as a link or form and as an htmx swap`() = testApplication {
        application { module() }
        val client = browser()
        client.post("/ui/notes", htmx = false, "title" to "first", "body" to "body one")
        val id = client.page().selectFirst("#notes-list li form")!!.attr("action").removePrefix("/ui/notes/").removeSuffix("/delete")

        // edit: a link to /?edit=<id> that htmx turns into a panel swap
        val editLink = client.page().selectFirst("#notes-list li a")!!
        assertEquals("/?edit=$id#notes", editLink.attr("href"))
        assertEquals("/ui/notes?edit=$id", editLink.attr("hx-get"))
        for (form in listOf(
            client.page("/?edit=$id").selectFirst("form.notes-form")!!,
            client.fragment("/ui/notes?edit=$id").selectFirst("form.notes-form")!!,
        )) {
            assertEquals("/ui/notes/$id", form.attr("action"))
            assertEquals("first", form.selectFirst("input[name=title]")!!.attr("value"))
            assertEquals("body one", form.selectFirst("textarea")!!.text())
            val cancel = form.selectFirst("a")!!
            assertEquals("/#notes", cancel.attr("href"))
            assertEquals("/ui/notes", cancel.attr("hx-get"))
        }
        // The fragment URL opened directly (no htmx) goes to the page instead of showing a bare fragment.
        assertEquals("/?edit=$id#notes", client.get("/ui/notes?edit=$id").headers[HttpHeaders.Location])

        // save
        val saved = Jsoup.parseBodyFragment(client.post("/ui/notes/$id", htmx = true, "title" to "renamed", "body" to "b2").bodyAsText()).body()
        assertEquals(listOf("renamed"), saved.select(".note-title").eachText())
        assertEquals("/ui/notes", saved.selectFirst("form.notes-form")!!.attr("action"), "back to the create form")
        assertEquals("/#notes", client.post("/ui/notes/$id", htmx = false, "title" to "renamed again", "body" to "b3").headers[HttpHeaders.Location])
        val invalid = client.post("/ui/notes/$id", htmx = true, "title" to "", "body" to "b4")
        assertEquals(HttpStatusCode.UnprocessableEntity, invalid.status)
        assertEquals("/ui/notes/$id", Jsoup.parseBodyFragment(invalid.bodyAsText()).selectFirst("form.notes-form")!!.attr("action"), "still editing")

        // delete, then a second delete and a save from a stale tab: the current list, not an error
        val deleted = Jsoup.parseBodyFragment(client.post("/ui/notes/$id/delete", htmx = true).bodyAsText()).body()
        assertEquals("Deleted.", deleted.selectFirst(".notes-notice")!!.text())
        assertTrue(deleted.select(".note-title").isEmpty())
        for (stale in listOf("/ui/notes/$id/delete", "/ui/notes/$id", "/ui/notes/not-a-uuid/delete")) {
            val again = client.post(stale, htmx = true, "title" to "t", "body" to "b")
            assertEquals(HttpStatusCode.OK, again.status, stale)
            assertEquals("That note no longer exists.", Jsoup.parseBodyFragment(again.bodyAsText()).selectFirst(".notes-notice")!!.text())
        }
        assertEquals(HttpStatusCode.Found, client.post("/ui/notes/$id/delete", htmx = false).status)
    }

    @Test
    fun `the page shows the newest fifty notes however many exist`() = testApplication {
        application { module() }
        val client = browser()
        repeat(53) { client.post("/ui/notes", htmx = false, "title" to "note $it", "body" to "") }
        val doc = client.page()
        assertEquals(50, doc.select("#notes-list .note-title").size)
        assertEquals("note 52", doc.selectFirst("#notes-list .note-title")!!.text(), "newest first")
        assertContains(doc.select("#notes-list li.empty").text(), "newest 50 of 53")
    }

    @Test
    fun `a form post through the tunnel is not refused by CORS`() = testApplication {
        application { module() }
        val client = browser()
        // What the public site sends: the browser's Origin is https, while the request reaches the
        // service as plain http behind the tunnel — so CORS sees a cross-origin POST.
        val response = client.post("/ui/notes", htmx = true, "title" to "via tunnel", "body" to "") {
            header(HttpHeaders.Host, "kotlin-tutorial.michaellamb.dev")
            header(HttpHeaders.Origin, "https://kotlin-tutorial.michaellamb.dev")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        // And on the LAN, same-origin over http.
        val lan = client.post("/ui/notes", htmx = true, "title" to "via lan", "body" to "") {
            header(HttpHeaders.Host, "192.168.1.140:8080")
            header(HttpHeaders.Origin, "http://192.168.1.140:8080")
        }
        assertEquals(HttpStatusCode.OK, lan.status)
    }

    @Test
    fun `the health badge fragment is the badge alone`() = testApplication {
        application { module() }
        val response = client.get("/ui/health") { header("HX-Request", "true") }
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val body = Jsoup.parseBodyFragment(response.bodyAsText()).body()
        assertEquals(1, body.children().size)
        assertEquals("health-badge", body.child(0).id(), "outerHTML swap: the fragment replaces the badge, polling attributes included")
        assertEquals("every 30s", body.child(0).attr("hx-trigger"))
        // /health itself is still the JSON the Docker HEALTHCHECK reads.
        assertContains(client.get("/health").bodyAsText(), "\"status\"")
    }
}
