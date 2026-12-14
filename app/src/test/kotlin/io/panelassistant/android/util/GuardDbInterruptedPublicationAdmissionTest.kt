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

/**
 * A process cut during the first startup-marker publication, reopened through the process admission that
 * Application.attachBaseContext primes. PaneldService redirects whenever maintenance is required, and the
 * maintenance service starts only on a Valid marker, so "maintenance required without a Valid marker" is
 * the panel with neither its dashboard nor its recovery listener.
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

    private enum class Outcome { ORDINARY, MAINTENANCE, STRANDED }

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
        val rows = listOf(
            Row("no residue: the cut came before the pending file was created", { _, _ -> }, Outcome.ORDINARY, false),
            Row("cut after create, before any bytes", { _, pending -> pending.createNewFile() }, Outcome.ORDINARY, false),
            Row("cut after the fsync: a complete pending INTENT resumes", { _, pending ->
                writeFsynced(pending, encodeGuardDbSentinel(intent))
            }, Outcome.MAINTENANCE, false),
            Row("cut during a promotion before any bytes: the INTENT record stands", { directory, pending ->
                assertTrue(store(directory).write(intent))
                pending.createNewFile()
            }, Outcome.MAINTENANCE, false),
            Row("non-empty unreadable pending is not a cut write and stays fail closed", { _, pending ->
                writeFsynced(pending, "malformed\n".toByteArray())
            }, Outcome.STRANDED, true),
            Row("foreign link at the pending path is neither followed nor deleted", { directory, pending ->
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
                GuardDbProcessAdmission.current() is GuardDbSentinelLoad.Valid -> Outcome.MAINTENANCE
                else -> Outcome.STRANDED
            }
            assertEquals(row.name, row.expected, outcome)
            assertEquals(row.name, row.pendingAfter, Files.exists(pending.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            if (row.expected == Outcome.ORDINARY) {
                // The owner can arm again, and backup/staging no longer see a maintenance record.
                assertEquals(row.name, false, reopened.present())
                assertTrue(row.name, reopened.write(intent))
            }
        }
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
