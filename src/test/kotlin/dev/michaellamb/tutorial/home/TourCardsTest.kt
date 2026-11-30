package dev.michaellamb.tutorial.home

import dev.michaellamb.tutorial.catalog.chapterCards
import dev.michaellamb.tutorial.catalog.tourChapters
import dev.michaellamb.tutorial.catalog.tourEndpoints
import dev.michaellamb.tutorial.htmx.TOUR_RUN_SCRIPT
import dev.michaellamb.tutorial.module
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.jsoup.Jsoup
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TourCardsTest {

    @Test
    fun `before any card loads the page already links every tour route and its docs`() = testApplication {
        application { module() }
        val doc = Jsoup.parse(client.get("/").bodyAsText())
        val chapters = doc.select("#tour .chapter")
        assertEquals(tourChapters.keys.toList(), chapters.map { it.selectFirst(".chapter-body")!!.attr("hx-get").removePrefix("/htmx/chapter/") })
        chapters.forEach { chapter ->
            val body = chapter.selectFirst(".chapter-body")!!
            assertEquals("revealed", body.attr("hx-trigger"))
            assertEquals("innerHTML", body.attr("hx-swap"))
        }
        assertTrue(doc.select("#tour .card").isEmpty(), "cards arrive per chapter, not with the page")
        // Every route is in the first response: as a link if a browser can simply open it (GET),
        // as text otherwise, and always with its Docs link.
        val index = doc.select("#tour .route-index li")
        assertEquals(tourEndpoints.size, index.size)
        tourEndpoints.forEach { card ->
            val row = index.single { it.selectFirst(".path")!!.text() == card.path }
            assertEquals(card.requestBody == null, row.selectFirst("a.path") != null, card.path)
            assertTrue(row.selectFirst("a.docs-link")!!.attr("href").startsWith("/swagger?docExpansion=none#/"))
        }
    }

    @Test
    fun `a chapter fragment is that chapter's cards, with no ids and only relative targets`() = testApplication {
        application { module() }
        for (chapter in tourChapters.keys) {
            val text = client.get("/htmx/chapter/$chapter") { header("HX-Request", "true") }.bodyAsText()
            assertFalse("<html" in text)
            val fragment = Jsoup.parseBodyFragment(text).body()
            val cards = fragment.select(".card")
            val expected = chapterCards(chapter)
            assertEquals(expected.map { it.path }, cards.map { it.selectFirst(".path")!!.text() }, chapter)
            // /htmx appends the same chapter twice; an id would then be duplicated.
            assertTrue(fragment.select("[id]").isEmpty(), "$chapter: ${fragment.select("[id]").eachAttr("id")}")
            assertContains(fragment.selectFirst(".meta")!!.text(), "${expected.size} routes · served to an htmx request: true")

            cards.zip(expected).forEach { (el, card) ->
                assertEquals("tour-run", el.attr("hx-ext"))
                val run = el.selectFirst(".run")!!
                assertEquals("next .result", run.attr("hx-target"))
                // Not innerHTML: a response is data and must never be parsed as markup.
                assertEquals("textContent", run.attr("hx-swap"))
                if (card.requestBody == null) {
                    assertEquals("a", run.tagName(), "a GET card's Run is a real link")
                    assertEquals(card.path, run.attr("href"))
                    assertEquals(card.path, run.attr("hx-get"), "…that htmx fetches from the same URL")
                } else {
                    assertEquals(card.path, run.attr("hx-post"))
                    assertEquals(card.requestBody, el.selectFirst("textarea.request-body")!!.text())
                }
                assertEquals("", el.selectFirst("pre.result")!!.text())
            }
        }
        // Opened directly, the same URL says so; an unknown chapter is an empty fragment.
        assertContains(client.get("/htmx/chapter/beginner").bodyAsText(), "served to an htmx request: false")
        assertContains(client.get("/htmx/chapter/nope").bodyAsText(), "0 routes")
    }

    @Test
    fun `highlighting happens on the server and never changes the code`() = testApplication {
        application { module() }
        val highlighted = tourChapters.keys.flatMap { chapter ->
            Jsoup.parseBodyFragment(client.get("/htmx/chapter/$chapter").bodyAsText()).select("pre.kotlin code")
        }
        assertEquals(tourEndpoints.size, highlighted.size)
        highlighted.zip(tourEndpoints).forEach { (code, card) ->
            // wholeText keeps every space and newline: the spans must add nothing and drop nothing.
            assertEquals(card.snippet, code.wholeText(), card.path)
        }
        val variables = highlighted.first()
        assertEquals(listOf("val", "var", "val"), variables.select("span.kw").eachText())
        assertTrue(variables.select("span.com").eachText().all { it.startsWith("//") })
        assertContains(variables.select("span.str").eachText(), "\"Kodee\"")
        assertContains(variables.select("span.num").eachText(), "42")
        // A keyword inside a string or a comment is not a keyword.
        assertTrue(variables.select("span.str span, span.com span").isEmpty())
    }

    @Test
    fun `the extension is served, and is the only script besides htmx`() = testApplication {
        application { module() }
        // The URL the pages link to carries a hash of the file, so an edit is a new URL — the
        // public edge rewrites the origin's no-cache into hours of browser cache.
        val expected = java.security.MessageDigest.getInstance("SHA-256")
            .digest(java.io.File("src/main/resources/static/js/tour-run.js").readBytes())
            .joinToString("") { "%02x".format(it) }.take(10)
        assertEquals("/assets/js/tour-run.js?v=$expected", TOUR_RUN_SCRIPT)
        val js = client.get(TOUR_RUN_SCRIPT)
        assertEquals(HttpStatusCode.OK, js.status)
        assertContains(js.bodyAsText(), "htmx.defineExtension('tour-run'")
        // Its name has no version, so a day-long cache would serve yesterday's script against
        // today's markup. Versioned files keep the long cache.
        assertEquals("no-cache", js.headers[HttpHeaders.CacheControl])
        assertContains(client.get("/assets/js/htmx-2.0.11.min.js").headers[HttpHeaders.CacheControl].orEmpty(), "max-age=86400")
    }

    @Test
    fun `a card's JSON post through the tunnel is not refused by CORS`() = testApplication {
        application { module() }
        // What Run sends from the public page: JSON, the browser's https Origin, and htmx's header,
        // arriving as plain http behind the tunnel.
        val response = client.post("/tour/null-safety") {
            header(HttpHeaders.Host, "kotlin-tutorial.michaellamb.dev")
            header(HttpHeaders.Origin, "https://kotlin-tutorial.michaellamb.dev")
            header("HX-Request", "true")
            contentType(ContentType.Application.Json)
            setBody("""{ "nickname": null }""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertContains(response.bodyAsText(), "anonymous")
        // Broken JSON reaches the route untouched and comes back as the service's own 400.
        val broken = client.post("/tour/null-safety") {
            contentType(ContentType.Application.Json)
            setBody("{ nope")
        }
        assertEquals(HttpStatusCode.BadRequest, broken.status)
    }
}
