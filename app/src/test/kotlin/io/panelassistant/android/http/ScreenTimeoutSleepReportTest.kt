package io.panelassistant.android.http

import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.ScreenTimeoutController
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.state.StateConverger
import io.panelassistant.android.testsupport.PanelRuntimeRig
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A screen OFF over the screen-timeout route writes a temporary short SCREEN_OFF_TIMEOUT. Android's Settings
 * observer may reconcile the Home Assistant timeout channel while that write waits for Android to sleep; the
 * channel must keep reporting the owner's configured timeout throughout, and after the sleep, an audit and the wake.
 */
internal class ScreenTimeoutSleepReportTest : PanelRuntimeRig() {
    private val rigs = mutableListOf<Rig>()

    @After fun tearDown() {
        rigs.forEach { it.close() }
    }

    private enum class Wake { COMMAND, ANDROID }

    private data class Row(
        val name: String,
        val androidSleeps: Boolean,
        val observerAroundWrites: Boolean,
        val wake: Wake = Wake.COMMAND,
        val auditRacesShortWrite: Boolean = false,
    )

    @Test fun theTimeoutChannelReportsTheConfiguredTimeoutThroughAScreenTimeoutSleep() {
        val rows = listOf(
            Row("observer runs around each write, Android sleeps", androidSleeps = true, observerAroundWrites = true),
            Row("observer runs around each write, Android declines the sleep", androidSleeps = false, observerAroundWrites = true),
            Row("observer runs around each write, Android wakes itself", androidSleeps = true, observerAroundWrites = true, wake = Wake.ANDROID),
            Row("an audit reads across the short write", androidSleeps = true, observerAroundWrites = false, auditRacesShortWrite = true),
            Row("control: no observer during the sleep", androidSleeps = true, observerAroundWrites = false),
        )
        val failures = rows.mapNotNull { row -> runRow(row)?.let { "${row.name}: $it" } }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    private fun runRow(row: Row): String? {
        val fake = FakeScreenPower().apply {
            canWrite = true
            timeoutMs = INITIAL_MS
            shortTimeoutSleeps = row.androidSleeps
        }
        val observer = AtomicReference<(() -> Unit)?>()
        val runObserver = { if (row.observerAroundWrites) observer.get()?.let { thread { it() }.join() } }
        val pauseRead = AtomicBoolean(false)
        val readPaused = CountDownLatch(1)
        val shortWritten = CountDownLatch(1)
        // One SCREEN_OFF_TIMEOUT: the screen controller's sleep route and the brightness controller's channel read share it.
        // The service's Settings observer runs on the main looper, so it can land just before a write as well as after it.
        val power = object : ScreenPower by fake {
            override fun setScreenOffTimeoutMs(ms: Int): Boolean {
                runObserver()
                val written = fake.setScreenOffTimeoutMs(ms)
                if (written && ms < 60_000) shortWritten.countDown()
                runObserver()
                return written
            }
        }
        val rig = rig(
            deviceSecure = false,
            screenOff = ScreenOff.SCREEN_TIMEOUT,
            screenPower = power,
            screenOffTimeout = ScreenTimeoutController(
                read = {
                    // An audit that has already chosen "no held record" reads the live value after the short write.
                    if (pauseRead.compareAndSet(true, false)) {
                        readPaused.countDown()
                        shortWritten.await(5, TimeUnit.SECONDS)
                    }
                    fake.timeoutMs
                },
                write = { fake.timeoutMs = it; true },
            ),
        ).also { it.start(); rigs += it }
        val reported = Collections.synchronizedList(mutableListOf<String>())
        rig.core.addStateSink { channel, observation ->
            if (channel == "screen_off_timeout") reported += (observation as? StateConverger.Observation.Known)?.payload ?: observation.toString()
        }
        if (submitNative(rig, "prevent_idle_dim", "OFF") != PanelAssistantCommandResult.Applied) return "prevent idle dim OFF was not applied"
        drainStatePump()
        // Prevent idle dim OFF puts the owner's saved timeout back; that is the configured value from here on.
        val configuredMs = fake.timeoutMs
        val configured = (configuredMs / 1_000).toString()
        rig.core.reconcile("screen_off_timeout")
        if (configuredMs < 60_000 || reported.lastOrNull() != configured) return "before the off the channel reported ${reported.toList()} for $configuredMs ms"
        reported.clear()
        observer.set { rig.core.reconcile("screen_off_timeout") }

        val audit = if (row.auditRacesShortWrite) {
            pauseRead.set(true)
            thread { rig.core.reconcile("screen_off_timeout") }.also {
                if (!readPaused.await(5, TimeUnit.SECONDS)) return "the audit never reached its live read"
            }
        } else null
        val off = submitNative(rig, "screen", CommandValue.Light(on = false))
        audit?.join(5_000)
        // A sleep Android does not take falls back to the visible floor and is answered as not applied.
        if ((off == PanelAssistantCommandResult.Applied) != row.androidSleeps) return "the OFF was answered $off"
        drainStatePump()
        rig.core.reconcile("screen_off_timeout")
        val afterOff = reported.toList()
        when (row.wake) {
            Wake.COMMAND -> {
                submitNative(rig, "screen", CommandValue.Light(on = true))
                fake.interactive = true
            }
            // The screen-on receiver's call when Android woke the panel itself.
            Wake.ANDROID -> {
                fake.interactive = true
                if (!rig.screen.reconcilePhysicalWake()) return "the platform wake was not adopted"
            }
        }
        drainStatePump()
        rig.core.reconcile("screen_off_timeout")

        val wrong = reported.filter { it != configured }
        if (wrong.isNotEmpty()) return "reported $wrong (after the off: $afterOff, all: ${reported.toList()})"
        if (fake.timeoutMs != configuredMs) return "Android was left at ${fake.timeoutMs} ms"
        return null
    }

    private companion object {
        const val INITIAL_MS = 45_000
    }
}
