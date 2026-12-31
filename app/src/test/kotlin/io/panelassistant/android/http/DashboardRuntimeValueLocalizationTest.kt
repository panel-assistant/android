package io.panelassistant.android.http

import io.panelassistant.android.RendererAdmissionPresentation
import io.panelassistant.android.i18n.Strings
import io.panelassistant.android.sensors.ProximityCalibrationRuntime
import io.panelassistant.android.testsupport.packagedCatalogues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardRuntimeValueLocalizationTest {
    private val loader = packagedCatalogues()
    private val zh = loader.strings("zh-Hans")
    private val en = loader.strings("en")
    @Test fun usbDebuggingFactsRenderObservedStatesWithoutASettingsControl() {
        for ((raw, key) in listOf("on" to "dashboard.value.on", "off" to "dashboard.value.off", "unknown" to "dashboard.value.unknown")) {
            val row = factRowsHtml(mapOf("USB debugging" to raw), listOf("USB debugging"), false, zh) { it }
            assertTrue(row, row.contains("<th>${zh.get("dashboard.fact.usb_debugging")}</th>"))
            assertTrue(row, row.contains("<td>${zh.get(key)}</td>"))
            assertFalse(row, row.contains("href="))
        }
    }
    @Test fun everyProximitySummaryUsesTheSelectedCatalogue() {
        listOf(
            "Proximity source unavailable" to "unavailable",
            "Follow proximity setup on the panel" to "calibrating",
            ProximityCalibrationRuntime.STORAGE_UNREADABLE_MESSAGE to "unreadable",
            "Proximity is not set up. It is optional; touch always wakes the panel." to "required",
            "Calibrated proximity · binary" to "ready",
        ).forEach { (raw, key) ->
            assertEquals(raw, zh.get("configure.proximity.setup.$key"), localizedProximitySummary(raw, zh))
        }
    }
    @Test fun everyOrdinaryBuiltInRendererStateUsesTheSelectedCatalogue() {
        data class Case(val source: String, val key: String, val age: String? = null, val theme: Boolean = false)
        val cases = listOf(
            Case("dashboard rendered", "dashboard.runtime.renderer.rendered"),
            Case("dashboard rendered", "dashboard.runtime.renderer.rendered", "2m"),
            Case(
                "dashboard rendered; admitted on a previously verified Home Assistant version",
                "dashboard.runtime.renderer.rendered_cached",
                "47s",
            ),
            Case(
                "admitted on a previously verified Home Assistant version; the dashboard has not connected",
                "dashboard.runtime.renderer.admitted_cached",
                "5m12s",
            ),
            Case("admitted; the dashboard has not connected yet", "dashboard.runtime.renderer.admitted_waiting", "9s"),
            Case("checking Home Assistant compatibility", "dashboard.runtime.renderer.checking"),
            Case("no admission observed for the current renderer", "dashboard.runtime.renderer.unobserved"),
            Case("dashboard rendered", "dashboard.runtime.renderer.rendered", theme = true),
            Case("dashboard rendered", "dashboard.runtime.renderer.rendered", "1h2m", theme = true),
        )

        cases.forEach { case ->
            val sourceSummary = case.source + if (case.theme) RendererAdmissionPresentation.OVERRIDDEN_SUMMARY_SUFFIX else ""
            val sourceStatus = "built-in · $sourceSummary"
            val raw = case.age?.let { "$sourceStatus · admitted $it ago" } ?: sourceStatus
            val localizedSummary = zh.get(case.key) +
                if (case.theme) zh.get("dashboard.runtime.renderer.theme_override_suffix") else ""
            val status = format(zh, "dashboard.runtime.renderer.builtin", "summary" to localizedSummary)
            val expected = case.age?.let {
                format(zh, "dashboard.runtime.renderer.admitted_age", "status" to status, "age" to it)
            } ?: status
            val actual = translated("HA renderer", raw, zh)

            assertEquals(raw, expected, actual)
            assertNotEquals(raw, actual)
            case.age?.let { assertEvidence(actual, it) }
            assertNoEnglish(actual, "built-in ·", case.source)
            if (case.theme) assertFalse(actual.contains(RendererAdmissionPresentation.OVERRIDDEN_SUMMARY_SUFFIX))
        }
    }

    @Test fun databaseOptionalShapesLocalizeLabelsWithoutChangingMeasurements() {
        listOf(
            "1.5 MB used" to format(zh, "dashboard.runtime.database.used", "bytes" to "1.5 MB"),
            "1.5 MB used · 2.0 MB on disk" to (
                format(zh, "dashboard.runtime.database.used", "bytes" to "1.5 MB") + " · " +
                    format(zh, "dashboard.runtime.database.on_disk", "bytes" to "2.0 MB")
                ),
            "1.5 MB used · schema 11" to (
                format(zh, "dashboard.runtime.database.used", "bytes" to "1.5 MB") + " · " +
                    format(zh, "dashboard.runtime.database.schema", "version" to "11")
                ),
            "1.5 MB used · 2.0 MB on disk · schema 11" to (
                format(zh, "dashboard.runtime.database.used", "bytes" to "1.5 MB") + " · " +
                    format(zh, "dashboard.runtime.database.on_disk", "bytes" to "2.0 MB") + " · " +
                    format(zh, "dashboard.runtime.database.schema", "version" to "11")
                ),
        ).forEach { (raw, expected) ->
            val actual = translated("App database", raw, zh)
            assertEquals(raw, expected, actual)
            Regex("""\d+(?:\.\d+)? (?:[KMGTPE]?B)|(?<=schema )\d+""").findAll(raw).forEach {
                assertEvidence(actual, it.value)
            }
            assertNoEnglish(actual, " used", "on disk", "schema")
        }
    }

    @Test fun everyCameraRuntimeTemplateHasEnglishParityAndAChineseRendering() {
        data class Case(val raw: String, val expected: String, val evidence: List<String> = emptyList())
        val url = "rtsp://192.0.2.1:8554/live"
        val noStreamEn = en.get("dashboard.runtime.camera.stream_not_listening")
        val noStreamZh = zh.get("dashboard.runtime.camera.stream_not_listening")
        val portEn = format(en, "dashboard.runtime.camera.stream_port", "port" to "8554")
        val portZh = format(zh, "dashboard.runtime.camera.stream_port", "port" to "8554")
        val urlEn = format(en, "dashboard.runtime.camera.stream_url", "url" to url)
        val urlZh = format(zh, "dashboard.runtime.camera.stream_url", "url" to url)
        val cases = listOf(
            Case("camera off", zh.get("dashboard.runtime.camera.off")),
            Case(
                "camera on, but Android has not granted the permission",
                zh.get("dashboard.runtime.camera.permission_needed"),
                listOf("Android"),
            ),
            Case("camera stopping", zh.get("dashboard.runtime.camera.stopping")),
            Case("camera opening; $noStreamEn", format(zh, "dashboard.runtime.camera.opening", "stream" to noStreamZh)),
            Case("camera opening; $portEn", format(zh, "dashboard.runtime.camera.opening", "stream" to portZh), listOf("8554")),
            Case("camera opening; $urlEn", format(zh, "dashboard.runtime.camera.opening", "stream" to urlZh), listOf(url)),
            Case("camera closed; nobody is watching; $urlEn", format(zh, "dashboard.runtime.camera.idle", "stream" to urlZh), listOf(url)),
            Case(
                "camera gave up after 3 failures (encode); $noStreamEn",
                format(zh, "dashboard.runtime.camera.degraded", "count" to "3", "fault" to "encode", "stream" to noStreamZh),
                listOf("3", "encode"),
            ),
            Case(
                "camera open for 1 client; $portEn",
                format(zh, "dashboard.runtime.camera.live_one", "count" to "1", "stream" to portZh),
                listOf("1", "8554"),
            ),
            Case(
                "camera open for 2 clients; $portEn",
                format(zh, "dashboard.runtime.camera.live_many", "count" to "2", "stream" to portZh),
                listOf("2", "8554"),
            ),
            Case(
                "camera open for 1 client (1 streaming); $urlEn",
                format(zh, "dashboard.runtime.camera.live_one_streaming", "count" to "1", "streaming" to "1", "stream" to urlZh),
                listOf("1", url),
            ),
            Case(
                "camera open for 2 clients (1 streaming); $noStreamEn",
                format(zh, "dashboard.runtime.camera.live_many_streaming", "count" to "2", "streaming" to "1", "stream" to noStreamZh),
                listOf("2", "1"),
            ),
        )

        cases.forEach { case ->
            assertEquals(
                "the English catalogue must reproduce the exact Camera runtime source template",
                case.raw,
                translated("Camera", case.raw, en),
            )
            val actual = translated("Camera", case.raw, zh)
            assertEquals(case.raw, case.expected, actual)
            assertNotEquals(case.raw, actual)
            assertEvidence(actual, *case.evidence.toTypedArray())
        }
    }

    @Test fun aCameraADashboardPageIsUsingIsSaidThroughTheCatalogue() {
        val raw = "camera in use by this panel's dashboard; stream listening on port 8554"
        assertEquals(raw, translated("Camera", raw, en))
        val stream = format(zh, "dashboard.runtime.camera.stream_port", "port" to "8554")
        assertEquals(format(zh, "dashboard.runtime.camera.page", "stream" to stream), translated("Camera", raw, zh))
    }

    @Test fun unknownEvidenceStaysVerbatimWhileRecognizedHaEvidenceLocalizesOnlyItsPrefix() {
        val unknown = "vendor probe E42 · /dev/example <opaque>&"
        assertEquals(unknown, translated("unrecognized fact", unknown, zh))

        val evidence = "RTT p95 842 ms via fd00::7"
        val raw = "healthy; $evidence"
        val actual = translated("HA network path", raw, zh)
        assertEquals(format(zh, "dashboard.runtime.ha_network_healthy", "evidence" to evidence), actual)
        assertNotEquals(raw, actual)
        assertEvidence(actual, evidence)
        assertEquals("recognized evidence must occur exactly once", 1, actual.windowed(evidence.length).count { it == evidence })
        assertNoEnglish(actual, "healthy;")
    }

    private fun translated(key: String, value: String, strings: Strings): String =
        localizedRuntimeValue(key, value, strings)

    private fun format(strings: Strings, key: String, vararg values: Pair<String, String>): String =
        values.fold(strings.get(key)) { text, (name, value) -> text.replace("{$name}", value) }

    private fun assertEvidence(actual: String, vararg evidence: String) {
        evidence.forEach { assertTrue("missing technical evidence $it in $actual", actual.contains(it)) }
    }

    private fun assertNoEnglish(actual: String, vararg fragments: String) {
        fragments.forEach {
            assertFalse("raw English scaffold '$it' leaked in $actual", actual.contains(it, ignoreCase = true))
        }
    }

}
