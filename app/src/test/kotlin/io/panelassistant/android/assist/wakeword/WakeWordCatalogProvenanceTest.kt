package io.panelassistant.android.assist.wakeword

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Who owns an imported wake word decides whether removing Panel Assistant's central definition deletes it: only a
 * model Panel Assistant itself installed goes; an owner's import of the same id stays, even with the same bytes.
 */
class WakeWordCatalogProvenanceTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val catalog by lazy {
        WakeWordCatalog(
            bundled = object : WakeWordCatalog.BundledModels {
                override fun ids() = listOf("okay_nabu")
                override fun manifest(id: String) = manifest("Okay Nabu", "okay_nabu.tflite")
                override fun model(file: String) = byteArrayOf(1)
            },
            importDir = folder.root,
            accepts = { _, _ -> true },
        )
    }

    private val model = byteArrayOf(7, 7, 7)
    private val earlier = byteArrayOf(5, 5)
    private val json = manifest("Hey Pantry", "pantry.tflite").toByteArray()

    private sealed interface Step {
        val label: String
    }
    private data class Owner(val bytes: ByteArray, override val label: String) : Step
    private data class Central(
        val bytes: ByteArray, val replaces: Set<String>, override val label: String, val installs: Boolean = true,
    ) : Step

    private fun run(step: Step): WakeWordCatalog.ImportResult = when (step) {
        is Owner -> catalog.import("hey_pantry", json, step.bytes)
        is Central -> catalog.importShared("hey_pantry", json, step.bytes, step.replaces)
    }

    private class Case(val name: String, val steps: List<Step>, val removal: WakeWordCatalog.Removal, val heldAfter: ByteArray?)

    @Test fun `removing the central definition deletes only a model Panel Assistant installed`() {
        val earlierSha = WakeWordCatalog.sha256(earlier)
        val cases = listOf(
            Case("owner import, then central import of the same bytes",
                listOf(Owner(model, "owner"), Central(model, emptySet(), "central")), WakeWordCatalog.Removal.KEPT, model),
            Case("central import, then owner re-import of the same bytes",
                listOf(Central(model, emptySet(), "central"), Owner(model, "owner")), WakeWordCatalog.Removal.KEPT, model),
            Case("owner import of bytes matching an earlier central copy, then the central update naming it",
                listOf(Owner(earlier, "owner"), Central(model, setOf(earlierSha), "central", installs = false)),
                WakeWordCatalog.Removal.KEPT, earlier),
            Case("central import alone",
                listOf(Central(model, emptySet(), "central")), WakeWordCatalog.Removal.REMOVED, null),
            Case("central import replacing its own earlier copy",
                listOf(Central(earlier, emptySet(), "first"), Central(model, setOf(earlierSha), "update")), WakeWordCatalog.Removal.REMOVED, null),
            Case("central import repeated with the same bytes",
                listOf(Central(model, emptySet(), "first"), Central(model, emptySet(), "again")), WakeWordCatalog.Removal.REMOVED, null),
        )
        for (case in cases) {
            folder.root.listFiles()!!.forEach { it.deleteRecursively() }
            for (step in case.steps) {
                val result = run(step)
                val expected = step !is Central || step.installs
                assertEquals("${case.name}: ${step.label} was $result", expected, result is WakeWordCatalog.ImportResult.Imported)
            }
            assertEquals(case.name, case.removal, catalog.removeShared("hey_pantry"))
            val held = File(folder.root, "hey_pantry/pantry.tflite")
            if (case.heldAfter == null) {
                assertEquals(case.name, false, held.exists())
            } else {
                assertArrayEquals(case.name, case.heldAfter, held.readBytes())
            }
        }
    }

    @Test fun `a central import of different bytes never replaces an owner's model`() {
        assertTrue(catalog.import("hey_pantry", json, earlier) is WakeWordCatalog.ImportResult.Imported)
        assertTrue(catalog.importShared("hey_pantry", json, model, emptySet()) is WakeWordCatalog.ImportResult.Refused)
        assertArrayEquals(earlier, File(folder.root, "hey_pantry/pantry.tflite").readBytes())
    }

    private fun manifest(phrase: String, model: String) = """
        {"type":"micro","wake_word":"$phrase","author":"me","model":"$model","trained_languages":["en"],"version":2,
         "micro":{"probability_cutoff":0.97,"feature_step_size":10,"sliding_window_size":5,"tensor_arena_size":26080}}
    """.trimIndent()
}
