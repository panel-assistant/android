package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.appVersion
import io.panelassistant.android.util.localIpv4
import io.panelassistant.android.util.localIpv6
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every page the sidebar's embed link loads, asked for the way Panel Assistant asks: a `page.<name>` over the panel's session. */
class SidebarPageHttpTest {
    private val pages = mapOf(
        "info" to "/", "configure" to "/configure", "setup" to "/setup",
        "install" to "/install", "entities" to "/entities",
    )

    private fun relay(fixture: PaneldServerHttpFixture, op: String, args: JSONObject): io.panelassistant.android.ManageReply {
        val answer = java.util.concurrent.LinkedBlockingQueue<io.panelassistant.android.ManageReply>()
        fixture.door.manage(
            java.util.UUID.randomUUID().toString(), op, args,
            io.panelassistant.android.CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
        ) { answer.put(it) }
        val reply = requireNotNull(answer.poll(20, java.util.concurrent.TimeUnit.SECONDS)) { op }
        assertEquals("$op: $reply", "applied", reply.outcome)
        return reply
    }

    private fun relayedPages(fixture: PaneldServerHttpFixture): Map<String, String> =
        pages.keys.associateWith { relay(fixture, "page.$it", JSONObject().put("embed", "v=1;lang=en")).result as String }

    private fun bodyTag(html: String): MatchResult = requireNotNull(Regex("<body[^>]*>").find(html)) { html }

    /** Panel Assistant reads the build from the body tag to choose its script bundle; everything else is checked. */
    private fun withoutBodyBuild(html: String): String {
        val body = bodyTag(html)
        assertTrue("the body tag still carries the build Panel Assistant reads", body.value.contains(" data-build=\""))
        return html.replaceRange(body.range, body.value.replace(Regex(" data-build=\"[^\"]*\""), ""))
    }

    @Test fun `pages served for the sidebar's embed link carry no panel identity build address or panel state`() {
        PaneldServerHttpFixture().use { fixture ->
            fixture.values["device_local_hardened_security"] = true
            fixture.enablePages()
            fixture.enableWarmDashboard()
            fixture.enableEntityPage()
            fixture.config.setRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Sentinel <panel>")
            val present = io.panelassistant.android.camera.CameraPresentation.absent().copy(state = io.panelassistant.android.camera.CameraState.DISABLED)
            fun panelState(on: Boolean) {
                fixture.profileLinks = if (on) listOf(io.panelassistant.android.device.profile.ProfileLink("Sentinel sheet", "https://sentinel-profile.example/sheet")) else emptyList()
                fixture.useCamera(if (!on) io.panelassistant.android.camera.AbsentCameraSurface else object : io.panelassistant.android.camera.CameraSurface {
                    override fun presentation() = present
                    override fun snapshot(requested: io.panelassistant.android.camera.CameraResolution?) = error("Unexpected snapshot")
                })
            }
            panelState(on = true)
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                client.get("/api/v1/info?lang=en")
                // Configure advertises IPv6 when this host has no usable IPv4 address.
                val address = requireNotNull(localIpv4() ?: localIpv6())
                val lan = pages.mapValues { (_, path) -> client.get("$path?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }.bodyAsText() }
                val identity = listOf("Sentinel", fixture.config.panelId, appVersion(), Config.VERSION, address)
                val dashboardState = listOf("sentinel-profile.example", "id=\"camtbl\"")
                // Each value is in a LAN page, so its absence below is a finding. The warm LAN Dashboard leaves out a
                // profile card with no rows, so the profile note is shown present by the relayed read at the end.
                (identity + "id=\"camtbl\"").forEach { value -> assertTrue("a LAN page carries $value", lan.values.any { it.contains(value) }) }
                lan.forEach { (page, html) ->
                    assertFalse("direct $page contains retired mode markup", html.contains("data-hardened"))
                    assertTrue("direct $page uses the local UI socket", bodyTag(html).value.contains(" data-ui-socket=\"ui\""))
                }

                val on = relayedPages(fixture).mapValues { (_, html) -> withoutBodyBuild(html) }
                on.forEach { (page, html) ->
                    assertFalse("page.$page offers the old Profile tab", html.contains("href=\"profiles?"))
                    identity.forEach { value -> assertFalse("page.$page names $value", html.contains(value)) }
                    dashboardState.forEach { value -> assertFalse("page.$page carries $value", html.contains(value)) }
                    assertFalse("page.$page contains retired mode markup", html.contains("data-hardened"))
                    // Shared scripts mention both transports. The body selects the transport for this page.
                    val body = bodyTag(html).value
                    assertTrue("page.$page uses the sidebar relay", body.contains(" data-ui-relay"))
                    assertFalse("page.$page selects the direct UI socket", body.contains(" data-ui-socket"))
                }
                panelState(on = false)
                val off = relayedPages(fixture).mapValues { (_, html) -> withoutBodyBuild(html) }
                (pages.keys - "install").forEach { page ->
                    assertEquals("page.$page is the same document whatever the panel's camera and profile", off.getValue(page), on.getValue(page))
                }

                // What the pages need still arrives over the administrator's connection.
                panelState(on = true)
                val info = JSONObject(relay(fixture, "info", JSONObject().put("lang", "en")).result.toString())
                assertFalse(info.has("hardened"))
                assertTrue(info.getString("camera").contains("id=\"camtbl\""))
                assertTrue(info.getString("profileNote").contains("https://sentinel-profile.example/sheet"))
                // install.js names a download from the panel's own name, which it asks for at download time.
                val values = JSONObject(relay(fixture, "config.values", JSONObject()).result.toString())
                assertEquals("Sentinel <panel>", values.getJSONObject("settings").getString("friendly_name"))
            }
        }
    }
}
