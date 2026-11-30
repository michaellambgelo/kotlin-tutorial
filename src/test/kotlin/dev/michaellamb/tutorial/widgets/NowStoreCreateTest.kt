package dev.michaellamb.tutorial.widgets

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NowStoreCreateTest {

    private fun client(status: HttpStatusCode, body: String) = HttpClient(
        MockEngine { respond(ByteReadChannel(body), status, headersOf(HttpHeaders.ContentType, "application/json")) },
    )

    @Test
    fun `create returns the persisted entry parsed from the 201 body`() = runBlocking {
        val json = """{"id":"abc","body":"Shipped it","url":"https://x","createdAt":"2026-06-28T12:00:00Z","expiresAt":1750000000}"""
        val entry = assertNotNull(NowStore(client(HttpStatusCode.Created, json), IntegrationConfig()).create("Shipped it", "https://x", "today"))
        assertEquals("abc", entry.id)
        assertEquals("Shipped it", entry.body)
        assertEquals("https://x", entry.url)
        assertEquals(Instant.parse("2026-06-28T12:00:00Z"), entry.createdAt)
        assertEquals(1750000000L, entry.expiresAt)
    }

    @Test
    fun `create returns null on a non-201 response`() = runBlocking {
        assertNull(NowStore(client(HttpStatusCode.BadRequest, """{"error":"body required"}"""), IntegrationConfig()).create("x", null, "today"))
    }

    @Test
    fun `address and service token come from the config, under the same three env names`() = runBlocking {
        val env = mapOf("NOW_STORE_URL" to "http://store.test:8787/", "CF_ACCESS_CLIENT_ID" to "id-1", "CF_ACCESS_CLIENT_SECRET" to "secret-1")
        val config = IntegrationConfig.fromEnv { env[it] }
        var seen: io.ktor.client.request.HttpRequestData? = null
        val http = HttpClient(
            MockEngine { request ->
                seen = request
                respond(ByteReadChannel("[]"), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        )
        assertEquals(emptyList(), NowStore(http, config).list())
        assertEquals("http://store.test:8787/entries", seen!!.url.toString())
        assertEquals("id-1", seen!!.headers["CF-Access-Client-Id"])
        assertEquals("secret-1", seen!!.headers["CF-Access-Client-Secret"])

        // Unset: the production address, and no token headers at all (a local store has no Access).
        val defaults = IntegrationConfig.fromEnv { null }
        assertEquals("https://now-store.michaellamb.dev", defaults.nowStoreUrl)
        NowStore(http, defaults).list()
        assertNull(seen!!.headers["CF-Access-Client-Id"])
    }
}
