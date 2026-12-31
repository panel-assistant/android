package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import io.panelassistant.android.HaPaneldV2Protocol
import io.panelassistant.android.RendererTarget
import io.panelassistant.android.dashboard.VideoCost
import io.panelassistant.android.metrics.PerfDump
import io.panelassistant.android.metrics.ProcessMetric
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VideoCostWarningHttpTest {
    private val fetches = AtomicInteger()
    private val frameReads = AtomicInteger()
    private var clock = 1_000L

    @Before fun clean() = VideoCost.reset()
    @After fun stop() { PerfReader.stop(); VideoCost.reset() }

    @Test fun `video that keeps the panel busy warns with no page open, and the warning ends with the video`() {
        run(minutes = 6, busy = 55) { VideoCost.report(ONE_STREAM, clock) }
        assertEquals("a reading a minute", 5, fetches.get())
        assertEquals("the frame figures are only for an open page", 0, frameReads.get())
        warnings { banners, status ->
            assertTrue(banners.contains(TITLE))
            assertTrue(banners.contains("takes 55% of this panel"))
            val index = (0 until status.getJSONArray("warnings").length())
                .single { status.getJSONArray("warnings").getString(it).contains(TITLE) }
            assertEquals("warning", status.getJSONArray("warning_severities").getString(index))
            val presentation = status.getJSONArray("warning_presentations").getJSONObject(index)
            assertEquals("status-video-cost", presentation.getString("code"))
            assertEquals("55", presentation.getJSONObject("params").getString("percent"))
        }
        val perf = JSONObject(PerfReader.json())
        assertEquals(
            """{"app":20,"page":15,"codec":12,"screen":8,"total":55}""",
            JSONObject(perf.getJSONObject("stack").toString()).let { stack ->
                listOf("app", "page", "codec", "screen", "total")
                    .joinToString(",", "{", "}") { "\"$it\":${stack.getInt(it)}" }
            },
        )
        assertEquals("camera.porch", perf.getJSONArray("video").getJSONObject(0).getString("card"))

        VideoCost.report(emptyList(), clock)
        warnings { banners, status ->
            assertFalse(banners.contains(TITLE))
            assertFalse(status.toString().contains(TITLE))
        }
    }

    @Test fun `one spike does not warn, and a warning that is up stays until the cost is well down`() {
        run(minutes = 8, busy = { if (it == 2) 55 else 38 }) { VideoCost.report(ONE_STREAM, clock) }
        assertEquals(null, VideoCost.warning(clock))
        VideoCost.reset()
        run(minutes = 8, busy = { if (it <= 4) 55 else 38 }) { VideoCost.report(ONE_STREAM, clock) }
        assertEquals(38, VideoCost.warning(clock))
    }

    @Test fun `light video does not warn`() {
        run(minutes = 6, busy = 25) { VideoCost.report(ONE_STREAM, clock) }
        warnings { banners, _ -> assertFalse(banners.contains(TITLE)) }
    }

    @Test fun `a busy panel with no video neither warns nor is read`() {
        run(minutes = 6, busy = 90) {}
        assertEquals(0, fetches.get())
        warnings { banners, _ -> assertFalse(banners.contains(TITLE)) }
    }

    @Test fun `video that a page stopped reporting no longer counts as playing`() {
        run(minutes = 6, busy = 55) { if (clock < 200_000L) VideoCost.report(ONE_STREAM, clock) }
        assertEquals(null, VideoCost.warning(clock))
    }

    @Test fun `the page's report is read whole or refused`() {
        fun parse(payload: String) = HaPaneldV2Protocol.parse("""{"type":"videoStreams","payload":$payload}""")
        val row = """{"card":"camera.porch","width":640,"height":360,"fps":15,"kbps":800,"codec":"H264"}"""
        assertEquals(HaPaneldV2Protocol.Incoming.VideoStreams(ONE_STREAM), parse("""{"streams":[$row]}"""))
        assertEquals(HaPaneldV2Protocol.Incoming.VideoStreams(emptyList()), parse("""{"streams":[]}"""))
        for (bad in listOf("null", "{}", """{"streams":[1]}""", """{"streams":[${List(9) { row }.joinToString(",")}]}""")) {
            assertEquals(HaPaneldV2Protocol.Incoming.Malformed("invalid-video-streams"), parse(bad))
        }
    }

    private fun run(minutes: Int, busy: Int, eachTenSeconds: () -> Unit) = run(minutes, { busy }, eachTenSeconds)

    /** The sampler for [minutes] of its own clock with no page open; the drawing processes take [busy] percent up to each reading. */
    private fun run(minutes: Int, busy: (reading: Int) -> Int, eachTenSeconds: () -> Unit) {
        fetches.set(0)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val done = CountDownLatch(1)
        val end = clock + minutes * 60_000L
        PerfReader.stop()
        // Named as the helper names them on Android 8 to 14: a command line, or the end of one.
        fun dump(n: Long, sum: Long = (1..n.toInt()).sumOf { busy(it).toLong() }) = PerfDump(
            stat = listOf(longArrayOf(n * 1_000L)), loadavg = emptyList(), tempMilli = 0L, gpuRaw = null, rend = emptyMap(),
            proc = listOf(
                ProcessMetric(1, 10 * (sum - n * 35), "own.package", null),
                ProcessMetric(2, n * 100, "com.android.webview:sandboxed_process0:org.chromium.content.app.SandboxedProcessService0:0", null),
                ProcessMetric(3, n * 50, "ocessService0:1", null),
                ProcessMetric(4, n * 70, "media.codec", null),
                ProcessMetric(5, n * 50, "android.hardware.media.c2@1.1-service", null),
                ProcessMetric(6, n * 50, "/system/bin/surfaceflinger", null),
                ProcessMetric(7, n * 30, "android.hardware.graphics.composer3-service.rockchip", null),
                ProcessMetric(8, n * 40, "some.other.app", null),
            ).let { if (sum >= n * 35) it else listOf(ProcessMetric(4, 10 * sum, "media.codec", null)) },
        )
        try {
            PerfReader.startForTest(
                scope = scope, ownPackage = "own.package", initialTarget = RendererTarget.Builtin,
                perfDump = { dump(fetches.incrementAndGet().toLong()) },
                elapsedRealtime = { clock },
                gfxInfo = { frameReads.incrementAndGet(); null },
                pause = {
                    clock += 2_000L
                    if (clock % 10_000L == 1_000L) eachTenSeconds()
                    if (clock >= end) { done.countDown(); awaitCancellation() }
                },
            )
            assertTrue(done.await(20, TimeUnit.SECONDS))
        } finally {
            scope.cancel()
        }
    }

    private fun warnings(check: (banners: String, status: JSONObject) -> Unit) =
        PaneldServerHttpFixture().use { fixture ->
            fixture.useManagementStatus {}
            fixture.enablePages()
            fixture.enableWarmDashboard()
            testApplication {
                application { fixture.mount(this) }
                check(
                    JSONObject(client.get("/api/v1/info?lang=en") { header(HttpHeaders.Cookie, "wiz_escape=1") }.bodyAsText())
                        .getString("banners"),
                    JSONObject(client.get("/api/v1/status").bodyAsText()),
                )
            }
        }

    private companion object {
        const val TITLE = "Video is keeping this panel busy"
        val ONE_STREAM = listOf(VideoCost.Stream("camera.porch", 640, 360, 15, "H264", 800))
    }
}
