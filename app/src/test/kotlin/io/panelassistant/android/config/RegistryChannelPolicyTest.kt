package io.panelassistant.android.config

import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.control.CpuController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

/** Registry policy for the settings Home Assistant sees as channels. */
class RegistryChannelPolicyTest {
    @Test fun silenceBootChimeDefaultHasOneAuthority() {
        assertTrue(SettingsRegistry.DEFAULT_SILENCE_BOOT_CHIME)
        assertEquals(
            SettingsRegistry.DEFAULT_SILENCE_BOOT_CHIME.toString(),
            SettingsRegistry.spec("silence_boot_chime")?.default,
        )
    }

    @Test fun publishedSettingLimitsAreTheRegistrys() {
        // Source-text reason: the published OpenAPI types, ranges, options and defaults are the settings wire contract.
        val published = JSONObject(TestSources.appFile("src/main/assets/openapi.json").readText())
            .getJSONObject("paths").getJSONObject("/api/v1/config").getJSONObject("post")
            .getJSONObject("requestBody").getJSONObject("content").getJSONObject("application/x-www-form-urlencoded")
            .getJSONObject("schema").getJSONObject("properties")

        val generalTextLimit = requireNotNull(SettingsRegistry.spec("panel_id")).maxChars

        val differences = published.keys().asSequence().toList().flatMap { key ->
            val spec = SettingsRegistry.spec(key) ?: return@flatMap listOf("$key: not a registered setting")
            val schema = published.getJSONObject(key)
            fun comparable(value: Any?) = if (value is Number) value.toDouble() else if (value is JSONArray) value.toString() else value
            fun differs(field: String, registry: Any?, shown: Any? = schema.opt(field)): String? =
                if (comparable(shown) == comparable(registry)) null else "$key $field: published $shown, registry $registry"
            listOfNotNull(
                differs("type", when (spec.type) {
                    SettingType.BOOL -> "boolean"
                    SettingType.INT, SettingType.LONG -> "integer"
                    SettingType.FLOAT -> "number"
                    else -> "string"
                }),
                differs("minimum", spec.min),
                differs("maximum", spec.max),
                // A setting that declares no length of its own has only the general text limit, which is not published.
                differs("maxLength", spec.maxChars.takeIf { it != generalTextLimit }),
                differs("enum", spec.options.takeIf { it.isNotEmpty() }?.let(::JSONArray)),
                // Not every default is published; one that is must be the registry's, and of the setting's own type.
                schema.opt("default")?.let { shown ->
                    differs("default", when (spec.type) {
                        SettingType.BOOL -> spec.default.toBooleanStrict()
                        SettingType.INT, SettingType.LONG, SettingType.FLOAT -> spec.default.toDouble()
                        else -> spec.default
                    }, shown)
                },
            )
        }
        assertEquals(emptyList<String>(), differences)
    }

    @Test fun cpuGovernorIsExplicitlyLiveOnly() {
        assertTrue(SettingsRegistry.spec("cpu_governor")?.transient == true)
    }

    @Test fun cpuGovernorOptionsStayAlignedWithRuntimeTiers() {
        assertEquals(CpuController.TIERS, SettingsRegistry.spec("cpu_governor")?.options)
    }

    @Test fun forceUpdateIsLimitedToTheBoundedMeasurementRefreshSet() {
        val expected = setOf(
            "illuminance", "proximity_level", "temperature", "humidity",
            "diag_cpu", "diag_memory", "diag_soc_temp", "diag_wifi_rssi",
            "diag_wifi_outages_24h", "room_temp", "room_humidity",
        )
        val periodic = SettingsRegistry.haCapable().filter { it.ha!!.periodicRefresh }

        assertEquals(expected, periodic.mapTo(linkedSetOf()) { it.key })
    }

    @Test fun adaptiveBrightnessTuningRemainsPanelLocal() {
        assertNull(SettingsRegistry.spec("auto_brightness_minimum_percent")!!.ha)
        assertNull(SettingsRegistry.spec("auto_brightness_response_percent")!!.ha)
        assertNull(SettingsRegistry.spec("auto_brightness_ha_entity")!!.ha)
        assertNull(SettingsRegistry.spec("brightness_bias"))
        assertNull(SettingsRegistry.spec("ambient_lux"))
    }

    @Test fun operationalPanelSettingsRemainLocalOnly() {
        listOf(
            "silence_boot_chime",
            "prevent_idle_dim",
            "watchdog_enabled",
            "zigbee_router",
        ).forEach { key ->
            assertNull("$key must not expose a Configure HA sync pip", SettingsRegistry.spec(key)!!.ha)
        }
    }

}
