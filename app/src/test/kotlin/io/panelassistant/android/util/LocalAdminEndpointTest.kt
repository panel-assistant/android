package io.panelassistant.android.util

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAdminEndpointTest {
    @Test fun externalUrlUsesConfiguredPortAndPreferredIpv4() {
        assertEquals(
            "http://192.0.2.8:9123/configure",
            LocalAdminEndpoint.externalUrl("192.0.2.8", "2001:db8::8", 9123, "/configure"),
        )
    }

    @Test fun externalUrlBracketsIpv6Fallback() {
        assertEquals(
            "http://[2001:db8::8]:9123/",
            LocalAdminEndpoint.externalUrl(null, "2001:db8::8", 9123),
        )
    }

    @Test fun `a panel with no address offers no scannable setup URL`() {
        // MainActivity's standing-screen QR is the only production caller of externalUrl, and it
        // hands over localIpv4()/localIpv6() unfiltered. Before Wi-Fi associates both are null, and the QR
        // then encodes 127.0.0.1, which on the scanning phone is the phone itself, never the panel.
        assertNull(LocalAdminEndpoint.externalUrl(null, null, 8888, "/setup"))
        assertNull(LocalAdminEndpoint.externalUrl("", "", 8888, "/setup"))
    }

    @Test fun `a link-local IPv4 address yields to a reachable IPv6 one or to no URL`() {
        assertEquals("http://[2001:db8::8]:8888/setup", LocalAdminEndpoint.externalUrl("169.254.7.9", "2001:db8::8", 8888, "/setup"))
        assertNull(LocalAdminEndpoint.externalUrl("169.254.7.9", null, 8888, "/setup"))
    }

    @Test fun loopbackUrlNormalizesPath() {
        assertEquals("http://127.0.0.1:8888/health", LocalAdminEndpoint.loopbackUrl(8888, "health"))
    }

    @Test fun readinessStopsAtFirstSuccess() = runTest {
        var probes = 0
        val pauses = mutableListOf<Long>()
        val ready = LocalAdminReadiness(attempts = 5, retryDelayMs = 20).await(
            probe = { ++probes == 3 },
            pause = { pauses += it },
        )
        assertTrue(ready)
        assertEquals(3, probes)
        assertEquals(listOf(20L, 20L), pauses)
    }

    @Test fun readinessIsBoundedWhenProbeFailsOrThrows() = runTest {
        var probes = 0
        var pauses = 0
        val ready = LocalAdminReadiness(attempts = 4, retryDelayMs = 0).await(
            probe = {
                probes++
                if (probes % 2 == 0) throw IllegalStateException("not ready")
                false
            },
            pause = { pauses++ },
        )
        assertFalse(ready)
        assertEquals(4, probes)
        assertEquals(3, pauses)
    }

    @Test fun healthReadinessRejectsForeignOrMalformedSuccessResponses() {
        assertTrue(LocalAdminReadiness.isExpectedHealthResponse(200, "ha-paneld 0.9.3 panel=test\n"))
        assertFalse(LocalAdminReadiness.isExpectedHealthResponse(200, "another local service\n"))
        assertFalse(LocalAdminReadiness.isExpectedHealthResponse(503, "ha-paneld unavailable\n"))
    }

    /** A screen offers an address only when that page answers with itself, not a redirect or nothing. */
    @Test
    fun aPageAnswersOnlyWithItsOwnOk() {
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/configure") { exchange ->
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/moved") { exchange ->
            exchange.responseHeaders.add("Location", "/configure")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val port = server.address.port
            assertTrue(LocalAdminReadiness.pageAnswers(LocalAdminEndpoint.url("127.0.0.1", port, "/configure#cfg-ha-oauth")))
            assertFalse("a redirect is not the page", LocalAdminReadiness.pageAnswers(LocalAdminEndpoint.url("127.0.0.1", port, "/moved")))
            assertFalse("a missing page is not the page", LocalAdminReadiness.pageAnswers(LocalAdminEndpoint.url("127.0.0.1", port, "/nothing")))
        } finally {
            server.stop(0)
        }
        val closed = java.net.ServerSocket(0).use { it.localPort }
        assertFalse("nothing listening", LocalAdminReadiness.pageAnswers(LocalAdminEndpoint.url("127.0.0.1", closed, "/configure"), timeoutMs = 300))
    }

    /**
     * The longest health line the app can produce still passes the panel's own liveness probe, and one
     * over the bound does not. Panel Assistant reads the same line under the same bound (PMARCH-18): at
     * 512 bytes a restart notice on a panel with a long ID failed its poll exactly when it mattered.
     */
    @Test
    fun theLongestHealthLineStillAnswersTheProbe() {
        val worst = "ha-paneld 1.0.0-preview1 panel=${"p".repeat(63)} build=1725312345678 cfg=0123abcd" +
            io.panelassistant.android.http.panelAssistantDiscoveryHealthToken("install", "android") +
            io.panelassistant.android.http.packageHealthToken("io.panelassistant.android") +
            io.panelassistant.android.http.versionCodeHealthToken(Int.MAX_VALUE) +
            io.panelassistant.android.http.protocolHealthToken(999, 999) +
            io.panelassistant.android.http.haLifecycleHealthToken(
                true,
                io.panelassistant.android.sensors.HaLifecycle.Snapshot(
                    state = io.panelassistant.android.sensors.HaLifecycleState.CONNECTION_LOST,
                    revision = 0L,
                    backOnlineRemainingMs = 0L,
                    offlineGraceRemainingMs = 9_999_999_999L,
                    reason = io.panelassistant.android.sensors.HaLifecycleReason.HOST_REBOOT,
                    elapsedMs = 9_999_999_999L,
                    expectedMs = 9_999_999_999L,
                ),
            ) +
            // The network suffix with every count at a size a week of probing could reach.
            " ha_net=critical ha_net_cause=latency ha_resp=critical ha_net_p95=9999999 ha_net_n=9999999" +
            " ha_net_miss=9999999 ha_net_age=9999999999" +
            " pa_restarting=panel,recovery,999999\n"
        assertTrue("worst line is ${worst.length} bytes", worst.length < LocalAdminReadiness.MAX_HEALTH_RESPONSE_BYTES - 200)
        val tooLong = "ha-paneld 1.0.0 panel=p " + "x".repeat(LocalAdminReadiness.MAX_HEALTH_RESPONSE_BYTES.toInt()) + "\n"
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        for ((path, line) in listOf("/worst" to worst, "/long" to tooLong)) {
            server.createContext(path) { exchange ->
                val body = line.toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val port = server.address.port
            assertTrue(LocalAdminReadiness.healthProbe(LocalAdminEndpoint.url("127.0.0.1", port, "/worst")))
            assertFalse(LocalAdminReadiness.healthProbe(LocalAdminEndpoint.url("127.0.0.1", port, "/long")))
        } finally {
            server.stop(0)
        }
    }

    @Test fun `a query goes ahead of the fragment, so a deep link still reaches its row`() {
        assertEquals("/configure?theme=dark#cfg-voice_enabled", LocalAdminEndpoint.withQuery("/configure#cfg-voice_enabled", "theme=dark"))
        assertEquals("/configure?theme=dark", LocalAdminEndpoint.withQuery("/configure", "theme=dark"))
        assertEquals("/setup?step=2&theme=light", LocalAdminEndpoint.withQuery("/setup?step=2", "theme=light"))
    }
}
