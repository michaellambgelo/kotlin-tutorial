/*
 * HTTP-level caching and compression.
 *
 * Pedagogical focus: the same idea at two layers. `widgets/WidgetCache` keeps each upstream's data
 * for 60s *inside* the process (saving the outbound call); CachingHeaders tells the browser it may
 * skip the request altogether for that same 60s (saving the round trip).
 *
 * ConditionalHeaders is the third layer and the one with a caveat worth knowing: it turns a request
 * into a 304 when the response *already carries* an ETag or Last-Modified — which Ktor supplies for
 * static file content, but not for a `respondText` built on the fly. Installing it does not
 * retroactively give every dynamic response a validator; earning a 304 for these widgets would mean
 * hashing the rendered fragment and setting the header explicitly. It is installed here because the
 * distinction between "a freshness lifetime" (Cache-Control) and "a validator" (ETag) is the point.
 *
 * Two paths get rules of their own: `/ui/` (the home page's fragments — never stored) and
 * `/assets/` (scripts with a version in the file name — a day; any other script — `no-cache`).
 *
 * Kotlin note: `when` over a nullable subject (see /tour/control-flow), returning `null` for "no
 * opinion", which is how Ktor's options provider signals "some other handler decides".
 */
package dev.michaellamb.tutorial.plugins

import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.content.CachingOptions
import io.ktor.server.application.Application
import io.ktor.server.application.install
import dev.michaellamb.tutorial.admin.adminHostFromEnv
import dev.michaellamb.tutorial.widgets.DegradedResponse
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.request.host
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.deflate
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.minimumSize
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders

private const val WIDGET_MAX_AGE_SECONDS = 60
private const val DEGRADED_MAX_AGE_SECONDS = 15
private const val STATIC_MAX_AGE_SECONDS = 600
private const val ASSET_MAX_AGE_SECONDS = 86_400

/** `htmx-2.0.11.min.js` yes, `tour-run.js` no. */
private val VERSIONED_ASSET = Regex("""-\d+(\.\d+)+(\.min)?\.js$""")

fun Application.configureHttp(adminHost: String? = adminHostFromEnv()) {
    install(ConditionalHeaders)

    install(CachingHeaders) {
        options { call, outgoing ->
            val path = call.request.local.uri.substringBefore('?')
            when {
                // Never let a browser hold onto an admin form or a mutation's result. On the admin
                // host that's every path; on the public host only the /admin* redirects (its /notes is the API).
                path.startsWith("/admin") || call.request.host().equals(adminHost, ignoreCase = true) ->
                    CachingOptions(CacheControl.NoStore(null))
                // The home page's own fragments (notes panel, health badge) change with every
                // write and every second; nothing should hold on to one.
                path.startsWith("/ui/") -> CachingOptions(CacheControl.NoStore(null))
                // Vendored scripts carry their version in the file name, so a new version is a new URL.
                // Scripts only, judged by what is actually being sent: a missing file's 404 (an error
                // body, not a script) must not be remembered for a day. The status is not reliably
                // set yet when this runs, so the content type is the test.
                path.startsWith("/assets/") && outgoing.contentType?.contentSubtype == "javascript" ->
                    if (VERSIONED_ASSET.containsMatchIn(path)) {
                        // The version is in the name, so a new version is a new URL: safe to keep.
                        CachingOptions(CacheControl.MaxAge(ASSET_MAX_AGE_SECONDS, visibility = CacheControl.Visibility.Public))
                    } else {
                        // Our own script, edited in place: may be stored, must be revalidated each time
                        // (static files carry Last-Modified, so that is a cheap 304).
                        CachingOptions(CacheControl.NoCache(null))
                    }
                // Matches the widgets' own 60s data TTL (WidgetSources) — the blog embeds these on every page view.
                // An "unavailable" fragment gets a much shorter life, or the edge would keep serving
                // it for a minute after the upstream is back.
                path.startsWith("/widgets/") && call.attributes.contains(DegradedResponse) ->
                    CachingOptions(CacheControl.MaxAge(DEGRADED_MAX_AGE_SECONDS, visibility = CacheControl.Visibility.Public))
                path.startsWith("/widgets/") ->
                    CachingOptions(CacheControl.MaxAge(WIDGET_MAX_AGE_SECONDS, visibility = CacheControl.Visibility.Public))
                outgoing.contentType?.withoutParameters() == ContentType.Text.CSS ->
                    CachingOptions(CacheControl.MaxAge(STATIC_MAX_AGE_SECONDS))
                else -> null // no opinion; let the response stand as-is
            }
        }
    }

    install(Compression) {
        gzip { priority = 1.0 }
        deflate { priority = 0.9 }
        // Below roughly one MTU, compressing costs more than it saves.
        minimumSize(1024)
    }
}
