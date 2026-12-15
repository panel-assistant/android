package io.panelassistant.android

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.PowerController
import io.panelassistant.android.control.PowerSafetyController
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.InMemoryDisplacedScreenTimeout
import io.panelassistant.android.control.PowerRepairStepStatus
import io.panelassistant.android.control.RouteSelection
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.platform.ScreenPower
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.state.StateConverger
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.ServiceRuntimeOwner
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Configure page's power-safety repair turns prevent_idle_dim on outside the command dispatcher.
 * Panel Assistant's prevent_idle_dim switch must learn of it from the repair itself, not from the next
 * 60-second audit. Drives the production caller ([ServiceDisplay.repairPowerSafety], which the
 * `/power-safety/repair` route invokes) against the real state core, with fakes only at the Android
 * power/settings boundary.
 */
internal class PowerSafetyRepairReportsSettingTest : PanelRuntimeRig() {

    private class PowerContext : ContextWrapper(null) {
        private val pm = allocate(PowerManager::class.java)
        private val resolver = object : ContentResolver(null) {}
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = if (name == Context.POWER_SERVICE) pm else null
        override fun getContentResolver(): ContentResolver = resolver
        override fun getPackageName(): String = "io.panelassistant.android"
    }

    private fun display(rig: Rig, screen: ScreenController? = null): ServiceDisplay {
        val context = PowerContext()
        val runtime = ServiceRuntimeOwner(
            PaneldService.NetworkRuntime(rig.core, rig.commands, allocate(MdnsAdvertiser::class.java)),
            "power-safety-repair-test",
        )
        val display = ServiceDisplay(
            service = context,
            scope = CoroutineScope(Dispatchers.Unconfined),
            teardownBoundary = ServiceTeardownBoundary(),
            config = { rig.config },
            profile = { error("repair reads no profile") },
            runtime = { runtime },
            runtimeInstalled = { true },
            liveSettingAuthority = { error("repair queues no live setting") },
            haLinks = { error("repair touches no HA link") },
            sensors = { error("repair reads no sensor") },
            sensorsReady = { false },
            controls = { error("repair uses no system control") },
        )
        val power = PowerController(context)
        fun set(name: String, value: Any) =
            ServiceDisplay::class.java.getDeclaredField(name).apply { isAccessible = true }.set(display, value)
        set("power", power)
        set("brightness", BrightnessController(context, FakeDaemon()))
        set(
            "powerSafety",
            PowerSafetyController(
                context = context,
                power = power,
                root = FakeRootShell(available = false),
                screenOffMechanism = "brightness_zero",
                screenRouteSelection = { RouteSelection(ScreenOff.BRIGHTNESS_ZERO, null, "test") },
            ).let { default ->
                // The service's wiring (ServiceDisplay.buildPowerAndSleep) when the test gives it a screen.
                screen?.let {
                    PowerSafetyController(
                        context = context,
                        power = power,
                        root = FakeRootShell(available = false),
                        screenOffMechanism = "screen_timeout",
                        screenRouteSelection = it::routeSelection,
                        sleepSettings = it::configuredSleepSettings,
                    )
                } ?: default
            },
        )
        return display
    }

    @Test fun aRepairThatTurnsOnPreventIdleDimReportsItToPanelAssistantAtOnce() {
        val rig = rig(configure = { it.setPreventIdleDim(false) })
        try {
            val reported = CopyOnWriteArrayList<String>()
            rig.core.addStateSink { channel, observation ->
                if (channel == "prevent_idle_dim" && observation is StateConverger.Observation.Known) {
                    reported += observation.payload
                }
            }

            display(rig).repairPowerSafety()

            assertTrue("the repair persisted the guard", rig.config.preventIdleDim)
            drainStatePump()
            assertEquals(
                "Panel Assistant's switch was left on OFF until the next audit",
                "ON",
                reported.lastOrNull(),
            )
        } finally { rig.close() }
    }

    @Test fun powerSafetyKeepsTheMaskUntilWakeRestoresIt() = checkMask()

    @Test fun powerSafetyKeepsTheMaskUntilRefusedSleepRollsBack() = checkMask(sleeps = false)

    @Test fun powerSafetyShowsLiveZeroAfterFailedRestoreUntilWakeRetries() = checkMask(failRestore = true)

