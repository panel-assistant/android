package io.panelassistant.android

import android.content.Context
import android.content.ContextWrapper
import android.app.Activity
import android.content.res.Configuration
import android.content.res.Resources
import android.hardware.Sensor
import io.panelassistant.android.control.AdaptiveBaselineCache
import io.panelassistant.android.control.AdaptiveBrightnessRange
import io.panelassistant.android.control.AmbientHistoryRuntime
import io.panelassistant.android.control.AutoBrightnessController
import io.panelassistant.android.control.BaselineEstimate
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.ManualBrightnessAuthority
import io.panelassistant.android.control.ManualBrightnessPreferenceRecord
import io.panelassistant.android.control.ManualBrightnessPreferenceStore
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.sensors.HaAmbientLuxSubscriber
import io.panelassistant.android.sensors.HaExactEntityStreamOwner
import io.panelassistant.android.sensors.SensorReporter
import java.lang.reflect.Proxy
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ln1p
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.util.DashboardTheme
import io.panelassistant.android.util.MonotonicDeadline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ambient reaches every themed surface through the effective policy, and a new verdict reaches the
 * dashboard through the same rebuild a Dashboard theme change uses.
 */
class AmbientThemeWiringContractTest {

    // --- when a verdict has to rebuild the dashboard ----------------------------------------------

    @Test fun `a verdict the page does not carry rebuilds the dashboard in front`() {
        assertTrue(ambientThemeNeedsRebuild(DashboardTheme.DARK, DashboardTheme.LIGHT, builtinRenderer = true, foreground = true))
        assertTrue(ambientThemeNeedsRebuild(DashboardTheme.FOLLOW, DashboardTheme.DARK, builtinRenderer = true, foreground = true))
    }

    @Test fun `a page that already carries the verdict is left alone`() {
        assertFalse(ambientThemeNeedsRebuild(DashboardTheme.DARK, DashboardTheme.DARK, builtinRenderer = true, foreground = true))
    }

    @Test fun `nothing is pulled to the front or rebuilt for a renderer that is not ours`() {
        assertFalse(ambientThemeNeedsRebuild(DashboardTheme.DARK, DashboardTheme.LIGHT, builtinRenderer = true, foreground = false))
        assertFalse(ambientThemeNeedsRebuild(DashboardTheme.DARK, DashboardTheme.LIGHT, builtinRenderer = false, foreground = true))
        assertFalse(ambientThemeNeedsRebuild(DashboardTheme.DARK, null, builtinRenderer = true, foreground = true))
    }

    @Test fun `one rebuild is requested per resolution so a relaunch that cannot rebuild does not loop`() {
        assertFalse(
            ambientThemeNeedsRebuild(
                DashboardTheme.DARK, DashboardTheme.LIGHT, builtinRenderer = true, foreground = true,
                alreadyRequested = DashboardTheme.DARK,
            ),
        )
        assertTrue(
            "a new resolution is requested even after an earlier one",
            ambientThemeNeedsRebuild(
                DashboardTheme.LIGHT, DashboardTheme.DARK, builtinRenderer = true, foreground = true,
                alreadyRequested = DashboardTheme.DARK,
            ),
        )
    }

    @Test fun `a verdict reached while the dashboard is away is applied when it returns, until adaptive brightness closes`() {
        AmbientDisplayRig().use { rig ->
            rig.config.setDashboardAmbientDark(true)
            rig.returnToFront()
            assertEquals("its return applies the verdict", listOf(rig.launch), rig.daemon.sent)

            BuiltinDashboard.setAppliedThemeSignature(rig.owner, DashboardTheme.DARK)
            rig.returnToFront()
            BuiltinDashboard.setAppliedThemeSignature(rig.owner, DashboardTheme.LIGHT)
            rig.display.closeAdaptive({ _, close -> close() }, MonotonicDeadline(0))
            rig.returnToFront()
            assertEquals("a stopped service answers no return", listOf(rig.launch), rig.daemon.sent)
        }
    }

