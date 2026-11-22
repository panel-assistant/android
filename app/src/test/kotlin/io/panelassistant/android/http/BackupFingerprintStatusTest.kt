package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.planOwnerChoices
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The backup fingerprint Panel Assistant reads from the status: it changes when what a restore would bring back
 * changes, and only then.
 */
class BackupFingerprintStatusTest {
    @get:Rule val temporary = TemporaryFolder()

    private var rows = listOf(
        row("controller-state", "volume", "50", updatedAt = 1),
        row("auto-brightness-runtime", "override", "10", updatedAt = 1),
    )
    private var stateReadable = true

    private val wakeWordDir by lazy { temporary.newFolder("wakeword") }
    private val wakeWords by lazy {
        io.panelassistant.android.assist.wakeword.WakeWordCatalog(
            bundled = object : io.panelassistant.android.assist.wakeword.WakeWordCatalog.BundledModels {
                override fun ids() = emptyList<String>()
                override fun manifest(id: String) = error("no bundled words")
                override fun model(file: String) = error("no bundled words")
            },
            importDir = wakeWordDir,
            accepts = { _, _ -> true },
        )
    }

    private fun withStatus(block: suspend (fixture: PaneldServerHttpFixture, fingerprint: suspend () -> String?) -> Unit) {
        PaneldServerHttpFixture().use { fixture ->
            fixture.useManagementStatus { error("Passive status read must not refresh storage") }
            val builder = fixture.backupBuilder(
                wakeWords,
                calibrations = object : io.panelassistant.android.persistence.ProximityCalibrationCustody {
                override fun export() = emptyList<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>()
                override fun restore(rows: List<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>): Nothing =
                    error("Backup fingerprint must not restore calibration")
            },
                exportState = { check(stateReadable) { "database unreadable" }; rows },
                // Live controller readings can reach root (the CPU governor); a passive status read never does.
                configLiveValues = { error("a status read must not read live controller values") },
            ) { spec, live -> effectiveSettingValue(fixture.config, spec, live) }
            val memo = BackupFingerprint.Memo()
            val status: () -> String? = { builder.fingerprint(memo) }
            PaneldServer::class.java.getDeclaredField("backupFingerprint").apply { isAccessible = true }.set(fixture.server, status)
            testApplication {
                application { fixture.mount(this) }
                block(fixture) {
                    JSONObject(client.get("/api/v1/status").bodyAsText()).optJSONObject("backup")?.getString("fingerprint")
                }
            }
        }
    }

    @Test fun aSettingChangeChangesTheFingerprintAndWritingTheSameValueAgainDoesNot() = withStatus { fixture, fingerprint ->
        val first = fingerprint()
        assertTrue("$first", first != null && Regex("^[0-9a-f]{64}$").matches(first))
        assertEquals("an unchanged panel reads the same fingerprint", first, fingerprint())

        fixture.values["friendly_name"] = "Kitchen"
        val renamed = fingerprint()
        assertNotEquals(first, renamed)
        fixture.values["friendly_name"] = "Kitchen"
        assertEquals(renamed, fingerprint())
    }

    @Test fun aRotatedAccessTokenOrItsExpiryDoesNotChangeTheFingerprint() = withStatus { fixture, fingerprint ->
        fixture.values["ha_token"] = "first-token"
        fixture.values["ha_token_expiry"] = 1_000L
        val before = fingerprint()
        assertTrue("a fingerprint is reported", before != null)
        fixture.values["ha_token"] = "rotated-token"
        assertEquals(before, fingerprint())
        fixture.values["ha_token_expiry"] = 2_000L
        assertEquals(before, fingerprint())
    }

    @Test fun changingTheRestApiSwitchDoesNotChangeTheBackupFingerprint() = withStatus { fixture, fingerprint ->
        val before = fingerprint()
        assertTrue("a fingerprint is reported", before != null)
        fixture.values["rest_api"] = true
        assertTrue(fixture.config.restApi)
        assertEquals(before, fingerprint())
    }

    @Test fun eachRestorableOwnerChoiceChangesTheStatusFingerprint() = withStatus { fixture, fingerprint ->
        val config = fixture.config
        val profile = BundledProfileFixtures.profile("tpa10")
        config.attachProfile(profile)
        val choices = listOf(
            row("config", "presence_ha_sources_v1", """["binary_sensor.occupied"]""", 1) to """["binary_sensor.motion"]""",
            row("config", "auto_sleep_source_exclusions_v1", "{}", 1) to
                """{"origin:https://ha.example":{"office":["binary_sensor.occupied"]}}""",
            row("config", "update_ignored", "Companion\t1.0", 1) to "Companion\t1.1",
            row("config", "ui_dashboard_layout", "old layout", 1) to "new layout",
            row("config", "last_led", "1,120,10,20,30", 1) to "1,120,10,20,40",
            row("config", "last_led_effect", "pulse", 1) to "blink",
            ConfigVault.StateRow("config", "last_button_backlight.${profile.id}.${profile.revision}", "int", "100", 1) to "150",
            ConfigVault.StateRow("config", "allow_apk_upload", "boolean", "1", 1) to "0",
        )
        val baseline = rows + choices.map { it.first }
        rows = baseline
        val before = fingerprint()
        assertNotNull(before)
        val restoredBefore = config.planOwnerChoices(rows, samePanel = true, profileMatches = true).values

        choices.forEach { (choice, newValue) ->
            rows = baseline.map { if (it == choice) it.copy(valueText = newValue) else it }
            val restoredAfter = config.planOwnerChoices(rows, samePanel = true, profileMatches = true).values
            assertNotEquals(choice.key, restoredBefore[choice.key], restoredAfter[choice.key])
            val after = fingerprint()
            assertNotNull(choice.key, after)
            assertNotEquals(choice.key, before, after)
        }
        rows = baseline.asReversed().map { it.copy(updatedAt = 2) }
        assertEquals(before, fingerprint())
    }

