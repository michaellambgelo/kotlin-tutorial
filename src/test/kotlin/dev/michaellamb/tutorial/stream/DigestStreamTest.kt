package dev.michaellamb.tutorial.stream

import dev.michaellamb.tutorial.BuildInfo
import dev.michaellamb.tutorial.plugins.configureAuthentication
import dev.michaellamb.tutorial.plugins.configureCors
import dev.michaellamb.tutorial.plugins.configureDependencies
import dev.michaellamb.tutorial.plugins.configureHttp
import dev.michaellamb.tutorial.plugins.configureRouting
import dev.michaellamb.tutorial.plugins.configureSerialization
import dev.michaellamb.tutorial.plugins.configureStatusPages
import dev.michaellamb.tutorial.plugins.configureStreaming
import dev.michaellamb.tutorial.signage.EMPTY_SECTION
import dev.michaellamb.tutorial.widgets.DigestCommit
import dev.michaellamb.tutorial.widgets.DigestFilm
import dev.michaellamb.tutorial.widgets.DigestRepo
import dev.michaellamb.tutorial.widgets.IntegrationConfig
import dev.michaellamb.tutorial.widgets.NowDigest
import dev.michaellamb.tutorial.widgets.NowEntry
import dev.michaellamb.tutorial.widgets.widgetClientDefaults
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.withTimeout
import org.jsoup.Jsoup
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What /stream/now sends, and what /signage does with it. Upstreams are an in-memory fake. */
class DigestStreamTest {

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

    // ---- which events a digest is worth (no server needed) ----

    private val t0: Instant = Instant.parse("2026-11-30T12:00:00Z")

    private fun note(body: String, ageSeconds: Long = 30) = NowEntry("n1", body, "https://x.test/p", t0.minusSeconds(ageSeconds), 4102444800)
    private fun film(title: String) = DigestFilm(title, "2026", 4.0, null, null, null)
    private val commits = listOf(DigestRepo("me/repo", "https://x.test/r", listOf(DigestCommit("abc1234", "Fix it", "https://x.test/c")), t0))

    private fun digest(notes: List<NowEntry> = listOf(note("Shipped it")), films: List<DigestFilm> = listOf(film("Bugonia")), repos: List<DigestRepo> = commits) =
        NowDigest(notes, films, emptyList(), repos)

    @Test
    fun `a new connection is sent everything, then nothing until something changes`() {
        val outbox = Outbox()
        assertEquals(listOf("digest", "updates", "films", "games", "commits"), outbox.eventsFor(digest(), t0).map { it.event })
        assertEquals(emptyList(), outbox.eventsFor(digest(), t0))
        // A second connection has its own memory, so it starts from the top as well.
        assertEquals(5, Outbox().eventsFor(digest(), t0).size)
    }

    @Test
    fun `changing one section re-sends that section and the json, and nothing else`() {
        val outbox = Outbox().also { it.eventsFor(digest(), t0) }
        val events = outbox.eventsFor(digest(films = listOf(film("Bugonia"), film("Club Kid"))), t0)
        assertEquals(listOf("digest", "films"), events.map { it.event })
        assertContains(events.last().data, "Club Kid")
        assertFalse("\n" in events.last().data, "fragments are sent on one line")
    }

    @Test
    fun `the notes card is re-sent when its relative age changes, though the data has not`() {
        // Without this "just now" would stay on the TV for hours: the old page reloaded every 5 minutes.
        val outbox = Outbox().also { it.eventsFor(digest(), t0) }
        assertEquals(emptyList(), outbox.eventsFor(digest(), t0.plusSeconds(20)), "still 'just now'")
        val later = outbox.eventsFor(digest(), t0.plusSeconds(120))
        assertEquals(listOf("updates"), later.map { it.event }, "the JSON carries timestamps, not ages, so it is unchanged")
        assertContains(later.single().data, "2m ago")
    }

    @Test
    fun `a section that empties is sent as a comment, because an event with no data is never delivered`() {
        val outbox = Outbox().also { it.eventsFor(digest(), t0) }
        val events = outbox.eventsFor(digest(repos = emptyList()), t0)
        assertEquals(EMPTY_SECTION, events.single { it.event == "commits" }.data)
        assertTrue(EMPTY_SECTION.startsWith("<!--"), "a comment leaves the strip :empty, so CSS hides it")
    }

    // ---- over a real connection ----

    private val stored = mutableListOf("old" to "First line\\nsecond line")

