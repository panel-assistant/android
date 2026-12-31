package io.panelassistant.android.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsRegistryPresentationTest {
    @Test fun panelNotificationsAreOptionalDeviceLocalAndApplyWithoutAReload() {
        val spec = SettingsRegistry.spec("notifications_enabled")!!
        assertEquals("false", spec.default)
        assertEquals(Scope.DEVICE, spec.scope)
        assertEquals(RendererApply.LIVE, spec.renderer)
        assertFalse(spec.haExposedByDefault)
    }

    @Test fun interfaceLanguageIsBasicDeviceLocalAndDoesNotApplyLive() {
        val spec = requireNotNull(SettingsRegistry.spec("ui_language"))

        assertEquals("System", spec.group)
        assertEquals(SettingsRegistry.DEFAULT_UI_LANGUAGE, spec.default)
        assertEquals(SettingsRegistry.UI_LANGUAGES, spec.options)
        assertEquals(Tier.BASIC, spec.tier)
        assertEquals(Scope.DEVICE, spec.scope)
        assertFalse(spec.liveApply)
        SettingsRegistry.UI_LANGUAGES.forEach { language ->
            assertEquals(language, (SettingValue.validate(spec, language) as Validation.Ok).normalized)
        }
        assertTrue("cs" in spec.options)
        assertTrue("pt-BR" in spec.options)
        assertTrue(SettingValue.validate(spec, "pt") is Validation.Bad)
        assertEquals("pt-PT", (SettingValue.validate(spec, "pt-PT") as Validation.Ok).normalized)
        assertTrue(SettingValue.validate(spec, "pt-AO") is Validation.Bad)
    }

    @Test fun keepPanelResponsiveDefaultsOn() {
        val spec = SettingsRegistry.spec("keep_awake")!!
        assertEquals("true", spec.default)
    }

    @Test fun networkAdbThenKeepAdbOffCloseTheSystemSettingsAndRetainSafeDefaults() {
        val spec = SettingsRegistry.spec("network_adb")!!
        assertEquals(listOf("network_adb", "adb_keep_off"), SettingsRegistry.SPECS.filter { it.group == "System" }.takeLast(2).map { it.key })
        val keepOff = SettingsRegistry.spec("adb_keep_off")!!
        assertEquals("Panel Assistant never closes ADB unless the owner asks", "false", keepOff.default)
        assertEquals(Tier.ADVANCED, keepOff.tier)
        assertNull("not a Home Assistant entity", keepOff.ha)
        assertEquals("false", spec.default)
        assertEquals(Tier.ADVANCED, spec.tier)
        assertFalse(spec.haExposedByDefault)
    }

    @Test fun launcherHelpExplainsAutomaticAndEnforcedHomeModes() {
        val help = SettingsRegistry.spec("launcher_package")!!.help
        assertTrue(help.contains("Blank auto-picks"))
        assertTrue(help.contains("Panel launcher (Panel Assistant)"))
        assertTrue(help.contains("Android Home app"))
    }

    @Test fun navbarModeIsAHomeAssistantSelectWithAConfigureSyncControl() {
        val spec = SettingsRegistry.spec("navbar_mode")!!
        assertFalse(spec.haExposedByDefault)
        assertEquals("select", spec.ha!!.component)
        assertEquals("navbar", spec.ha!!.objectSuffix)
        assertEquals(listOf("Off", "Always on", "Swipe reveal"), spec.optionsFor(Capabilities()))
        assertEquals(
            listOf("Off", "Always on", "Swipe reveal", "Native"),
            spec.optionsFor(Capabilities(hasNativeNavbar = true)),
        )
    }

    @Test fun lastBootTimeRenamesPresentationWithoutChangingIdentity() {
        val spec = SettingsRegistry.spec("diag_boot")!!
        assertEquals("sensor", spec.ha!!.component)
        assertEquals("diag_boot", spec.ha!!.objectSuffix)
        assertEquals("timestamp", spec.ha!!.facts.deviceClass)
        assertTrue(spec.ha!!.readOnly)
    }

    @Test fun appStartIsAlwaysAvailableAndExitRequiresAndroidExitHistory() {
        val start = SettingsRegistry.spec("diag_app_start")!!
        val exit = SettingsRegistry.spec("diag_app_exit")!!
        assertTrue(start.availableWhen(Capabilities()))
        assertFalse(exit.availableWhen(Capabilities()))
        assertTrue(exit.availableWhen(Capabilities(hasAppExitInfo = true)))
        for (spec in listOf(start, exit)) {
            assertEquals("Diagnostics", spec.group)
            assertTrue(spec.ha!!.readOnly)
        }
    }

    @Test fun sensorsCardImmediatelyPrecedesDiagnosticsAndContainsOnlySensorReadings() {
        val groups = SettingsRegistry.SPECS.map { it.group }.distinct()
        assertTrue(groups.indexOf("Sensors") < groups.indexOf("Diagnostics"))
        assertEquals(
            listOf("screen", "illuminance", "room_noise_level", "proximity", "proximity_level", "auto_sleep_activity", "temperature", "humidity", "room_temp", "room_humidity", "room_temp_offset"),
            SettingsRegistry.SPECS.filter { it.group == "Sensors" }.map { it.key },
        )
        val screen = SettingsRegistry.spec("screen")!!
        val volume = SettingsRegistry.spec("volume")!!
        assertTrue(screen.readOnly)
        assertTrue(volume.readOnly)
        assertEquals(Tier.BASIC, volume.tier)
        val behaviour = SettingsRegistry.SPECS.filter { it.group == "Behaviour" }.map { it.key }
        assertEquals("volume", behaviour[behaviour.indexOf("touch_sound") - 1])
        assertTrue(screen.haExposedByDefault)
        assertTrue(volume.haExposedByDefault)
        assertEquals("light", screen.ha!!.component)
        assertEquals("screen", screen.ha!!.objectSuffix)
        assertEquals("number", volume.ha!!.component)
        assertEquals("volume", volume.ha!!.objectSuffix)
        assertTrue(SettingsRegistry.spec("illuminance")!!.availableWhen(Capabilities(hasLight = true)))
        assertFalse(SettingsRegistry.spec("illuminance")!!.availableWhen(Capabilities()))
        assertTrue(SettingsRegistry.spec("proximity")!!.availableWhen(Capabilities(hasLearnedProximity = true)))
        assertFalse(SettingsRegistry.spec("proximity")!!.availableWhen(Capabilities(hasProximity = true)))
        listOf(
            "volume", "illuminance", "proximity", "proximity_level", "temperature", "humidity",
            "room_temp", "room_humidity",
        ).forEach {
            assertTrue(SettingsRegistry.spec(it)!!.haExposedByDefault)
            assertTrue(SettingsRegistry.spec(it)!!.ha!!.readOnly)
        }
        assertFalse(SettingsRegistry.spec("auto_sleep_activity")!!.haExposedByDefault)
        assertTrue(SettingsRegistry.spec("auto_sleep_activity")!!.ha!!.readOnly)
    }

    @Test fun onlySensorReadingsVolumeAndTheMicrophoneMuteSyncToHomeAssistantByDefault() {
        SettingsRegistry.SPECS.filter { it.ha != null }.forEach { spec ->
            assertEquals(
                "unexpected HA sync default for ${spec.key}",
                // The owner's microphone mute is the one control enabled by default: a privacy switch an
                // automation should find without first enabling a hidden entity.
                spec.group == "Sensors" && spec.key !in setOf("auto_sleep_activity") ||
                    spec.key in setOf("volume", "microphone_mute"),
                spec.haExposedByDefault,
            )
        }
    }

    @Test fun proximitySetupAndTelemetryFollowSeparateSourceAndLearningCapabilities() {
        val wake = SettingsRegistry.spec("wake_on_wave")!!
        val proximity = SettingsRegistry.spec("proximity")!!
        val level = SettingsRegistry.spec("proximity_level")!!

        val absent = Capabilities()
        assertFalse(wake.availableWhen(absent))
        assertFalse(proximity.availableWhen(absent))
        assertFalse(level.availableWhen(absent))

        val sourcePresentButUnlearned = Capabilities(hasProximity = true)
        assertTrue(wake.availableWhen(sourcePresentButUnlearned))
        assertFalse(proximity.availableWhen(sourcePresentButUnlearned))
        assertFalse(level.availableWhen(sourcePresentButUnlearned))

        val learned = Capabilities(hasProximity = true, hasLearnedProximity = true)
        assertTrue(wake.availableWhen(learned))
        assertTrue(proximity.availableWhen(learned))
        assertTrue(level.availableWhen(learned))

        val learnedLossWithSourceRemaining = Capabilities(hasProximity = true, hasLearnedProximity = false)
        assertTrue(wake.availableWhen(learnedLossWithSourceRemaining))
        assertFalse(proximity.availableWhen(learnedLossWithSourceRemaining))
        assertFalse(level.availableWhen(learnedLossWithSourceRemaining))
    }

    @Test fun wifiReadingsRemainOptInDiagnosticsAndUseNativeSignalUnits() {
        val ssid = SettingsRegistry.spec("diag_wifi_ssid")!!
        val rssi = SettingsRegistry.spec("diag_wifi_rssi")!!
        assertEquals("Diagnostics", ssid.group)
        assertEquals("Diagnostics", rssi.group)
        assertFalse(ssid.haExposedByDefault)
        assertFalse(rssi.haExposedByDefault)
        assertFalse(ssid.availableWhen(Capabilities()))
        assertFalse(ssid.availableWhen(Capabilities(hasWifi = true)))
        assertTrue(ssid.availableWhen(Capabilities(hasWifi = true, hasWifiSsid = true)))
        assertTrue(rssi.availableWhen(Capabilities(hasWifi = true)))
        assertEquals("signal_strength", rssi.ha!!.facts.deviceClass)
        assertEquals("dBm", rssi.ha!!.facts.unit)
        assertEquals("diagnostic", rssi.ha!!.facts.entityCategory)
    }

    /** Outage counters follow the Wi-Fi diagnostics shape: opt-in, capability-gated, diagnostic. */
    @Test fun wifiOutageCountersRemainOptInDiagnosticsGatedOnWifi() {
        for (key in listOf("diag_wifi_outages_24h")) {
            val spec = SettingsRegistry.spec(key)!!
            assertEquals("Diagnostics", spec.group)
            assertFalse(spec.haExposedByDefault)
            assertFalse(spec.availableWhen(Capabilities()))
            assertTrue(spec.availableWhen(Capabilities(hasWifi = true)))
            assertTrue(spec.ha!!.readOnly)
            assertEquals("diagnostic", spec.ha!!.facts.entityCategory)
        }
    }
}
