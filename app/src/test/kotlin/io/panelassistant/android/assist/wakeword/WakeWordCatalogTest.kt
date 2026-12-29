package io.panelassistant.android.assist.wakeword

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WakeWordCatalogTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var engineAccepts = true
    private var acceptedArenas = mutableListOf<Int>()

    private fun catalog(dir: File = folder.root) = WakeWordCatalog(
        bundled = object : WakeWordCatalog.BundledModels {
            override fun ids() = listOf("okay_nabu")
            override fun manifest(id: String) = manifest("Okay Nabu", "okay_nabu.tflite")
            override fun model(file: String) = byteArrayOf(1)
        },
        importDir = dir,
        accepts = { _, config -> acceptedArenas += config.tensorArenaSize; engineAccepts },
    )

    @Test fun `an imported model is listed after the bundled ones, under the id its name gives`() {
        val result = catalog().import("Hey Computer.tflite", manifest("Hey Computer", "hey.tflite").toByteArray(), byteArrayOf(9, 9))

        assertEquals("hey_computer", (result as WakeWordCatalog.ImportResult.Imported).config.id)
        val listed = catalog().available()
        assertEquals(listOf("okay_nabu", "hey_computer"), listed.map { it.id })
        assertEquals("Hey Computer", listed.last().wakeWord)
        assertArrayEquals(byteArrayOf(9, 9), File(folder.root, "hey_computer/hey.tflite").readBytes())
    }

    @Test fun `a rejected import keeps the last good model of that id`() {
        catalog().import("porch", manifest("Porch", "porch.tflite").toByteArray(), byteArrayOf(1, 2, 3))

        engineAccepts = false
        val refused = catalog().import("porch", manifest("Porch v2", "porch.tflite").toByteArray(), byteArrayOf(4))
        engineAccepts = true
        val malformed = catalog().import("porch", "{not json".toByteArray(), byteArrayOf(5))

        assertTrue(refused is WakeWordCatalog.ImportResult.Refused)
        assertTrue(malformed is WakeWordCatalog.ImportResult.Refused)
        assertEquals("Porch", catalog().available().single { it.id == "porch" }.wakeWord)
        assertArrayEquals(byteArrayOf(1, 2, 3), File(folder.root, "porch/porch.tflite").readBytes())
        assertEquals(listOf("porch"), folder.root.list()!!.toList())
    }

    @Test fun `an import cannot replace a bundled wake word`() {
        val result = catalog().import("okay_nabu", manifest("Mine", "m.tflite").toByteArray(), byteArrayOf(1))

        assertTrue(result is WakeWordCatalog.ImportResult.Refused)
        assertEquals(listOf("okay_nabu"), catalog().available().map { it.id })
    }

    /** Home Assistant refuses a satellite's whole wake word list when one entry is outside its bounds. */
    @Test fun `a model Home Assistant could not list is refused, and the panel never holds more than it can list`() {
        val long = catalog().import("long", manifest("x".repeat(65), "long.tflite").toByteArray(), byteArrayOf(1))
        assertTrue(long is WakeWordCatalog.ImportResult.Refused)

        repeat(WakeWordCatalog.MAX_WAKE_WORDS - 1) { i ->
            val ok = catalog().import("word_$i", manifest("Word $i", "w.tflite").toByteArray(), byteArrayOf(1))
            assertTrue("import $i: $ok", ok is WakeWordCatalog.ImportResult.Imported)
        }
        val over = catalog().import("one_more", manifest("One more", "w.tflite").toByteArray(), byteArrayOf(1))
        assertTrue(over is WakeWordCatalog.ImportResult.Refused)
        // Replacing one already held is still allowed at the limit.
        val replaced = catalog().import("word_0", manifest("Word zero", "w.tflite").toByteArray(), byteArrayOf(2))
        assertTrue(replaced is WakeWordCatalog.ImportResult.Imported)
        assertEquals(WakeWordCatalog.MAX_WAKE_WORDS, catalog().available().size)
    }

    @Test fun `an id cut to the longest length is its own id`() {
        assertEquals("a".repeat(63), WakeWordCatalog.idFor("a".repeat(63) + "-.tflite"))
        val cut = requireNotNull(WakeWordCatalog.idFor("a".repeat(63) + "-demo.tflite"))
        assertEquals("an id is its own id", cut, WakeWordCatalog.idFor(cut))
    }

    @Test fun `a name with nothing usable in it is refused`() {
        assertEquals(null, WakeWordCatalog.idFor("---.tflite"))
        assertEquals(null, WakeWordCatalog.idFor("9lives"))
        assertEquals("ok_panel_2", WakeWordCatalog.idFor("OK, Panel #2.json"))
    }

    /** A process killed between setting the working model aside and moving its replacement in. */
    @Test fun `a replacement interrupted between its two renames puts the previous model back at next use`() {
        catalog().import("porch", manifest("Porch", "porch.tflite").toByteArray(), byteArrayOf(1, 2, 3))
        assertTrue(File(folder.root, "porch").renameTo(File(folder.root, ".previous-porch")))
        File(folder.root, ".staging-porch").mkdirs()
        File(folder.root, ".staging-porch/porch.tflite").writeBytes(byteArrayOf(7))

        val recovered = catalog()
        assertEquals(listOf("okay_nabu", "porch"), recovered.available().map { it.id })
        assertArrayEquals(byteArrayOf(1, 2, 3), File(folder.root, "porch/porch.tflite").readBytes())
        assertEquals(listOf("porch"), folder.root.list()!!.toList())
        // Idempotent: a second pass finds nothing to do and changes nothing.
        assertEquals(listOf("okay_nabu", "porch"), recovered.available().map { it.id })
        assertArrayEquals(byteArrayOf(1, 2, 3), File(folder.root, "porch/porch.tflite").readBytes())
    }

    /** A process killed after the swap but before the old model was deleted: the new model stands. */
    @Test fun `a replacement interrupted after its swap keeps the new model and drops the old one`() {
        catalog().import("porch", manifest("Porch v2", "porch.tflite").toByteArray(), byteArrayOf(4))
        File(folder.root, ".previous-porch").mkdirs()
        File(folder.root, ".previous-porch/porch.tflite").writeBytes(byteArrayOf(1, 2, 3))

        assertEquals("Porch v2", catalog().available().single { it.id == "porch" }.wakeWord)
        assertArrayEquals(byteArrayOf(4), File(folder.root, "porch/porch.tflite").readBytes())
        assertEquals(listOf("porch"), folder.root.list()!!.toList())
    }

    @Test fun `oversized and negative arenas are refused before native acceptance and preserve the held model`() {
        val catalog = catalog()
        val original = manifest("Porch", "porch.tflite")
        catalog.import("porch", original.toByteArray(), byteArrayOf(1))
        acceptedArenas.clear()
        for (arena in listOf(Int.MAX_VALUE, 1048577, -1)) {
            val result = catalog.import("porch", original.replace("26080", arena.toString()).toByteArray(), byteArrayOf(2))
            assertTrue("arena $arena: $result", result is WakeWordCatalog.ImportResult.Refused)
            assertTrue("native acceptance must not see arena $arena", acceptedArenas.isEmpty())
            assertArrayEquals(byteArrayOf(1), File(folder.root, "porch/porch.tflite").readBytes())
        }
    }

    @Test fun `zero omitted and one MiB arenas remain importable`() {
        val catalog = catalog()
        for ((id, arena) in listOf("zero" to "0", "maximum" to "1048576", "default" to null)) {
            var json = manifest("Porch", "porch.tflite")
            json = if (arena == null) json.replace(",\"tensor_arena_size\":26080", "") else json.replace("26080", arena)
            assertTrue(catalog.import(id, json.toByteArray(), byteArrayOf(1)) is WakeWordCatalog.ImportResult.Imported)
        }
        assertEquals(listOf(0, 1048576, 0), acceptedArenas)
    }

    @Test fun `out of range feature step and sliding window are refused before native acceptance and preserve the held model`() {
        val catalog = catalog()
        val original = manifest("Porch", "porch.tflite")
        catalog.import("porch", original.toByteArray(), byteArrayOf(1))
        acceptedArenas.clear()
        val badManifests = listOf(
            original.replace("\"feature_step_size\":10", "\"feature_step_size\":31"),
            original.replace("\"feature_step_size\":10", "\"feature_step_size\":0"),
            original.replace("\"sliding_window_size\":5", "\"sliding_window_size\":1001"),
            original.replace("\"sliding_window_size\":5", "\"sliding_window_size\":500000000"),
        )
        for (bad in badManifests) {
            val result = catalog.import("porch", bad.toByteArray(), byteArrayOf(2))
            assertTrue("expected refusal for $bad: $result", result is WakeWordCatalog.ImportResult.Refused)
            assertTrue("native acceptance must not see $bad", acceptedArenas.isEmpty())
            assertArrayEquals(byteArrayOf(1), File(folder.root, "porch/porch.tflite").readBytes())
        }
        val atBounds = original
            .replace("\"feature_step_size\":10", "\"feature_step_size\":30")
            .replace("\"sliding_window_size\":5", "\"sliding_window_size\":1000")
        assertTrue(catalog.import("bounded", atBounds.toByteArray(), byteArrayOf(3)) is WakeWordCatalog.ImportResult.Imported)
    }

    @Test fun `legacy out of bounds on disk model preserves custody backup and removal without entering inference`() {
        val legacyManifest = manifest("My Legacy", "porch.tflite")
            .replace("\"feature_step_size\":10", "\"feature_step_size\":40")
            .replace("\"sliding_window_size\":5", "\"sliding_window_size\":2000")
        val legacyBytes = byteArrayOf(11, 22, 33)
        val legacySha = WakeWordCatalog.sha256(legacyBytes)
        val legacyDir = File(folder.root, "porch").apply { mkdirs() }
        File(legacyDir, "porch.json").writeText(legacyManifest)
        File(legacyDir, "porch.tflite").writeBytes(legacyBytes)

        val downloadManifest = manifest("Porch Community", "porch.tflite")
        val downloadBytes = byteArrayOf(44, 55)
        val downloadsJson = """
            {"models":[{"id":"porch","wake_word":"Porch Community","author":"Community","license":"Apache-2.0",
              "license_url":"https://example.invalid/license","manifest_url":"https://example.invalid/porch.json",
              "manifest_sha256":"${WakeWordCatalog.sha256(downloadManifest.toByteArray())}",
              "model_sha256":"${WakeWordCatalog.sha256(downloadBytes)}","model_bytes":${downloadBytes.size}}]}
        """.trimIndent()
        val catalog = WakeWordCatalog(
            bundled = object : WakeWordCatalog.BundledModels {
                override fun ids() = listOf("okay_nabu")
                override fun manifest(id: String) = manifest("Okay Nabu", "okay_nabu.tflite")
                override fun model(file: String) = byteArrayOf(1)
                override fun downloads() = downloadsJson
            },
            importDir = folder.root,
            accepts = { _, config -> acceptedArenas += config.tensorArenaSize; engineAccepts },
            fetch = { url, dest, _ ->
                dest.writeBytes(if (url.endsWith(".json")) downloadManifest.toByteArray() else downloadBytes)
                true
            },
        )

        // Not usable for selection or inference.
        assertEquals(listOf("okay_nabu"), catalog.available().map { it.id })
        assertEquals(null, catalog.load("porch"))

        // Custody, full backup, shared import protection, and pinned download protection all preserve it.
        assertEquals(legacySha, catalog.importedSha256("porch"))
        val exported = catalog.exportImported()
        assertEquals(listOf("porch"), exported.map { it.id })
        assertArrayEquals(legacyBytes, exported.single().model)

        val sharedOverwrite = catalog.importShared("porch", downloadManifest.toByteArray(), downloadBytes, setOf(legacySha))
        assertTrue("shared import must not overwrite owner's legacy model: $sharedOverwrite",
            sharedOverwrite is WakeWordCatalog.ImportResult.Refused)
        val downloadOverwrite = catalog.download("porch")
        assertTrue("pinned download must not overwrite owner's legacy model: $downloadOverwrite",
            downloadOverwrite is WakeWordCatalog.ImportResult.Refused)
        assertEquals(WakeWordCatalog.Removal.KEPT, catalog.removeShared("porch"))
        assertArrayEquals(legacyBytes, File(legacyDir, "porch.tflite").readBytes())

        // A Panel Assistant-sent legacy model (matching sent marker) can still be removed or upgraded cleanly.
        File(legacyDir, ".panel_assistant_sent").writeText(legacySha, Charsets.US_ASCII)
        assertEquals(WakeWordCatalog.Removal.REMOVED, catalog.removeShared("porch"))
        assertTrue(!legacyDir.exists())
    }

    @Test fun `retained legacy models count toward wake word capacity and keep backup archives within limit`() {
        val legacyManifest = manifest("Legacy", "model.tflite")
            .replace("\"feature_step_size\":10", "\"feature_step_size\":40")
        for (i in 1..5) {
            val id = "legacy_$i"
            val dir = File(folder.root, id).apply { mkdirs() }
            File(dir, "$id.json").writeText(legacyManifest)
            File(dir, "model.tflite").writeBytes(byteArrayOf(i.toByte()))
        }
        val catalog = catalog() // 1 bundled ("okay_nabu") + 5 retained legacy = 6 slots used
        val validManifest = manifest("Valid", "model.tflite").toByteArray()
        val room = WakeWordCatalog.MAX_WAKE_WORDS - 1 - 5
        for (i in 1..room) {
            val res = catalog.import("valid_$i", validManifest, byteArrayOf((10 + i).toByte()))
            assertTrue("import valid_$i within cap should succeed: $res", res is WakeWordCatalog.ImportResult.Imported)
        }
        // Capacity is now full (1 bundled + 5 legacy + 26 valid = 32): a new id is refused.
        val overCap = catalog.import("one_too_many", validManifest, byteArrayOf(99))
        assertTrue("new id past cap including retained legacy models must be refused: $overCap",
            overCap is WakeWordCatalog.ImportResult.Refused)
        // Replacing an existing id (including a legacy id) is still allowed at capacity.
        val replaceExisting = catalog.import("valid_1", validManifest, byteArrayOf(77))
        assertTrue("replacing an existing id at cap must remain allowed: $replaceExisting",
            replaceExisting is WakeWordCatalog.ImportResult.Imported)
        val replaceLegacy = catalog.import("legacy_1", validManifest, byteArrayOf(88))
        assertTrue("replacing a retained legacy id at cap must remain allowed: $replaceLegacy",
            replaceLegacy is WakeWordCatalog.ImportResult.Imported)
        // Exported backup payload stays within WakeWordBackup.decode's MAX_WAKE_WORDS limit.
        val exported = catalog.exportImported()
        assertEquals(WakeWordCatalog.MAX_WAKE_WORDS - 1, exported.size)
        val encoded = requireNotNull(io.panelassistant.android.backup.WakeWordBackup.encode(exported))
        assertEquals(exported.map { it.id }, io.panelassistant.android.backup.WakeWordBackup.decode(encoded).map { it.id })
    }

    private fun manifest(phrase: String, model: String) = """
        {"type":"micro","wake_word":"$phrase","author":"me","model":"$model","trained_languages":["en"],"version":2,
         "micro":{"probability_cutoff":0.97,"feature_step_size":10,"sliding_window_size":5,"tensor_arena_size":26080}}
    """.trimIndent()
}
