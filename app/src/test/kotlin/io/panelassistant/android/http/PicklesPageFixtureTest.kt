package io.panelassistant.android.http

import java.io.File
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.setHaConnection
import org.junit.Assert.assertEquals
import org.junit.Test

/** Real guarded page documents, consumed by the tools/test browser tests that read build/test-fixtures. */
class PicklesPageFixtureTest {
    @Test fun `export localized production pages for browser failure journeys`() {
        val output = File("build/test-fixtures/pickles").apply { mkdirs() }
        val pages = listOf(
            "dashboard" to "/", "dashboard-warm" to "/", "dashboard-stale" to "/", "configure" to "/configure",
            "install" to "/install", "api" to "/api", "404" to "/missing-page",
        )
        for ((name, path) in pages) PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            when (name) {
                "dashboard" -> fixture.enableColdDashboard()
                "dashboard-warm", "dashboard-stale" -> {
                    fixture.enableWarmDashboard()
                    if (name == "dashboard-stale") {
                        val observations = PaneldServer::class.java.getDeclaredField("managementObservations").apply { isAccessible = true }
                            .get(fixture.server) as ManagementObservations
                        observations.snapCache.invalidate()
                    }
                }
                "configure" -> fixture.enableConfigurePage(false)
                "install" -> fixture.enableInstallPage()
            }
            testApplication {
                application { fixture.mount(this) }
                for (locale in listOf("en", "de", "fr", "it", "es", "zh-Hans", "nl", "pl", "uk")) {
                    val response = client.get("$path?lang=$locale") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                        header(HttpHeaders.Accept, "text/html")
                    }
                    assertEquals("$name/$locale", if (name == "404") HttpStatusCode.NotFound else HttpStatusCode.OK, response.status)
                    val html = response.bodyAsText()
                    if (name == "dashboard-stale") assertEquals(true, html.contains("data-hydrate=\"1\""))
                    File(output, "$name-$locale.html").writeText(html)
                }
            }
        }
    }

    @Test fun `export the pages and setting schema of a panel signed out of Home Assistant`() {
        val output = File("build/test-fixtures/signed-out").apply { mkdirs() }
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            fixture.config.setHaConnection("http://ha.invalid:8123", "")
            testApplication {
                application { fixture.mount(this) }
                for ((name, path) in listOf(
                    "dashboard.html" to "/?lang=en", "configure.html" to "/configure?lang=en",
                    "schema.json" to "/api/v1/config/schema",
                )) {
                    val response = client.get(path) { header(HttpHeaders.Cookie, "wiz_escape=1") }
                    assertEquals(name, HttpStatusCode.OK, response.status)
                    File(output, name).writeText(response.bodyAsText())
                }
            }
        }
    }

    @Test fun `export the Dashboard of a panel that can take pictures and of one that cannot`() {
        val output = File("build/test-fixtures/screen-picture").apply { mkdirs() }
        for (able in listOf(true, false)) for (cold in listOf(true, false)) PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            if (cold) fixture.enableColdDashboard() else fixture.enableWarmDashboard()
            fixture.useInteractive(io.panelassistant.android.control.InteractiveController(
                canSu = false,
                root = io.panelassistant.android.control.FakeRootShell(available = false, runResult = false),
                daemon = io.panelassistant.android.control.FakeDaemon(available = false),
                accessibility = object : io.panelassistant.android.platform.AccessibilityActions {
                    override fun back() = false
                    override fun recents() = false
                    override fun tap(x: Int, y: Int) = false
                    override fun canScreenshot() = able
                },
            ))
            testApplication {
                application { fixture.mount(this) }
                val name = "${if (able) "able" else "unable"}-${if (cold) "cold" else "warm"}"
                val page = client.get("/?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }
                assertEquals(name, HttpStatusCode.OK, page.status)
                File(output, "$name.html").writeText(page.bodyAsText())
                if (!cold) File(output, "$name-info.json").writeText(client.get("/api/v1/info?lang=en").bodyAsText())
            }
        }
    }
}
