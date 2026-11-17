package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** "Open in Home Assistant" is the device Panel Assistant names, on the panel's own route; the panel reads no registry. */
internal class HaDeviceLinkFromPanelAssistantTest : PanelRuntimeRig() {
    @Test fun `the stated device id becomes the device link, and a new statement moves it`() {
        val rig = rig()
        // Nothing listens here, so a registry read could not have produced the link.
        rig.config.setHaConnection("http://127.0.0.1:9/ha", "token")
        val route = HaConnectionRoutes.current(rig.config)
        HaConnectionRoutes.learn(rig.config, route, HaConnectionAdvertisement("a".repeat(32), "b".repeat(32), emptyList()), "entry")
        assertEquals("http://127.0.0.1:9/ha", rig.config.haLinkUrl)

        PanelAssistantHaFactsStore.replace(rig.config, route, JSONObject().put("device_id", "dev1"), "s1")
        rig.core.maybeResolveHaLink()
        assertEquals("http://127.0.0.1:9/ha/config/devices/device/dev1", rig.config.haLinkUrl)

        // Panel Assistant re-registers the device; its statement replaces the link.
        PanelAssistantHaFactsStore.merge(rig.config, JSONObject().put("device_id", "dev2"), "s1") { true }
        rig.core.maybeResolveHaLink()
        assertEquals("http://127.0.0.1:9/ha/config/devices/device/dev2", rig.config.haLinkUrl)
    }
}