    @Test fun `the service's controller publishes its verdict to the dashboard rebuild`() {
        // Source-text reason: the service builds its controller over the panel's SQLite state store, which
        // this JVM cannot open. The controller's publication and the rebuild it reaches both run here and
        // in AmbientThemeConsentTest; only the constructor argument joining them is read, wherever it sits.
        val construction = TestSources.productionCode().values.flatMap { code ->
            Regex("""(?<!class )\bAutoBrightnessController\((?:[^()]|\([^()]*\))*\)""").findAll(code).map { it.value }.toList()
        }
        assertEquals("the service builds one controller", 1, construction.size)
        assertTrue(construction.single(), construction.single().contains("onAmbientThemeChanged = ::reconcileAmbientTheme"))
    }

    @Test fun `the return listener fires only when the dashboard comes to the front`() {
        val owner = BuiltinDashboard.acquireActivityOwner()
        var gained = 0
        try {
            BuiltinDashboard.setActivityForeground(owner, false)
            BuiltinDashboard.setForegroundGainedListener { gained++ }
            BuiltinDashboard.setActivityForeground(owner, true)
            assertEquals("coming to the front fires once", 1, gained)
            BuiltinDashboard.setActivityForeground(owner, true)
            assertEquals("staying in front does not fire again", 1, gained)
            BuiltinDashboard.setActivityForeground(owner, false)
            assertEquals("leaving the front does not fire", 1, gained)
            BuiltinDashboard.setActivityForeground(owner, true)
            assertEquals("each return fires", 2, gained)
            BuiltinDashboard.setForegroundGainedListener(null)
            BuiltinDashboard.setActivityForeground(owner, false)
            BuiltinDashboard.setActivityForeground(owner, true)
            assertEquals("a cleared listener is not called", 2, gained)
        } finally {
            BuiltinDashboard.setForegroundGainedListener(null)
            BuiltinDashboard.releaseActivityOwner(owner)
        }
    }

    @Test fun `the controller judges smoothed light on the learned room scale`() {
        AmbientControllerRig().use { rig ->
            rig.sample(0, 100.0)
            assertEquals("100 lx is this room's dark endpoint", 0.0, rig.controller.status().ambientTheme.level!!, 1e-9)
            rig.sample(250, 10_000.0)
            val level = rig.controller.status().ambientTheme.level!!
            assertTrue("the model smooths a sudden change rather than judging raw lux: $level", level > 0.0 && level < 0.4)
            assertEquals("a transient bright sample has not changed the persisted verdict", false, rig.config.dashboardAmbientDark)
        }
    }

    @Test fun `a pending verdict is judged at its dwell deadline and published persisted off lock`() {
        AmbientControllerRig().use { rig ->
            rig.sample(0, 100.0)
            assertEquals(true, rig.controller.status().ambientTheme.pendingDark)
            assertEquals(false, rig.config.dashboardAmbientDark)
            assertTrue(rig.callbacks.isEmpty())

            // This earlier evaluation replaces the calm timer. Its successor must still fire at
            // the original dwell deadline, even if the room never supplies another sample.
            rig.sample(59_000, 1.0)
            assertEquals("remaining dwell wins over the calm interval", 60_000L, rig.scheduler.nextDeadline())
            rig.advance(59_999)
            assertEquals(false, rig.config.dashboardAmbientDark)
            assertTrue(rig.callbacks.isEmpty())
            rig.advance(60_000)
            assertEquals(true, rig.controller.status().ambientTheme.verdictDark)
            assertEquals(true, rig.config.dashboardAmbientDark)
            assertEquals("one callback, after persistence and outside the controller monitor", listOf(true to false), rig.callbacks)
            rig.advance(120_000)
            assertEquals("a stable verdict is not published twice", listOf(true to false), rig.callbacks)
        }
    }

