package io.panelassistant.android.http

import io.panelassistant.android.testsupport.packagedCatalogues
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthAuditTest {
    @Test fun healthyPanelHasNoFindings() {
        val f = HealthAudit.evaluate(webViewTooOld = false, webViewDisplay = "138.0", hasRenderer = true, homeAssistantConfigured = true)
        assertTrue(f.isEmpty())
    }

    @Test fun oldWebViewCarriesTheVersionToShow() {
        val f = HealthAudit.evaluate(webViewTooOld = true, webViewDisplay = "com.android.webview 107.0.5304.105", hasRenderer = true, homeAssistantConfigured = true)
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
        )
        assertEquals(listOf(HealthAudit.Kind.NO_RENDERER), f.map { it.kind })
    }

    @Test fun missingRendererIsDeferredUntilBrokerConfiguration() {
        val f = HealthAudit.evaluate(
            webViewTooOld = false,
            webViewDisplay = "",
            hasRenderer = false,
            homeAssistantConfigured = false,
        )
        assertTrue(f.isEmpty())
    }

    @Test fun schemaRollbackIsReportedFirstAndCarriesTheVersionDetail() {
        val f = HealthAudit.evaluate(
            webViewTooOld = true, webViewDisplay = "107", hasRenderer = false, homeAssistantConfigured = true,
            schemaRolledBack = true, schemaRollbackDetail = "schema 13 → 11",
        )
        assertEquals(HealthAudit.Kind.SCHEMA_ROLLED_BACK, f.first().kind) // most severe -> first
        assertEquals("schema 13 → 11", f.first().detail)
        assertEquals(
            listOf(
                HealthAudit.Kind.SCHEMA_ROLLED_BACK,
                HealthAudit.Kind.WEBVIEW_OLD,
                HealthAudit.Kind.NO_RENDERER,
            ),
            f.map { it.kind },
        )
    }


    @Test fun aMissingAddressIsNotReportedAsAMissingDashboardApp() {
        val strings = packagedCatalogues().strings("en")
        fun notice(addressMissing: Boolean) = noRendererNotice(
            HealthAudit.evaluate(false, "", hasRenderer = false, homeAssistantConfigured = true, addressMissing = addressMissing).single(),
            strings,
        )
        assertTrue(notice(true).contains(strings.get("dashboard.banner.no_address.title")))
        assertTrue(notice(true).contains("configure#cfg-ha_url"))
        assertTrue(notice(false).contains(strings.get("dashboard.banner.no_renderer.title")))
    }
}
