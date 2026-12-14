package io.panelassistant.android.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A process cut during a startup-marker publication, reopened through the process admission that
 * Application.attachBaseContext primes. PaneldService redirects whenever maintenance is required and the
 * maintenance service starts only on a Valid marker (it then runs its own startup decision, which may still
 * resume ordinary startup), so "maintenance required without a Valid marker" is the panel with neither
 * its dashboard nor the maintenance service.
 */
class GuardDbInterruptedPublicationAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    private val intent = GuardDbStartupSentinel(
        state = GuardDbSentinelState.INTENT,
        session = "1".repeat(64),
        bootNonce = "2".repeat(64),
        aSha256 = "a".repeat(64),
        aVersionCode = 568L,
        aSchema = 14,
        bSha256 = "b".repeat(64),
        bVersionCode = 569L,
        bSchema = 15,
        settingsAuthorityVersion = GuardDbSettingsAuthority.VERSION,
        settingsAuthorityBytes = 3L,
        settingsAuthoritySha256 = "c".repeat(64),
        securityAuthorityEpoch = 42L,
        httpPort = 8888,
    )

    private enum class Outcome { ORDINARY, MAINTENANCE_SERVICE, STRANDED }

    private class Row(
        val name: String,
        val cut: (directory: File, pending: File) -> Unit,
        val expected: Outcome,
        val pendingAfter: Boolean,
    )

    @After fun resetAdmission() {
        GuardDbProcessAdmission.update(GuardDbSentinelLoad.Absent)
        GuardDbProcessAdmission.updateTerminalRetirement(GuardDbTerminalRetirementLoad.Absent)
    }

    @Test fun `a cut first marker publication reopens to a dashboard or a recovery listener`() {
        val encoded = encodeGuardDbSentinel(intent)
        val rows = listOf(
            Row("no residue", { _, _ -> }, Outcome.ORDINARY, false),
            Row("cut after create, before any bytes", { directory, _ ->
                File(directory, STAGING).createNewFile()
            }, Outcome.ORDINARY, false),
            Row("cut after a short write: a prefix of the record survives", { directory, _ ->
                writeFsynced(File(directory, STAGING), encoded.copyOf(64))
            }, Outcome.ORDINARY, false),
            Row("cut after the fsync, before the move: publication never returned", { directory, _ ->
                writeFsynced(File(directory, STAGING), encoded)
            }, Outcome.ORDINARY, false),
            Row("cut during a promotion after a short write: the INTENT record stands", { directory, _ ->
                assertTrue(store(directory).write(intent))
                writeFsynced(File(directory, STAGING), encodeGuardDbSentinel(
                    intent.copy(state = GuardDbSentinelState.BASELINE_READY),
                ).copyOf(64))
            }, Outcome.MAINTENANCE_SERVICE, false),
            Row("a link at the staging name is removed, never followed", { directory, _ ->
                val target = File(directory, "target").apply { writeText("kept") }
                Files.createSymbolicLink(File(directory, STAGING).toPath(), target.toPath())
            }, Outcome.ORDINARY, false),
            Row("complete fsynced pending record resumes", { _, pending ->
                writeFsynced(pending, encoded)
            }, Outcome.MAINTENANCE_SERVICE, false),
            Row("unreadable pending record stays fail closed", { _, pending ->
                writeFsynced(pending, "malformed\n".toByteArray())
            }, Outcome.STRANDED, true),
            Row("link at the pending record is neither followed nor deleted", { directory, pending ->
                Files.createSymbolicLink(pending.toPath(), File(directory, "missing").toPath())
            }, Outcome.STRANDED, true),
        )
        rows.forEachIndexed { index, row ->
            val directory = temporary.newFolder("row-$index")
            val pending = File(directory, ".guard-db-maintenance.v1.pending")
            row.cut(directory, pending)

            // The new process: one fresh store over the same directory, primed as attachBaseContext does.
            val reopened = store(directory)
            GuardDbProcessAdmission.prime(reopened, GuardDbTerminalRetirementStore(directory, { true }, { it.isFile }))

            val outcome = when {
                GuardDbProcessAdmission.ordinaryMutationsAllowed() -> Outcome.ORDINARY
                GuardDbProcessAdmission.current() is GuardDbSentinelLoad.Valid -> Outcome.MAINTENANCE_SERVICE
                else -> Outcome.STRANDED
            }
            assertEquals(row.name, row.expected, outcome)
            assertEquals(row.name, row.pendingAfter, Files.exists(pending.toPath(), LinkOption.NOFOLLOW_LINKS))
            assertEquals(row.name, false, Files.exists(File(directory, STAGING).toPath(), LinkOption.NOFOLLOW_LINKS))
            File(directory, "target").takeIf { it.exists() }?.let { assertEquals(row.name, "kept", it.readText()) }
            if (row.expected == Outcome.ORDINARY) {
                // The owner can arm again, and backup/staging no longer see a maintenance record.
                assertEquals(row.name, false, reopened.present())
                assertTrue(row.name, reopened.write(intent))
                assertEquals(row.name, intent, (reopened.load() as GuardDbSentinelLoad.Valid).sentinel)
            }
        }
    }

    private companion object {
        const val STAGING = ".guard-db-maintenance.v1.staging"
    }

    private fun store(directory: File) =
        GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })

    private fun writeFsynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }
}
