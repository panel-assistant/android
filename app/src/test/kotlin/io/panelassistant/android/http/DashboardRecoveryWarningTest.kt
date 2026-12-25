package io.panelassistant.android.http

import io.panelassistant.android.PanelStatus.DashboardRecoveryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardRecoveryWarningTest {
    @Test
    fun noRecoverySuppressionHasNoWarning() {
        assertNull(recoveryNotice(DashboardRecoveryState.NONE, englishCatalogue))
    }

    @Test
    fun builtinWarningOffersAnExplicitReload() {
        val notice = requireNotNull(recoveryNotice(DashboardRecoveryState.BUILTIN_RENDERER, englishCatalogue))
        val warning = notice.wire()
        assertEquals(NoticeSeverity.ACTION_NEEDED, notice.severity)
        assertEquals("The built-in dashboard could not stay open", notice.title)
        assertTrue(warning.contains("Press Reload"))
    }

    @Test
    fun externalWarningRetainsDashboardAppRemediation() {
        val notice = requireNotNull(recoveryNotice(DashboardRecoveryState.EXTERNAL_RENDERER, englishCatalogue))
        assertEquals("The dashboard app does not stay open", notice.title)
        assertTrue(notice.wire().contains("choose another Dashboard app"))
    }
}
