/*
 * Distributed tracing: following one piece of work across services.
 *
 * Pedagogical focus: **context that travels with a coroutine, and where it stops**. A trace is a
 * tree of spans; a new span becomes a child of "the current span". On a thread, "current" is a
 * ThreadLocal. In a coroutine it has to be a `CoroutineContext` element instead (the same reason
 * `callIdMdc` exists — see plugins/Monitoring.kt), and the Ktor instrumentation installs one for
 * each request. Everything the handler calls *inside its own coroutine* inherits it for free.
 *
 * It stops at `launch` on a different scope. `call.application.launch { }` starts a coroutine whose
 * parent is the application, not the request, so the request's span is not in its context and the
 * work it does would start a new, unrelated trace. [traceContext] captures the current span as a
 * context element so it can be handed over explicitly: `launch(traceContext()) { … }` (see the bot
 * hook in admin/AdminRoutes.kt).
 *
 * Tracing is off unless OTEL_EXPORTER_OTLP_ENDPOINT is set. The SDK is assembled by hand rather than
 * with OpenTelemetry's autoconfigure module, which treats "nothing set" as "export to localhost".
 * Here no endpoint means no SDK, no exporter thread and no connection attempts.
 *
 * Two filters decide what leaves the process:
 *  - [RequestWorkSampler] — *which* spans: work done for a request, not the service's housekeeping.
 *  - [RedactingSpanExporter] — *what is in them*: no URL paths or query strings, no error messages,
 *    nothing about the visitor.
 *    The Steam Web API takes its key in the query string.
 */
package dev.michaellamb.tutorial.telemetry

import dev.michaellamb.tutorial.BuildInfo
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.Context
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.extension.kotlin.asContextElement
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.SpanProcessor
import io.opentelemetry.sdk.trace.data.DelegatingSpanData
import io.opentelemetry.sdk.trace.data.EventData
import io.opentelemetry.sdk.trace.data.LinkData
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.data.StatusData
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.samplers.Sampler
import io.opentelemetry.sdk.trace.samplers.SamplingResult
import java.net.URI
import kotlin.coroutines.CoroutineContext

object Tracing {
    const val SERVICE_NAME = "kotlin-tutorial"
    private const val TRACES_PATH = "/v1/traces"

    /**
     * What the shared HTTP client traces with. A no-op until `Application.moduleWith` replaces it,
     * which happens before the client is built.
     */
    @Volatile
    var openTelemetry: OpenTelemetry = OpenTelemetry.noop()

    /**
     * The tracing SDK for [endpoint], or null when it is null or blank (tracing off).
     *
     * [endpoint] is the collector's base URL (`http://172.17.0.1:4318`), as the
     * OTEL_EXPORTER_OTLP_ENDPOINT convention has it. The exporter's builder wants the full signal
     * URL, so the traces path is added here.
     */
    fun sdkFor(endpoint: String?): OpenTelemetrySdk? {
        val base = endpoint?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        val url = if (base.endsWith(TRACES_PATH)) base else base + TRACES_PATH
        val exporter = RedactingSpanExporter(OtlpHttpSpanExporter.builder().setEndpoint(url).build())
        return sdkWith(BatchSpanProcessor.builder(exporter).build())
    }

    /** The same SDK around any span processor: [sdkFor] exports over OTLP, tests keep spans in memory. */
    fun sdkWith(processor: SpanProcessor): OpenTelemetrySdk {
        val resource = Resource.getDefault().merge(
            Resource.create(
                Attributes.of(
                    AttributeKey.stringKey("service.name"), SERVICE_NAME,
                    AttributeKey.stringKey("service.version"), BuildInfo.version,
                ),
            ),
        )
        val tracerProvider = SdkTracerProvider.builder()
            .setResource(resource)
            .setSampler(RequestWorkSampler)
            .addSpanProcessor(processor)
            .build()
        return OpenTelemetrySdk.builder()
            .setTracerProvider(tracerProvider)
            // W3C `traceparent`: the header homelab-bot reads to continue this trace.
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build()
    }
}

/**
 * The current span, as a coroutine context element. Pass it to a `launch` on another scope so the
 * work started there stays in the same trace. With tracing off this is an empty context's worth of
 * nothing: safe to pass always.
 */
fun traceContext(): CoroutineContext = Context.current().asContextElement()

/**
 * Traces work done for a request; drops the service's own housekeeping.
 *
 * - A span with a parent follows its parent: whatever started the trace already decided.
 * - A client span with **no** parent is a fetch nobody's request is waiting on: dropped.
 * - A server span for a probe (`/health`, `/ready`, `/metrics`) is Docker or Alloy: dropped.
 * - A server span for a stream (`/stream/now`, `/ws/now`) is dropped, and takes its children with
 *   it: the connection lasts as long as the TV stays on, so its span would never end, and every
 *   fetch the stream makes would pile into one endless trace.
 */
