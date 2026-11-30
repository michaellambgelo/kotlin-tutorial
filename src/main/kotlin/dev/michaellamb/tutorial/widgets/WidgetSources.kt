/*
 * The upstream data every /now surface reads, behind one cache.
 *
 * The HTML widgets, `/widgets/now.json`, `/signage` and the live streams all used to call the fetch
 * functions themselves, each with its own idea of caching (a rendered string, a serialized string,
 * or none at all). They now ask this class, so one upstream is fetched at most once per [WIDGET_TTL]
 * no matter how many of them are being served.
 *
 * Each reader returns null when the upstream is failing *and* there is no copy from the last hour
 * to fall back on. Null is "unavailable", an empty list is "nothing to show" — the widgets render
 * those differently, and a failure must not be shown as "no commits today".
 */
package dev.michaellamb.tutorial.widgets

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import kotlinx.html.div
import kotlinx.html.span
import kotlinx.html.stream.createHTML
import kotlinx.html.style
import java.time.Duration

internal val WIDGET_TTL: Duration = Duration.ofSeconds(60)

class WidgetSources(val client: HttpClient, val cache: WidgetCache, val config: IntegrationConfig) {
    suspend fun films(): List<Film>? = cache.getOrNull(FILMS, WIDGET_TTL) { fetchFilms(client, config) }

    /** Empty, not null, when Steam is not configured: that is a setting, not an outage. */
    suspend fun games(): List<SteamGame>? =
        if (!config.steamConfigured) emptyList() else cache.getOrNull(GAMES, WIDGET_TTL) { fetchRecentGames(client, config) }

    internal suspend fun repos(): List<RepoGroup>? = cache.getOrNull(REPOS, WIDGET_TTL) { fetchRepoGroups(client, config) }

    suspend fun cluster(): List<ServiceGroup>? = cache.getOrNull(CLUSTER, WIDGET_TTL) { fetchKumaStatus(client, config) }

    /** The one now-store client: the widgets read through it and the admin form writes through it. */
    val nowStore = NowStore(client, config)

    suspend fun updates(): List<NowEntry>? = cache.getOrNull(UPDATES, WIDGET_TTL) { nowStore.list() }

    /**
     * Counts changes this service made itself, before the cache would notice them. A `StateFlow`
     * rather than a stream of events on purpose: a reader notes the number, does its work, then
     * waits for the number to differ — so a change that lands *while* it was working is still seen.
     * An event with no memory would have been missed.
     */
    private val changeCount = MutableStateFlow(0)
    val revision: StateFlow<Int> = changeCount.asStateFlow()

    /** The admin form published or deleted a note: drop the cached list and wake the live streams. */
    fun updatesChanged() {
        cache.invalidate(UPDATES)
        changeCount.update { it + 1 }
    }
}

/**
 * Set on a call whose widget had nothing to show because its upstream is down. plugins/Http.kt
 * reads it to shorten the response's cache lifetime, so a browser or Cloudflare does not keep
 * showing "unavailable" for a full minute after the upstream recovers.
 */
val DegradedResponse = AttributeKey<Unit>("DegradedWidgetResponse")

/**
 * Sends [html], or — when it is null — a small "unavailable" fragment in the widget's own wrapper.
 * Status is 200 either way: the blog embeds these fragments, and an error status would leave the
 * embed's loading placeholder on screen instead of a message.
 */
internal suspend fun ApplicationCall.respondWidget(html: String?, cssClass: String, message: String) {
    if (html != null) return respondText(html, ContentType.Text.Html)
    attributes.put(DegradedResponse, Unit)
    respondText(
        createHTML().div("widget $cssClass unavailable") {
            style = "font-size:0.9rem;opacity:0.65;font-style:italic"
            span("empty") { +message }
        },
        ContentType.Text.Html,
    )
}
