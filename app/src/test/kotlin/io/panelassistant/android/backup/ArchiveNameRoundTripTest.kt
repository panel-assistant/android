package io.panelassistant.android.backup

import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Imported wake words through the backup archive: written and read by the same [PanelBackup] container
 * and [WakeWordBackup] section functions the backup and restore routes use, and put back through the
 * catalogue's own import.
 */
class ArchiveNameRoundTripTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var engineAccepts: (Int) -> Boolean = { true }

    private fun catalog(dir: File) = WakeWordCatalog(
        bundled = object : WakeWordCatalog.BundledModels {
            override fun ids() = listOf("okay_nabu")
            override fun manifest(id: String) = manifest("Okay Nabu", "okay_nabu.tflite")
            override fun model(file: String) = byteArrayOf(1)
        },
        importDir = dir,
        accepts = { buffer, _ -> engineAccepts(buffer.capacity()) },
    )

    /** Build an archive the way the backup route does: the section is an entry beside a manifest naming it. */
    private fun backup(source: WakeWordCatalog): File {
        val imported = source.exportImported()
        val text = WakeWordBackup.encode(imported)
        val archive = folder.newFile()
        val sources = ArrayList<PanelBackup.ArchiveSource>()
        val manifest = StringBuilder("{\"kind\":\"ha-paneld-backup\",\"schema\":2")
        if (text != null) {
            val entry = folder.newFile().apply { writeText(text) }
            sources += PanelBackup.ArchiveSource(WakeWordBackup.ENTRY, entry)
            manifest.append(",\"wake_words\":").append(WakeWordBackup.manifestFragment(entry.length(), imported.size))
        }
        archive.outputStream().use { PanelBackup.writeArchive(it, manifest.append('}').toString(), sources) }
        return archive
    }

    /** Read an archive the way the restore route does: declared entries only, then the section. */
    private fun restoreSection(archive: File): List<WakeWordCatalog.ImportedFiles> {
        val manifest = JSONObject(requireNotNull(PanelBackup.readManifest(archive, 1024 * 1024)))
        val section = manifest.optJSONObject("wake_words") ?: return emptyList()
        val entries = setOf(WakeWordBackup.declaredEntry(section))
        assertTrue(PanelBackup.extractArchive(archive, emptyList(), entries))
        return WakeWordBackup.read(archive, section, entries, folder.newFolder())
    }


    private fun verifyRoundTrip(length: Int) {
        val source = catalog(folder.newFolder())
        val file = "a".repeat(length) + "-demo.tflite"
        val model = byteArrayOf(1, 2, 3)
        source.import(file, manifest("Porch", file).toByteArray(), model)
        val id = source.exportImported().single().id
        assertEquals(64, id.length)
        val target = catalog(folder.newFolder())
        val restored = WakeWordBackup.restore(target, restoreSection(backup(source)))
        assertEquals(listOf(id), restored.restored)
        assertArrayEquals(model, target.exportImported().single().model)
    }

    @Test fun separatorBeforeLastPositionRestores() = verifyRoundTrip(62)
    @Test fun separatorAtLastPositionAlsoRestores() = verifyRoundTrip(63)

    private fun manifest(phrase: String, model: String) = """
        {"type":"micro","wake_word":"$phrase","author":"me","model":"$model","trained_languages":["en"],"version":2,
         "micro":{"probability_cutoff":0.97,"feature_step_size":10,"sliding_window_size":5,"tensor_arena_size":26080}}
    """.trimIndent()
}
