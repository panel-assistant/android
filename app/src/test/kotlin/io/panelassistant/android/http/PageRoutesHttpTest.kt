package io.panelassistant.android.http

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.BuildConfig
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PageRoutesHttpTest {
    private val localEditor = !BuildConfig.ENTITY_FILTER_CENTRAL_ONLY

    @Test fun `retired profile console is no longer served by the panel`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/profiles?lang=en") {
                    header(HttpHeaders.Cookie, "wiz_escape=1")
                    header(HttpHeaders.Accept, "text/html")
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
                assertFalse(response.bodyAsText().contains("id=\"profile-runtime\""))
            }
        }
    }

    @Test fun `local UI socket cannot request the legacy embedded Profile page`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                createClient { install(WebSockets) }.webSocket("/ui", request = {
                    header(HttpHeaders.Host, "localhost")
                }) {
                    send(Frame.Text("""{"kind":"manage","command_id":"profile-page","op":"page.profiles","args":{"embed":"v=1;lang=en"}}"""))
                    val reply = withTimeout(5_000) {
                        var frame: JSONObject
                        do {
                            frame = JSONObject((incoming.receive() as Frame.Text).readText())
                        } while (frame.optString("command_id") != "profile-page")
                        frame
                    }
                    assertEquals("unknown_command", reply.optString("code"))
                    assertFalse(reply.optString("result").contains("profile-management"))
                }
            }
        }
    }

    @Test fun `a browser opening the panel's logs address gets the moved-viewer page`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/logs?lang=en") {
                    header(HttpHeaders.Cookie, "wiz_escape=1")
                    header(HttpHeaders.Accept, "text/html")
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val html = response.bodyAsText()
                assertTrue(html, html.contains(LOGS_MOVED))
                assertFalse("no Panel Assistant version has to own a named tab", html.contains("All panels, Logs"))
                assertFalse(html.contains("id=\"lg-out\""))
            }
        }
    }

    @Test fun `legacy embedded Logs page points to Panel Assistant's central Logs`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                val answer = java.util.concurrent.LinkedBlockingQueue<io.panelassistant.android.ManageReply>()
                fixture.door.manage(
                    java.util.UUID.randomUUID().toString(), "page.logs", JSONObject().put("embed", "v=1;lang=en"),
                    io.panelassistant.android.CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
                ) { answer.put(it) }
                val reply = requireNotNull(answer.poll(20, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(reply.toString(), "applied", reply.outcome)
                val html = reply.result as String
                assertTrue(html, html.contains("<p id=\"logs-management\">$LOGS_MOVED</p>"))
                assertTrue(Regex("<body[^>]*data-ui-relay").containsMatchIn(html))
                assertFalse("the pointer carries no navigation", html.contains("class=\"nav\""))
                assertFalse(html.contains("id=\"lg-out\""))
                assertFalse(html.contains("assets/logs.js"))
            }
        }
    }

    @Test fun `local UI socket cannot request the Logs page, embedded or plain`() {
        for (args in listOf("""{"embed":"v=1;lang=en"}""", """{"lang":"en"}""")) PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                createClient { install(WebSockets) }.webSocket("/ui", request = {
                    header(HttpHeaders.Host, "localhost")
                }) {
                    send(Frame.Text("""{"kind":"manage","command_id":"logs-page","op":"page.logs","args":$args}"""))
                    val reply = withTimeout(5_000) {
                        var frame: JSONObject
                        do {
                            frame = JSONObject((incoming.receive() as Frame.Text).readText())
                        } while (frame.optString("command_id") != "logs-page")
                        frame
                    }
                    assertEquals("unknown_command", reply.optString("code"))
                    assertFalse(reply.optString("result").contains("logs-management"))
                }
            }
        }
    }

    @Test fun `relayed callers get the Logs and Profiles pages only as an embedded user`() {
        val user = io.panelassistant.android.CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1")
        val cases = listOf(
            Triple("page.logs", JSONObject(), user),
            Triple("page.logs", JSONObject().put("embed", "v=1;lang=en"), io.panelassistant.android.CommandOrigin.panelAssistant()),
            Triple("page.profiles", JSONObject(), user),
            Triple("page.profiles", JSONObject().put("embed", "v=1;lang=en"), io.panelassistant.android.CommandOrigin.panelAssistant()),
        )
        for ((op, args, origin) in cases) PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                val answer = java.util.concurrent.LinkedBlockingQueue<io.panelassistant.android.ManageReply>()
                fixture.door.manage(java.util.UUID.randomUUID().toString(), op, args, origin) { answer.put(it) }
                val reply = requireNotNull(answer.poll(20, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals("$op $args", 404, reply.status)
                assertFalse(reply.result.toString().contains("logs-management"))
            }
        }
    }

    @Test fun `configure navigation does not offer a local profile tab`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableConfigurePage(proximity = false)
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/configure?lang=en") {
                    header(HttpHeaders.Cookie, "wiz_escape=1")
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val html = response.bodyAsText()
                assertTrue(html.contains("class=\"nav\""))
                assertFalse(Regex("""<a href="profiles(?:[?"#])""").containsMatchIn(html))
                assertFalse(Regex("""<a href="logs(?:[?"#])""").containsMatchIn(html))
            }
        }
    }

    @Test fun `missing browser pages show Pickles beneath production admission and retain machine errors`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.mount(this) }
                val page = client.get("/missing-page?lang=de") { header(HttpHeaders.Accept, "text/html") }
                assertEquals(HttpStatusCode.NotFound, page.status)
                assertEquals("text/html; charset=UTF-8", page.headers[HttpHeaders.ContentType])
                val html = page.bodyAsText()
                assertTrue(html.contains("Pickles ist ausgebüxt"))
                assertTrue(html.contains("<code>/missing-page</code>"))
                assertTrue(html.contains("href=\"./?lang=de\""))
                assertEquals("DENY", page.headers["X-Frame-Options"])
                assertEquals("de", page.headers[HttpHeaders.ContentLanguage])
                for (path in listOf("/api/v1/missing", "/assets/missing.js", "/missing.css")) {
                    val machine = client.get(path) { header(HttpHeaders.Accept, "text/html") }
                    assertEquals(path, HttpStatusCode.NotFound, machine.status)
                    assertFalse(path, machine.bodyAsText().contains("Pickles"))
                }
                for (accept in listOf("application/json", "*/*", "text/html;q=0")) {
                    val machine = client.get("/missing-page") { header(HttpHeaders.Accept, accept) }
                    assertEquals(HttpStatusCode.NotFound, machine.status)
                    assertFalse(machine.bodyAsText().contains("Pickles"))
                }
                val write = client.post("/missing-page") { header(HttpHeaders.Accept, "text/html") }
                assertEquals(HttpStatusCode.NotFound, write.status)
                assertFalse(write.bodyAsText().contains("Pickles"))
                val refused = client.get("/missing-page") {
                    header(HttpHeaders.Accept, "text/html")
                    header(HttpHeaders.Host, "elsewhere.example")
                }
                assertEquals(HttpStatusCode.Forbidden, refused.status)
                assertTrue(refused.bodyAsText(), refused.bodyAsText().contains("use the panel’s IP address"))
                assertFalse(refused.bodyAsText().contains("Pickles"))
                val refusedMachine = client.get("/missing-page") { header(HttpHeaders.Host, "elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, refusedMachine.status)
                assertEquals("host not allowed\n", refusedMachine.bodyAsText())
                val crossSite = client.post("/missing-page") {
                    header(HttpHeaders.Accept, "text/html")
                    header(HttpHeaders.Origin, "http://elsewhere.example")
                }
                assertEquals(HttpStatusCode.Forbidden, crossSite.status)
                assertEquals("cross-origin refused\n", crossSite.bodyAsText())
                val svg = client.get("/assets/pickles.svg")
                assertEquals(HttpStatusCode.OK, svg.status)
                assertEquals("image/svg+xml", svg.headers[HttpHeaders.ContentType]?.substringBefore(';'))
            }
        }
    }

    @Test fun `API specification is JSON at the canonical route and retains root admission`() {
        PaneldServerHttpFixture().use { fixture ->
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/openapi.json")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("application/json", response.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertEquals("nosniff", response.headers["X-Content-Type-Options"])
                val spec = org.json.JSONObject(response.bodyAsText())
                assertEquals("3.0.3", spec.getString("openapi"))
                assertEquals("ha-paneld", spec.getJSONObject("info").getString("title"))
                assertTrue(spec.getJSONObject("paths").has("/api/v1/info"))
                val refused = client.get("/api/v1/openapi.json") { header(HttpHeaders.Host, "elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, refused.status)
                assertEquals("host not allowed\n", refused.bodyAsText())
            }
        }
    }

    @Test fun `dashboard hydration retains localized JSON and root response guards`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            testApplication {
                application { fixture.mount(this) }
                val response = client.get("/api/v1/info?lang=zh-Hans")
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("application/json", response.headers[HttpHeaders.ContentType]?.substringBefore(';'))
                assertTrue(response.headers.getAll(HttpHeaders.Vary).orEmpty().joinToString().contains("Accept-Language"))
                assertTrue(response.headers[HttpHeaders.ContentLanguage].orEmpty().contains("zh-Hans"))
                assertEquals("nosniff", response.headers["X-Content-Type-Options"])
                val payload = org.json.JSONObject(response.bodyAsText())
                assertEquals(io.panelassistant.android.BuildConfig.VERSION_CODE, payload.getInt("versionCode"))
                assertTrue(payload.getJSONObject("cards").getString("infotbl").contains("Warm &lt;panel&gt;"))
                assertTrue(payload.getJSONObject("cards").getString("livetbl").contains("50% (128)"))
                val refused = client.get("/api/v1/info") { header(HttpHeaders.Host, "elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, refused.status)
                assertEquals("host not allowed\n", refused.bodyAsText())
            }
        }
    }

    @Test fun `configure keeps proximity mounts conditional and root guards active`() {
        for (proximity in listOf(false, true)) {
            PaneldServerHttpFixture().use { fixture ->
                fixture.enablePages()
                fixture.enableConfigurePage(proximity)
                testApplication {
                    application { fixture.server.mount(this) }
                    val response = client.get("/configure?lang=en") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                    }
                    assertEquals(HttpStatusCode.OK, response.status)
                    val html = response.bodyAsText()
                    assertTrue(html.contains("id=\"cfg-groups\""))
                    assertTrue(html.contains("id=\"cfg-msg\""))
                    val scripts = Regex("""<script src="assets/(configure[^"]*\.js)"></script>""").findAll(html)
                        .map { it.groupValues[1] }.toList()
                    assertEquals(listOf(
                        "configure-state.js", "configure-view.js", "configure-help.js", "configure-controls.js",
                        "configure-brightness.js", "configure-auto-sleep.js", "configure-cards.js", "configure-render.js", "configure-voice-tuning.js",
                        "configure.js",
                    ), scripts)
                    assertEquals(proximity, html.contains("id=\"proximity-learning-mount\""))
                    assertEquals(proximity, html.contains("src=\"assets/proximity-learning.js\""))
                    val refused = client.get("/configure") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                        header(HttpHeaders.Host, "elsewhere.example")
                    }
                    assertEquals(HttpStatusCode.Forbidden, refused.status)
                }
            }
        }
    }

    @Test fun `entity learning renders all three tables only for enabled builtin dashboard`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.server.mount(this) }
                suspend fun entities() = client.get("/entities?lang=en") {
                    header(HttpHeaders.Cookie, "wiz_escape=1")
                }
                val disabled = entities()
                val editorStatus = if (localEditor) HttpStatusCode.OK else HttpStatusCode.Gone
                assertEquals(editorStatus, disabled.status)
                if (!localEditor) assertEquals("gone", JSONObject(disabled.bodyAsText()).getString("error"))
                assertFalse(disabled.bodyAsText().contains("id=\"entity-status\""))
                fixture.enableEntityPage()
                val enabled = entities()
                assertEquals(editorStatus, enabled.status)
                val html = enabled.bodyAsText()
                if (!localEditor) assertEquals("gone", JSONObject(html).getString("error"))
                assertEquals(localEditor, html.contains("id=\"entity-status\""))
                for (table in listOf("current", "suggested", "review")) {
                    assertEquals(localEditor, html.contains("data-table=\"$table\""))
                }
                for (rule in listOf("static", "runtime")) {
                    assertEquals(localEditor, html.contains("id=\"entity-auto-$rule\" disabled"))
                }
                assertEquals(localEditor, html.contains("src=\"assets/entities.js\""))
            }
        }
    }

    @Test fun `every page keeps keyboard focus across its redraws`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            fixture.enableConfigurePage()
            fixture.enableInstallPage()
            fixture.enableEntityPage()
            testApplication {
                application { fixture.server.mount(this) }
                for (path in listOf("", "configure", "install", "entities", "setup")) {
                    val html = client.get("/$path?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }.bodyAsText()
                    val copies = if (path == "entities" && !localEditor) 0 else 1
                    assertEquals("/$path focus scripts", copies, html.split("<script src=\"assets/keep-focus.js\"></script>").size - 1)
                }
                assertTrue(client.get("/assets/keep-focus.js").bodyAsText().contains("KeepFocus"))
            }
        }
    }

    @Test fun `every page with a masonry card wall loads the column alignment once before its own scripts`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            fixture.enableWarmDashboard()
            fixture.enableConfigurePage()
            fixture.enableInstallPage()
            fixture.enableEntityPage()
            testApplication {
                application { fixture.server.mount(this) }
                val tag = "<script src=\"assets/card-column-alignment.js\"></script>"
                val walls = Regex("class=\"cards[\" ]")
                val masonry = mutableListOf<String>()
                for (path in listOf("", "configure", "install", "entities", "setup", "profiles", "logs")) {
                    val html = client.get("/$path?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }.bodyAsText()
                    if (!walls.containsMatchIn(html)) continue
                    masonry += path
                    assertEquals("/$path loads the alignment once", 1, html.split(tag).size - 1)
                    val firstPageScript = Regex("<script src=\"(?:info\\.js|assets/(?:configure|install|entities)[^\"]*)\"").find(html)
                    if (firstPageScript != null) assertTrue("/$path loads it before its page scripts", html.indexOf(tag) < firstPageScript.range.first)
                }
                val expected = listOf("", "configure", "install") + if (localEditor) listOf("entities") else emptyList()
                assertEquals(expected, masonry)
            }
        }
    }

    @Test fun `simple pages render localized shell and bodies through guarded production mount`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.enablePages()
            testApplication {
                application { fixture.server.mount(this) }
                for ((path, marker) in listOf(
                    "setup" to "id=\"wiz-step\"",
                    "entities" to "entities.disabled.title",
                )) {
                    val response = client.get("/$path?lang=zh-Hans") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                    }
                    val refused = client.get("/$path") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                        header(HttpHeaders.Host, "elsewhere.example")
                    }
                    assertEquals(HttpStatusCode.Forbidden, refused.status)
                    assertEquals("host not allowed\n", refused.bodyAsText())
                    if (path == "entities" && !localEditor) {
                        assertEquals(HttpStatusCode.Gone, response.status)
                        assertEquals("DENY", response.headers["X-Frame-Options"])
                        assertEquals("gone", JSONObject(response.bodyAsText()).getString("error"))
                        continue
                    }
                    assertEquals(path, HttpStatusCode.OK, response.status)
                    assertEquals("text/html; charset=UTF-8", response.headers[HttpHeaders.ContentType])
                    val html = response.bodyAsText()
                    assertTrue(path, html.contains("<html lang=\"zh-Hans\""))
                    assertTrue(path, html.contains("Contract &lt;panel&gt;"))
                    assertTrue(path, html.contains("href=\"configure?lang=zh-Hans\""))
                    assertTrue(path, html.contains(marker))
                    if (path == "setup") {
                        val bridge = html.substringAfter("<script id=\"ha-i18n\" type=\"application/json\">")
                            .substringBefore("</script>")
                        val strings = org.json.JSONObject(bridge).getJSONObject("strings")
                        assertTrue(strings.getString("configure.area.unavailable").contains("Panel Assistant"))
                    }
                    // The header carries the brand lock-up: the name drawn inline from the brand asset set, and the build.
                    val brand = html.substringAfter("<span class=\"brand\">").substringBefore("</h1>")
                    assertTrue(path, brand.startsWith("<svg class=\"brand-name\"") && "<path" in brand && "<!--" !in brand)
                    assertTrue(path, brand.contains(">${io.panelassistant.android.appVersion()}</small>"))
                    assertEquals("DENY", response.headers["X-Frame-Options"])
                    assertTrue(response.headers.getAll(HttpHeaders.Vary).orEmpty().joinToString().contains("Accept-Language"))
                }
                val setup = client.get("/setup?lang=en").bodyAsText()
                assertTrue(setup.contains("href=\"configure?lang=en\""))
                assertTrue(setup.contains("wiz_escape=1;path=/;max-age=3600"))
                val api = client.get("/api?lang=zh-Hans") {
                    header(HttpHeaders.Cookie, "wiz_escape=1")
                }
                assertEquals(HttpStatusCode.OK, api.status)
                assertTrue(api.bodyAsText().contains("Contract &lt;panel&gt;"))
                assertFalse(api.bodyAsText().contains("__API_I18N_PAYLOAD__"))
                // The API explorer shares the shell's stylesheet and header lock-up.
                // Source-text reason: the shipped name.svg is the expected header payload, not an implementation pin.
                assertTrue(api.bodyAsText().contains("""<link rel="stylesheet" href="info.css">"""))
                assertTrue(api.bodyAsText().contains("""<h1>${brandLockup { File("src/main/assets", it).readText() }} <small>"""))
                val refusedApi = client.get("/api") {
                    header(HttpHeaders.Cookie, "wiz_escape=1")
                    header(HttpHeaders.Host, "elsewhere.example")
                }
                assertEquals(HttpStatusCode.Forbidden, refusedApi.status)
            }
        }
    }

    private companion object {
        const val LOGS_MOVED = "The live log viewer moved to Panel Assistant: update Panel Assistant to its latest version to read the logs of this panel there. Without a Panel Assistant connection, a computer with ADB access to this panel can read its full log with adb logcat, and while the panel's REST API is on, its Dashboard page can send its recent log lines to the developer for support."
    }
}
