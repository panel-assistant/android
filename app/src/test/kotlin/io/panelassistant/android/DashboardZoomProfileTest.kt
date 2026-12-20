package io.panelassistant.android

import android.content.res.Resources
import android.util.DisplayMetrics
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.ConfigValueProjection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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

    /**
     * The publication reaches every Activity that registered for it, not only the one showing the dashboard.
     * A renderer latched on a refused login keeps its WebView behind the latch page, and an Activity a newer
     * one has taken the renderer from lives on until its onDestroy. Neither may start a load, open a bus
     * document, re-enter admission or arm the handshake watchdog because of it; the owner's healthy page
     * still reloads at the new default.
     */
    @Test fun `the profile zoom reloads only the owning dashboard that is not latched`() {
        val portal = BundledProfileFixtures.profile("meta-portal-10-gen2")
        data class Row(val name: String, val committed: String, val resolved: Boolean)
        listOf(
            Row("latched, the dashboard page still committed", "${DashboardRendererRig.HA}/lovelace", resolved = true),
            Row("latched, the blank latch document committed", BLANK, resolved = true),
            Row("latched, blank committed and no home resolved", BLANK, resolved = false),
        ).forEach { row ->
            ServiceProfileZoom.publish(null)
            Renderer().use { latched ->
                latched.start(resolved = row.resolved)
                latched.rig.call("latchAuthFailure", "test: login refused")
                (latched.rig.get("shownPage") as ShownPageTracker).onCommitVisible(row.committed)
                latched.settled()

                Config(latched.rig.store.instance).attachServiceProfile(portal)
                latched.runQueued()

                assertEquals(row.name, RendererPhase.AUTH_LATCHED, latched.rig.phase)
                latched.assertUntouched(row.name)
            }
        }
        // The latched page's next load is a deliberate reload, and it runs at the profile zoom.
        ServiceProfileZoom.publish(null)
        Renderer().use { latched ->
            latched.start()
            latched.rig.call("latchAuthFailure", "test: login refused")
            (latched.rig.get("shownPage") as ShownPageTracker).onCommitVisible(BLANK)
            latched.settled()
            Config(latched.rig.store.instance).attachServiceProfile(portal)
            latched.runQueued()

            BuiltinDashboard.requestExplicitReload("test: reload")
            latched.rig.relaunch(android.content.Intent())
            latched.runQueued()

            val calls = latched.navigationsAndScales()
            val load = calls.indexOfFirst { it.startsWith("loadUrl") }
            assertTrue("the consented reload loads the dashboard: $calls", load >= 0)
            assertEquals("its scale is the profile's: $calls", "setInitialScale 170", calls.take(load).lastOrNull { it.startsWith("setInitialScale") })
            assertEquals(emptyList<Throwable>(), latched.escaped)
        }
        ServiceProfileZoom.publish(null)
        Renderer().use { old ->
            old.start()
            old.settled()
            // A newer Activity takes the renderer (a relaunch that made a new instance); the old one has
            // not reached onDestroy yet.
            Renderer().use { current ->
                current.start()
                current.settled()
                assertFalse("fixture: the old Activity lost the renderer", BuiltinDashboard.ownsActivity(old.rig.owner))

                Config(current.rig.store.instance).attachServiceProfile(portal)
                old.runQueued()
                current.runQueued()

                old.assertUntouched("the superseded Activity")
                assertEquals("the owner reloads at the profile zoom", listOf("setInitialScale 170", "reload"), current.navigationsAndScales())
                assertEquals("the owner's reload is watched", 1, current.watchdog.pending)
                assertEquals(emptyList<Throwable>(), current.escaped)
            }
        }
    }

    /** A dashboard Activity in the rig, with its own queued main thread and watchdog clock. */
    private class Renderer : AutoCloseable {
        private val queued = ArrayDeque<Runnable>()
        val escaped = mutableListOf<Throwable>()
        val rig = DashboardRendererRig(
            prefs = DashboardRendererRig.SIGNED_IN + ("friendly_name" to "Zoom test"),
            activityScope = CoroutineScope(
                java.util.concurrent.Executor { queued.addLast(it) }.asCoroutineDispatcher() +
                    kotlinx.coroutines.CoroutineExceptionHandler { _, e -> escaped += e },
            ),
        )
        // Scripts answer at once, so a load queued behind the pre-29 theme write runs.
        val page = RecordingWebView("${DashboardRendererRig.HA}/lovelace", answerScripts = true)
        val watchdog = WatchdogClock()
        private var document: Any? = null

        fun start(resolved: Boolean = true) {
            rig.set("reconnectSurfaceDark", { true })
            // The latch page offers no phone sign-in address here.
            DashboardStatusScreens::class.java.getDeclaredField("signInAddress").apply { isAccessible = true }
                .set(rig.statusScreens, { _: String -> null })
            rig.setPaced("postWatchdog", watchdog.post)
            rig.setPaced("cancelWatchdog", watchdog.cancel)
            if (resolved) rig.admitted()
            rig.call("watchProfileZoom")
            rig.show(page)
            rig.activity.withDensity(2f)
            val generation = rig.get("rendererGeneration") as Long
            rig.bridge.beginDocument(page, rig.config, generation)
            rig.phase = RendererPhase.CONNECTED
            rig.call("applyZoom")
        }

        /** Forget what setting up drew, keeping the WebView, its bus document and the watchdog as they stand. */
        fun settled() {
            runQueued()
            page.calls.clear()
            watchdog.clear()
            document = bridgeDocument()
        }

        fun runQueued() { while (queued.isNotEmpty()) queued.removeFirst().run() }

        fun navigationsAndScales() = page.calls.filter {
            it == "reload" || it == "loadData" || it.startsWith("loadUrl") || it.startsWith("setInitialScale")
        }

        private fun bridgeDocument(): Any? = DashboardFrontendBridge::class.java.getDeclaredField("v2BridgeDocument")
            .apply { isAccessible = true }.get(rig.bridge)

        fun assertUntouched(name: String) {
            assertEquals("$name: no load", emptyList<String>(), page.calls.filter { it == "reload" || it == "loadData" || it.startsWith("loadUrl") })
            assertSame("$name: no new bus document", document, bridgeDocument())
            assertSame("$name: the WebView stays, no re-admission", page, rig.get("web"))
            assertEquals("$name: no watchdog armed", 0, watchdog.pending)
            assertEquals("$name: nothing escaped", emptyList<Throwable>(), escaped)
        }

        override fun close() {
            (rig.get("profileZoomChanges") as AutoCloseable?)?.close()
            rig.close()
        }
    }

    private class WatchdogClock {
        private val tasks = mutableListOf<Runnable>()
        val pending: Int get() = tasks.size
        val post: (Runnable, Long) -> Boolean = { task, _ -> tasks.add(task) }
        val cancel: (Runnable) -> Unit = { task -> tasks.removeAll { it === task } }
        fun clear() = tasks.clear()
    }

    private companion object {
        const val BLANK = "data:text/html,"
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
