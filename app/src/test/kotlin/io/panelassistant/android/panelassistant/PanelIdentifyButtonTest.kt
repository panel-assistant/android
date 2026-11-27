package io.panelassistant.android.panelassistant

import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/**
 * Panel Assistant's Identify button, through the production state core and command dispatcher: it is
 * described as Home Assistant's identify button, offered on every panel, and a press shows the panel's
 * own name, answering applied once the overlay is up and hardware unavailable when it cannot be shown.
 */
internal class PanelIdentifyButtonTest : PanelRuntimeRig() {
    @Test fun theDescriptorIsAnIdentifyButtonLikeReload() {
        val identify = PanelAssistantChannelCatalog.describe("identify")!!
        val reload = PanelAssistantChannelCatalog.describe("reload")!!
        assertEquals("button", identify.platform)
        assertEquals("identify", identify.translationKey)
        assertEquals("identify", identify.uniqueSuffix)
        assertEquals(PanelAssistantValueKind.BUTTON, identify.kind)
        assertEquals("identify", identify.deviceClass)
        assertEquals(reload.entityCategory, identify.entityCategory)
        assertEquals(reload.enabledDefault, identify.enabledDefault)
    }

    @Test(timeout = 60_000)
    fun aPressShowsThePanelsNameAndAnswersApplied() {
        val shown = Collections.synchronizedList(mutableListOf<String>())
        val rig = rig(
            identify = { name -> shown += name; true },
            configure = { it.editor().putString("friendly_name", "Panel by the door").commit() },
        )
        try {
            rig.start()
            assertTrue("identify" in rig.core.nativeChannelShape().served)
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "identify", "PRESS"))
            assertEquals(listOf("Panel by the door"), shown.toList())
        } finally {
            rig.close()
        }
    }

    @Test(timeout = 60_000)
    fun anOverlayThatCannotBeShownAnswersHardwareUnavailable() {
        val rig = rig(identify = { false }, configure = { it.editor().putString("friendly_name", "Panel on the shelf").commit() })
        try {
            rig.start()
            assertEquals(PanelAssistantCommandResult.Failed("hardware_unavailable"), submitNative(rig, "identify", "PRESS"))
        } finally {
            rig.close()
        }
    }
}
