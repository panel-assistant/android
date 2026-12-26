package io.panelassistant.android.state

import io.panelassistant.android.control.*
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

internal class ScreenCommandOutcomeTest : PanelRuntimeRig() {
    @After fun restoreRenderer() { BuiltinDashboard.onScreenAwake(true) }

    @Test fun offRefusedByAVisibleHoldReachesTheNativeCallerAndRetryRecovers() {
        val rig = rig()
        val owner = Any()
        try {
            assertTrue(rig.screen.acquireVisibleHold(owner))
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertEquals(false, rig.screen.observedDark())
            rig.screen.releaseVisibleHold(owner)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertEquals(true, rig.screen.observedDark())
        } finally { rig.close() }
    }

    @Test fun visibleSafetyDimIsRefusedAndKeepsTheRendererAwake() {
        val rig = rig(screenWakeTap = FakeWakeTap(canArm = false))
        try {
            BuiltinDashboard.onScreenAwake(true)
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertEquals(false, rig.screen.observedDark())
            assertTrue(BuiltinDashboard.screenAwakeNow)
        } finally { rig.close() }
    }

    @Test fun brightnessZeroSleepsTheRendererOnlyWhenDarkAndOnRestoresIt() {
        val rig = rig()
        try {
            BuiltinDashboard.onScreenAwake(true)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertFalse("confirmed dark pauses the dashboard", BuiltinDashboard.screenAwakeNow)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(true)))
            assertTrue(BuiltinDashboard.screenAwakeNow)
        } finally { rig.close() }
    }

    @Test fun aClampedRawZeroIsNotAnAppliedOff() {
        val backlight = object : Backlight {
            var level = 160
            override fun getBrightness() = level
            override fun setBrightness(level: Int) { this.level = level }
            override fun setBrightnessRaw(level: Int) { this.level = level.coerceAtLeast(8) }
        }
        val rig = rig(screenBacklight = backlight)
        try {
            BuiltinDashboard.onScreenAwake(true)
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertEquals(false, rig.screen.observedDark())
            assertTrue(BuiltinDashboard.screenAwakeNow)
        } finally { rig.close() }
    }

    @Test fun onCannotSucceedWhileAndroidRemainsAsleep() {
        val rig = rig(screenOff = ScreenOff.SCREEN_TIMEOUT, screenPower = FakeScreenPower(interactive = false))
        try {
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(true)))
        } finally { rig.close() }
    }

    @Test fun anOutsideBrightnessWriteWhileOffRestoresItsCommandedLevelRatherThanItsNodeLevel() {
        val backlight = object : Backlight {
            var commandedLevel = 160
            var effective = 160
            override fun getCommanded() = commandedLevel
            override fun getBrightness() = effective
            override fun setBrightness(level: Int) {
                commandedLevel = level
                effective = if (level == 241) 102 else level
            }
            override fun setBrightnessRaw(level: Int) { commandedLevel = level; effective = level }
        }
        val rig = rig(screenBacklight = backlight)
        val observer = BrightnessSettingObserver(
            handler = null,
            initialLevel = 160,
            readSetting = { backlight.commandedLevel },
            levelFromSetting = { it },
            consumeOwnedWrite = { false },
            observedDark = rig.screen::observedDark,
            noteExternal = { _, _ -> fail("an OFF-owned write is not a brightness preference") },
            background = { it() },
            captureOffGeneration = rig.screen::currentOffGeneration,
            handleWhileOff = rig.screen::noteBrightnessWhileOff,
        )
        try {
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            backlight.commandedLevel = 241
            backlight.effective = 102
            observer.onChange(false)
            assertEquals("the outside write does not wake the panel", 0, backlight.effective)

            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(true)))

            assertEquals("ON restores the HA-scale level", 241, backlight.commandedLevel)
            assertEquals(102, backlight.effective)
        } finally { rig.close() }
    }

    @Test fun aFailedOnFromAnOwnedOffKeepsATapRetryThatCanRelightThePanel() =
        assertFailedOnKeepsTapRetry(ScreenOff.BRIGHTNESS_ZERO)

    @Test fun aFailedOnFromABlPowerFallbackKeepsATapRetryThatCanRelightThePanel() =
        assertFailedOnKeepsTapRetry(ScreenOff.DAEMON_BLPOWER)

    private fun assertFailedOnKeepsTapRetry(route: ScreenOff) {
        val backlight = object : Backlight {
            var level = 160
            var wakeWorks = false
            override fun getBrightness() = level
            override fun setBrightness(level: Int) { if (wakeWorks) this.level = level }
            override fun setBrightnessRaw(level: Int) { this.level = level }
        }
        val wakeTap = FakeWakeTap()
        val rig = rig(
            screenOff = route,
            screenBacklight = backlight,
            screenWakeTap = wakeTap,
            screenRoot = FakeRootShell(runResult = false),
            screenDaemon = if (route == ScreenOff.DAEMON_BLPOWER) FakeDaemon(mapOf("BLPOWER" to "0")) else FakeDaemon(),
        )
        var tapWakes = 0
        rig.screen.onWakeByTap = { tapWakes++ }
        try {
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertFalse(BuiltinDashboard.screenAwakeNow)

            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(true)))

            assertEquals(true, rig.screen.observedDark())
            assertTrue("the failed wake retains an OFF owner", rig.screen.isIntendedOff())
            assertTrue("a person can retry through the consuming overlay", wakeTap.armed)
            assertFalse("a failed wake does not resume the dark dashboard", BuiltinDashboard.screenAwakeNow)
            backlight.wakeWorks = true
            wakeTap.fireTap()
            assertEquals(false, rig.screen.observedDark())
            assertTrue(BuiltinDashboard.screenAwakeNow)
            assertFalse(rig.screen.isIntendedOff())
            assertFalse(wakeTap.armed)
            assertEquals(1, tapWakes)
        } finally { rig.close() }
    }

    @Test fun aRepeatedOffThatDegradesToVisibleDimResumesThePreviouslySleepingRenderer() {
        val backlight = FakeBacklight(160)
        val wakeTap = FakeWakeTap()
        val rig = rig(screenBacklight = backlight, screenWakeTap = wakeTap)
        try {
            BuiltinDashboard.onScreenAwake(true)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))
            assertEquals(true, rig.screen.observedDark())
            assertFalse(BuiltinDashboard.screenAwakeNow)

            wakeTap.canArm = false
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "screen", CommandValue.Light(false)))

            assertEquals(false, rig.screen.observedDark())
            assertTrue("a visible fallback must resume the previously frozen dashboard", BuiltinDashboard.screenAwakeNow)
        } finally { rig.close() }
    }

    @Test fun backWakesBeforeNavigationAndDoesNotNavigateWhenWakeFails() {
        var interactive = false
        var wakeWorks = false
        val power = object : ScreenPower {
            override fun isInteractive() = interactive
            override fun pulseWake() { if (wakeWorks) interactive = true }
        }
        var backs = 0
        val navigationStates = mutableListOf<Boolean>()
        val navigation = InteractiveController(false, FakeRootShell(available = false),
            accessibility = object : io.panelassistant.android.platform.AccessibilityActions {
                override fun back(): Boolean { navigationStates += interactive; backs++; return true }
                override fun recents() = false
                override fun tap(x: Int, y: Int) = false
            })
        val rig = rig(screenOff = ScreenOff.SCREEN_TIMEOUT, screenPower = power, navigation = navigation)
        try {
            assertNotEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "back", CommandValue.Press))
            assertEquals(0, backs)
            wakeWorks = true
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "back", CommandValue.Press))
            assertEquals(1, backs)
            assertEquals(listOf(true), navigationStates)
        } finally { rig.close() }
    }

    @Test fun refusedOffStillReportsRealBrightnessAndKeepsWakeRestoreLevel() {
        var settingValue = 150
        val setting = object : BrightnessSetting {
            override fun read(): Int = settingValue
            override fun write(value: Int): Boolean { settingValue = value; return true }
        }
        val power = FakeScreenPower(interactive = true, deviceSecure = true)
        val rig = rig(
            screenOff = ScreenOff.KEYEVENT,
            brightnessSetting = setting,
            screenPower = power,
        )
        try {
            val states = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
            rig.core.addStateSink { channel, observation ->
                if (channel == "screen" && observation is StateConverger.Observation.Known) {
                    states += org.json.JSONObject(observation.payload)
                }
            }
            rig.start()
            rig.core.reconcile("screen")
            drainStatePump()
            assertEquals(150, states.last().getInt("brightness"))

            // 1. Refused AutoOff dims visibly to floor 10 without clearing intendedOff; state sync
            //    must still report 10 (not stale 150) while preserving 150 for the next wake.
            assertNull(rig.screen.sleepAutomatically())
            val recoveryEpoch = requireNotNull(rig.screen.automaticRecoveryEpoch())
            assertEquals(10, settingValue)
            assertTrue(rig.screen.isIntendedOff())
            assertFalse(rig.screen.isConfirmedDark())
            repeat(2) {
                kotlinx.coroutines.runBlocking { rig.core.observeForNativeHello { true } }
                drainStatePump()
            }
            assertEquals("ON", states.last().getString("state"))
            assertEquals("visible floor dim after refused AutoOff must be reported", 10, states.last().getInt("brightness"))

            // 2. An external brightness change while the refused off holds must also be reported.
            settingValue = 80
            repeat(2) {
                kotlinx.coroutines.runBlocking { rig.core.observeForNativeHello { true } }
                drainStatePump()
            }
            assertEquals("outside brightness change after refused off must be reported", 80, states.last().getInt("brightness"))

            // 3. Reset to floor 10 and wake: must still restore the pre-refusal 150.
            settingValue = 10
            assertEquals(WakeOutcome.WOKEN, rig.screen.wakeAutomaticallyIfOwned(recoveryEpoch))
            assertEquals("next wake still restores pre-refusal level", 150, settingValue)
        } finally { rig.close() }
    }

    @Test fun clampedBrightnessZeroAutoOffReportsRealLevelInsteadOfStalePreOffLevel() {
        var settingValue = 150
        var nodeValue = 12
        val setting = object : BrightnessSetting {
            override fun read(): Int = settingValue
            override fun write(value: Int): Boolean { settingValue = value; return true }
        }
        val clampedDaemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = true
            override fun send(cmd: String): String? = if (cmd == "BLREAD") "$nodeValue 255" else null
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val clampedBrightness = BrightnessController(
            FakeContext(io.panelassistant.android.testsupport.scratchDirectory("clamped-bz").toFile(), MemoryPreferences()),
            clampedDaemon,
            setting = setting,
        )
        val clampedRig = rig(
            screenOff = ScreenOff.BRIGHTNESS_ZERO,
            brightnessController = clampedBrightness,
            screenBacklight = clampedBrightness,
        )
        try {
            val states = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
            clampedRig.core.addStateSink { channel, observation ->
                if (channel == "screen" && observation is StateConverger.Observation.Known) {
                    states += org.json.JSONObject(observation.payload)
                }
            }
            clampedRig.start()
            clampedRig.core.reconcile("screen")
            drainStatePump()
            assertEquals(150, states.last().getInt("brightness"))

            assertNull(clampedRig.screen.sleepAutomatically())
            assertEquals(0, settingValue)
            assertTrue(clampedRig.screen.isIntendedOff())
            assertFalse(clampedRig.screen.isConfirmedDark())
            repeat(2) {
                kotlinx.coroutines.runBlocking { clampedRig.core.observeForNativeHello { true } }
                drainStatePump()
            }
            assertEquals("ON", states.last().getString("state"))
            assertEquals("clamped brightness-zero AutoOff must stop reporting stale 150", 1, states.last().getInt("brightness"))

            // External backlight jump from clamped 12 to 30 while setting stays raw 0 must not
            // back-map through the bogus 1/12 ratio and get stuck reporting 2 inside deadband.
            nodeValue = 30
            clampedBrightness.getFreshBrightness()
            repeat(2) {
                kotlinx.coroutines.runBlocking { clampedRig.core.observeForNativeHello { true } }
                drainStatePump()
            }
            assertEquals("raw 0 setting must not scale clamped node drift to 2", 1, states.last().getInt("brightness"))

            assertTrue(clampedRig.screen.wake())
            assertEquals("next wake restores pre-refusal level", 150, settingValue)
        } finally {
            clampedRig.close()
        }
    }

    @Test fun statePassUnfreezesDashboardOnLitPanelAndReportsOffForConfirmedDarkSuBlPowerWithoutHelper() {
        // 1. A lit panel without a confirmed dark off never keeps a frozen dashboard past the next state pass.
        val litRig = rig(screenOff = ScreenOff.BRIGHTNESS_ZERO)
        try {
            litRig.start()
            BuiltinDashboard.onScreenAwake(false)
            assertFalse(BuiltinDashboard.screenAwakeNow)
            kotlinx.coroutines.runBlocking { litRig.core.observeForNativeHello { true } }
            drainStatePump()
            assertTrue("state pass must resume a frozen dashboard on a lit panel", BuiltinDashboard.screenAwakeNow)
        } finally {
            litRig.close()
        }

        // 2. Confirmed-dark su bl_power off with no helper and positive backlight reading reports OFF,
        //    not stale ON/160, and stays frozen while dark.
        val suRig = rig(
            screenOff = ScreenOff.SU_BLPOWER,
            screenBacklight = FakeBacklight(160),
            screenRoot = FakeRootShell(runResult = true),
            screenDaemon = FakeDaemon(), // helper gone -> observedBlPower() is null
        )
        try {
            val states = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
            suRig.core.addStateSink { channel, observation ->
                if (channel == "screen" && observation is StateConverger.Observation.Known) {
                    states += org.json.JSONObject(observation.payload)
                }
            }
            suRig.start()
            suRig.core.reconcile("screen")
            drainStatePump()
            assertEquals("ON", states.last().getString("state"))

            assertEquals(PanelAssistantCommandResult.Applied, submitNative(suRig, "screen", CommandValue.Light(false)))
            drainStatePump()
            assertTrue(suRig.screen.isConfirmedDark())
            assertEquals("confirmed-dark su bl_power off without helper must report OFF", "OFF", states.last().getString("state"))
            assertFalse("confirmed-dark panel keeps dashboard frozen", BuiltinDashboard.screenAwakeNow)

            kotlinx.coroutines.runBlocking { suRig.core.observeForNativeHello { true } }
            drainStatePump()
            assertEquals("OFF", states.last().getString("state"))
            assertFalse(BuiltinDashboard.screenAwakeNow)
        } finally {
            suRig.close()
        }
    }
}
