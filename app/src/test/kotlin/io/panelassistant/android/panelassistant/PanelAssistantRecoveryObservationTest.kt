package io.panelassistant.android.panelassistant

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PanelAssistantRecoveryObservationTest {
    private val boot = "fb44645c-76bf-4550-a94e-b510ef9e8c67"

    @Test fun `states the boot id, the shell's uptime form and HOME as the shell prints it`() {
        val observed = PanelAssistantRecoveryObservation.observe({ "$boot\n" }, { "1234.56" }, { "io.panelassistant.android/.DashboardActivity" })
        assertEquals(setOf("boot_id", "uptime", "home"), observed!!.keys().asSequence().toSet())
        assertEquals(boot, observed.getString("boot_id"))
        assertEquals("1234.56", observed.getString("uptime"))
        assertEquals("io.panelassistant.android/.DashboardActivity", observed.getString("home"))
    }

    @Test fun `no boot id is no observation, and a HOME it cannot state is empty`() {
        for (bad in listOf("", "not-a-boot-id", boot.uppercase(), "$boot extra")) {
            assertNull(PanelAssistantRecoveryObservation.observe({ bad }, { "1.00" }, { "a/.B" }), bad)
        }
        assertNull(PanelAssistantRecoveryObservation.observe({ error("unreadable") }, { "1.00" }, { "a/.B" }))
        for (bad in listOf("0.00", "12", "1.5", "-1.00", "1.00 2.00")) {
            assertNull(PanelAssistantRecoveryObservation.observe({ boot }, { bad }, { "a/.B" }), bad)
        }
        for (home in listOf<() -> String?>({ null }, { error("no package manager") }, { "a/" + "B".repeat(260) }, { "a/.B C" })) {
            assertEquals("", PanelAssistantRecoveryObservation.observe({ boot }, { "1.00" }, home)!!.getString("home"))
        }
    }
}
