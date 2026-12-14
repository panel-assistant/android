package io.panelassistant.android

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.panelassistant.android.util.ServiceRestartBarrier
import java.util.concurrent.CompletableFuture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: a service generation that replaces an older one in the same process replays exactly the saved-settings
 * journal the older one left when it finished. An entry the older generation retired while it drained (a newer Home
 * Assistant command superseding a deferred Configure intent) is never replayed, and an entry it wrote while draining
 * is replayed at its newest value.
 *
 * The real service: [PaneldService.start] creates the successor, which waits on the same process restart barrier a
 * stopping generation holds. The test holds that barrier itself, as the older generation, and changes the journal
 * through a [LiveSettingAuthority] over the same durable store, the object the older generation's dispatcher retires
 * entries through. It does so only once the successor's startup lane is parked at the barrier, so the successor has
 * done everything it does before the wait. Releasing the barrier lets the successor finish startup and run its
 * replay; the owner-visible result is the setting's stored value. A second pending setting, left untouched, proves
 * the replay ran before the result is read. Dedicated runner: one fresh process and cleared data per method.
 */
@RunWith(AndroidJUnit4::class)
class LiveSettingAcrossServiceReplacementInstrumentedTest {
    @Test fun aHomeAssistantCommandThatRetiredTheIntentWhileTheOldServiceDrainedIsNotReversed() =
        replacement(expected = { initial -> initial }) { old, config, initial ->
            // PanelCommandDispatcher.handlePreventIdleDim stores the command's value, then consume() retires the
            // queued Configure intent through onExternalSettingApplied, which is the old authority's discard.
            assertTrue(config.commitRaw(config.specOf(KEY), initial.toString()))
            assertTrue(old.discard(KEY))
        }

    @Test fun aNewerConfigureIntentJournalledWhileTheOldServiceDrainedReplaysAtItsNewestValue() =
        replacement(expected = { initial -> initial }) { old, config, initial ->
            // The stored value moves to the older intent, then a newer Configure request asks for the other value.
            // Only a replay of the newest journal entry can bring the stored value back.
            assertTrue(config.commitRaw(config.specOf(KEY), (!initial).toString()))
            old.applyOrQueue(KEY, initial.toString()) { _, _ -> LiveSettingApplyResult.DEFERRED }
            assertEquals("stored before the successor is released", !initial, config.preventIdleDim)
        }

    @Test fun controlAnIntentNothingRetiredReplaysAfterTheReplacement() =
        replacement(expected = { initial -> !initial }) { _, _, _ -> }

    /**
     * The deferred Configure intent is the opposite of the setting's value on this cleared emulator ([initial]). The
     * Home Assistant row keeps [initial] stored, so a stale replay shows as a flip; the newer-intent row stores the
     * opposite first, so only a replay of the newest entry restores [initial].
     */
    private fun replacement(
        expected: (initial: Boolean) -> Boolean,
        whileOldServiceDrains: (LiveSettingAuthority, Config, initial: Boolean) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" },
        )
        val context = instrumentation.targetContext
        val config = Config(context)
        val leftOver = LiveSettingAuthority.persistent(context, PanelCommandDispatcher.APPLY_SETTING_KEYS).pendingSnapshot()
        assertTrue("Runner must clear app data before every method", KEY !in leftOver && WITNESS !in leftOver)
        val initial = config.preventIdleDim
        val witness = !config.touchSound

        // The older generation: it holds the process restart barrier until its teardown is complete.
        val barrier = PaneldService::class.java.getDeclaredField("SERVICE_RESTART_BARRIER")
            .apply { isAccessible = true }.get(null) as ServiceRestartBarrier
        // On some images the app's own service is already running when the method starts. Stop it and let its
        // teardown finish, so the test's lease is the only generation ahead of the successor.
        val tail = ServiceRestartBarrier::class.java.getDeclaredField("tail").apply { isAccessible = true }
        fun noGenerationRunning() = (tail.get(barrier) as CompletableFuture<*>).isDone
        if (!noGenerationRunning()) {
            context.stopService(android.content.Intent(context, PaneldService::class.java))
            awaitTrue("the already-running service generation must finish its teardown") { noGenerationRunning() }
        }
        val older = barrier.enter()
        // Every step after the lease is taken runs under this finally, so a failed check never parks the process.
        try {
            val olderPredecessor = ServiceRestartBarrier.Lease::class.java.getDeclaredField("predecessor")
                .apply { isAccessible = true }.get(older) as CompletableFuture<*>
            assertTrue("No other service generation may be running in this fresh process", olderPredecessor.isDone)
            val old = LiveSettingAuthority.persistent(context, PanelCommandDispatcher.APPLY_SETTING_KEYS)
            // Configure's deferred request to prevent idle dimming, which the older generation never applied.
            old.applyOrQueue(KEY, (!initial).toString()) { _, _ -> LiveSettingApplyResult.DEFERRED }
            old.applyOrQueue(WITNESS, witness.toString()) { _, _ -> LiveSettingApplyResult.DEFERRED }
            PaneldService.start(context)
            awaitTrue("the successor's startup lane must park at the restart barrier") {
                threadsIn("ServiceRestartBarrier\$Lease.awaitPredecessor")
            }
            whileOldServiceDrains(old, config, initial)
        } finally {
            older.completeTeardown()
        }

        awaitTrue("the successor must replay the untouched pending setting") {
            config.touchSound == witness
        }
        awaitTrue("the successor's replay must finish") { !threadsIn("LiveSettingAuthority.replayKeysObserved") }
        assertEquals("the stored dimming setting after the replacement", expected(initial), config.preventIdleDim)
    }

    private fun threadsIn(frame: String): Boolean = Thread.getAllStackTraces().values.any { stack ->
        stack.any { "${it.className.substringAfterLast('.')}.${it.methodName}" == frame }
    }

    private fun awaitTrue(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 30_000
        while (SystemClock.uptimeMillis() < deadline && !condition()) SystemClock.sleep(50)
        assertTrue(message, condition())
    }

    private companion object {
        const val KEY = "prevent_idle_dim"
        const val WITNESS = "touch_sound"
    }
}
