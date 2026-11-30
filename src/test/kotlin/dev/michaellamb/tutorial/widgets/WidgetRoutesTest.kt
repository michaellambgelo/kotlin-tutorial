package dev.michaellamb.tutorial.widgets

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import dev.michaellamb.tutorial.plugins.configureAuthentication
import dev.michaellamb.tutorial.plugins.configureCors
import dev.michaellamb.tutorial.plugins.configureDependencies
import dev.michaellamb.tutorial.plugins.configureHttp
import dev.michaellamb.tutorial.plugins.configureRouting
import dev.michaellamb.tutorial.plugins.configureSerialization
import dev.michaellamb.tutorial.plugins.configureStatusPages
import dev.michaellamb.tutorial.plugins.configureStreaming
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.io.TempDir
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.File
import java.time.Duration
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The widget and admin routes against scripted upstreams. The app is the real install list; only
 * the HTTP client, the cache's clock and the integration settings are swapped — registered before
 * `configureDependencies()`, which under the test engine keeps the first registration.
 *
 * Any request to a host the test did not script fails the test, so nothing here reaches the network.
 */
class WidgetRoutesTest {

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

    private val clock = TestClock()
    private val seen = mutableListOf<String>()

    /** Per-host scripted answers; a test replaces the entries it cares about. */
    private val script = mutableMapOf<String, suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData>(
        "letterboxd.com" to { respond(RSS, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/rss+xml")) },
        "api.steampowered.com" to { json(STEAM) },
        "api.github.com" to { json(GITHUB) },
        "kuma.test" to { req -> json(if ("heartbeat" in req.url.encodedPath) KUMA_HEARTBEAT else KUMA_PAGE) },
        "bot.test" to { req -> respond("", if (req.method == HttpMethod.Post) HttpStatusCode.Accepted else HttpStatusCode.NoContent) },
        NOW_STORE_HOST to { req ->
            when (req.method) {
                HttpMethod.Get -> json(ENTRIES)
                else -> respond("", HttpStatusCode.NoContent)
            }
        },
    )

    private fun ApplicationTestBuilder.mount() {
        val engine = MockEngine { req ->
            seen += "${req.method.value} ${req.url.host}${req.url.encodedPath}"
            val handler = script[req.url.host] ?: error("unscripted upstream: ${req.url.host}")
            handler(req)
        }
        application {
            dependencies {
                provide<HttpClient> { HttpClient(engine) { widgetClientDefaults() } }
                provide<WidgetCache> { WidgetCache(clock) }
                provide<IntegrationConfig> {
                    IntegrationConfig(
                        steamApiKey = "k", steamId = "1", kumaBaseUrl = "https://kuma.test", kumaSlug = "home",
                        noteHookUrl = "http://bot.test/hooks/now-entry", noteHookSecret = "s3cret",
                    )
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

    private fun down(status: HttpStatusCode, body: String = """{"message":"nope"}"""):
        suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { json(body, status) }

    private fun requestsTo(host: String) = seen.count { " $host/" in it }

    /** The hook call is launched after the redirect is sent, so give it a moment to arrive. */
    private suspend fun awaitHook(expected: String) {
        withTimeout(3_000) { while (expected !in seen) delay(10) }
    }

    // ---- healthy ----

    @Test
    fun `each widget renders its upstream's data`() = testApplication {
        mount()
        assertTrue("Heat" in client.get("/widgets/letterboxd").bodyAsText())
        assertTrue("Hades" in client.get("/widgets/steam").bodyAsText())
        assertTrue("fix the thing" in client.get("/widgets/github").bodyAsText())
        assertTrue("grafana" in client.get("/widgets/cluster").bodyAsText())
        assertTrue("Shipped it" in client.get("/widgets/recently-updated").bodyAsText())
    }

    @Test
    fun `now json keeps its shape`() = testApplication {
        mount()
        // homelab-bot's /now command parses this document; the field names are a contract.
        val doc = jacksonObjectMapper().readTree(client.get("/widgets/now.json").bodyAsText())
        assertEquals(setOf("recentlyUpdated", "films", "games", "repos"), doc.fieldNames().asSequence().toSet())
        assertEquals(
            setOf("id", "body", "url", "createdAt", "expiresAt"),
            doc["recentlyUpdated"][0].fieldNames().asSequence().toSet(),
        )
        assertEquals("2026-06-28T12:00:00Z", doc["recentlyUpdated"][0]["createdAt"].asText())
        assertEquals(
            setOf("title", "year", "rating", "link", "posterUrl", "watchedDate"),
            doc["films"][0].fieldNames().asSequence().toSet(),
        )
        assertEquals(
            setOf("name", "recentMinutes", "totalMinutes", "iconUrl", "artUrl", "storeUrl"),
            doc["games"][0].fieldNames().asSequence().toSet(),
        )
        assertEquals(setOf("repo", "url", "commits", "latest"), doc["repos"][0].fieldNames().asSequence().toSet())
        assertEquals(setOf("sha", "title", "url"), doc["repos"][0]["commits"][0].fieldNames().asSequence().toSet())
    }

    @Test
    fun `widget, digest and signage share one fetch per upstream`() = testApplication {
        mount()
        client.get("/widgets/letterboxd")
        client.get("/widgets/now.json")
        assertEquals(HttpStatusCode.OK, client.get("/signage").status)
        client.get("/widgets/now.json")
        assertEquals(1, requestsTo("letterboxd.com"))
        assertEquals(1, requestsTo("api.github.com"))
        assertEquals(1, requestsTo(NOW_STORE_HOST))
    }

    // ---- degraded ----

    @Test
    fun `a failing upstream gives an unavailable fragment, not a 500 and not an empty list`() = testApplication {
        mount()
        // 403 with a JSON body: before the status check this parsed as "no commits".
        script["api.github.com"] = down(HttpStatusCode.Forbidden, """{"message":"API rate limit exceeded"}""")
        val response = client.get("/widgets/github")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue("unavailable right now" in body, body)
        assertFalse("No commits" in body, body)
        // Short-lived at the edge, so recovery is not hidden behind a 60s cached "unavailable".
        assertEquals("max-age=15, public", response.headers[HttpHeaders.CacheControl])
    }

    @Test
    fun `every widget degrades the same way`() = testApplication {
        mount()
        for (host in listOf("letterboxd.com", "api.steampowered.com", "kuma.test", NOW_STORE_HOST)) {
            script[host] = down(HttpStatusCode.InternalServerError)
        }
        for (path in listOf("letterboxd", "steam", "cluster", "recently-updated")) {
            val response = client.get("/widgets/$path")
            assertEquals(HttpStatusCode.OK, response.status, path)
            assertTrue("unavailable right now" in response.bodyAsText(), path)
        }
        // The digest still answers, with the failed sections empty.
        val doc = jacksonObjectMapper().readTree(client.get("/widgets/now.json").bodyAsText())
        assertEquals(0, doc["films"].size())
        assertEquals(1, doc["repos"].size())
    }

    @Test
    fun `the last good copy is served while the upstream is down, and replaced when it recovers`() = testApplication {
        mount()
        assertTrue("Heat" in client.get("/widgets/letterboxd").bodyAsText())
        clock.advance(Duration.ofSeconds(61))
        script["letterboxd.com"] = down(HttpStatusCode.BadGateway)
        val stale = client.get("/widgets/letterboxd")
        assertTrue("Heat" in stale.bodyAsText())
        assertEquals("max-age=60, public", stale.headers[HttpHeaders.CacheControl])

        clock.advance(Duration.ofSeconds(16))
        script["letterboxd.com"] = { respond(RSS.replace("Heat", "Thief"), HttpStatusCode.OK) }
        assertTrue("Thief" in client.get("/widgets/letterboxd").bodyAsText())
    }

    @Test
    fun `an upstream slower than the client timeout degrades like any other failure`() = testApplication {
        mount()
        // The path production takes: the client's own 2.5s request timeout fires before the 3s
        // budget. It must arrive as a failure (fragment, remembered), not as a cancellation.
        script["api.steampowered.com"] = { delay(60_000); json(STEAM) }
        val body = client.get("/widgets/steam").bodyAsText()
        assertTrue("unavailable right now" in body, body)
        assertEquals(1, requestsTo("api.steampowered.com"), "a timeout is not retried")
        client.get("/widgets/steam")
        assertEquals(1, requestsTo("api.steampowered.com"), "and the failure was remembered")
    }

    @Test
    fun `a failing GET is tried twice, then left alone until the retry window passes`() = testApplication {
        mount()
        script["api.steampowered.com"] = down(HttpStatusCode.BadGateway)
        client.get("/widgets/steam")
        assertEquals(2, requestsTo("api.steampowered.com"))
        client.get("/widgets/steam")
        client.get("/widgets/now.json")
        assertEquals(2, requestsTo("api.steampowered.com"), "no new attempts within 15s of a failure")
    }

    // ---- admin notes ----

    private suspend fun ApplicationTestBuilder.adminPost(path: String, vararg fields: Pair<String, String>) =
        createClient { followRedirects = false }.submitForm(path, parameters { fields.forEach { (k, v) -> append(k, v) } }) {
            header(HttpHeaders.Host, ADMIN)
            header(HttpHeaders.Origin, "http://$ADMIN")
        }

    @Test
    fun `a delete the store refuses is reported, and nothing is retracted`() = testApplication {
        mount()
        script[NOW_STORE_HOST] = down(HttpStatusCode.Forbidden)
        val response = adminPost("/notes/entries/abc/delete")
        // Not a redirect: the page comes straight back, saying so (the list is then re-read).
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        assertTrue("did not confirm that delete" in response.bodyAsText())
        delay(200) // long enough for a wrongly launched retract to have reached the scripted bot
        assertEquals(1, seen.count { it.startsWith("DELETE") }, "DELETE is not retried")
        assertEquals(0, requestsTo("bot.test"), "no hook is called")
    }

    @Test
    fun `a confirmed delete retracts the Discord post, with the bearer secret`() = testApplication {
        mount()
        var auth: String? = null
        script["bot.test"] = { req -> auth = req.headers[HttpHeaders.Authorization]; respond("", HttpStatusCode.NoContent) }
        assertEquals("/notes?notice=deleted", adminPost("/notes/entries/abc/delete").headers[HttpHeaders.Location])
        awaitHook("DELETE bot.test/hooks/now-entry/abc")
        assertEquals("Bearer s3cret", auth)
    }

    @Test
    fun `a confirmed publish announces the stored note once`() = testApplication {
        mount()
        script[NOW_STORE_HOST] = { json(ENTRY, HttpStatusCode.Created) }
        assertEquals("/notes?notice=published", adminPost("/notes/entries", "body" to "Shipped it").headers[HttpHeaders.Location])
        awaitHook("POST bot.test/hooks/now-entry")
        delay(200)
        assertEquals(1, requestsTo("bot.test"))
    }

    @Test
    fun `a bot that is down does not fail the publish`() = testApplication {
        mount()
        script[NOW_STORE_HOST] = { json(ENTRY, HttpStatusCode.Created) }
        script["bot.test"] = down(HttpStatusCode.ServiceUnavailable)
        assertEquals("/notes?notice=published", adminPost("/notes/entries", "body" to "Shipped it").headers[HttpHeaders.Location])
        awaitHook("POST bot.test/hooks/now-entry")
        delay(200)
        assertEquals(1, requestsTo("bot.test"), "the hook POST is not retried either")
    }

    @Test
    fun `deleting an entry that already expired counts as deleted`() = testApplication {
        mount()
        script[NOW_STORE_HOST] = down(HttpStatusCode.NotFound)
        assertEquals("/notes?notice=deleted", adminPost("/notes/entries/abc/delete").headers[HttpHeaders.Location])
        awaitHook("DELETE bot.test/hooks/now-entry/abc") // gone from the page either way, so the post goes too
    }

    @Test
    fun `a publish the store refuses is reported and not retried`() = testApplication {
        mount()
        script[NOW_STORE_HOST] = down(HttpStatusCode.BadGateway)
        val response = adminPost("/notes/entries", "body" to "Shipped it")
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        assertTrue("may not have been published" in response.bodyAsText())
        assertEquals(1, seen.count { it.startsWith("POST $NOW_STORE_HOST") }, "a retried POST would publish the note twice")
        delay(200)
        assertEquals(0, requestsTo("bot.test"))
    }

    @Test
    fun `publishing drops the cached list so the widget shows the note at once`() = testApplication {
        mount()
        client.get("/widgets/recently-updated")
        script[NOW_STORE_HOST] = { req ->
            if (req.method == HttpMethod.Post) json(ENTRY, HttpStatusCode.Created) else json("[$ENTRY,${ENTRY.replace("Shipped it", "Second note")}]")
        }
        adminPost("/notes/entries", "body" to "Second note")
        assertTrue("Second note" in client.get("/widgets/recently-updated").bodyAsText())
    }

    @Test
    fun `the notice shows a fixed message and never echoes the query string`() = testApplication {
        mount()
        suspend fun page(query: String) = client.get("/notes?notice=$query") { header(HttpHeaders.Host, ADMIN) }.bodyAsText()
        assertTrue("role=\"status\">Deleted." in page("deleted"))
        assertTrue("role=\"status\">Published." in page("published"))
        val odd = page("%3Cscript%3Ealert(1)%3C/script%3E")
        assertFalse("alert(1)" in odd)
        assertFalse("role=\"status\"" in odd)
    }

    private companion object {
        const val ADMIN = "admin.test"
        val NOW_STORE_HOST: String = io.ktor.http.Url(IntegrationConfig().nowStoreUrl).host

        fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
            respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))

        const val ENTRY =
            """{"id":"abc","body":"Shipped it","url":"https://x.test/post","createdAt":"2026-06-28T12:00:00Z","expiresAt":4102444800}"""
        const val ENTRIES = "[$ENTRY]"

        val RSS = """
            <?xml version="1.0" encoding="utf-8"?>
            <rss version="2.0" xmlns:letterboxd="https://letterboxd.com"><channel><item>
              <link>https://letterboxd.com/michaellamb/film/heat-1995/</link>
              <letterboxd:watchedDate>2026-11-20</letterboxd:watchedDate>
              <letterboxd:filmTitle>Heat</letterboxd:filmTitle>
              <letterboxd:filmYear>1995</letterboxd:filmYear>
              <letterboxd:memberRating>4.5</letterboxd:memberRating>
              <description><![CDATA[<p><img src="https://img.test/heat.jpg"/></p>]]></description>
            </item></channel></rss>
        """.trimIndent()

        const val STEAM =
            """{"response":{"games":[{"appid":1145360,"name":"Hades","playtime_2weeks":90,"playtime_forever":600,"rtime_last_played":1796000000,"img_icon_url":"abc"}]}}"""

        const val GITHUB = """{"items":[{"sha":"0123456789abcdef","html_url":"https://github.com/u/r/commit/0123456",
            "commit":{"author":{"date":"2026-11-29T10:00:00Z"},"message":"fix the thing\n\nbody"},
            "repository":{"full_name":"u/r","html_url":"https://github.com/u/r"}}]}"""

        const val KUMA_PAGE = """{"publicGroupList":[{"name":"Core","monitorList":[{"id":7,"name":"grafana"}]}]}"""
        const val KUMA_HEARTBEAT = """{"heartbeatList":{"7":[{"status":1,"ping":12}]}}"""
    }
}