    @Test fun `native screens follow the ambient verdict over a contrary Home Assistant preference`() {
        val resources = object : Resources(null, null, null) {
            override fun getConfiguration(): Configuration = Configuration().apply {
                uiMode = Configuration.UI_MODE_NIGHT_NO
            }
        }
        val activity = object : Activity() {
            override fun getPackageName(): String = "io.panelassistant.android"
            override fun getResources(): Resources = resources
        }
        for (roomDark in listOf(true, false)) {
            val prefs = fakePreferences(initial = mapOf(
                "dashboard_theme" to DashboardTheme.AMBIENT,
                "auto_brightness" to true,
                "dashboard_theme_ambient_dark" to roomDark,
                "dashboard_theme_dark" to !roomDark,
            ))
            assertEquals("native surface follows the room", roomDark, StatusSurface.darkFor(activity, Config(prefs.instance)))
            prefs.values["auto_brightness"] = false
            assertEquals("without the ambient model it follows Home Assistant", !roomDark, StatusSurface.darkFor(activity, Config(prefs.instance)))
        }
    }

    @Test fun `a changed ambient input reaches the status screens' redraw`() {
        // Source-text reason: the mockable Android jar makes Activity.runOnUiThread a no-op and the activity is
        // final, so nothing the preference listener dispatches runs here. This reads only which stored keys
        // reach the call that redraws, wherever the listener sits, not the redraw itself.
        val conditions = TestSources.productionCode().values.flatMap { code ->
            Regex("""if \(([^{}]*)\) \{\s*runOnUiThread \{[^{}]*\bconvergeStatusTheme\(\)""").findAll(code).map { it.groupValues[1] }.toList()
        }
        assertEquals("one listener redraws the status screens", 1, conditions.size)
        for (key in listOf("dashboard_theme_ambient_dark", "auto_brightness")) {
            assertTrue("$key: ${conditions.single()}", conditions.single().contains("key == \"$key\""))
        }
    }

    /** The service's display owner with its adaptive brightness started, over a page carrying the light scheme. */
    private class AmbientDisplayRig : AutoCloseable {
        val launch = "START io.panelassistant.android/.DashboardActivity"
        val daemon = FakeDaemon(replies = mapOf(launch to "OK"))
        val owner = BuiltinDashboard.acquireActivityOwner()
        private val room = AmbientControllerRig(DashboardRendererRig.SIGNED_IN + ("dashboard_theme" to DashboardTheme.AMBIENT))
        val config get() = room.config
        private val running = Job()
        val display: ServiceDisplay

        init {
            BuiltinDashboard.setAppliedThemeSignature(owner, DashboardTheme.LIGHT)
            val sensors = DashboardRendererRig.allocate(SensorReporter::class.java)
            set(sensors, "lightSensor", DashboardRendererRig.allocate(Sensor::class.java))
            display = ambientServiceDisplay(
                config, SystemController(FakeSystemEnv(ownPackage = "io.panelassistant.android"), FakeRootShell(), daemon, sdkInt = 29),
                sensors = { sensors }, scope = CoroutineScope(Dispatchers.Unconfined + running),
            )
            set(display, "autoBright", room.controller)
            set(display, "brightness", BrightnessController(ContextWrapper(null), FakeDaemon()))
            val scope = CoroutineScope(running)
            set(display, "haAmbientLux", HaAmbientLuxSubscriber(
                scope, unused(), unused(), HaExactEntityStreamOwner(scope, unused(), unused()), onSample = {},
            ))
            display.startAdaptive()
        }

        /** Leave the front and come back, then let whatever that started finish. */
        fun returnToFront() {
            BuiltinDashboard.setActivityForeground(owner, false)
            BuiltinDashboard.setActivityForeground(owner, true)
            runBlocking { running.children.toList().joinAll() }
        }

        private inline fun <reified T : Any> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            error("unused: ${method.name}")
        } as T

