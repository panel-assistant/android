package io.panelassistant.android

import android.content.ContextWrapper
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.sensors.SensorReporter
import io.panelassistant.android.util.DashboardTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test

/** The service's display owner over [config], launching the dashboard through [system]. */
internal fun ambientServiceDisplay(
    config: Config,
    system: SystemController,
    sensors: () -> SensorReporter = { error("unused") },
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
): ServiceDisplay {
    val controls = DashboardRendererRig.allocate(ServiceSystemControls::class.java)
    ServiceSystemControls::class.java.getDeclaredField("system").apply { isAccessible = true }.set(controls, system)
    return ServiceDisplay(
        service = ContextWrapper(null), scope = scope,
        teardownBoundary = ServiceTeardownBoundary(), config = { config },
        profile = { error("unused") }, runtime = { error("unused") }, runtimeInstalled = { false },
        liveSettingAuthority = { error("unused") }, haLinks = { error("unused") },
        sensors = sensors, sensorsReady = { false }, controls = { controls },
    )
}

class AmbientThemeConsentTest {
    @Test fun anAmbientVerdictReconcilesWithoutExplicitRetryConsent() {
        val ha = LoopbackHa()
        val rig = DashboardRendererRig(prefs = mapOf(
            "ha_url" to ha.url, "ha_token" to "expired",
            "ha_token_expiry" to System.currentTimeMillis() / 1000 - 10,
            "ha_refresh_token" to "ambient-refused", "ha_client_id" to "client",
            "dashboard_theme" to DashboardTheme.AMBIENT, "auto_brightness" to true,
            "dashboard_theme_ambient_dark" to false,
        ))
        try {
            HaCredentialManager.forgetRefusal()
            BuiltinDashboard.clearRendererLatch()
            BuiltinDashboard.setActivityForeground(rig.owner, true)
            BuiltinDashboard.setActivityAuthLatched(rig.owner, true)
            BuiltinDashboard.setAppliedThemeSignature(rig.owner, DashboardTheme.LIGHT)
            ha.answer(400, """{"error":"invalid_grant"}""")
            assertTrue(HaCredentialManager.resolve(rig.config).rejected)
            assertEquals(1, ha.requests.get())
            val start = "START io.panelassistant.android/.DashboardActivity"
            val daemon = FakeDaemon(replies = mapOf(start to "OK"))
            val system = SystemController(FakeSystemEnv(ownPackage = "io.panelassistant.android"), FakeRootShell(), daemon, sdkInt = 29)
            val display = ambientServiceDisplay(rig.config, system)
            var reconciles = 0
            BuiltinDashboard.setReconciler(rig.owner) { reconciles++ }
            val reconcile = ServiceDisplay::class.java.getDeclaredMethod("reconcileAmbientTheme").apply { isAccessible = true }
            rig.config.setDashboardAmbientDark(true)
            repeat(2) { reconcile.invoke(display) }
            assertEquals("one request per resolution", 1, reconciles)
            assertFalse("room light is not retry consent", BuiltinDashboard.consumeReloadRequest())
            assertEquals("", BuiltinDashboard.consumeReloadReason())
            assertTrue(BuiltinDashboard.authLatched)
            assertTrue(HaCredentialManager.resolve(rig.config).rejected)
            assertEquals("no repeated refused token request", 1, ha.requests.get())

            // Once the page carries the verdict the request is spent, so a page that later drifts
            // from it (a relaunch baked another scheme) is rebuilt again.
            BuiltinDashboard.setAppliedThemeSignature(rig.owner, rig.config.dashboardThemeEffective)
            reconcile.invoke(display)
            assertEquals("a page that carries the verdict is left alone", 1, reconciles)
            BuiltinDashboard.setAppliedThemeSignature(rig.owner, DashboardTheme.LIGHT)
            reconcile.invoke(display)
            assertEquals("a page that drifted from the verdict is asked again", 2, reconciles)
            assertEquals("a launch pauses the dashboard, which ends a call", emptyList<String>(), daemon.sent)

            BuiltinDashboard.setAppliedThemeSignature(rig.owner, rig.config.dashboardThemeEffective)
            reconcile.invoke(display)
            BuiltinDashboard.setAppliedThemeSignature(rig.owner, DashboardTheme.LIGHT)
            while (BuiltinDashboard.consumeRebuildBudget(1_000L)) Unit
            reconcile.invoke(display)
            assertEquals("a renderer that keeps crashing is left alone", 2, reconciles)
        } finally {
            BuiltinDashboard.clearRendererLatch()
            BuiltinDashboard.consumeSupersededReload()
            HaCredentialManager.forgetRefusal()
            rig.close()
            ha.close()
        }
    }
}
