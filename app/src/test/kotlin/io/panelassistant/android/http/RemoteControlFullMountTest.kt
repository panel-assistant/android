package io.panelassistant.android.http

import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.security.LocalApprovalBroker
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeDreamAccessibility
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SystemEnv
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RemoteControlFullMountTest {
    private companion object { const val OWN = "io.github.maxlyth.hapaneld" }
    private var stopping = true

    @Test fun `credentialed reboot returns a reason before approval or privileged execution`() {
        for (legacyMode in listOf(false, true)) {
            PaneldServerHttpFixture().use { fixture ->
                val power = FakeScreenPower(deviceSecure = true)
                val daemon = FakeDaemon(replies = mapOf("REBOOT AWAIT" to "OK"))
                val root = FakeRootShell()
                val notices = mutableListOf<String>()
                val owner = RemoteControlRoutes(
                    fixture.config, InteractiveController(canSu = false),
                    SystemController(FakeSystemEnv(), root, daemon,
                        beforeReboot = { notices += "reboot" }, isDeviceSecure = power::isDeviceSecure),
                    stepVolume = {}, stopping = { false }, cacheScreenshot = { null },
                )
                field(fixture.server, "remoteControlRoutes", owner)
                if (legacyMode) fixture.config.edit { putBoolean("device_local_hardened_security", true) }
                LocalApprovalBroker.instance.clear()
                try {
                    testApplication {
                        application { fixture.mount(this) }
                        val response = client.submitForm("/api/v1/action", Parameters.build { append("a", "reboot") })
                        assertEquals(HttpStatusCode.Conflict, response.status)
                        val body = JSONObject(response.bodyAsText())
                        assertEquals("device-credential", body.getString("error"))
                        assertTrue(body.getString("message").contains("screen-lock credential"))
                        assertTrue(notices.isEmpty())
                        assertTrue(daemon.sent.isEmpty())
                        assertTrue(root.ran.isEmpty())
                        assertTrue(LocalApprovalBroker.instance.pending().isEmpty())
                    }
                } finally {
                    owner.closeAndJoin(1_000)
                    LocalApprovalBroker.instance.clear()
                }
            }
        }
    }

    @Test fun `REST opt-in lets an unsecured panel reboot from LAN on the first request`() {
        PaneldServerHttpFixture().use { fixture ->
            val lanPeer = "192.168.50.20"
            val rebooted = CountDownLatch(1)
            val daemon = FakeDaemon(replies = mapOf("REBOOT AWAIT" to "OK")) {
                if (it == "REBOOT AWAIT") rebooted.countDown()
            }
            val owner = RemoteControlRoutes(
                fixture.config, InteractiveController(canSu = false),
                SystemController(FakeSystemEnv(), FakeRootShell(), daemon, isDeviceSecure = { false }),
                stepVolume = {}, stopping = { false }, cacheScreenshot = { null },
            )
            field(fixture.server, "remoteControlRoutes", owner)
            fixture.config.edit { putBoolean("device_local_hardened_security", true) }
            activateManagedRestPolicy(fixture.config)
            assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            val broker = LocalApprovalBroker.instance
            val before = broker.pending().map { it.id }.toSet()
            try {
                testApplication {
                    application {
                        intercept(ApplicationCallPipeline.Setup) {
                            context.mutableOriginConnectionPoint.remoteAddress = lanPeer
                        }
                        fixture.server.mount(this) { lanPeer }
                    }
                    val response = client.submitForm("/api/v1/action", Parameters.build { append("a", "reboot") })
                    assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
                    assertEquals("accepted\n", response.bodyAsText())
                    assertTrue(rebooted.await(10, TimeUnit.SECONDS))
                    assertEquals(1, daemon.sent.count { it == "REBOOT AWAIT" })
                    assertEquals(before, broker.pending().map { it.id }.toSet())
                }
            } finally {
                owner.closeAndJoin(1_000)
                broker.pending().filter { it.id !in before }.forEach { broker.deny(it.id) }
            }
        }
    }

    @Test fun `Visit controls waiting in the worker lose authority across REST off and back on`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            activateManagedRestPolicy(config)
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(config.commitRaw(restApi, "true"))
            val workerStarted = CountDownLatch(1)
            val releaseWorker = CountDownLatch(1)
            val workerDrained = CountDownLatch(1)
            val effects = mutableListOf<String>()
            val accessibility = object : AccessibilityActions {
                override fun back() = false
                override fun recents() = false
                override fun tap(x: Int, y: Int): Boolean {
                    effects += "tap $x $y"
                    return true
                }
            }
            val owner = RemoteControlRoutes(
                config, InteractiveController(canSu = false, accessibility = accessibility),
                SystemController(FakeSystemEnv(), FakeRootShell(onRun = { effects += it }), FakeDaemon(),
                    isDeviceSecure = { false }),
                stepVolume = { up ->
                    if (up) {
                        workerStarted.countDown()
                        check(releaseWorker.await(10, TimeUnit.SECONDS))
                    } else {
                        workerDrained.countDown()
                    }
                },
                stopping = { false }, cacheScreenshot = { null },
            )
            field(fixture.server, "remoteControlRoutes", owner)
            try {
                testApplication {
                    application { fixture.server.mount(this) { "192.0.2.10" } }
                    createClient { install(WebSockets) }.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                        suspend fun accepted(id: String, op: String, args: JSONObject = JSONObject()) {
                            send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", id)
                                .put("op", op).put("args", args).toString()))
                            val reply = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                            assertEquals(id, reply.getString("command_id"))
                            assertEquals("applied", reply.getString("outcome"), reply.toString())
                        }
                        accepted("hold", "action", JSONObject().put("a", "volup"))
                        assertTrue(workerStarted.await(5, TimeUnit.SECONDS))
                        accepted("old-tap", "input", JSONObject().put("x", 10).put("y", 20))
                        accepted("old-dashboard", "action.dashboard")
                        assertTrue(config.commitRaw(restApi, "false"))
                        assertTrue(config.commitRaw(restApi, "true"))
                        accepted("fresh", "action", JSONObject().put("a", "voldn"))
                        releaseWorker.countDown()
                        assertTrue(workerDrained.await(5, TimeUnit.SECONDS))
                        assertEquals(emptyList(), effects)
                    }
                }
            } finally {
                releaseWorker.countDown()
                owner.closeAndJoin(1_000)
            }
        }
    }

    @Test fun `Visit tap capture refuses the frame and skips capture when REST is revoked during the tap`() {
        PaneldServerHttpFixture().use { fixture ->
            val config = fixture.config
            activateManagedRestPolicy(config)
            val restApi = requireNotNull(SettingsRegistry.spec("rest_api"))
            assertTrue(config.commitRaw(restApi, "true"))
            val tapStarted = CountDownLatch(1)
            val releaseTap = CountDownLatch(1)
            val screenshotCount = AtomicInteger()
            val cacheCount = AtomicInteger()
            val accessibility = object : AccessibilityActions {
                override fun back() = false
                override fun recents() = false
                override fun tap(x: Int, y: Int): Boolean {
                    tapStarted.countDown()
                    return releaseTap.await(10, TimeUnit.SECONDS)
                }
                override fun canScreenshot() = true
                override fun screenshot(timeoutMs: Long): ByteArray {
                    screenshotCount.incrementAndGet()
                    return byteArrayOf(1, 2, 3)
                }
            }
            val owner = RemoteControlRoutes(
                config, InteractiveController(canSu = false, daemon = FakeDaemon(available = false), accessibility = accessibility),
                SystemController(FakeSystemEnv(), isDeviceSecure = { false }),
                stepVolume = {}, stopping = { false }, cacheScreenshot = { cacheCount.incrementAndGet(); null },
            )
            field(fixture.server, "remoteControlRoutes", owner)
            try {
                testApplication {
                    application { fixture.server.mount(this) { "192.0.2.10" } }
                    createClient { install(WebSockets) }.webSocket("/ui", request = { header(HttpHeaders.Host, "localhost") }) {
                        send(Frame.Text(JSONObject().put("kind", "manage").put("command_id", "revoked-capture")
                            .put("op", "input").put("args", JSONObject().put("x", 10).put("y", 20).put("capture", "1"))
                            .toString()))
                        assertTrue(tapStarted.await(5, TimeUnit.SECONDS))
                        assertTrue(config.commitRaw(restApi, "false"))
                        assertTrue(config.commitRaw(restApi, "true"))
                        releaseTap.countDown()
                        val reply = withTimeout(5_000) { JSONObject((incoming.receive() as Frame.Text).readText()) }
                        assertEquals("revoked-capture", reply.getString("command_id"))
                        assertEquals(0, screenshotCount.get())
                        assertEquals(0, cacheCount.get())
                        assertEquals(403, reply.optInt("status"), reply.toString())
                        assertEquals("rest_api_off", reply.getJSONObject("result").getString("error"))
                    }
                }
            } finally {
                releaseTap.countDown()
                owner.closeAndJoin(1_000)
            }
        }
    }

    @Test fun `full mount validates remote input and actions behind root guards and bounded readers`() {
        PaneldServerHttpFixture().use { fixture ->
            closedControls(fixture)
            testApplication {
                application { fixture.mount(this) }
                suspend fun form(path: String, body: String) = client.post("/api/v1/$path") {
                    header(HttpHeaders.ContentType, ContentType.Application.FormUrlEncoded.toString())
                    setBody(body)
                }
                val coordinates = form("input", "x=NaN&y=2")
                assertEquals(HttpStatusCode.BadRequest, coordinates.status)
                assertEquals("bad-coords\n", coordinates.bodyAsText())
                val capture = form("input", "x=1&y=2&capture=nonsense")
                assertEquals(HttpStatusCode.BadRequest, capture.status)
                assertEquals("bad-capture\n", capture.bodyAsText())
                val action = form("action", "a=arbitrary-command")
                assertEquals(HttpStatusCode.BadRequest, action.status)
                assertEquals("bad-action\n", action.bodyAsText())
                val origin = client.post("/api/v1/input") { header(HttpHeaders.Origin, "http://elsewhere.example") }
                assertEquals(HttpStatusCode.Forbidden, origin.status)
                assertEquals("cross-origin refused\n", origin.bodyAsText())
                val oversized = form("input", "x=" + "1".repeat(PaneldServer.MAX_SMALL_FORM_POST_BODY_BYTES.toInt()))
                assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
                assertEquals("request too large\n", oversized.bodyAsText())
            }
        }
    }

    @Test fun `full mount distinguishes a stopped control plane from a busy live queue`() {
        PaneldServerHttpFixture().use { fixture ->
            closedControls(fixture)
            testApplication {
                application { fixture.mount(this) }
                suspend fun back() = client.submitForm("/api/v1/action", Parameters.build { append("a", "back") })
                val stopped = back()
                assertEquals(HttpStatusCode.ServiceUnavailable, stopped.status)
                assertEquals("control queue busy\n", stopped.bodyAsText())
                stopping = false
                val busy = back()
                assertEquals(HttpStatusCode.Conflict, busy.status)
                assertEquals("control queue busy\n", busy.bodyAsText())
            }
        }
    }

    @Test fun `dashboard and reload actions end a running screensaver before starting the dashboard`() {
        for (action in listOf("dashboard", "reload")) {
            val events = dreamPanelAction(action, dreaming = true)
            assertEquals(listOf("back", "am start -n $OWN/io.panelassistant.android.DashboardActivity"), events, action)
        }
    }

    @Test fun `dashboard action without a screensaver sends no Back`() {
        assertEquals(listOf("am start -n $OWN/io.panelassistant.android.DashboardActivity"),
            dreamPanelAction("dashboard", dreaming = false))
    }

    /** POST [action] through the production mount on a panel with a dream in front or not, and return
     *  the Back presses and root commands in the order they happened. */
    private fun dreamPanelAction(action: String, dreaming: Boolean): List<String> {
        BuiltinDashboard.clearRendererLatch()
        val accessibility = FakeDreamAccessibility(dreaming)
        val events = accessibility.events
        PaneldServerHttpFixture().use { fixture ->
            val owner = RemoteControlRoutes(
                fixture.config, InteractiveController(canSu = false, accessibility = accessibility),
                SystemController(FakeSystemEnv(), FakeRootShell(onRun = { events += it }), FakeDaemon(),
                    accessibility = accessibility),
                stepVolume = {}, stopping = { false }, cacheScreenshot = { null },
            )
            field(fixture.server, "remoteControlRoutes", owner)
            try {
                testApplication {
                    application { fixture.mount(this) }
                    val response = client.submitForm("/api/v1/action", Parameters.build { append("a", action) })
                    assertEquals(HttpStatusCode.Accepted, response.status)
                }
                val deadline = System.currentTimeMillis() + 5_000
                while (events.none { it.startsWith("am start") } && System.currentTimeMillis() < deadline) Thread.sleep(10)
            } finally {
                owner.closeAndJoin(1_000)
                BuiltinDashboard.consumeSupersededReload()
            }
        }
        return events.toList()
    }

    private fun closedControls(fixture: PaneldServerHttpFixture) {
        val owner = RemoteControlRoutes(
            config = fixture.config,
            interactive = InteractiveController(canSu = false),
            system = SystemController(object : SystemEnv {
                override val ownPackage = "io.github.maxlyth.hapaneld"
                override fun isInstalled(pkg: String) = false
                override fun launchComponent(pkg: String): String? = null
                override fun homeActivities(): List<ActivityRef> = emptyList()
                override fun defaultHome(): ActivityRef? = null
                override fun directStart(component: String) = error("Closed control owner")
            }, isDeviceSecure = { false }),
            stepVolume = { error("Closed control owner") },
            stopping = { stopping },
            cacheScreenshot = { error("Closed control owner") },
        )
        check(owner.closeAndJoin(1_000))
        field(fixture.server, "remoteControlRoutes", owner)
    }

    private fun field(server: PaneldServer, name: String, value: Any) {
        PaneldServer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(server, value)
    }
}
