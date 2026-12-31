package io.panelassistant.android.config

import io.panelassistant.android.http.shouldSnapshotConfigSetting
import io.panelassistant.android.http.planRestoreSettings
import io.panelassistant.android.http.projectConfigSnapshot
import io.panelassistant.android.http.preserveUnconfiguredZigbeeOwnership
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigBundleTest {
    @Test fun exportedConfigSnapshotContainsNoAutomaticUpdateControls() {
        val snapshot = projectConfigSnapshot(
            specs = SettingsRegistry.settable(),
            zigbeeRouterConfigured = true,
            effectiveValue = { it.default },
        )
        listOf(
            "self_update", "update_channel", "companion_auto_update", "companion_update_channel",
            "webview_auto_update",
        ).forEach { key -> assertFalse("export still carries $key", key in snapshot) }
        assertTrue("retained ordinary settings still export", "keep_awake" in snapshot)
    }

    @Test fun transientSettingsAreSkippedBeforeTheirLiveValueIsEvaluated() {
        val evaluated = mutableListOf<String>()

        projectConfigSnapshot(
            specs = SettingsRegistry.settable(),
            zigbeeRouterConfigured = true,
            effectiveValue = { spec -> evaluated += spec.key; spec.default },
        )

        assertFalse("cpu_governor is transient and must never be probed for a snapshot", "cpu_governor" in evaluated)
        assertTrue("non-transient controller values still belong in the snapshot", "touch_sound" in evaluated)
    }

    @Test fun unconfiguredZigbeeIntentIsOmittedInsteadOfBecomingExplicitOff() {
        assertFalse(shouldSnapshotConfigSetting("zigbee_router", zigbeeRouterConfigured = false))
        assertTrue(shouldSnapshotConfigSetting("zigbee_router", zigbeeRouterConfigured = true))
        assertTrue(shouldSnapshotConfigSetting("keep_awake", zigbeeRouterConfigured = false))

        val fullBackupConfig = projectConfigSnapshot(
            specs = SettingsRegistry.settable(),
            zigbeeRouterConfigured = false,
            excludedKeys = setOf("dashboard_entity_overrides"),
            effectiveValue = { it.default },
        )
        assertFalse(fullBackupConfig.containsKey("zigbee_router"))
        assertFalse(fullBackupConfig.containsKey("dashboard_entity_overrides"))
        assertTrue(fullBackupConfig.containsKey("keep_awake"))

        val legacyRestore = linkedMapOf("zigbee_router" to "false", "keep_awake" to "true")
        assertTrue(preserveUnconfiguredZigbeeOwnership(legacyRestore, targetConfigured = false))
        assertFalse(legacyRestore.containsKey("zigbee_router"))
        assertEquals("true", legacyRestore["keep_awake"])

        val explicitOn = linkedMapOf("zigbee_router" to "true")
        assertFalse(preserveUnconfiguredZigbeeOwnership(explicitOn, targetConfigured = false))
        assertEquals("true", explicitOn["zigbee_router"])

        val configuredTarget = linkedMapOf("zigbee_router" to "false")
        assertFalse(preserveUnconfiguredZigbeeOwnership(configuredTarget, targetConfigured = true))
        assertEquals("false", configuredTarget["zigbee_router"])
    }
    @Test fun roundTripsThroughSerialize() {
        val b = ConfigBundle.fromValues(
            values = mapOf("dashboard_zoom" to "120", "friendly_name" to "Front Room"),
            schema = 1, exportedAt = "2026-06-29T00:00:00Z", exportedBy = "test",
        )
        val parsed = ConfigBundle.parse(b.serialize())
        assertNotNull(parsed)
        assertEquals(b, parsed)
    }

    @Test fun valuesAreSortedForStableOutput() {
        val json = ConfigBundle.fromValues(mapOf("z" to "1", "a" to "2")).serialize()
        assertTrue(json.indexOf("\"a\"") < json.indexOf("\"z\""))
    }

    @Test fun escapesAndUnescapes() {
        val v = mapOf("k" to "a\\b\"c\nd")
        val parsed = ConfigBundle.parse(ConfigBundle.fromValues(v).serialize())!!
        assertEquals("a\\b\"c\nd", parsed.values["k"])
    }

    @Test fun credentialBundlePreservesPasswordWhitespaceAndOauthExpiry() {
        val values = mapOf(
            "ha_token" to "  exact password bytes  ",
            "ha_token_expiry" to "2345678901",
        )
        val parsed = ConfigBundle.parse(ConfigBundle.fromValues(values).serialize())!!

        assertEquals("  exact password bytes  ", parsed.values["ha_token"])
        assertEquals("2345678901", parsed.values["ha_token_expiry"])
        assertEquals(
            "  exact password bytes  ",
            (SettingValue.validate(
                SettingsRegistry.spec("ha_token")!!,
                parsed.values.getValue("ha_token"),
            ) as Validation.Ok).normalized,
        )
    }

    @Test fun autoSleepSurvivesAnOlderBundlesRoundTripAndMigration() {
        val legacy = ConfigBundle.fromValues(mapOf("auto_sleep" to "true"), schema = 17)
        val parsed = ConfigBundle.parse(legacy.serialize())!!
        val (migrated, warnings) = Migrations.migrate(parsed.schema, parsed.values)

        assertTrue(warnings.isEmpty())
        assertEquals("true", migrated["auto_sleep"])
        assertEquals(
            Validation.Ok("true"),
            SettingValue.validate(requireNotNull(SettingsRegistry.spec("auto_sleep")), migrated.getValue("auto_sleep")),
        )
    }

    @Test fun malformedReturnsNull() {
        assertNull(ConfigBundle.parse("not json"))
        assertNull(ConfigBundle.parse("{\"kind\":"))
        assertNull(ConfigBundle.parse(ConfigBundle.fromValues(mapOf("a" to "1")).serialize() + " trailing"))
    }

    @Test fun missingKeysFallBackToDefaults() {
        val parsed = ConfigBundle.parse("{}")!!
        assertEquals("", parsed.kind)
        assertEquals(0, parsed.schema)
        assertEquals("", parsed.exportedAt)
        assertEquals("", parsed.exportedBy)
        assertTrue(parsed.values.isEmpty())
    }

    @Test fun unknownTopLevelKeysAreIgnored() {
        val parsed = ConfigBundle.parse(
            "{\"kind\":\"ha-paneld-config\",\"schema\":3,\"extra\":\"ignored\",\"values\":{\"a\":\"1\"}}",
        )!!
        assertEquals("ha-paneld-config", parsed.kind)
        assertEquals(3, parsed.schema)
        assertEquals(mapOf("a" to "1"), parsed.values)
    }

    @Test fun wrongTypesRejectTheWholeBundle() {
        // A JSON array, not an object.
        assertNull(ConfigBundle.parse("[]"))
        // kind present but not a string.
        assertNull(ConfigBundle.parse("{\"kind\":5}"))
        // schema present but not a number.
        assertNull(ConfigBundle.parse("{\"schema\":\"2\"}"))
        // values present but not an object.
        assertNull(ConfigBundle.parse("{\"values\":\"x\"}"))
        // values present but a member is not a string.
        assertNull(ConfigBundle.parse("{\"values\":{\"a\":1}}"))
    }
}

