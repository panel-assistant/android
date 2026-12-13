package io.panelassistant.android.util

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A helper provisioned before the upgrade-only verb (every 0.9.x helper, such as one dated 2026-09-24)
 * answers an unknown verb with `ERR` before any payload and still accepts `INSTALLSTREAM`. The app
 * cannot replace such a helper when it has no su of its own, so a strict install must still converge.
 */
class HelperInstallOlderHelperTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun strictUpgradeOnAHelperWithoutTheVerbStreamsAfterAFreshAdmission() {
        val bytes = byteArrayOf(0x50, 0x4b, 3, 4, 9)
        val source = apk("provider.apk", bytes)
        val helper = OlderHelper(known = setOf("INSTALLSTREAM", "INSTALL"))
        val admissions = mutableListOf<Int>()

        val outcome = HelperInstallTransaction(helper).install(
            source, temporary.newFolder(), strictUpgrade = true,
            beforeSubmit = { admissions += helper.commands.size; null },
        )

        assertEquals(InstallOutcome.Succeeded, outcome)
        assertEquals(listOf("INSTALLSTREAMUPGRADE 5", "INSTALLSTREAM 5"), helper.commands)
        // The caller's no-downgrade admission ran again immediately before the fallback submission.
        assertEquals(listOf(0, 1), admissions)
        assertArrayEquals(bytes, helper.payloads.single())
        assertTrue("strict installs never use the path-based verb", helper.pathCommands.isEmpty())
        assertFalse(source.exists())
    }

    @Test fun anAdmissionRefusedBeforeTheFallbackSubmitsNothing() {
        val source = apk("provider.apk", byteArrayOf(1, 2, 3))
        val helper = OlderHelper(known = setOf("INSTALLSTREAM", "INSTALL"))
        val refused = InstallOutcome.Rejected("current")
        var admissions = 0

        val outcome = HelperInstallTransaction(helper).install(
            source, temporary.newFolder(), strictUpgrade = true,
            beforeSubmit = { if (admissions++ == 0) null else refused },
        )

        assertEquals(refused, outcome)
        assertEquals(listOf("INSTALLSTREAMUPGRADE 3"), helper.commands)
        assertTrue(helper.payloads.isEmpty())
        assertFalse(source.exists())
    }

    @Test fun withoutACallerAdmissionAStrictInstallNeverFallsBack() {
        val source = apk("provider.apk", byteArrayOf(1, 2, 3))
        val helper = OlderHelper(known = setOf("INSTALLSTREAM", "INSTALL"))

        val outcome = HelperInstallTransaction(helper).install(source, temporary.newFolder(), strictUpgrade = true)

        assertTrue(outcome is InstallOutcome.Rejected)
        assertEquals(listOf("INSTALLSTREAMUPGRADE 3"), helper.commands)
        assertTrue(helper.payloads.isEmpty())
    }

    @Test fun aHelperWithNoStreamVerbStillRefusesAStrictInstall() {
        val source = apk("provider.apk", byteArrayOf(1, 2, 3))
        val helper = OlderHelper(known = setOf("INSTALL"))

        val outcome = HelperInstallTransaction(helper).install(
            source, temporary.newFolder(), strictUpgrade = true, beforeSubmit = { null },
        )

        assertTrue(outcome is InstallOutcome.Rejected)
        assertEquals(listOf("INSTALLSTREAMUPGRADE 3", "INSTALLSTREAM 3"), helper.commands)
        assertTrue(helper.pathCommands.isEmpty())
        assertFalse(source.exists())
    }

    @Test fun aCurrentHelperThatRejectsTheUpgradeIsNeverRetriedOnTheDowngradeVerb() {
        val source = apk("provider.apk", byteArrayOf(1, 2, 3))
        val helper = OlderHelper(known = setOf("INSTALLSTREAMUPGRADE", "INSTALLSTREAM"), finalReply = "ERR")

        val outcome = HelperInstallTransaction(helper).install(
            source, temporary.newFolder(), strictUpgrade = true, beforeSubmit = { null },
        )

        assertTrue(outcome is InstallOutcome.Rejected)
        assertEquals(listOf("INSTALLSTREAMUPGRADE 3"), helper.commands)
    }

    /** Answers through the production stream exchange with the bytes the helper's dispatcher sends. */
    private class OlderHelper(private val known: Set<String>, private val finalReply: String = "OK") : Daemon {
        val commands = mutableListOf<String>()
        val payloads = mutableListOf<ByteArray>()
        val pathCommands = mutableListOf<String>()

        override fun available() = true
        override fun send(cmd: String): String? = null
        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
            pathCommands += cmd
            return DaemonLongResult.Reply("OK")
        }
        override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult {
            commands += cmd
            val replies = if (cmd.substringBefore(' ') in known) "READY\n$finalReply\n" else "ERR\n"
            val written = ByteArrayOutputStream()
            val result = DaemonStreamProtocol.exchange(
                command = cmd,
                openSource = source::inputStream,
                expectedBytes = source.length(),
                replies = ByteArrayInputStream(replies.toByteArray()),
                output = written,
                shutdownOutput = {},
            )
            val payload = written.toByteArray().drop(cmd.length + 1).toByteArray()
            if (payload.isNotEmpty()) payloads += payload
            return result
        }
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    private fun apk(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }
}