    @Test fun equivalentRestoredOwnerChoicesKeepTheStatusFingerprint() = withStatus { fixture, fingerprint ->
        val config = fixture.config
        val lights = BundledProfileFixtures.profile("tpa10")
        val storedLed = row("config", "last_led", "1,120,10,20,30", 1)
        val cases = listOf(
            Triple(
                lights,
                listOf(row("config", "update_ignored", "Paneld\t1.1\nCompanion\t1.0", 1)),
                listOf(row("config", "update_ignored", "Companion\t1.0\nPaneld\t1.1", 1)),
            ),
            Triple(lights, listOf(ConfigVault.StateRow("config", "allow_apk_upload", "boolean", "1", 1)), emptyList()),
            Triple(
                BundledProfileFixtures.profile("nspanel-pro"),
                listOf(storedLed, ConfigVault.StateRow("config", "last_button_backlight.${lights.id}.${lights.revision}", "int", "100", 1)),
                emptyList(),
            ),
            Triple(lights, listOf(storedLed), listOf(storedLed, row("config", "last_led_effect", "", 1))),
        )
        val common = rows
        for ((profile, original, equivalent) in cases) {
            config.attachProfile(profile)
            rows = common + original
            val before = fingerprint()
            assertNotNull(before)
            rows = common + equivalent
            assertEquals(original.map { it.key }.toString(), before, fingerprint())
        }
    }

    @Test fun deviceLocalRowsCountButRuntimeScratchAndRowTimestampsDoNot() = withStatus { _, fingerprint ->
        val before = fingerprint()
        // The same value written again: only its timestamp moves.
        rows = rows.map { it.copy(updatedAt = it.updatedAt + 60_000) }
        assertEquals(before, fingerprint())
        // A manual brightness override in progress is runtime scratch (TRANSIENT).
        rows = rows.map { if (it.namespace == "auto-brightness-runtime") it.copy(valueText = "90") else it }
        assertEquals(before, fingerprint())
        // A device-local value a restore to this panel brings back.
        rows = rows.map { if (it.namespace == "controller-state") it.copy(valueText = "70") else it }
        assertNotEquals(before, fingerprint())
    }

    @Test fun stateThePanelRewritesOnItsOwnIsNoReasonForANewBackup() = withStatus { _, fingerprint ->
        rows = rows + row("auto-sleep-learning", "partition", "a", 1) + row("wifi-stability", "outages_v1", "1", 1) +
            row("config", "auto_sleep_generation_v1", "1", 1).copy(type = "long")
        val before = fingerprint()
        rows = rows.map {
            when (it.namespace) {
                "auto-sleep-learning" -> it.copy(valueText = "b")
                "wifi-stability" -> it.copy(valueText = "2")
                "config" -> it.copy(valueText = "2")
                else -> it
            }
        }
        assertEquals(before, fingerprint())
    }

    @Test fun anImportedWakeWordCountsAndAnUnchangedReadDoesNotReadTheModelsAgain() = withStatus { _, fingerprint ->
        val before = fingerprint()
        wakeWords.import("hey_pickle", MANIFEST.toByteArray(), byteArrayOf(1, 2, 3))
        val imported = fingerprint()
        assertNotEquals(before, imported)
        // Altered behind the catalogue's back, the model is not read again while nothing was imported.
        java.io.File(wakeWordDir, "hey_pickle/hey_pickle.tflite").writeBytes(byteArrayOf(9, 9, 9))
        assertEquals(imported, fingerprint())
        wakeWords.import("hey_pickle", MANIFEST.toByteArray(), byteArrayOf(4, 5, 6))
        assertNotEquals(imported, fingerprint())
    }

    @Test fun aPanelWhoseStateCannotBeReadReportsNoFingerprint() = withStatus { _, fingerprint ->
        assertTrue(fingerprint() != null)
        stateReadable = false
        assertEquals(null, fingerprint())
        stateReadable = true
        assertFalse(fingerprint().isNullOrEmpty())
    }

    private companion object {
        const val MANIFEST =
            """{"type":"micro","wake_word":"Hey Pickle","author":"me","model":"hey_pickle.tflite","trained_languages":["en"],"version":2,""" +
                """"micro":{"probability_cutoff":0.97,"feature_step_size":10,"sliding_window_size":5,"tensor_arena_size":26080}}"""

        fun row(namespace: String, key: String, value: String, updatedAt: Long) =
            ConfigVault.StateRow(namespace, key, "string", value, updatedAt)
    }
}
