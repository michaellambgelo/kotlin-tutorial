package dev.michaellamb.tutorial.health

import dev.michaellamb.tutorial.module
import dev.michaellamb.tutorial.plugins.configureSerialization
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HealthRoutesTest {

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

    @Test
    fun `the real application is ready when both databases answer`() = testApplication {
        application { module() }
        val response = client.get("/ready")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue(""""notesDb":"ok"""" in body.replace(" ", ""), body)
        assertTrue(""""projectsDb":"ok"""" in body.replace(" ", ""), body)
    }

    @Test
    fun `not ready names the failing check, and health stays ok`() = testApplication {
        application {
            configureSerialization()
            routing { healthRoutes(Readiness(mapOf("notesDb" to { true }, "projectsDb" to { error("disk gone") }))) }
        }
        val response = client.get("/ready")
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        val body = response.bodyAsText().replace(" ", "")
        assertTrue(""""notesDb":"ok"""" in body, body)
        assertTrue(""""projectsDb":"failing"""" in body, body)
        assertFalse("disk gone" in body, "the reason stays in the log, not the response")

        assertEquals(HttpStatusCode.OK, client.get("/health").status)
    }

    @Test
    fun `metrics answers the address Alloy scrapes`() = testApplication {
        application { module() }
        client.get("/health")
        val scrape = client.get("/metrics") { header(HttpHeaders.Host, "127.0.0.1:8080") }
        assertEquals(HttpStatusCode.OK, scrape.status)
        assertTrue("ktor_http_server_requests_seconds_count" in scrape.bodyAsText())
        assertEquals(HttpStatusCode.OK, client.get("/metrics") { header(HttpHeaders.Host, "192.168.1.140:8080") }.status)
    }

    @Test
    fun `metrics is not found under either public hostname`() = testApplication {
        application { module() }
        for (host in listOf("kotlin-tutorial.michaellamb.dev", "admin.michaellamb.dev", "node5.lan:8080", "8.8.8.8")) {
            val response = client.get("/metrics") { header(HttpHeaders.Host, host) }
            assertEquals(HttpStatusCode.NotFound, response.status, host)
            assertFalse("jvm_" in response.bodyAsText(), host)
        }
    }

    @Test
    fun `only loopback and private IPv4 addresses count as the LAN`() {
        for (host in listOf("localhost", "127.0.0.1", "10.1.2.3", "192.168.1.140", "172.17.0.1", "172.31.255.255")) assertTrue(isLanAddress(host), host)
        for (host in listOf("", "8.8.8.8", "172.32.0.1", "192.169.1.1", "1.2.3", "256.1.1.1", "node5", "0x7f.0.0.1", "127.0.0.0001")) assertFalse(isLanAddress(host), host)
    }
}