    private fun ApplicationTestBuilder.mount() {
        val json = headersOf(HttpHeaders.ContentType, "application/json")
        val engine = MockEngine { req ->
            when {
                req.url.host == "store.test" && req.method == HttpMethod.Get ->
                    respond(stored.joinToString(",", "[", "]") { (id, body) -> """{"id":"$id","body":"$body","createdAt":"2026-06-28T12:00:00Z","expiresAt":4102444800}""" }, HttpStatusCode.OK, json)
                req.url.host == "store.test" && req.method == HttpMethod.Post -> {
                    stored += "new" to "Shipped it"
                    respond("""{"id":"new","body":"Shipped it","createdAt":"2026-06-28T12:00:00Z","expiresAt":4102444800}""", HttpStatusCode.Created, json)
                }
                // Films, games and commits: every other upstream is down, which a digest shows as empty.
                else -> respond("nope", HttpStatusCode.BadGateway)
            }
        }
        application {
            dependencies {
                provide<HttpClient> { HttpClient(engine) { widgetClientDefaults() } }
                provide<IntegrationConfig> { IntegrationConfig(nowStoreUrl = "https://store.test") }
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

    /**
     * Reads events off /stream/now until [until] says stop. [afterFirstBatch] runs once the opening
     * events have arrived, while the connection is still open.
     */
    private suspend fun ApplicationTestBuilder.events(
        afterFirstBatch: suspend () -> Unit = {},
        until: (List<Pair<String, String>>) -> Boolean,
    ): List<Pair<String, String>> = withTimeout(10_000) {
        client.prepareGet("/stream/now") { header(HttpHeaders.Accept, "text/event-stream") }.execute { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            val channel = response.bodyAsChannel()
            val events = mutableListOf<Pair<String, String>>()
            var event: String? = null
            val data = mutableListOf<String>()
            var nudged = false
            while (!until(events)) {
                val line = channel.readUTF8Line() ?: break
                when {
                    line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                    line.startsWith("data:") -> data += line.removePrefix("data:").removePrefix(" ")
                    line.isEmpty() && event != null -> {
                        events += event!! to data.joinToString("\n")
                        event = null
                        data.clear()
                        if (!nudged && events.size == OPENING.size) {
                            nudged = true
                            afterFirstBatch()
                        }
                    }
                }
            }
            events
        }
    }

    @Test
    fun `two connections in a row each start with the version and every section`() = testApplication {
        mount()
        repeat(2) {
            val events = events { it.size == OPENING.size }
            assertEquals(OPENING, events.map { it.first })
            assertEquals(BuildInfo.startId, events.first().second)
        }
    }

    @Test
    fun `a note with a line break arrives as one intact event`() = testApplication {
        mount()
        val updates = events { it.size == OPENING.size }.single { it.first == "updates" }.second
        val body = Jsoup.parseBodyFragment(updates).selectFirst(".update-body")!!
        assertEquals("First line\nsecond line", body.wholeText())
    }

    @Test
    fun `publishing a note reaches an open stream at once, not a minute later`() = testApplication {
        mount()
        val events = events(
            afterFirstBatch = {
                val response = createClient { followRedirects = false }.submitForm("/notes/entries", parameters { append("body", "Shipped it") }) {
                    header(HttpHeaders.Host, ADMIN)
                    header(HttpHeaders.Origin, "https://$ADMIN")
                }
                assertEquals(HttpStatusCode.Found, response.status)
            },
            until = { all -> all.drop(OPENING.size).any { it.first == "updates" } },
        )
        // Only what changed: the JSON and the notes card. (The test's own timeout is 10 s; the poll is 60.)
        assertEquals(listOf("digest", "updates"), events.drop(OPENING.size).map { it.first })
        assertContains(events.last().second, "Shipped it")
    }

    // ---- the page ----

    @Test
    fun `the first response is the whole page, wired to the stream, with refreshes for when there is none`() = testApplication {
        mount()
        val doc = Jsoup.parse(client.get("/signage").bodyAsText())
        val body = doc.body()
        assertEquals("sse", body.attr("hx-ext"))
        assertEquals("/stream/now", body.attr("sse-connect"))
        assertEquals(
            listOf("/assets/js/htmx-2.0.11.min.js", "/assets/js/htmx-ext-sse-2.2.4.js"),
            doc.select("script[src]").eachAttr("src"),
        )
        assertTrue(doc.select("script:not([src])").isEmpty())
        // Content is in the HTML already: the stream only keeps it current.
        assertEquals("First line\nsecond line", doc.selectFirst("[sse-swap=updates] .update-body")!!.wholeText())
        assertEquals(listOf("updates", "films", "games", "commits"), doc.select("[sse-swap]").eachAttr("sse-swap"))
        // No commits: the strip is there for the stream to fill, and truly empty so CSS can hide it.
        assertEquals(0, doc.selectFirst(".signage-ticker[sse-swap=commits]")!!.childNodeSize())
        // The reload check, carrying the start id this page was rendered by.
        val check = doc.selectFirst("[hx-trigger=sse:version]")!!
        assertEquals("/signage/version?v=${BuildInfo.startId}", check.attr("hx-get"))
        assertEquals("none", check.attr("hx-swap"))
        // Without JavaScript: reload every five minutes, as before. With it: an hourly backstop.
        assertEquals("300", Jsoup.parse(doc.selectFirst("head noscript")!!.html()).selectFirst("meta[http-equiv=refresh]")!!.attr("content"))
        assertEquals(listOf("3600"), doc.select("head > meta[http-equiv=refresh]").eachAttr("content"))
    }

    @Test
    fun `the version check asks for a reload only when the server has been restarted since the page loaded`() = testApplication {
        mount()
        val same = client.get("/signage/version?v=${BuildInfo.startId}")
        assertEquals(HttpStatusCode.NoContent, same.status)
        assertNull(same.headers["HX-Refresh"])
        val stale = client.get("/signage/version?v=an-older-start")
        assertEquals(HttpStatusCode.NoContent, stale.status)
        assertEquals("true", stale.headers["HX-Refresh"])
        assertEquals("true", client.get("/signage/version").headers["HX-Refresh"])
        assertEquals(HttpStatusCode.OK, client.get("/assets/js/htmx-ext-sse-2.2.4.js").status)
    }

    private companion object {
        const val ADMIN = "admin.test"
        val OPENING = listOf("version", "digest", "updates", "films", "games", "commits")
    }
}