        private fun set(target: Any, field: String, value: Any) =
            target.javaClass.getDeclaredField(field).apply { isAccessible = true }.set(target, value)

        override fun close() {
            running.cancel()
            BuiltinDashboard.setForegroundGainedListener(null)
            BuiltinDashboard.releaseActivityOwner(owner)
            room.close()
        }
    }

    /** Real controller ticks, with only time, IO scheduling and baseline evidence supplied by the test. */
    private class AmbientControllerRig(prefs: Map<String, Any?> = emptyMap()) : AutoCloseable {
        var now = 0L
        val scheduler = ManualScheduler { now }
        private val historyScheduler = ManualScheduler { now }
        val config = Config(fakePreferences(prefs + mapOf(
            "auto_brightness" to true, "dashboard_theme_ambient_dark" to false,
        )).instance)
        val callbacks = mutableListOf<Pair<Boolean?, Boolean>>()
        lateinit var controller: AutoBrightnessController
            private set

        init {
            val context = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            }
            controller = AutoBrightnessController(
                context, BrightnessController(context, FakeDaemon()), config,
                wallClockMs = { 1_700_000_000_000L + now }, elapsedRealtimeMs = { now },
                history = AmbientHistoryRuntime(context, executor = historyScheduler),
                preference = ManualBrightnessAuthority(object : ManualBrightnessPreferenceStore {
                    override fun load(): ManualBrightnessPreferenceRecord? = null
                    override fun save(record: ManualBrightnessPreferenceRecord) = Unit
                    override fun clear() = Unit
                }, wallClockMs = { 1_700_000_000_000L + now }, elapsedRealtimeMs = { now }, bootCount = { 1 }),
                baselineCache = AdaptiveBaselineCache { _, _, _, _, _ ->
                    BaselineEstimate(ln1p(100.0), 0.1, 0, 0,
                        AdaptiveBrightnessRange(ln1p(100.0), ln1p(10_000.0), 1.0))
                },
                canWriteBrightness = { false },
                onAmbientThemeChanged = { callbacks += config.dashboardAmbientDark to Thread.holdsLock(controller) },
            )
            // No production scheduler injection exists. Replace the idle executor before the first
            // public sensor input; ticks, rescheduling and callback dispatch remain production code.
            val field = AutoBrightnessController::class.java.getDeclaredField("scheduler").apply { isAccessible = true }
            (field.get(controller) as ScheduledThreadPoolExecutor).shutdownNow()
            field.set(controller, scheduler)
        }

        fun sample(at: Long, lux: Double) {
            now = at
            controller.submitPanelLux(lux)
            scheduler.runDue()
        }
        fun advance(at: Long) { now = at; scheduler.runDue() }
        override fun close() { controller.closeAndJoin(0); historyScheduler.shutdownNow(); scheduler.shutdownNow() }
    }

    private class ManualScheduler(private val clock: () -> Long) : ScheduledThreadPoolExecutor(1) {
        private val tasks = mutableListOf<Task>()
        private inner class Task(val at: Long, runnable: Runnable) : FutureTask<Unit>(runnable, Unit), ScheduledFuture<Unit> {
            override fun getDelay(unit: TimeUnit): Long = unit.convert(at - clock(), TimeUnit.MILLISECONDS)
            override fun compareTo(other: Delayed): Int = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        }
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            Task(clock() + unit.toMillis(delay), command).also { tasks += it }
        override fun execute(command: Runnable) { schedule(command, 0, TimeUnit.MILLISECONDS) }
        fun nextDeadline(): Long = tasks.filterNot { it.isDone }.minOf { it.at }
        fun runDue() {
            while (true) {
                val task = tasks.filter { !it.isDone && it.at <= clock() }.minByOrNull { it.at } ?: return
                task.run()
                task.get() // Surface uncaught task failures rather than silently swallowing them.
            }
        }
    }
}
