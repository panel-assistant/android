package io.panelassistant.android.util

import io.panelassistant.android.device.profile.BundledProfileFixtures
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The device projection is presentation text, so every unusable field must vanish, not leak. */
class PanelAssistantDeviceTest {
    private fun project(
        friendlyName: String? = "Test Panel",
        manufacturer: String? = "Electron",
        model: String? = "WF1589T (ha-paneld)",
        area: String? = "Test Area",
    ) = JSONObject(PanelAssistantDevice.json(friendlyName, manufacturer, model, area))

    @Test fun completeHardwareFactsProjectEveryCardField() {
        val device = project()
        assertEquals("Test Panel", device.getString("name"))
        assertEquals("Electron", device.getString("manufacturer"))
        assertEquals("WF1589T", device.getString("model"))
        assertEquals("Test Area", device.getString("area"))
        assertEquals(4, device.length())
    }

    /** Hardware facts travel beside this object: the integration refuses an unknown key inside it. */
    @Test fun theDeviceObjectCarriesNoHardwareFacts() {
        val device = project()
        assertFalse(device.has("hw_version"))
        assertFalse(device.toString().contains("Android"))
    }

    /**
     * The X2i reports the Android codename `Jenna` as its model, device and product, so the card
     * names the product only because the bundled profile does. This is the value `Config.model`
     * takes, application marker and all, when nobody has overridden it.
     */
    @Test fun theBundledX2iProfileNamesTheProductRatherThanTheAndroidCodename() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i", "shelly_x2_1.0.0")
        val device = project(
            manufacturer = x2i.manufacturer,
            model = x2i.model + PanelAssistantDevice.APP_MODEL_SUFFIX,
        )
        assertEquals("Shelly", device.optString("manufacturer", null))
        assertEquals("Wall Display X2i", device.optString("model", null))
    }

    /**
     * One NSPanel Pro profile covers the 86P and the 120P, so the device card's model is the family; the
     * hardware facts name the exact model the panel's product version shows, without its firmware.
     */
    @Test fun theHardwareFactsNameTheExactModelWhereAProfileCoversSeveral() {
        val profile = BundledProfileFixtures.profile("nspanel-pro", "s6_android_4.0.12")
        val facts = JSONObject(PanelAssistantDevice.hardwareJson(
            "x", "8.1.0", null, "id", modelVariant = profile.panelModelLabel("s6_android_4.0.12"),
        ))
        assertEquals("NSPanel 86P", facts.getString("model_variant"))
        assertFalse(JSONObject(PanelAssistantDevice.hardwareJson("x", "8.1.0", null, "id")).has("model_variant"))
    }

    @Test fun theApplicationMarkerNeverReachesTheHardwareModel() {
        assertEquals("WF1589T", project(model = "WF1589T (ha-paneld)").getString("model"))
        assertEquals("WF1589T", project(model = "WF1589T (ha-paneld) ").getString("model"))
        assertEquals("NSPanel 86", project(model = "NSPanel 86").getString("model"))
        assertFalse(project(model = " (ha-paneld)").has("model"))
    }

    @Test fun aFieldThePanelCannotStateSafelyIsAbsentRatherThanBlank() {
        assertFalse(project(friendlyName = "").has("name"))
        assertFalse(project(friendlyName = "   ").has("name"))
        assertFalse(project(friendlyName = null).has("name"))
        assertFalse(project(manufacturer = "a".repeat(129)).has("manufacturer"))
        assertFalse(project(area = "Two\nLines").has("area"))
        assertFalse(project(friendlyName = "Bell\u0007").has("name"))
        assertFalse(project(area = "Two\u2028Lines").has("area"))
        assertFalse(project(area = "Two\u2029Lines").has("area"))
        assertFalse(project(friendlyName = "Family \uD83D\uDC68\u200D\uD83D\uDC69").has("name"))
        assertFalse(project(friendlyName = "Private \uE000").has("name"))
        assertFalse(project(friendlyName = "Unassigned \u0378").has("name"))
        assertFalse(project(friendlyName = "Surrogate \uD800").has("name"))
        assertTrue(project(manufacturer = "a".repeat(128)).has("manufacturer"))
        assertEquals("Rocket \uD83D\uDE80", project(friendlyName = "Rocket \uD83D\uDE80").getString("name"))
    }

    @Test fun anUnusablePanelStillProducesAValidEmptyObject() {
        val device = project(
            friendlyName = null,
            manufacturer = null,
            model = null,
            area = null,
        )
        assertEquals(0, device.length())
    }

    @Test fun theProjectionNeverCarriesAHardwareIdentifier() {
        val raw = PanelAssistantDevice.json(
            "Test Panel", "Electron", "WF1589T (ha-paneld)", "Test Area",
        )
        for (forbidden in listOf("serial", "android_id", "androidId", "mac", "did")) {
            assertFalse(forbidden, raw.contains(forbidden, ignoreCase = true))
        }
    }

    private fun hardware(
        firmware: String? = "1.11.0",
        androidRelease: String? = "8.1.0",
        hardwareSerial: String? = "G000000000000000001",
        androidId: String? = "0123456789abcdef",
    ) = JSONObject(PanelAssistantDevice.hardwareJson(firmware, androidRelease, hardwareSerial, androidId))

    @Test fun theHardwareSerialIsTheCardSerialWhenThePanelCanReadIt() {
        val facts = hardware()
        assertEquals("1.11.0", facts.getString("firmware"))
        assertEquals("8.1.0", facts.getString("android_release"))
        assertEquals("G000000000000000001", facts.getString("serial_number"))
        assertEquals(3, facts.length())
    }

    @Test fun withoutAHardwareSerialTheAndroidIdStandsIn() {
        for (unreadable in listOf(null, "", "  ")) {
            assertEquals("0123456789abcdef", hardware(hardwareSerial = unreadable).getString("serial_number"))
        }
    }

    /** The vendor's firmware string is matched against its release history, so it is sent verbatim. */
    @Test fun theVendorFirmwareIsSentVerbatim() {
        val tuya = "tpa10-userdebug 11 RD2A.211001.002 2.6.8-beta.33 release-keys"
        assertEquals(tuya, hardware(firmware = tuya).getString("firmware"))
    }

    @Test fun aFactThePanelCannotStateIsLeftOut() {
        val facts = hardware(firmware = "bad\u0000value", androidRelease = null, hardwareSerial = null, androidId = "")
        assertEquals(0, facts.length())
    }

    @Test fun theVendorSoftwareAndItsLastChangeTravelWithTheHardwareFacts() {
        val fp = "Shelly/Jenna/Jenna:11/RD2A.211001.002/vJenna.9a5979d:user/release-keys"
        val old = io.panelassistant.android.platform.VendorIdentity(
            fp, io.panelassistant.android.platform.VendorApp("cloud.shelly.stargate", "device_owner", "2.8.4", 261019446, null),
        )
        val new = old.copy(app = old.app!!.copy(versionName = "2.8.5", versionCode = 261100000))
        val state = io.panelassistant.android.platform.VendorSoftwareState(
            new, 5, listOf(io.panelassistant.android.platform.VendorTransition(5, old, new, mapOf("home" to "ok"))),
        )
        val facts = JSONObject(PanelAssistantDevice.hardwareJson("RD2A", "11", null, "id", buildFingerprint = fp, vendorSoftware = state))
        assertEquals(fp, facts.getString("build_fingerprint"))
        assertEquals(261100000L, facts.getJSONObject("vendor_software").getLong("version_code"))
        val change = facts.getJSONObject("vendor_change")
        assertEquals(261019446L, change.getJSONObject("from").getJSONObject("vendor").getLong("version_code"))
        assertEquals("ok", change.getJSONObject("checks").getString("home"))
    }

    @Test fun aPanelWithNoVendorAppSendsNullAndNoChangeUntilThereIsOne() {
        val state = io.panelassistant.android.platform.VendorSoftwareState(
            io.panelassistant.android.platform.VendorIdentity("tuya/tpa10", null), 1, emptyList(),
        )
        val facts = JSONObject(PanelAssistantDevice.hardwareJson("x", "11", null, "id", vendorSoftware = state))
        assertTrue(facts.isNull("vendor_software"))
        assertFalse(facts.has("vendor_change"))
    }
}
