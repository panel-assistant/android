package io.panelassistant.android.state

import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Invariant: a brightness-zero panel that went dark at the owner's level L relights at L, whichever
 * process wakes it: the one that turned it off, or one that replaced it (an app update or a crash) while
 * the backlight was still at zero. Excludes a newer positive level written meanwhile, which wins.
 *
 * Driven through the production dispatcher and screen owner; a replacement is a second runtime built over
 * the same durable Config and the same backlight, without closing the first, as a killed process is.
 */
internal class ScreenLevelAcrossReplacementTest : PanelRuntimeRig() {
    @After fun restoreRenderer() { BuiltinDashboard.onScreenAwake(true) }

    private enum class Wake { HA_ON_COMMAND, NEVER_BLANK_WATCHDOG }

    private data class Case(val name: String, val replaced: Boolean, val wake: Wake, val relitMeanwhile: Int? = null)

    @Test(timeout = 120_000)
    fun aDarkPanelRelightsAtTheOwnersLevel() {
        val ownerLevel = 90
        val cases = listOf(
            Case("same process, Home Assistant ON", replaced = false, wake = Wake.HA_ON_COMMAND),
            Case("replaced process, Home Assistant ON", replaced = true, wake = Wake.HA_ON_COMMAND),
            Case("replaced process, never-blank watchdog", replaced = true, wake = Wake.NEVER_BLANK_WATCHDOG),
            Case("replaced process, relit at 40 before the ON", replaced = true, wake = Wake.HA_ON_COMMAND, relitMeanwhile = 40),
        )
        for (case in cases) {
            val backlight = FakeBacklight(ownerLevel)
            val first = rig(screenBacklight = backlight)
            var second: Rig? = null
            try {
                first.start()
                assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(first, "screen", CommandValue.Light(false)))
                assertEquals(case.name, 0, backlight.level)

                val waking = if (case.replaced) {
                    rig(sharedConfig = first.config, screenBacklight = backlight).also { second = it; it.start() }
                } else first
                case.relitMeanwhile?.let { backlight.level = it }
                backlight.calls.clear()

                when (case.wake) {
                    Wake.HA_ON_COMMAND ->
                        assertEquals(case.name, PanelAssistantCommandResult.Applied, submitNative(waking, "screen", CommandValue.Light(true)))
                    Wake.NEVER_BLANK_WATCHDOG -> waking.screen.recoverUnexpectedDark()
                }
                assertEquals(case.name, case.relitMeanwhile ?: ownerLevel, backlight.level)
            } finally {
                second?.close()
                first.close()
            }
        }
    }
}
