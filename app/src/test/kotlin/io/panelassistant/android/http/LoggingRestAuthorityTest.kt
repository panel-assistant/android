package io.panelassistant.android.http

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.logship.LogCapture
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoggingRestAuthorityTest {
    @Test fun restoringRestDoesNotReviveALogViewerWaitingForRawBacklog() {
        val dumpStarted = CountDownLatch(1)
        val finishDump = CountDownLatch(1)
        withLogServer(
            helperDump = {
                dumpStarted.countDown()
                try {
                    check(finishDump.await(5, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    // The helper call can outlive the request if it cannot be interrupted.
                    check(finishDump.await(5, TimeUnit.SECONDS))
                }
                listOf("[ 11-24 14:10:36.000  123:  456 I/Paneld ]", "backlog-ready-after-opt-out", "")
            },
        ) { config, port, _, capture ->
            val stream = openLogStream(port)
            val request = CompletableFuture.supplyAsync { stream.responseCode }
            try {
                assertTrue("the open stream has reached its backlog read", dumpStarted.await(5, TimeUnit.SECONDS))
                config.setRest(false)
                config.setRest(true)
                // Probe the sole slot while the shared helper dump still holds its barrier.
                val slotAvailable = runBlocking { awaitViewerSlot(capture) }
                finishDump.countDown()
                assertEquals("no stale backlog body may start", 403, request.get(4, TimeUnit.SECONDS))
                assertEquals(RestApiGate.OFF_BODY, stream.errorStream.bufferedReader().use { it.readText() })
                assertTrue("revocation frees the slot independently of the dump", slotAvailable)
            } finally {
                finishDump.countDown()
                stream.disconnect()
            }
        }
    }

    @Test fun restoringRestClosesTheLiveLanViewerAndLeavesTheLoopbackViewerAlone() =
        withLogServer { config, port, live, _ ->
            val lan = openLogStream(port)
            try {
                live.trySend("visible-before-opt-out").getOrThrow()
                assertEquals(200, lan.responseCode)
                assertEquals("text/event-stream; charset=UTF-8", lan.contentType)
                lan.inputStream.bufferedReader().use { reader ->
                    reader.expectEvent("visible-before-opt-out")
                    config.setRest(false)
                    config.setRest(true)
                    live.trySend("emitted-after-opt-out").getOrThrow()
                    assertNull("the prior LAN stream ended without another event", reader.readLine())
                }
            } finally {
                lan.disconnect()
            }
            config.setRest(false)
            val loopback = openLogStream(port, loopback = true)
            try {
                // This capture only admits one viewer, so 200 also establishes that the ended
                // LAN stream released its lease.
                live.trySend("loopback-while-rest-is-off").getOrThrow()
                assertEquals(200, loopback.responseCode)
                loopback.inputStream.bufferedReader().use { reader ->
                    reader.expectEvent("loopback-while-rest-is-off")
                    config.setRest(true)
                    config.setRest(false)
                    live.trySend("loopback-after-another-opt-out").getOrThrow()
                    reader.expectEvent("loopback-after-another-opt-out")
                }
            } finally {
                loopback.disconnect()
            }
        }

    private fun withLogServer(
        helperDump: ((Int) -> List<String>)? = null,
        block: (Config, Int, Channel<String>, LogCapture) -> Unit,
    ) = withFullReadServer { config, fixture ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val live = Channel<String>(Channel.UNLIMITED)
        val capture = LogCapture(
            scope,
            streamCmd = emptyList(),
            dumpCmd = { emptyList() },
            maxViewers = 1,
            helperDump = helperDump,
            lineStream = { emit ->
                for (line in live) emit(line)
                awaitCancellation()
            },
        )
        PaneldServer::class.java.getDeclaredField("logApp").apply {
            isAccessible = true
            set(fixture.server, capture)
        }
        val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair().public.encoded.joinToString("") { "%02x".format(it) }
        assertTrue(config.recordRestApiSession(
            listOf(PanelAssistantTransportProtocol.CAPABILITY_REST_API_OPTIONAL), peer = null, fallbackKey = key,
        ))
        config.setRest(true)
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            fixture.server.mount(this) { call ->
                if (call.request.headers["X-Test-Loopback"] == "1") "127.0.0.1" else "192.168.50.20"
            }
        }.start(wait = false)
        try {
            block(config, runBlocking { server.engine.resolvedConnectors() }.single().port, live, capture)
        } finally {
            server.stop(100, 1_000)
            live.close()
            scope.cancel()
        }
    }

    private suspend fun awaitViewerSlot(capture: LogCapture): Boolean = withTimeoutOrNull(2_000) {
        var admitted = capture.admitViewer()
        while (admitted == LogCapture.ViewerAdmission.CapacityExceeded) {
            delay(10)
            admitted = capture.admitViewer()
        }
        (admitted as LogCapture.ViewerAdmission.Accepted).lease.close()
        true
    } ?: false

    private fun openLogStream(port: Int, loopback: Boolean = false): HttpURLConnection =
        (URL("http://127.0.0.1:$port/api/v1/logs/stream?source=app-raw").openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 4_000
            if (loopback) setRequestProperty("X-Test-Loopback", "1")
        }

    private fun Config.setRest(enabled: Boolean) {
        assertTrue(commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), enabled.toString()))
    }

    private fun BufferedReader.expectEvent(marker: String) {
        val expected = "data: $marker"
        var matched = false
        while (!matched) {
            val line = readLine() ?: error("stream ended before $expected")
            matched = line == expected
        }
        assertEquals("", readLine())
    }
}
