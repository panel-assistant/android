package io.panelassistant.android.http

import io.panelassistant.android.i18n.CatalogueLoader
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.testing.testApplication
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PaneldRootRoutesTest {
    // Source-text reason: bundled locale data is runtime input, not a source-shape assertion.
    private val catalogue = CatalogueLoader { java.io.File("src/main/assets", it).readText() }

    @Test fun `production root admits local reads and keeps shared write and host guards`() = testApplication {
        application {
            paneldRoot(
                allowedHosts = { emptySet() },
                setupNeedsUser = { false },
                setupRedirectLocation = { "/setup" },
                requestStrings = { catalogue.strings("en") },
            ) {
                get("/api/v1/probe") { call.respondText("read-ok") }
                post("/api/v1/probe") { call.respondText("write-ok") }
            }
        }

        val read = client.get("/api/v1/probe")
        assertEquals(HttpStatusCode.OK, read.status)
        assertEquals("read-ok", read.bodyAsText())
        assertEquals("nosniff", read.headers["X-Content-Type-Options"])
        assertEquals("DENY", read.headers["X-Frame-Options"])

        val automationPost = client.post("/api/v1/probe")
        assertEquals(HttpStatusCode.OK, automationPost.status)
        assertEquals("write-ok", automationPost.bodyAsText())

        val crossOrigin = client.post("/api/v1/probe") {
            header(HttpHeaders.Origin, "http://elsewhere.example")
        }
        assertEquals(HttpStatusCode.Forbidden, crossOrigin.status)
        assertEquals("cross-origin refused\n", crossOrigin.bodyAsText())

        val reboundHost = client.get("/api/v1/probe") {
            header(HttpHeaders.Host, "elsewhere.example")
        }
        assertEquals(HttpStatusCode.Forbidden, reboundHost.status)
        assertEquals("host not allowed\n", reboundHost.bodyAsText())
        val reboundPage = client.get("/") {
            header(HttpHeaders.Host, "elsewhere.example")
            header(HttpHeaders.Accept, "text/html,application/xhtml+xml")
        }
        assertEquals(HttpStatusCode.Forbidden, reboundPage.status)
        assertTrue(esc(catalogue.strings("en").get("shell.host_not_allowed")) in reboundPage.bodyAsText())

        val oauthRejection = client.get(HA_OAUTH_CALLBACK_PATH) {
            header(HttpHeaders.Host, "elsewhere.example")
        }
        assertEquals(HttpStatusCode.Forbidden, oauthRejection.status)
        assertNotNull(oauthRejection.headers[HttpHeaders.CacheControl])
    }

    @Test fun `a managed panel's Entities bookmark opens a page and keeps the JSON answer for other callers`() = testApplication {
        val strings = CatalogueLoader { File("src/main/assets", it).readText() }.strings("en")
        application {
            paneldRoot({ emptySet() }, { false }, { "/setup" }, localEntityEditsBlocked = { true }, requestStrings = { strings }) {}
        }

        val browser = client.get("/entities") { header(HttpHeaders.Accept, "text/html,*/*;q=0.8") }
        assertEquals(HttpStatusCode.Gone, browser.status)
        assertTrue(browser.bodyAsText().contains(strings.get("shell.pickles.back")))
        val other = client.get("/entities")
        assertEquals(HttpStatusCode.Gone, other.status)
        assertEquals(StubEndpoints.GONE_BODY, other.bodyAsText())
    }
}
