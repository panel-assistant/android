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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoggingRestAuthorityTest {
    @Test fun anOptOutClosesTheLiveLanViewerAndLeavesTheLoopbackViewerAlone() =
        withLogServer { config, port, live ->
            val lan = openLogStream(port)
            try {
                assertEquals(200, lan.responseCode)
                assertEquals("text/event-stream; charset=UTF-8", lan.contentType)
                // Sent once the stream is subscribed, so a capture still winding down cannot swallow it.
                live.trySend("visible-before-opt-out").getOrThrow()
                lan.inputStream.bufferedReader().use { reader ->
                    reader.expectEvent("visible-before-opt-out")
                    config.setRest(false)
                    live.trySend("emitted-after-opt-out").getOrThrow()
                    assertNull("the prior LAN stream ended without another event", reader.readLine())
                }
            } finally {
                lan.disconnect()
            }
            val loopback = openLogStream(port, loopback = true)
            try {
                // This capture only admits one viewer, so 200 also establishes that the ended
                // LAN stream released its lease.
                assertEquals(200, loopback.responseCode)
                live.trySend("loopback-while-rest-is-off").getOrThrow()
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

    @Test fun anOptOutWhileTheBacklogIsReadRefusesTheStream() {
        val dumpStarted = java.util.concurrent.CountDownLatch(1)
        val finishDump = java.util.concurrent.CountDownLatch(1)
        withLogServer(
            helperDump = {
                dumpStarted.countDown()
                check(finishDump.await(5, java.util.concurrent.TimeUnit.SECONDS))
                listOf("[ 11-24 14:10:36.000  123:  456 I/Paneld ]", "backlog-ready-after-opt-out", "")
            },
        ) { config, port, _ ->
            val stream = openLogStream(port)
            val request = java.util.concurrent.CompletableFuture.supplyAsync { stream.responseCode }
            try {
                assertTrue("the open stream has reached its backlog read", dumpStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
                config.setRest(false)
                finishDump.countDown()
                assertEquals("no backlog body starts after the opt-out", 403, request.get(4, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(RestApiGate.OFF_BODY, stream.errorStream.bufferedReader().use { it.readText() })
            } finally {
                finishDump.countDown()
                stream.disconnect()
            }
        }
    }

    @Test fun anOptOutDuringTheSystemLogProbeRefusesTheStream() {
        val probing = java.util.concurrent.CountDownLatch(1)
        val finishProbe = java.util.concurrent.CountDownLatch(1)
        withLogServer(systemProbe = {
            probing.countDown()
            check(finishProbe.await(5, java.util.concurrent.TimeUnit.SECONDS))
            true
        }) { config, port, _ ->
            val stream = openLogStream(port, source = "system-raw")
            val request = java.util.concurrent.CompletableFuture.supplyAsync { stream.responseCode }
            try {
                assertTrue("the stream reached the system-log probe", probing.await(5, java.util.concurrent.TimeUnit.SECONDS))
                config.setRest(false)
                config.setRest(true)
                finishProbe.countDown()
                assertEquals("an opt-out during the probe ends the stream", 403, request.get(4, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                finishProbe.countDown()
                stream.disconnect()
            }
        }
    }

    @Test fun anOptOutReleasesTheCaptureAndViewerOfAStalledLanClient() {
        val captureStopped = java.util.concurrent.CountDownLatch(1)
        withLogServer(captureStopped = captureStopped) { config, port, live ->
            val lan = openLogStream(port)
            val loopback = openLogStream(port, loopback = true)
            try {
                assertEquals(200, lan.responseCode)
                // The client stops reading while lines keep coming, so the panel's write blocks on a full socket.
                val line = "x".repeat(60_000)
                repeat(400) { live.trySend("$line-$it").getOrThrow() }
                Thread.sleep(1_000)
                config.setRest(false)
                // The client is still connected and still not reading: the capture it alone held stops anyway.
                assertTrue("the stalled stream's capture stopped", captureStopped.await(2, java.util.concurrent.TimeUnit.SECONDS))
                // This capture admits one viewer: 200 means the stalled LAN stream gave its viewer back.
                assertEquals("the stalled stream's viewer was released", 200, loopback.responseCode)
            } finally {
                loopback.disconnect()
                lan.disconnect()
            }
        }
    }

    private fun withLogServer(
        helperDump: ((Int) -> List<String>)? = null,
        systemProbe: (() -> Boolean)? = null,
        captureStopped: java.util.concurrent.CountDownLatch? = null,
        block: (Config, Int, Channel<String>) -> Unit,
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
                try {
                    for (line in live) emit(line)
                    awaitCancellation()
                } finally {
                    captureStopped?.countDown()
                }
            },
        )
        PaneldServer::class.java.getDeclaredField("logApp").apply {
            isAccessible = true
            set(fixture.server, capture)
        }
        if (systemProbe != null) {
            PaneldServer::class.java.getDeclaredField("logSystem").apply { isAccessible = true; set(fixture.server, capture) }
            PaneldServer::class.java.getDeclaredField("systemLogAvailable").apply { isAccessible = true; set(fixture.server, systemProbe) }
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
            block(config, runBlocking { server.engine.resolvedConnectors() }.single().port, live)
        } finally {
            server.stop(100, 1_000)
            live.close()
            scope.cancel()
        }
    }

    private fun openLogStream(port: Int, loopback: Boolean = false, source: String = "app-raw"): HttpURLConnection =
        (URL("http://127.0.0.1:$port/api/v1/logs/stream?source=$source").openConnection() as HttpURLConnection).apply {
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
