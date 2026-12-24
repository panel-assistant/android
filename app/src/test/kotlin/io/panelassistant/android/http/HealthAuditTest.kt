package io.panelassistant.android.http

import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.util.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthAuditTest {
    private val update = UpdateChecker.UpdateInfo("HA Companion", "2026.5.4", "2026.6.5", "https://x")

    @Test fun healthyPanelHasNoFindings() {
        val f = HealthAudit.evaluate(webViewTooOld = false, webViewDisplay = "138.0", hasRenderer = true, homeAssistantConfigured = true, updates = emptyList())
        assertTrue(f.isEmpty())
    }

    @Test fun oldWebViewCarriesTheVersionToShow() {
        val f = HealthAudit.evaluate(webViewTooOld = true, webViewDisplay = "com.android.webview 107.0.5304.105", hasRenderer = true, homeAssistantConfigured = true, updates = emptyList())
        assertEquals(1, f.size)
        assertEquals(HealthAudit.Kind.WEBVIEW_OLD, f[0].kind)
        assertEquals("com.android.webview 107.0.5304.105", f[0].detail)
    }

    @Test fun missingRendererIsReportedAfterBrokerConfiguration() {
        val f = HealthAudit.evaluate(
            webViewTooOld = false,
            webViewDisplay = "",
            hasRenderer = false,
            homeAssistantConfigured = true,
            updates = emptyList(),
        )
        assertEquals(listOf(HealthAudit.Kind.NO_RENDERER), f.map { it.kind })
    }

    @Test fun missingRendererIsDeferredUntilBrokerConfiguration() {
        val f = HealthAudit.evaluate(
            webViewTooOld = false,
            webViewDisplay = "",
            hasRenderer = false,
            homeAssistantConfigured = false,
            updates = emptyList(),
        )
        assertTrue(f.isEmpty())
    }

    @Test fun eachUpdateBecomesOneFindingCarryingItsInfo() {
        val f = HealthAudit.evaluate(webViewTooOld = false, webViewDisplay = "", hasRenderer = true, homeAssistantConfigured = true, updates = listOf(update))
        assertEquals(1, f.size)
        assertEquals(HealthAudit.Kind.UPDATE, f[0].kind)
        assertEquals(update, f[0].update)
    }

    @Test fun schemaRollbackIsReportedFirstAndCarriesTheVersionDetail() {
        val f = HealthAudit.evaluate(
            webViewTooOld = true, webViewDisplay = "107", hasRenderer = false, homeAssistantConfigured = true,
            updates = listOf(update),
            schemaRolledBack = true, schemaRollbackDetail = "schema 13 → 11",
        )
        assertEquals(HealthAudit.Kind.SCHEMA_ROLLED_BACK, f.first().kind) // most severe -> first
        assertEquals("schema 13 → 11", f.first().detail)
        assertEquals(
            listOf(
                HealthAudit.Kind.SCHEMA_ROLLED_BACK,
                HealthAudit.Kind.WEBVIEW_OLD,
                HealthAudit.Kind.NO_RENDERER,
                HealthAudit.Kind.UPDATE,
            ),
            f.map { it.kind },
        )
    }


    @Test fun aMissingAddressIsNotReportedAsAMissingDashboardApp() {
        val strings = CatalogueLoader { java.io.File("src/main/assets", it).readText() }.strings("en")
        fun notice(addressMissing: Boolean) = noRendererNotice(
            HealthAudit.evaluate(false, "", hasRenderer = false, homeAssistantConfigured = true, updates = emptyList(), addressMissing = addressMissing).single(),
            strings,
        )
        assertTrue(notice(true).contains(strings.get("dashboard.banner.no_address.title")))
        assertTrue(notice(true).contains("configure#cfg-ha_url"))
        assertTrue(notice(false).contains(strings.get("dashboard.banner.no_renderer.title")))
    }
}
