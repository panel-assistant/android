package io.panelassistant.android.backup

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompanionRestoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val pkg = "io.homeassistant.companion.android.minimal"

    private fun staged(rel: String, value: ByteArray = "data".toByteArray()) = CompanionRestore.FilePayload(
        rel, File.createTempFile("companion-restore-", ".payload", temporary.root).apply { writeBytes(value) },
    )

    @Test fun aCompletePlanIsOrderedBeforeExecution() {
        val result = CompanionRestore.planFiles(
            pkg,
            listOf(
                staged("shared_prefs/session_0.xml", "session".toByteArray()),
                staged("databases/HomeAssistantDB", "database".toByteArray()),
            ),
            setOf(pkg),
        ) as CompanionRestore.PlanResult.Valid
        result.plan.use { plan ->
            assertEquals(
                listOf("databases/HomeAssistantDB", "shared_prefs/session_0.xml"),
                plan.files.map { it.relativePath },
            )
            assertArrayEquals("database".toByteArray(), plan.files.first().file.readBytes())
        }
        assertEquals(emptyList<File>(), temporary.root.listFiles()?.filter { it.exists() }.orEmpty())
    }

    @Test fun packageAndFileMetadataMustBeSafeSupportedAndUnique() {
        val unsafePackage = CompanionRestore.planFiles(
                "bad;pkg",
                listOf(staged(CompanionRestore.DATABASE_FILE)),
                setOf("bad;pkg"),
            )
        assertTrue("unsafe package must be refused", unsafePackage is CompanionRestore.PlanResult.Invalid)
        assertEquals("companion-unsupported-package", (unsafePackage as CompanionRestore.PlanResult.Invalid).presentation?.code)
        assertTrue(CompanionRestore.planFiles(pkg, emptyList(), setOf(pkg)) is CompanionRestore.PlanResult.Invalid)
        val unsafeFile = CompanionRestore.planFiles(
            pkg,
            listOf(staged("../x")),
            setOf(pkg),
        )
        assertTrue("unlisted path must be refused", unsafeFile is CompanionRestore.PlanResult.Invalid)
        assertEquals("companion-payload-invalid", (unsafeFile as CompanionRestore.PlanResult.Invalid).presentation?.code)
        assertTrue(
            CompanionRestore.planFiles(
                pkg,
                listOf(staged(CompanionRestore.DATABASE_FILE), staged(CompanionRestore.DATABASE_FILE)),
                setOf(pkg),
            ) is CompanionRestore.PlanResult.Invalid,
        )
        assertEquals(emptyList<File>(), temporary.root.listFiles()?.filter { it.exists() }.orEmpty())
    }

    @Test fun aWellFormedPackageThatIsNotInstalledIsRefused() {
        val result = CompanionRestore.planFiles(
            "io.example.other",
            listOf(staged(CompanionRestore.DATABASE_FILE)),
            setOf(pkg),
        )
        assertTrue("an uninstalled package must be refused, got $result", result is CompanionRestore.PlanResult.Invalid)
        assertEquals("companion-unsupported-package", (result as CompanionRestore.PlanResult.Invalid).presentation?.code)
        assertEquals(emptyList<File>(), temporary.root.listFiles()?.filter { it.exists() }.orEmpty())
    }

    @Test fun limitsAreInclusiveAndFailureCleansEveryStagedFile() {
        val atLimit = ByteArray(CompanionRestore.MAX_PREFERENCE_BYTES.toInt()) { 7 }
        val valid = CompanionRestore.planFiles(
            pkg,
            listOf(staged("shared_prefs/session_0.xml", atLimit)),
            setOf(pkg),
        ) as CompanionRestore.PlanResult.Valid
        valid.plan.use { assertEquals(CompanionRestore.MAX_PREFERENCE_BYTES, it.files.single().size) }

        val oversized = ByteArray((CompanionRestore.MAX_PREFERENCE_BYTES + 1L).toInt()) { 9 }
        assertTrue(
            CompanionRestore.planFiles(
                pkg,
                listOf(
                    staged("shared_prefs/session_0.xml", "first".toByteArray()),
                    staged("shared_prefs/integration_0.xml", oversized),
                ),
                setOf(pkg),
            ) is CompanionRestore.PlanResult.Invalid,
        )
        assertEquals(emptyList<File>(), temporary.root.listFiles()?.filter { it.exists() }.orEmpty())
    }

    @Test fun alreadyStagedFileBoundsAreCheckedWithoutReadingIntoMemory() {
        val sparse = temporary.newFile("large.db")
        RandomAccessFile(sparse, "rw").use { it.setLength(CompanionRestore.MAX_DATABASE_BYTES + 1L) }
        val result = CompanionRestore.planFiles(
            pkg,
            listOf(CompanionRestore.FilePayload(CompanionRestore.DATABASE_FILE, sparse, deleteOnClose = false)),
            setOf(pkg),
        )
        assertTrue(result is CompanionRestore.PlanResult.Invalid)
        assertTrue("caller-owned files are retained", sparse.exists())
    }
}
