package io.panelassistant.android

import android.content.res.Resources
import android.util.DisplayMetrics
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.ConfigValueProjection
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The built-in dashboard reads a Config of its own that the service never attaches a profile to. Its page
 * scale, applied at start, on resume and after every page load, must match the zoom Configure shows.
 */
class DashboardZoomProfileTest {
    @After fun forgetProcessProfile() { ProcessDeviceProfile.current = null }

    @Test fun `the built-in dashboard scales to the zoom Configure shows on a Portal`() {
        val portal = BundledProfileFixtures.profile("meta-portal-10-gen2")
        data class Row(val name: String, val stored: Int?, val expected: Int, val profiled: Boolean = true)
        listOf(
            Row("no stored zoom: the profile's default", stored = null, expected = 85),
            Row("an explicit zoom the owner set", stored = 96, expected = 96),
            Row("an explicit zoom equal to the old product default", stored = 100, expected = 100),
            Row("no profile resolved: the product default", stored = null, expected = 100, profiled = false),
        ).forEach { row ->
            ProcessDeviceProfile.current = null
            val prefs = DashboardRendererRig.SIGNED_IN + ("friendly_name" to "Zoom test") +
                listOfNotNull(row.stored?.let { "dashboard_zoom" to it })
            DashboardRendererRig(prefs = prefs).use { rig ->
                // The service: its own Config over the same store, with the profile it resolved.
                val service = Config(rig.store.instance)
                if (row.profiled) service.attachServiceProfile(portal)
                val configure = JSONObject(ConfigValueProjection(
                    service, { emptyMap() }, { emptyMap() }, { emptyMap() }, { emptySet() }, { "{}" }, { "{}" }, { null },
                ).settingsValuesJson()).getInt("dashboard_zoom")
                assertEquals(row.name, row.expected, configure)

                val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace")
                rig.show(page)
                rig.activity.withDensity(2f)
                rig.call("applyZoom")

                assertEquals(row.name, row.expected, (rig.get("activityConfig") as Config).dashboardZoom)
                assertEquals(row.name, listOf("setInitialScale ${2 * row.expected}"), page.calls.filter { it.startsWith("setInitialScale") })
                assertEquals(row.name, row.stored, rig.store.values["dashboard_zoom"])
            }
        }
    }

    /** Gives the allocated activity resources whose display density is [density]. */
    private fun DashboardActivity.withDensity(density: Float) {
        val metrics = DisplayMetrics().also { it.density = density }
        @Suppress("DEPRECATION")
        val resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics(): DisplayMetrics = metrics
        }
        var type: Class<*>? = javaClass
        while (type != null) {
            type.declaredFields.filter { it.name == "mResources" && it.type == Resources::class.java }
                .forEach { it.isAccessible = true; it.set(this, resources) }
            type = type.superclass
        }
    }
}