class MigrationsTest {
    @Test fun theUpdateNoticeCannotReturnThroughOlderCurrentOrNewerBundles() {
        val retired = mapOf(
            "update_ignored" to "HA Companion\t2026.6.5", "update_target_paneld" to "", "update_target_companion" to "{}",
        )
        for (schema in listOf(17, SettingsRegistry.SCHEMA, SettingsRegistry.SCHEMA + 1)) {
            val bundle = ConfigBundle.fromValues(retired + ("friendly_name" to "My panel"), schema = schema)
            val parsed = requireNotNull(ConfigBundle.parse(bundle.serialize()))
            val (migrated, warnings) = Migrations.migrate(parsed.schema, parsed.values)

            retired.keys.forEach { key -> assertFalse("schema $schema retained $key", key in migrated) }
            assertEquals("My panel", migrated["friendly_name"])
            val restore = planRestoreSettings(migrated)
            assertTrue("an old notice must not reject a whole backup: ${restore.errors}", restore.errors.isEmpty())
            assertEquals(mapOf("friendly_name" to "My panel"), restore.accepted)
            assertEquals("only future bundles warn", schema > SettingsRegistry.SCHEMA, warnings.isNotEmpty())
            assertEquals(migrated, Migrations.migrate(SettingsRegistry.SCHEMA, migrated).first)
        }
    }

    @Test fun sameSchemaNoChange() {
        val (m, w) = Migrations.migrate(SettingsRegistry.SCHEMA, mapOf("a" to "1"))
        assertEquals(mapOf("a" to "1"), m)
        assertTrue(w.isEmpty())
    }

    @Test fun newerThanCurrentToleratesWithWarning() {
        val (m, w) = Migrations.migrate(SettingsRegistry.SCHEMA + 5, mapOf("a" to "1"))
        assertEquals(mapOf("a" to "1"), m)
        assertTrue(w.any { it.contains("newer") })
    }
}

class ConfigDiffTest {
    @Test fun reportsOnlyChangedKeys() {
        val current = mapOf("a" to "1", "b" to "2")
        val candidate = mapOf("a" to "1", "b" to "3", "c" to "9")
        val d = ConfigDiff.diff(current, candidate)
        assertEquals(2, d.size)
        assertEquals(ConfigDiff.Change("b", "2", "3"), d[0])
        assertEquals(ConfigDiff.Change("c", null, "9"), d[1])
    }
}

class RevisionRingTest {
    @Test fun noEvictionUnderCap() {
        assertTrue(RevisionRing.toEvict(listOf(1L, 2L, 3L), max = 20).isEmpty())
    }

    @Test fun evictsOldestWhenAddingOverflows() {
        val existing = (1L..20L).toList()
        assertEquals(listOf(1L), RevisionRing.toEvict(existing, max = 20))
    }

    @Test fun evictsMultipleWhenFarOver() {
        val existing = (1L..25L).toList()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), RevisionRing.toEvict(existing, max = 20))
    }
}
