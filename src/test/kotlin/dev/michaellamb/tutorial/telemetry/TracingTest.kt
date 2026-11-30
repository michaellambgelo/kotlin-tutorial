package dev.michaellamb.tutorial.telemetry

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.spi.AppenderAttachable
import dev.michaellamb.tutorial.plugins.configureAuthentication
import dev.michaellamb.tutorial.plugins.configureCors
import dev.michaellamb.tutorial.plugins.configureDependencies
import dev.michaellamb.tutorial.plugins.configureHttp
import dev.michaellamb.tutorial.plugins.configureMonitoring
import dev.michaellamb.tutorial.plugins.configureRouting
import dev.michaellamb.tutorial.plugins.configureSerialization
import dev.michaellamb.tutorial.plugins.configureStatusPages
import dev.michaellamb.tutorial.plugins.configureStreaming
import dev.michaellamb.tutorial.plugins.meterRegistry
import dev.michaellamb.tutorial.widgets.IntegrationConfig
import dev.michaellamb.tutorial.widgets.WidgetCache
import dev.michaellamb.tutorial.widgets.widgetClientDefaults
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.parameters
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.TraceFlags
import io.opentelemetry.api.trace.TraceState
import io.opentelemetry.context.Context
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.samplers.SamplingDecision
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TracingTest {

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

    private val spans = InMemorySpanExporter.create()
    // Through the same redaction the real exporter gets (Tracing.sdkFor).
    private val sdk = Tracing.sdkWith(SimpleSpanProcessor.create(RedactingSpanExporter(spans)))

    /** What each upstream request looked like when it arrived. */
    private class Seen(val line: String, val traceparent: String?)
    private val seen: MutableList<Seen> = Collections.synchronizedList(mutableListOf())

    private var steam: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { json(STEAM) }

    /** The real routes and plugins, traced, against scripted upstreams. */
    private fun ApplicationTestBuilder.mount() {
        val engine = MockEngine { req ->
            seen += Seen("${req.method.value} ${req.url.host}${req.url.encodedPath}", req.headers["traceparent"])
            when (req.url.host) {
                "api.steampowered.com" -> steam(req)
                "bot.test" -> respond("", if (req.method == HttpMethod.Post) HttpStatusCode.Accepted else HttpStatusCode.NoContent)
                else -> if (req.method == HttpMethod.Get) json("[$ENTRY]") else json(ENTRY, HttpStatusCode.Created)
            }
        }
        application {
            dependencies {
                provide<HttpClient> { HttpClient(engine) { widgetClientDefaults(sdk) } }
                provide<WidgetCache> { WidgetCache() }
                provide<IntegrationConfig> {
                    IntegrationConfig(
                        steamApiKey = SECRET, steamId = "1",
                        noteHookUrl = "http://bot.test/hooks/now-entry", noteHookSecret = "hook-secret",
                    )
                }
            }
            configureDependencies()
            configureMonitoring(openTelemetry = sdk)
            configureStatusPages()
            configureSerialization()
            configureHttp(adminHost = ADMIN)
            configureCors(adminHost = ADMIN)
            configureAuthentication(null)
            configureStreaming()
            configureRouting(null, adminHost = ADMIN)
        }
    }

    private fun SpanData.everything(): String = buildString {
        append(name).append(' ').append(status.description).append(' ').append(attributes)
        events.forEach { append(' ').append(it.name).append(' ').append(it.attributes) }
    }

    // ---- off by default ----

    @Test
    fun `no endpoint means no tracing at all`() {
        assertNull(Tracing.sdkFor(null))
        assertNull(Tracing.sdkFor(""))
        assertNull(Tracing.sdkFor("  "))
        // An endpoint builds an SDK without contacting it (a closed port), and closes cleanly.
        assertNotNull(Tracing.sdkFor("http://127.0.0.1:9/")).close()
    }

    // ---- one trace across services ----

    @Test
    fun `a widget request and its upstream fetch are one trace`() = testApplication {
        mount()
        assertEquals(HttpStatusCode.OK, client.get("/widgets/steam").status)

        val server = spans.finishedSpanItems.single { it.kind == SpanKind.SERVER }
        val fetch = spans.finishedSpanItems.single { it.kind == SpanKind.CLIENT }
        assertEquals(server.traceId, fetch.traceId)
        assertEquals(server.spanId, fetch.parentSpanId)
        assertTrue(seen.single().traceparent!!.contains(server.traceId))
    }

    @Test
    fun `publishing a note carries its trace to the bot hook`() = testApplication {
        mount()
        val published = createClient { followRedirects = false }.submitForm("/notes/entries", parameters { append("body", "Shipped it") }) {
            header(HttpHeaders.Host, ADMIN)
            header(HttpHeaders.Origin, "http://$ADMIN")
        }
        assertEquals(HttpStatusCode.Found, published.status)
        // The hook is launched on the application's scope after the redirect is sent — outside the
        // request's coroutine, which is exactly where a trace would normally be lost.
        withTimeout(3_000) { while (seen.none { it.line == "POST bot.test/hooks/now-entry" }) delay(10) }

        val publish = spans.finishedSpanItems.first { it.kind == SpanKind.SERVER }
        val hook = seen.first { it.line == "POST bot.test/hooks/now-entry" }
        assertTrue(hook.traceparent?.contains(publish.traceId) == true, "hook traceparent was ${hook.traceparent}, publish trace ${publish.traceId}")
    }

    @Test
    fun `a line logged during a request carries the trace id and the call id`() = testApplication {
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        @Suppress("UNCHECKED_CAST")
        val otel = assertNotNull(root.getAppender("OTEL"), "logback.xml must route through the OTEL appender") as AppenderAttachable<ILoggingEvent>
        otel.addAppender(captured)
        try {
            mount()
            steam = { json("""{"message":"nope"}""", HttpStatusCode.InternalServerError) } // makes the cache log a warning
            client.get("/widgets/steam") { header("X-Request-Id", "req-123") }

            val warning = captured.list.first { it.loggerName.endsWith("WidgetCache") }
            val traceId = spans.finishedSpanItems.first { it.kind == SpanKind.SERVER }.traceId
            assertEquals(traceId, warning.mdcPropertyMap["trace_id"])
            assertEquals("req-123", warning.mdcPropertyMap["callId"])
        } finally {
            otel.detachAppender(captured)
        }
    }

    // ---- what is not traced ----

    @Test
    fun `probes are not traced`() = testApplication {
        mount()
        client.get("/health"); client.get("/ready"); client.get("/metrics")
        assertEquals(emptyList(), spans.finishedSpanItems.map { it.name })
    }

    @Test
    fun `streams are not traced, and neither is anything they fetch`() {
        fun decide(kind: SpanKind, path: String?, parent: Context = Context.root()): SamplingDecision {
            val attributes = if (path == null) Attributes.empty() else Attributes.builder().put("url.path", path).build()
            return RequestWorkSampler.shouldSample(parent, "0af7651916cd43dd8448eb211c80319c", "x", kind, attributes, emptyList()).decision
        }
        assertEquals(SamplingDecision.DROP, decide(SpanKind.SERVER, "/stream/now"))
        assertEquals(SamplingDecision.DROP, decide(SpanKind.SERVER, "/ws/now"))
        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, decide(SpanKind.SERVER, "/widgets/steam"))

        // A fetch made by a stream has the stream's unsampled span as its parent, so it follows it.
        fun parent(sampled: Boolean) = Context.root().with(
            Span.wrap(
                SpanContext.create(
                    "0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331",
                    if (sampled) TraceFlags.getSampled() else TraceFlags.getDefault(), TraceState.getDefault(),
                ),
            ),
        )
        assertEquals(SamplingDecision.DROP, decide(SpanKind.CLIENT, null, parent(sampled = false)))
        assertEquals(SamplingDecision.RECORD_AND_SAMPLE, decide(SpanKind.CLIENT, null, parent(sampled = true)))
        // And a fetch with no request behind it at all.
        assertEquals(SamplingDecision.DROP, decide(SpanKind.CLIENT, null))
    }

    // ---- what is never exported ----

    @Test
    fun `the Steam key is not exported when the fetch succeeds`() = testApplication {
        mount()
        client.get("/widgets/steam?token=$SECRET")

        assertTrue(seen.single().line.startsWith("GET api.steampowered.com"), "the real fetch ran")
        assertEquals(2, spans.finishedSpanItems.size)
        spans.finishedSpanItems.forEach { assertTrue(SECRET !in it.everything(), "${it.kind} span: ${it.everything()}") }
    }

    @Test
    fun `the Steam key is not exported when the fetch times out`() = testApplication {
        mount()
        // What Ktor's own timeout looks like: the whole request URL, key included, in the message.
        steam = { req -> throw IOException("Request timeout has expired [url=${req.url}, request_timeout=2500 ms]") }
        client.get("/widgets/steam")

        val finished = spans.finishedSpanItems
        assertTrue(finished.any { it.kind == SpanKind.CLIENT }, "the failed fetch was traced")
        finished.forEach { assertTrue(SECRET !in it.everything(), "${it.kind} span: ${it.everything()}") }
    }

    @Test
    fun `a visitor's address and browser are not exported`() = testApplication {
        mount()
        client.get("/widgets/steam") {
            header("X-Forwarded-For", "203.0.113.9")      // what the tunnel adds: the visitor's real address
            header("CF-Connecting-IP", "203.0.113.9")
            header(HttpHeaders.UserAgent, "MarkerBrowser/9.9")
        }
        val finished = spans.finishedSpanItems
        assertEquals(2, finished.size)
        finished.forEach {
            assertTrue("203.0.113.9" !in it.everything(), "${it.kind} span: ${it.everything()}")
            assertTrue("MarkerBrowser" !in it.everything(), "${it.kind} span: ${it.everything()}")
        }
    }

    // ---- meters ----

    @Test
    fun `upstream calls are timed by name and outcome`() = testApplication {
        fun count(outcome: String) =
            meterRegistry.find("tutorial.upstream.requests").tags("upstream", "steam", "outcome", outcome).timer()?.count() ?: 0
        val okBefore = count("ok")
        val failedBefore = count("failed")
        mount()

        client.get("/widgets/steam")
        assertEquals(okBefore + 1, count("ok"))

        steam = { json("{}", HttpStatusCode.BadGateway) }
        client.get("/widgets/now.json") // served from the cache: no new call
        assertEquals(failedBefore, count("failed"))
    }

    private companion object {
        const val ADMIN = "admin.test"
        const val SECRET = "STEAMKEY0123456789ABCDEF"
        const val ENTRY =
            """{"id":"abc","body":"Shipped it","url":"https://x.test/post","createdAt":"2026-06-28T12:00:00Z","expiresAt":4102444800}"""
        const val STEAM =
            """{"response":{"games":[{"appid":1145360,"name":"Hades","playtime_2weeks":90,"playtime_forever":600,"rtime_last_played":1796000000,"img_icon_url":"abc"}]}}"""

        fun MockRequestHandleScope.json(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
            respond(body, status, headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()))
    }
}
