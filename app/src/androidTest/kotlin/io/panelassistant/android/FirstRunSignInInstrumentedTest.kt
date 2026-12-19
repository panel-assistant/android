package io.panelassistant.android

import android.content.Intent
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Dedicated runner clears both packages and starts a fresh process for EACH method. */
@RunWith(AndroidJUnit4::class)
class FirstRunSignInInstrumentedTest {
    @Test fun urlWithoutTokenShowsPhysicalSignIn() = checkSignIn(learning = false)

    @Test fun entityLearningWithoutTokenStillShowsPhysicalSignIn() = checkSignIn(learning = true)

    @Test fun configuredTokenWaitsForTheUnansweredSetupQuestion() {
        val (device, config) = freshConfig()
        assertTrue(config.setHaConnection("http://127.0.0.1:18763", "fixture-token"))
        config.setupIdentityConfirmed = true
        config.setupEntityFilterAnswered = false
        config.setupEverCompleted = false
        config.setDashboardEntityLearningEnabled(false)
        assertTrue(config.builtInRendererReady())
        ActivityScenario.launch<DashboardActivity>(
            Intent(Intent.ACTION_MAIN).setClass(
                InstrumentationRegistry.getInstrumentation().targetContext,
                DashboardActivity::class.java,
            ),
        ).use {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            assertTrue(
                "A credentialed panel must keep its real setup-question surface",
                device.wait(Until.hasObject(By.text(context.getString(R.string.notice_line_setup_question))), 30_000),
            )
            assertFalse(device.hasObject(By.clazz("android.webkit.WebView")))
        }
    }

    private fun checkSignIn(learning: Boolean) {
        val (device, config) = freshConfig()
        SignInServer().use { server ->
            assertTrue(config.setHaConnection(server.url, ""))
            config.setHaRefreshToken("")
            config.setupIdentityConfirmed = true
            config.setupEntityFilterAnswered = false
            config.setupEverCompleted = false
            config.setDashboardEntityLearningEnabled(learning)
            assertFalse("The regression input must be before renderer readiness", config.builtInRendererReady())
            assertFalse(config.setupEverCompleted)
            assertFalse(config.setupEntityFilterAnswered)
            // On a panel the service starts at boot and listens long before this activity. A cold test process
            // could show sign-in first, and the retried load then never surfaced the page to UI Automator
            // (2026-11-07); Android 8.1 starts no service until something asks.
            PaneldService.start(InstrumentationRegistry.getInstrumentation().targetContext)
            assertTrue("The panel's local HTTP server must listen before sign-in starts", localServerListens(config.httpPort))
            ActivityScenario.launch<DashboardActivity>(
                Intent(Intent.ACTION_MAIN).setClass(
                    InstrumentationRegistry.getInstrumentation().targetContext,
                    DashboardActivity::class.java,
                ),
            ).use {
                assertTrue(
                    "The real Activity must display the local HA authorization page before any entity hold",
                    // One query per poll: a node held across a reload goes stale and throws out of the wait.
                    device.wait(
                        Condition<UiDevice, Boolean> { current ->
                            current.hasObject(By.clazz("android.webkit.WebView").hasDescendant(By.text(SignInServer.MARKER))) ||
                                current.hasObject(By.clazz("android.webkit.WebView").hasDescendant(By.desc(SignInServer.MARKER)))
                        },
                        30_000,
                    ),
                )
                assertTrue(device.hasObject(By.clazz("android.webkit.WebView")))
                assertTrue("The visible page must have come through HA authorization", server.authorizations.get() > 0)
                assertNull("The fake HA listener must not fail silently", server.failure.get())
                assertEquals("", config.haToken)
                assertEquals("", config.haRefreshToken)
            }
        }
    }

    private fun localServerListens(port: Int): Boolean {
        // JmDNS can still be resolving the emulator address after 20 s, before HTTP binds.
        // Leave room for the 30 s WebView check and teardown inside the 150 s method limit.
        val deadline = SystemClock.uptimeMillis() + 60_000
        while (true) {
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0) return false
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), minOf(500L, remaining).toInt()) }
                return true
            } catch (_: IOException) {
                SystemClock.sleep((deadline - SystemClock.uptimeMillis()).coerceIn(0L, 200L))
            }
        }
    }

    private fun freshConfig(): Pair<UiDevice, Config> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any {
                device.executeShellCommand("getprop $it").trim() == "1"
            },
        )
        device.executeShellCommand("settings put secure immersive_mode_confirmations confirmed")
        assertEquals(
            "The disposable emulator must acknowledge Android's fullscreen introduction",
            "confirmed",
            device.executeShellCommand("settings get secure immersive_mode_confirmations").trim(),
        )
        val context = instrumentation.targetContext
        assertTrue(
            "Dashboard network admission requires an active emulator network",
            context.getSystemService(ConnectivityManager::class.java).activeNetwork != null,
        )
        val config = Config(context)
        assertEquals("Runner must clear app data before every method", "", config.haUrl)
        assertEquals("", config.haToken)
        assertEquals("", config.haRefreshToken)
        assertFalse(config.setupEverCompleted)
        return device to config
    }

    private class SignInServer : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}"
        val authorizations = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        private val worker = thread(name = "first-run-ha") {
            try {
                while (!socket.isClosed) {
                    socket.accept().use { client ->
                        client.soTimeout = 5_000
                        try {
                            respond(client)
                        } catch (_: SocketException) {
                            // A WebView reload can close this connection mid-response. Keep serving the next one.
                        } catch (_: SocketTimeoutException) {
                            // A speculative connection may never send a request.
                        }
                    }
                }
            } catch (error: Throwable) {
                if (error !is SocketException || !socket.isClosed) failure.set(error)
            }
        }

        private fun respond(client: Socket) {
            val input = client.getInputStream().bufferedReader()
            val request = input.readLine() ?: return
            while (true) {
                val line = input.readLine() ?: return
                if (line.isEmpty()) break
            }
            val authorization = request.startsWith("GET /auth/authorize?")
            if (authorization) authorizations.incrementAndGet()
            val body = if (authorization) {
                "<!doctype html><html><body><h1>$MARKER</h1><label>User<input></label></body></html>"
            } else ""
            val bytes = body.toByteArray(Charsets.UTF_8)
            val status = if (authorization) "200 OK" else "404 Not Found"
            client.getOutputStream().apply {
                write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                write(bytes)
                flush()
            }
        }

        override fun close() {
            socket.close()
            worker.join(6_000)
            assertFalse("The local HA listener must stop", worker.isAlive)
            assertNull("The local HA listener must finish without unexpected errors", failure.get())
        }

        companion object {
            const val MARKER = "First run HA authorization fixture"
        }
    }
}
