package io.panelassistant.android

import android.content.res.Resources
import android.util.DisplayMetrics
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.ConfigValueProjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The built-in dashboard reads a Config of its own that the service never attaches a profile to, and can
 * start before the service resolves the profile. Its page scale must end at the zoom Configure shows.
 */
class DashboardZoomProfileTest {
    @After fun forgetPublishedZoom() = ServiceProfileZoom.publish(null)

    @Test fun `the built-in dashboard ends at the zoom Configure shows whichever starts first`() {
        val portal = BundledProfileFixtures.profile("meta-portal-10-gen2")
        val generic = BundledProfileFixtures.profile("generic")
        data class Row(
            val name: String,
            val stored: Int?,
            val profile: DeviceProfile,
            val dashboardFirst: Boolean,
            val expected: Int,
            /** The scales the page is given, in order, and whether the publication reloads it. */
            val scales: List<Int>,
            val reloaded: Boolean,
        )
        listOf(
            Row("dashboard first, no stored zoom: reloads at the profile's", null, portal, true, 85, listOf(100, 85), true),
            Row("dashboard first, stored 96", 96, portal, true, 96, listOf(96), false),
            Row("dashboard first, stored 100", 100, portal, true, 100, listOf(100), false),
            Row("dashboard first, a profile with no zoom default", null, generic, true, 100, listOf(100), false),
            Row("service first, no stored zoom: built at the profile's", null, portal, false, 85, listOf(85), false),
        ).forEach { row ->
            ServiceProfileZoom.publish(null)
            val prefs = DashboardRendererRig.SIGNED_IN + ("friendly_name" to "Zoom test") +
                listOfNotNull(row.stored?.let { "dashboard_zoom" to it })
            // The activity's own scope runs what it launches at once, as Main.immediate does on the main thread.
            DashboardRendererRig(prefs = prefs, activityScope = CoroutineScope(Dispatchers.Unconfined)).use { rig ->
                // The service: its own Config over the same store, attaching the profile it resolved.
                val service = Config(rig.store.instance)
                fun serviceStarts() = service.attachServiceProfile(row.profile)
                if (!row.dashboardFirst) serviceStarts()

                // The renderer's start: it watches for the profile, then its first page loads and is scaled.
                rig.admitted()
                rig.call("watchProfileZoom")
                val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace")
                rig.show(page)
                rig.activity.withDensity(2f)
                rig.call("applyZoom")

                if (row.dashboardFirst) serviceStarts()

                val configure = JSONObject(ConfigValueProjection(
                    service, { emptyMap() }, { emptyMap() }, { emptyMap() }, { emptySet() }, { "{}" }, { "{}" }, { null },
                ).settingsValuesJson()).getInt("dashboard_zoom")
                assertEquals(row.name, row.expected, configure)
                assertEquals(row.name, row.expected, (rig.get("activityConfig") as Config).dashboardZoom)
                assertEquals(
                    row.name,
                    row.scales.map { "setInitialScale ${2 * it}" },
                    page.calls.filter { it.startsWith("setInitialScale") },
                )
                assertEquals(row.name, row.reloaded, page.calls.any { it == "reload" || it.startsWith("loadUrl") })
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
