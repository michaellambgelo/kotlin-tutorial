/*
 * Combined "/now" digest — a single JSON document aggregating every section of the blog's /now
 * page (curated "Recently updated" feed + Letterboxd watches + Steam plays + GitHub commits).
 *
 * Pedagogical focus: structured concurrency — `coroutineScope { async { } }` fans the four
 * independent upstream fetches out in parallel and joins them, so the digest is as slow as the
 * slowest single source rather than their sum. Each section falls back to its last good copy, then
 * to empty (see WidgetCache), so one flaky upstream never fails the whole digest.
 *
 * Consumed by the homelab-bot `/now` Discord command. Served via respondText with a pre-serialized
 * string (like the HTML widgets) so the OpenAPI plugin doesn't try to schema the DTOs.
 */
package dev.michaellamb.tutorial.widgets

import io.ktor.http.ContentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Instant

/** The full /now digest. Empty sections are kept (callers decide whether to omit them). */
data class NowDigest(
    val recentlyUpdated: List<NowEntry>,
    val films: List<DigestFilm>,
    val games: List<DigestGame>,
    val repos: List<DigestRepo>,
)

data class DigestFilm(
    val title: String,
    val year: String?,
    val rating: Double?,
    val link: String?,
    val posterUrl: String?,
    val watchedDate: String?,
)
data class DigestGame(
    val name: String,
    val recentMinutes: Int,
    val totalMinutes: Int,
    val iconUrl: String?,
    val artUrl: String,
    val storeUrl: String,
)
data class DigestRepo(val repo: String, val url: String, val commits: List<DigestCommit>, val latest: Instant)
data class DigestCommit(val sha: String, val title: String, val url: String)

fun Route.nowDigest(sources: WidgetSources) {
    get("/now.json") {
        // No cache of the serialized string: the four sections are cached as data (WidgetSources),
        // so a second layer here would only add up to another minute of staleness.
        call.respondText(nowStoreMapper.writeValueAsString(buildDigest(sources)), ContentType.Application.Json)
    }
}

/**
 * Reads all four /now sections concurrently. Each comes from the shared cache, so a section whose
 * upstream is failing is its last good copy for up to an hour, and empty only once that runs out.
 */
internal suspend fun buildDigest(sources: WidgetSources): NowDigest = coroutineScope {
    val updated = async { sources.updates().orEmpty() }
    val films = async { sources.films().orEmpty() }
    val games = async { sources.games().orEmpty() }
    val repos = async { sources.repos().orEmpty() }

    NowDigest(
        recentlyUpdated = updated.await(),
        films = films.await().map {
            DigestFilm(it.title, it.year, it.rating, it.link, it.posterUrl, it.watchedDate)
        },
        games = games.await().map {
            DigestGame(
                name = it.name,
                recentMinutes = it.playtimeRecent ?: 0,
                totalMinutes = it.playtimeTotal,
                iconUrl = steamIconUrl(it.appid, it.iconHash),
                artUrl = steamArtUrl(it.appid),
                storeUrl = steamStoreUrl(it.appid),
            )
        },
        repos = repos.await().map { g ->
            DigestRepo(g.repo, g.repoUrl, g.commits.map { DigestCommit(it.shortSha, it.title, it.url) }, g.latest)
        },
    )
}