    private fun checkMask(sleeps: Boolean = true, failRestore: Boolean = false) {
        val rig = rig()
        try {
            val fake = FakeScreenPower().apply {
                canWrite = true
                canWriteSecure = true
                stayOnMask = 7
                shortTimeoutSleeps = sleeps
            }
            val saved = InMemoryDisplacedScreenTimeout()
            var afterClear: Int? = null
            lateinit var page: ServiceDisplay
            fun reported() = page.powerSafety.assess(
                keepAwakeConfigured = true, preventIdleDimConfigured = true,
            ).observation.stayOnWhilePluggedIn

            val power = object : ScreenPower by fake {
                override fun setStayOnWhilePluggedInMask(mask: Int): Boolean {
                    if (mask != 0 && fake.timeoutWrites == 1) assertEquals("during restore", 7, reported())
                    return fake.setStayOnWhilePluggedInMask(mask)
                }
            }
            val screen = ScreenController(
                FakeBacklight(200), power, FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.SCREEN_TIMEOUT, nap = {}, displacedTimeout = saved, touchCount = {
                    // The first touch sample pauses sleep after the mask clear, before the short timeout.
                    if (fake.timeoutWrites == 0) {
                        assertEquals(0, fake.stayOnMask)
                        afterClear = reported()
                    }
                    0L
                },
            )
            page = display(rig, screen)
            screen.sleep()
            assertEquals("after clear", 7, afterClear)
            assertEquals(!sleeps, fake.interactive)
            if (sleeps) {
                assertEquals(7, reported())
                fake.interactive = true
                fake.canWriteSecure = !failRestore
                screen.wake()
            }
            if (failRestore) {
                assertEquals(0, reported())
                assertEquals(7, saved.displacedStayOnMask)
                fake.canWriteSecure = true
                screen.wake()
            }
            assertEquals(7, fake.stayOnMask)
            assertEquals(-1, saved.displacedStayOnMask)
            assertEquals(7, reported())
        } finally { rig.close() }
    }

    private class SleepRow(val name: String, val pauseOnRead: Int, val read: (ServiceDisplay) -> Pair<PowerRepairStepStatus?, Int?>)

    /**
     * A screen-timeout sleep writes a temporary short SCREEN_OFF_TIMEOUT while the configured one is held. Every Power
     * Safety read, the page's and both of Repair's, must judge the configured value even when it chose "no held sleep"
     * just before that short write landed; Repair must not then turn prevent_idle_dim on again for a guarded panel.
     */
    @Test fun powerSafetyReadsTheConfiguredTimeoutAcrossAScreenTimeoutSleepsShortWrite() {
        val repair = { display: ServiceDisplay ->
            display.repairPowerSafety().let { it.preventIdleDim to it.assessment.observation.screenOffTimeoutMs }
        }
        val rows = listOf(
            SleepRow("Repair's first read crosses the short write", pauseOnRead = 1, read = repair),
            SleepRow("Repair's last read crosses the short write", pauseOnRead = 2, read = repair),
            SleepRow("the page's read crosses the short write", pauseOnRead = 1, read = { display ->
                null to display.powerSafety.assess(keepAwakeConfigured = true, preventIdleDimConfigured = true).observation.screenOffTimeoutMs
            }),
            SleepRow("control: no sleep", pauseOnRead = 0, read = repair),
        )
        val failures = rows.mapNotNull { row -> runSleepRow(row)?.let { "${row.name}: $it" } }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runSleepRow(row: SleepRow): String? {
        val rig = rig(configure = { it.setKeepAwake(true); it.setPreventIdleDim(true) })
        try {
            val fake = FakeScreenPower().apply {
                canWrite = true
                canWriteSecure = true
                stayOnMask = 7
                timeoutMs = Int.MAX_VALUE
            }
            val reader = AtomicReference<Thread?>()
            val reads = AtomicInteger()
            val readPaused = CountDownLatch(1)
            val shortWritten = CountDownLatch(1)
            val power = object : ScreenPower by fake {
                override fun screenOffTimeoutMs(): Int {
                    // The reader has chosen its held record; the sleep's short write lands before it reads Android.
                    if (Thread.currentThread() === reader.get() && reads.incrementAndGet() == row.pauseOnRead) {
                        readPaused.countDown()
                        shortWritten.await(5, TimeUnit.SECONDS)
                    }
                    return fake.screenOffTimeoutMs()
                }
                override fun setScreenOffTimeoutMs(ms: Int): Boolean =
                    fake.setScreenOffTimeoutMs(ms).also { if (it && ms < 60_000) shortWritten.countDown() }
            }
            val screen = ScreenController(
                FakeBacklight(200), power, FakeRootShell(runResult = false), FakeDaemon(), FakeWakeTap(),
                ScreenOff.SCREEN_TIMEOUT, nap = {}, displacedTimeout = InMemoryDisplacedScreenTimeout(), touchCount = { 0L },
            )
            val display = display(rig, screen)
            val result = AtomicReference<Pair<PowerRepairStepStatus?, Int?>>()
            val failure = AtomicReference<Throwable?>()
            val read = Thread { runCatching { result.set(row.read(display)) }.onFailure(failure::set) }
            reader.set(read)
            read.start()
            if (row.pauseOnRead > 0) {
                if (!readPaused.await(5, TimeUnit.SECONDS)) return "the read never reached Android's timeout"
                screen.sleep()
                if (fake.timeoutMs >= 60_000) return "precondition: the sleep wrote no short timeout"
            }
            read.join(10_000)
            failure.get()?.let { return "the read threw $it" }
            val (step, timeoutMs) = result.get() ?: return "the read never finished"
            if (step != null && step != PowerRepairStepStatus.ALREADY) return "Repair turned prevent_idle_dim on again ($step)"
            if (timeoutMs != Int.MAX_VALUE) return "judged a screen timeout of $timeoutMs ms"
            return null
        } finally { rig.close() }
    }
}
