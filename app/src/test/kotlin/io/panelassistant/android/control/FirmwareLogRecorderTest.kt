package io.panelassistant.android.control

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.platform.RootRunOutcome
import io.panelassistant.android.platform.RootShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareLogRecorderTest {
    /** Firmware whose switch root can set; null [switch] is a property read that failed. */
    private class Firmware(var switch: String?, var outcome: RootRunOutcome = RootRunOutcome.RAN_OK) : RootShell {
        val writes = mutableListOf<String>()
        var stopWanted = true
        val recorder = FirmwareLogRecorder({ stopWanted }, { switch }, this)

        override fun available() = outcome != RootRunOutcome.NO_LAUNCH
        override fun run(cmd: String) = runClassified(cmd) == RootRunOutcome.RAN_OK
        override fun runClassified(cmd: String): RootRunOutcome {
            writes += cmd
            if (outcome == RootRunOutcome.RAN_OK) switch = cmd.substringAfterLast(' ')
            return outcome
        }
        override fun runOutput(cmd: String): String? = null
        override fun runBytes(cmd: String): ByteArray? = null
    }

    @Test fun `a start stops the recorder the firmware started`() {
        val firmware = Firmware("1")
        firmware.recorder.applyAtStart()
        assertEquals(listOf("setprop persist.sys.abc_switch 0"), firmware.writes)
        assertEquals("0", firmware.switch)
    }

    @Test fun `a later start writes nothing while the recorder is still stopped`() {
        val firmware = Firmware("1")
        repeat(3) { firmware.recorder.applyAtStart() }
        assertEquals(1, firmware.writes.size)
    }

    @Test fun `the second look after a boot stops a recorder the firmware switched on after the first`() {
        val firmware = Firmware("0")
        firmware.recorder.applyAtStart()
        firmware.switch = "1"
        firmware.recorder.applyAtStart()
        assertEquals("0", firmware.switch)
    }

    @Test fun `an owner who keeps the recorder has it left running at every start`() {
        val firmware = Firmware("1").apply { stopWanted = false }
        firmware.recorder.applyAtStart()
        assertEquals("1", firmware.switch)
        assertEquals(emptyList<String>(), firmware.writes)
    }

    @Test fun `turning the setting off starts the recorder again and on stops it`() {
        val firmware = Firmware("0")
        assertEquals(ControlApplyOutcome.APPLIED, firmware.recorder.apply(stop = false))
        assertEquals("1", firmware.switch)
        assertEquals(ControlApplyOutcome.APPLIED, firmware.recorder.apply(stop = true))
        assertEquals("0", firmware.switch)
    }

    @Test fun `firmware without the recorder is never given its switch`() {
        val firmware = Firmware("")
        firmware.recorder.applyAtStart()
        assertEquals(ControlApplyOutcome.APPLIED, firmware.recorder.apply(stop = false))
        assertEquals(ControlApplyOutcome.APPLIED, firmware.recorder.apply(stop = true))
        assertEquals(emptyList<String>(), firmware.writes)
        assertFalse(firmware.recorder.present)
    }

    @Test fun `a change that did not take is reported`() {
        assertEquals(ControlApplyOutcome.FAILED, Firmware("1", RootRunOutcome.RAN_FAILED).recorder.apply(stop = true))
        assertEquals(ControlApplyOutcome.UNAVAILABLE, Firmware("1", RootRunOutcome.NO_LAUNCH).recorder.apply(stop = true))
        assertEquals(ControlApplyOutcome.FAILED, Firmware(null).recorder.apply(stop = true))
    }

    @Test fun `the setting is offered only where the firmware has the recorder, and is on by default`() {
        val spec = requireNotNull(SettingsRegistry.spec("stop_firmware_log_recorder"))
        assertEquals("true", spec.default)
        assertTrue(spec.availableWhen(Capabilities(hasFirmwareLogRecorder = Firmware("0").recorder.present)))
        assertFalse(spec.availableWhen(Capabilities(hasFirmwareLogRecorder = Firmware("").recorder.present)))
        assertFalse(spec.availableWhen(Capabilities(hasFirmwareLogRecorder = Firmware(null).recorder.present)))
    }
}