object RequestWorkSampler : Sampler {
    private val untracedPaths = setOf("/health", "/ready", "/metrics", "/stream/now", "/ws/now")
    private val urlPath = AttributeKey.stringKey("url.path")
    private val followParent: Sampler = Sampler.parentBased(Sampler.alwaysOn())

    override fun shouldSample(
        parentContext: Context,
        traceId: String,
        name: String,
        spanKind: SpanKind,
        attributes: Attributes,
        parentLinks: List<LinkData>,
    ): SamplingResult {
        val hasParent = Span.fromContext(parentContext).spanContext.isValid
        if (spanKind == SpanKind.SERVER && attributes.get(urlPath) in untracedPaths) return SamplingResult.drop()
        if (!hasParent && spanKind == SpanKind.CLIENT) return SamplingResult.drop()
        return followParent.shouldSample(parentContext, traceId, name, spanKind, attributes, parentLinks)
    }

    override fun getDescription(): String = "RequestWorkSampler"
}

/**
 * Removes what a URL or an error message can give away before a span is exported.
 *
 * The HTTP instrumentation records the full URL of every outbound call (`url.full`), the query
 * string of every inbound one (`url.query`), and any exception a span ended with. Steam's key is in
 * a query string, and Ktor's timeout errors quote the whole request URL (see widgets/Upstream.kt,
 * which hides the same message from the logs for the same reason). So:
 *  - `url.full` is cut down to `scheme://host:port`;
 *  - `url.query` is dropped;
 *  - an error keeps its type and loses its message and stack trace;
 *  - the visitor's address and browser string are dropped. This is a public site, and a trace needs
 *    to say what the service did, not who asked.
 *
 * Done at export rather than per call site, so a fetch added later cannot forget it.
 */
class RedactingSpanExporter(private val delegate: SpanExporter) : SpanExporter {
    override fun export(spans: Collection<SpanData>): CompletableResultCode = delegate.export(spans.map(::redact))
    override fun flush(): CompletableResultCode = delegate.flush()
    override fun shutdown(): CompletableResultCode = delegate.shutdown()

    private fun redact(span: SpanData): SpanData {
        val original = span.attributes
        val cleaned = original.toBuilder()
            .apply { original.get(URL_FULL)?.let { put(URL_FULL, originOf(it)) } }
            .remove(URL_QUERY)
            .apply { VISITOR.forEach { remove(it) } }
            .build()
        val events = span.events.map { event ->
            if (event.attributes.get(EXCEPTION_MESSAGE) == null && event.attributes.get(EXCEPTION_STACKTRACE) == null) {
                event
            } else {
                EventData.create(
                    event.epochNanos,
                    event.name,
                    event.attributes.toBuilder().remove(EXCEPTION_MESSAGE).remove(EXCEPTION_STACKTRACE).build(),
                )
            }
        }
        // The description of a failed span is the exception's message too.
        val status = if (span.status.description.isNullOrEmpty()) span.status else StatusData.create(span.status.statusCode, null)
        return object : DelegatingSpanData(span) {
            override fun getAttributes(): Attributes = cleaned
            override fun getTotalAttributeCount(): Int = cleaned.size()
            override fun getEvents(): List<EventData> = events
            override fun getStatus(): StatusData = status
        }
    }

    companion object {
        private val URL_FULL = AttributeKey.stringKey("url.full")
        private val URL_QUERY = AttributeKey.stringKey("url.query")
        /** Who made the request: the tunnel passes the visitor's real address in `X-Forwarded-For`. */
        private val VISITOR = listOf("client.address", "client.port", "network.peer.address", "network.peer.port")
            .map { AttributeKey.stringKey(it) } + AttributeKey.longKey("client.port") + AttributeKey.longKey("network.peer.port") +
            AttributeKey.stringKey("user_agent.original")
        private val EXCEPTION_MESSAGE = AttributeKey.stringKey("exception.message")
        private val EXCEPTION_STACKTRACE = AttributeKey.stringKey("exception.stacktrace")

        /** `scheme://host[:port]`, or a fixed marker when the value does not parse as a URL. */
        internal fun originOf(url: String): String = runCatching {
            val uri = URI(url)
            val host = requireNotNull(uri.host)
            "${uri.scheme}://$host" + if (uri.port >= 0) ":${uri.port}" else ""
        }.getOrDefault("redacted")
    }
}
