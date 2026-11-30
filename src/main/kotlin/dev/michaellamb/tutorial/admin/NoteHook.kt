/*
 * Fire-and-forget notifier: after a note is persisted to now-store, POST it to homelab-bot's
 * internal `/hooks/now-entry` so the bot posts a Discord embed to #general. After a note is
 * deleted, DELETE the same resource (`/hooks/now-entry/{id}`) so the bot retracts the embed.
 *
 * No-op (feature-flagged off) unless BOTH `HOMELAB_BOT_NOTE_HOOK_URL` and `NOTE_HOOK_SECRET` are
 * set — mirroring the other optional integrations. The call is LAN-internal (node5 → node4); the
 * shared secret is presented as a bearer token so the (otherwise open) endpoint can authenticate it.
 */
package dev.michaellamb.tutorial.admin

import dev.michaellamb.tutorial.widgets.Budgets
import dev.michaellamb.tutorial.widgets.IntegrationConfig
import dev.michaellamb.tutorial.widgets.NowEntry
import dev.michaellamb.tutorial.widgets.UpstreamException
import dev.michaellamb.tutorial.widgets.nowStoreMapper
import dev.michaellamb.tutorial.widgets.allow
import dev.michaellamb.tutorial.widgets.upstream
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess

object NoteHook {
    /** Posts [entry] to the bot. A no-op unless [config] has both the hook URL and its secret. */
    suspend fun announce(client: HttpClient, entry: NowEntry, config: IntegrationConfig) {
        announce(client, entry, config.noteHookUrl ?: return, config.noteHookSecret ?: return)
    }

    /** Asks the bot to remove the embed for [entryId]. A no-op unless the hook is configured. */
    suspend fun retract(client: HttpClient, entryId: String, config: IntegrationConfig) {
        retract(client, entryId, config.noteHookUrl ?: return, config.noteHookSecret ?: return)
    }

    /** Injectable seam: posts the note to [target] with a [token] bearer header. */
    internal suspend fun announce(client: HttpClient, entry: NowEntry, target: String, token: String) {
        val payload = buildMap<String, Any?> {
            put("id", entry.id)
            put("body", entry.body)
            put("url", entry.url)
            put("createdAt", entry.createdAt.toString())
        }
        upstream("bot-hook", Budgets.BOT_HOOK) {
            client.post(target) {
                allow(Budgets.BOT_HOOK)
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(nowStoreMapper.writeValueAsString(payload))
            }.requireOk()
        }
    }

    /** Injectable seam: deletes the embed for [entryId] at `[target]/[entryId]` with a [token] bearer header. */
    internal suspend fun retract(client: HttpClient, entryId: String, target: String, token: String) {
        upstream("bot-hook", Budgets.BOT_HOOK) {
            val status = client.delete("$target/$entryId") {
                allow(Budgets.BOT_HOOK)
                header(HttpHeaders.Authorization, "Bearer $token")
            }.status
            // 404: the bot never posted an embed for this note, or already removed it. Nothing to undo.
            if (!status.isSuccess() && status != HttpStatusCode.NotFound) {
                throw UpstreamException("bot-hook", "HTTP ${status.value}")
            }
        }
    }

    private fun HttpResponse.requireOk() {
        if (!status.isSuccess()) throw UpstreamException("bot-hook", "HTTP ${status.value}")
    }
}
