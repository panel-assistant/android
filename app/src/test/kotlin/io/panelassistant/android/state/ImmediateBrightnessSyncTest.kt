package io.panelassistant.android.state

import io.panelassistant.android.control.BrightnessController
import io.panelassistant.android.control.BrightnessSetting
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/**
 * Production [BrightnessController] + [PanelStateCore.syncLocalState] regression tests proving
 * a state pass never reports a stale cached pre-ramp or mid-ramp backlight level after a command,
 * while still reporting genuine external firmware dims once the ramp has settled.
 */
internal class ImmediateBrightnessSyncTest : PanelRuntimeRig() {
    @Test fun statePassAfterLevelChangeIgnoresStaleCacheAndMidRampButStillReportsFirmwareDim() {
        var settingVal = 150
        var nodeVal = 150
        var clockMs = 10_000L
        val tmp = Files.createTempDirectory("immediate-brightness-sync").toFile()
        val daemon = object : Daemon {
            override fun available(): Boolean = true
            override fun send(cmd: String): String? = when {
                cmd == "BLPOWER" -> "0"
                cmd == "BLREAD" -> "$nodeVal 255"
                cmd.startsWith("BLSET ") -> "ERR"
                else -> null
            }
            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.Indeterminate
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val setting = object : BrightnessSetting {
            override fun write(value: Int): Boolean { settingVal = value; return true }
            override fun read(): Int = settingVal
        }
        val brightness = BrightnessController(
            context = FakeContext(tmp, MemoryPreferences()),
            daemon = daemon,
            setting = setting,
            elapsedRealtimeMs = { clockMs },
        )
        val rig = rig(
            brightnessController = brightness,
            screenOff = ScreenOff.DAEMON_BLPOWER,
            screenBacklight = brightness,
            screenDaemon = FakeDaemon(mapOf("BLPOWER" to "0", "SCREEN ON" to "OK")),
        )
        val screenLevels = mutableListOf<Int>()
        rig.core.addStateSink { channel, obs ->
            if (channel == "screen" && obs is StateConverger.Observation.Known) {
                val json = JSONObject(obs.payload)
                if (json.optString("state") == "ON" && json.has("brightness")) {
                    screenLevels += json.getInt("brightness")
                }
            }
        }
        try {
            rig.start()
            pass(rig)
            assertEquals(150, screenLevels.last())

            // 1. Command 40 while node is still at pre-ramp 150; 4 s later (within EFFECTIVE_TTL_MS=5 s),
            //    Android's 500 ms ramp has finished at 40. The state pass must NOT capture stale 150.
            screenLevels.clear()
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 40)),
            )
            assertEquals(40, screenLevels.last())

            clockMs += 4_000L
            nodeVal = 40
            pass(rig)

            clockMs += 60_000L
            pass(rig)
            assertTrue("must never dip to 10 from stale cached 150; saw $screenLevels", screenLevels.all { it == 40 })

            // 2. Command 120 -> 40; a state pass 1 s later lands mid-ramp (node=95, ramp=2 s).
            //    It must skip baseline capture while settling so the next pass at settled 40 does not dip to 16.
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 120)),
            )
            clockMs += 5_000L
            nodeVal = 120
            pass(rig)

            screenLevels.clear()
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "screen", CommandValue.Light(on = true, brightness = 40)),
            )
            clockMs += 1_000L
            nodeVal = 95 // mid-ramp
            pass(rig)

            clockMs += 60_000L
            nodeVal = 40 // settled
            pass(rig)
            assertTrue("must never dip to 16 from mid-ramp baseline 95; saw $screenLevels", screenLevels.all { it == 40 })

            // 3. Once settled baseline 40 is captured above, a real external firmware dim to 15 IS reported.
            clockMs += 60_000L
            nodeVal = 15
            pass(rig)
            assertEquals("real external firmware dim must still be reported", 15, screenLevels.last())
        } finally {
            rig.close()
            tmp.deleteRecursively()
        }
    }

    @Test fun settledLocalAdoptionCapturesBaselineImmediatelySoNextPassReportsFirmwareDim() {
        var settingVal = 150
        var nodeVal = 150
        var clockMs = 10_000L
        val tmp = Files.createTempDirectory("immediate-brightness-local-adopt").toFile()
        val daemon = object : Daemon {
            override fun available(): Boolean = true
            override fun send(cmd: String): String? = when {
                cmd == "BLPOWER" -> "0"
                cmd == "BLREAD" -> "$nodeVal 255"
                cmd.startsWith("BLSET ") -> "ERR"
                else -> null
            }
            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.Indeterminate
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val setting = object : BrightnessSetting {
            override fun write(value: Int): Boolean { settingVal = value; return true }
            override fun read(): Int = settingVal
        }
        val brightness = BrightnessController(
            context = FakeContext(tmp, MemoryPreferences()),
            daemon = daemon,
            setting = setting,
            elapsedRealtimeMs = { clockMs },
        )
        val rig = rig(
            brightnessController = brightness,
            screenOff = ScreenOff.DAEMON_BLPOWER,
            screenBacklight = brightness,
            screenDaemon = FakeDaemon(mapOf("BLPOWER" to "0", "SCREEN ON" to "OK")),
        )
        val screenLevels = mutableListOf<Int>()
        rig.core.addStateSink { channel, obs ->
            if (channel == "screen" && obs is StateConverger.Observation.Known) {
                val json = JSONObject(obs.payload)
                if (json.optString("state") == "ON" && json.has("brightness")) {
                    screenLevels += json.getInt("brightness")
                }
            }
        }
        try {
            rig.start()
            pass(rig)
            assertEquals(150, screenLevels.last())

            // External local write sets both Android setting and hardware node to 40, held across
            // two passes 60 s apart so the second pass adopts 40 and must capture baseline 40.
            settingVal = 40
            nodeVal = 40
            clockMs += 60_000L
            pass(rig)
            clockMs += 60_000L
            pass(rig)
            assertEquals(40, screenLevels.last())

            // Firmware dims node to 15 before the next pass: baseline 40 was captured on adoption,
            // so the very next pass must report 15 rather than adopting 15 as baseline and staying 40.
            nodeVal = 15
            clockMs += 60_000L
            pass(rig)
            assertEquals("firmware dim after settled local adoption must be reported", 15, screenLevels.last())
        } finally {
            rig.close()
            tmp.deleteRecursively()
        }
    }

    private fun pass(rig: Rig) {
        rig.core.requestLocalObservation { true }
        drainStatePump()
    }
}
