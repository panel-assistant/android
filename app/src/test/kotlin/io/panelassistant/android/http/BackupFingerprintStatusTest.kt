package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.persistence.ConfigVault
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
                override fun restore(rows: List<io.panelassistant.android.dashboard.EntityCatalogStore.ProximityModelRow>) = 0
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
        rows = rows + row("auto-sleep-learning", "partition", "a", 1) + row("wifi-stability", "outages_v1", "1", 1)
        val before = fingerprint()
        rows = rows.map {
            when (it.namespace) {
                "auto-sleep-learning" -> it.copy(valueText = "b")
                "wifi-stability" -> it.copy(valueText = "2")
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
