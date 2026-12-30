package io.panelassistant.android.http

import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.DashboardSnapshotCapture
import io.panelassistant.android.platform.RootShell
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.testing.testApplication
import io.ktor.server.routing.routing
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.async
import org.junit.Test

class ScreenshotRoutesHttpTest {
    @Test fun `live capture is cached by content and remains available after capture failure`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val captures = AtomicInteger()
        var available = true
        val root = object : RootShell by FakeRootShell(available = false, runResult = false) {
            override fun runBytesBounded(cmd: String, maxBytes: Long): ByteArray? {
                assertEquals("screencap -p", cmd)
                assertEquals(32L * 1024 * 1024, maxBytes)
                captures.incrementAndGet()
                return if (available) png else null
            }
        }
        PaneldServerHttpFixture().use { fixture ->
            fixture.useInteractive(InteractiveController(
                canSu = true,
                root = root,
                daemon = FakeDaemon(available = false),
                accessibility = object : AccessibilityActions {
                    override fun back() = false
                    override fun recents() = false
                    override fun tap(x: Int, y: Int) = false
                },
            ))
            testApplication {
                application { fixture.mount(this) }
                val live = client.get("/api/v1/screenshot.png")
                assertEquals(HttpStatusCode.OK, live.status)
                assertEquals("image/png", live.headers[HttpHeaders.ContentType])
                assertEquals("no-store", live.headers[HttpHeaders.CacheControl])
                assertArrayEquals(png, live.bodyAsBytes())
                val id = MessageDigest.getInstance("SHA-256").digest(png).joinToString("") { "%02x".format(it) }
                assertEquals(id, live.headers["X-ha-paneld-Screenshot-Id"])
                assertEquals(1, captures.get())

                available = false
                val failed = client.get("/api/v1/screenshot.png")
                assertEquals(HttpStatusCode.ServiceUnavailable, failed.status)
                assertEquals("screenshot-unavailable\n", failed.bodyAsText())
                assertEquals("no-store", failed.headers[HttpHeaders.CacheControl])
                assertEquals(2, captures.get())

                val cached = client.get("/api/v1/screenshot.png?cached=$id")
                assertEquals(HttpStatusCode.OK, cached.status)
                assertArrayEquals(png, cached.bodyAsBytes())
                assertEquals("private, max-age=31536000, immutable", cached.headers[HttpHeaders.CacheControl])
                assertEquals(2, captures.get())
                val missing = client.get("/api/v1/screenshot.png?cached=invalid")
                assertEquals(HttpStatusCode.ServiceUnavailable, missing.status)
                assertEquals("screenshot-unavailable\n", missing.bodyAsText())
                assertEquals("no-store", missing.headers[HttpHeaders.CacheControl])
                assertEquals(2, captures.get())

                val refused = client.get("/api/v1/screenshot.png?cached=$id") {
                    header("Sec-Fetch-Site", "cross-site")
                }
                assertEquals(HttpStatusCode.Forbidden, refused.status)
                assertEquals(2, captures.get())
                assertEquals("nosniff", cached.headers["X-Content-Type-Options"])
            }
        }
    }

    @Test fun `a failed capture says when the panel's screen is off`() {
        var off = false
        testApplication {
            application {
                routing {
                    screenshotRoutes(ScreenshotCache(createTempDirectory("shots").toFile()), { null }, { off }, { true })
                }
            }
            assertEquals("screenshot-unavailable\n", client.get("/screenshot.png").bodyAsText())
            off = true
            val dark = client.get("/screenshot.png")
            assertEquals(HttpStatusCode.ServiceUnavailable, dark.status)
            assertEquals("screenshot-screen-off\n", dark.bodyAsText())
        }
    }

    @Test fun `the blank picture of a display that sleeps when a capture starts or ends never replaces the last one`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        var asleep = false
        var changesDuringCapture = false
        PaneldServerHttpFixture().use { fixture ->
            fixture.useInteractive(InteractiveController(
                canSu = true,
                root = object : RootShell by FakeRootShell(available = true, runResult = true) {
                    // Android answers for a sleeping display too: with a picture that has nothing on it.
                    override fun runBytesBounded(cmd: String, maxBytes: Long): ByteArray {
                        val blank = asleep || changesDuringCapture
                        if (changesDuringCapture) asleep = !asleep
                        return if (blank) byteArrayOf(0) else png
                    }
                },
                daemon = FakeDaemon(available = false),
                displayAsleep = { asleep },
            ))
            testApplication {
                application { fixture.mount(this) }
                val id = client.get("/api/v1/screenshot.png").headers["X-ha-paneld-Screenshot-Id"]
                changesDuringCapture = true
                for (asleepAtStart in listOf(false, true)) {
                    asleep = asleepAtStart
                    assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/api/v1/screenshot.png").status)
                    assertArrayEquals(png, client.get("/api/v1/screenshot.png?cached=$id").bodyAsBytes())
                }
            }
        }
    }

    @Test fun `a picture asked for while another is being taken waits for its turn`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useInteractive(InteractiveController(
                canSu = true,
                root = object : RootShell by FakeRootShell(available = true, runResult = true) {
                    override fun runBytesBounded(cmd: String, maxBytes: Long): ByteArray {
                        started.countDown()
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                        return png
                    }
                },
                daemon = FakeDaemon(available = false),
            ))
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                kotlinx.coroutines.coroutineScope {
                    val first = async(kotlinx.coroutines.Dispatchers.IO) { client.get("/api/v1/screenshot.png").status }
                    started.await(10, java.util.concurrent.TimeUnit.SECONDS)
                    val second = async(kotlinx.coroutines.Dispatchers.IO) { client.get("/api/v1/screenshot.png").status }
                    // Long enough for the second request to reach the busy capture; today it is refused at once.
                    kotlinx.coroutines.delay(300)
                    release.countDown()
                    assertEquals(HttpStatusCode.OK, first.await())
                    assertEquals(HttpStatusCode.OK, second.await())
                }
            }
        }
    }

    @Test fun `a panel with neither root nor the helper serves its screenshot through the accessibility capture`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 1)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useInteractive(InteractiveController(
                canSu = false,
                root = FakeRootShell(available = false, runResult = false),
                daemon = FakeDaemon(available = false),
                accessibility = object : AccessibilityActions {
                    override fun back() = false
                    override fun recents() = false
                    override fun tap(x: Int, y: Int) = false
                    override fun canScreenshot() = true
                    override fun screenshot(timeoutMs: Long) = png
                },
            ))
            testApplication {
                application { fixture.mount(this) }
                val live = client.get("/api/v1/screenshot.png")
                assertEquals(HttpStatusCode.OK, live.status)
                assertEquals("image/png", live.headers[HttpHeaders.ContentType])
                assertArrayEquals(png, live.bodyAsBytes())
            }
        }
    }

    @Test fun `a rootless api 26 to 29 panel serves live and post-tap snapshots through the in-app pixelcopy route`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 28)
        var foreground = true
        val taps = mutableListOf<Pair<Int, Int>>()
        val interactive = InteractiveController(
            canSu = false,
            root = FakeRootShell(available = false, runResult = false),
            daemon = FakeDaemon(available = false),
            accessibility = object : AccessibilityActions {
                override fun connected() = true
                override fun back() = false
                override fun recents() = false
                override fun tap(x: Int, y: Int): Boolean { taps += x to y; return true }
                override fun canScreenshot() = false
                override fun screenshot(timeoutMs: Long): ByteArray? = null
            },
            dashboardSnapshot = object : DashboardSnapshotCapture {
                override fun canCapture() = foreground
                override fun capturePng(timeoutMs: Long): ByteArray? = if (foreground) png else null
            },
        )
        PaneldServerHttpFixture().use { fixture ->
            fixture.useInteractive(interactive)
            val remote = RemoteControlRoutes(
                fixture.config,
                interactive,
                SystemController(FakeSystemEnv(), FakeRootShell(available = false, runResult = false), FakeDaemon(available = false), isDeviceSecure = { false }),
                stepVolume = {},
                stopping = { false },
                cacheScreenshot = { ScreenshotCache(fixture.directory).store(it) },
            )
            PaneldServer::class.java.getDeclaredField("remoteControlRoutes").apply { isAccessible = true }.set(fixture.server, remote)
            try {
                testApplication {
                    application { fixture.mount(this) }
                    val live = client.get("/api/v1/screenshot.png")
                    assertEquals(HttpStatusCode.OK, live.status)
                    assertEquals("image/png", live.headers[HttpHeaders.ContentType])
                    assertArrayEquals(png, live.bodyAsBytes())
                    val id = requireNotNull(live.headers["X-ha-paneld-Screenshot-Id"])

                    val tapCapture = client.submitForm(
                        "/api/v1/input",
                        Parameters.build { append("x", "15"); append("y", "25"); append("capture", "1") },
                    )
                    assertEquals(HttpStatusCode.OK, tapCapture.status)
                    assertEquals("accessibility", tapCapture.headers["X-ha-paneld-Input-Route"])
                    assertEquals("app", tapCapture.headers["X-ha-paneld-Screenshot-Route"])
                    assertArrayEquals(png, tapCapture.bodyAsBytes())
                    assertEquals(listOf(15 to 25), taps)

                    // Once the dashboard leaves foreground, live capture returns 503 while cached stays served.
                    foreground = false
                    val unavailable = client.get("/api/v1/screenshot.png")
                    assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
                    val cached = client.get("/api/v1/screenshot.png?cached=$id")
                    assertEquals(HttpStatusCode.OK, cached.status)
                    assertArrayEquals(png, cached.bodyAsBytes())
                }
            } finally {
                remote.closeAndJoin(1_000)
            }
        }
    }
}
