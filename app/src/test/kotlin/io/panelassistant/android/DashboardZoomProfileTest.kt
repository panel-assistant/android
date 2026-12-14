package io.panelassistant.android

import android.content.res.Resources
import android.util.DisplayMetrics
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.ConfigValueProjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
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
            /** The on-panel sign-in, not a dashboard page, is what the renderer shows. */
            val signIn: Boolean = false,
        )
        listOf(
            // The page loads at 100, the service publishes 85, and a resume rescales it before the queued
            // publication callback runs: the page was still loaded at 100, so it reloads.
            Row("dashboard first, no stored zoom: reloads at the profile's", null, portal, true, 85, listOf(100, 85, 85), true),
            Row("dashboard first, stored 96", 96, portal, true, 96, listOf(96, 96), false),
            Row("dashboard first, stored 100", 100, portal, true, 100, listOf(100, 100), false),
            Row("dashboard first, a profile with no zoom default", null, generic, true, 100, listOf(100, 100), false),
            Row("service first, no stored zoom: built at the profile's", null, portal, false, 85, listOf(85, 85), false),
            Row("dashboard first, on-panel sign-in showing: never reloaded", null, portal, true, 85, listOf(100, 85), false, signIn = true),
        ).forEach { row ->
            ServiceProfileZoom.publish(null)
            val prefs = DashboardRendererRig.SIGNED_IN + ("friendly_name" to "Zoom test") +
                listOfNotNull(row.stored?.let { "dashboard_zoom" to it })
            // The main thread's queue: what the activity launches waits until the test runs it.
            val queued = ArrayDeque<Runnable>()
            fun runQueued() { while (queued.isNotEmpty()) queued.removeFirst().run() }
            val escaped = mutableListOf<Throwable>()
            val main = CoroutineScope(
                java.util.concurrent.Executor { queued.addLast(it) }.asCoroutineDispatcher() +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e -> escaped += e },
            )
            DashboardRendererRig(prefs = prefs, activityScope = main).use { rig -> try {
                // The service: its own Config over the same store, attaching the profile it resolved.
                val service = Config(rig.store.instance)
                fun serviceStarts() = service.attachServiceProfile(row.profile)
                if (!row.dashboardFirst) serviceStarts()

                // The renderer's start: it watches for the profile, then its first page loads and is scaled.
                rig.admitted()
                rig.call("watchProfileZoom")
                val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace")
                rig.show(page)
                rig.phase = RendererPhase.CONNECTED   // the first page connected
                if (row.signIn) rig.set("signInShownForUrl", DashboardRendererRig.HA)
                rig.activity.withDensity(2f)
                rig.call("applyZoom")   // the first page finishing

                if (row.dashboardFirst) serviceStarts()
                rig.call("applyZoom")   // a resume, ahead of the queued publication callback
                runQueued()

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
                assertEquals(row.name, emptyList<Throwable>(), escaped)
            } finally {
                (rig.get("profileZoomChanges") as AutoCloseable?)?.close()
            } }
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
