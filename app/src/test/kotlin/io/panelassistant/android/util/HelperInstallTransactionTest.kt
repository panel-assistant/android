package io.panelassistant.android.util

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class HelperInstallTransactionTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun helperUnreachable(component: String = "apk") = InstallOutcome.Retryable(
        "install failed: daemon unreachable",
        InstallPresentation("install-helper-unreachable", mapOf("component" to component)),
    )

    @Test fun selfUpdateNeverSubmitsADowngradeAndReleasesItsSource() {
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"), DaemonStreamResult.Unsupported)
        val source = apk("self.apk", byteArrayOf(1))

        val result = HelperInstallTransaction(daemon).install(source, temporary.newFolder(), replacingSelf = true)

        assertTrue(result is InstallOutcome.Retryable)
        assertEquals(listOf("INSTALLSTREAMUPGRADE2 1", "INSTALLSTREAMUPGRADE 1"), daemon.streamCalls.map { it.first })
        assertTrue(daemon.calls.isEmpty())
        assertFalse(source.exists())
    }

    @Test fun strictUpgradeUsesOnlyTheUpgradeStreamVerb() {
        val source = apk("upgrade.apk", byteArrayOf(1, 2, 3))
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"), DaemonStreamResult.Reply("OK"))
        assertEquals(InstallOutcome.Succeeded, HelperInstallTransaction(daemon).install(source, temporary.newFolder(), strictUpgrade = true))
        assertEquals("INSTALLSTREAMUPGRADE2 3", daemon.streamCalls.single().first)
        assertTrue(daemon.calls.isEmpty())
    }

    @Test fun strictUpgradeNeverFallsBackToDowngradeCapableLegacyHelper() {
        val source = apk("old-helper.apk", byteArrayOf(1, 2, 3))
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"), DaemonStreamResult.Unsupported)
        assertTrue(HelperInstallTransaction(daemon).install(source, temporary.newFolder(), strictUpgrade = true) is InstallOutcome.Retryable)
        assertEquals(listOf("INSTALLSTREAMUPGRADE2 3", "INSTALLSTREAMUPGRADE 3"), daemon.streamCalls.map { it.first })
        assertTrue(daemon.calls.isEmpty())
        assertFalse(source.exists())
    }

    @Test fun callerOwnedUpgradeStageSurvivesDefiniteAndUncertainReturns() {
        val bytes = byteArrayOf(1, 2, 3)
        listOf(
            DaemonStreamResult.Reply("OK") to InstallOutcome.Succeeded,
            DaemonStreamResult.Reply("FAIL SIGNATURE_MISMATCH") to InstallOutcome.Rejected(
                "install failed: Android rejected the APK signature",
                InstallPresentation(
                    "install-durable-rejection", mapOf("component" to "webview", "install_reason" to "signature_mismatch"),
                ),
            ),
            DaemonStreamResult.NotSubmitted to helperUnreachable("webview"),
            DaemonStreamResult.Indeterminate to InstallOutcome.Retryable(
                "install outcome unknown: caller retains source",
                InstallPresentation(
                    "install-retryable-failure", mapOf("component" to "webview", "install_reason" to "unknown_reply"),
                ),
                mayHaveCommitted = true,
            ),
            DaemonStreamResult.Unsupported to InstallOutcome.Retryable(
                "install refused: helper does not support upgrade-only installation",
            ),
        ).forEachIndexed { index, (reply, expected) ->
            val source = apk("retained-upgrade-$index.apk", bytes)
            val staging = temporary.newFolder("retained-upgrade-$index")
            val daemon = LongDaemon(DaemonLongResult.Reply("OK"), reply)

            val outcome = HelperInstallTransaction(daemon).install(
                source, staging, strictUpgrade = true, retainSource = true,
            )

            assertEquals(expected, outcome)
            assertArrayEquals(bytes, source.readBytes())
            val commands = if (reply == DaemonStreamResult.Unsupported) {
                listOf("INSTALLSTREAMUPGRADE2 3", "INSTALLSTREAMUPGRADE 3")
            } else {
                listOf("INSTALLSTREAMUPGRADE2 3")
            }
            assertEquals(commands, daemon.streamCalls.map { it.first })
            assertTrue(daemon.calls.isEmpty())
            assertTrue(staging.listFiles().orEmpty().isEmpty())
        }
    }

    private class LongDaemon(
        var result: DaemonLongResult,
        var streamResult: DaemonStreamResult = DaemonStreamResult.Unsupported,
        private val onStream: (String, File, Long) -> Unit = { _, _, _ -> },
        private val onSend: (String) -> String? = { null },
        private val onCall: (String, Long) -> Unit = { _, _ -> },
    ) : Daemon {
        val calls = mutableListOf<Pair<String, Long>>()
        val shortCalls = mutableListOf<String>()
        val streamCalls = mutableListOf<Triple<String, File, Long>>()

        override fun available() = true
        override fun send(cmd: String): String? {
            shortCalls += cmd
            return onSend(cmd)
        }
        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
            calls += cmd to timeoutMs
            onCall(cmd, timeoutMs)
            return result
        }
        override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult {
            streamCalls += Triple(cmd, source, timeoutMs)
            onStream(cmd, source, timeoutMs)
            return streamResult
        }
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    private fun apk(name: String, bytes: ByteArray): File =
        temporary.newFile(name).apply { writeBytes(bytes) }

    @Test fun invalidLocalInputIsRejectedBeforeEitherDaemonProtocol() {
        val empty = apk("empty.apk", byteArrayOf())
        val directory = temporary.newFolder("invalid-staging")
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"), streamResult = DaemonStreamResult.Reply("OK"))

        assertEquals(InstallOutcome.Retryable("install failed: invalid APK input"), HelperInstallTransaction(daemon).install(empty, directory))
        assertFalse(empty.exists())
        assertTrue(daemon.streamCalls.isEmpty())
        assertTrue(daemon.calls.isEmpty())
    }

    @Test fun revokedAdmissionBeforeStreamDeletesInputWithoutSubmitting() {
        val source = apk("not-admitted.apk", byteArrayOf(1, 2))
        val directory = temporary.newFolder("not-admitted-staging")
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"))
        val refusal = InstallOutcome.Retryable("Panel Assistant must be online with update policy")

        assertEquals(refusal, HelperInstallTransaction(daemon).install(source, directory) { refusal })
        assertFalse(source.exists())
        assertTrue(daemon.streamCalls.isEmpty())
        assertTrue(daemon.calls.isEmpty())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun revokedAdmissionDuringUnsupportedNegotiationRefusesFreshInstall() {
        listOf<InstallOutcome.Failure>(
            InstallOutcome.Retryable("Panel Assistant must be online with update policy"),
            InstallOutcome.Rejected("refused (Panel Assistant update policy permits stable builds only)"),
        ).forEachIndexed { index, refusal ->
            var admitted = true
            val source = apk("negotiation-$index.apk", byteArrayOf(1, 2))
            val directory = temporary.newFolder("negotiation-staging-$index")
            val daemon = LongDaemon(DaemonLongResult.Reply("OK"), onStream = { _, _, _ -> admitted = false })

            assertEquals(refusal, HelperInstallTransaction(daemon).install(source, directory) {
                if (admitted) null else refusal
            })
            assertEquals(1, daemon.streamCalls.size)
            assertTrue(daemon.calls.isEmpty())
            assertFalse(source.exists())
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun revokedAdmissionDuringStagingDeletesOnlyTheClaimedInput() {
        var admitted = true
        val directory = temporary.newFolder("revoked-staging")
        val unrelated = File(directory, "owner.apk").apply { writeBytes(byteArrayOf(9, 8)) }
        val source = object : File(temporary.root, "revoke-on-claim.apk") {
            override fun renameTo(destination: File): Boolean = super.renameTo(destination).also {
                admitted = false
            }
        }.apply { writeBytes(byteArrayOf(1, 2)) }
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"))
        val refusal = InstallOutcome.Retryable("Panel Assistant must be online with update policy")
        val staging = HelperInstallStaging()

        assertEquals(refusal, HelperInstallTransaction(daemon, staging = staging).install(source, directory) {
            if (admitted) null else refusal
        })
        assertEquals(listOf("INSTALLSTREAM2 2", "INSTALLSTREAM 2"), daemon.streamCalls.map { it.first })
        assertTrue(daemon.calls.isEmpty())
        assertFalse(source.exists())
        assertEquals(listOf(unrelated), directory.listFiles().orEmpty().toList())
        assertArrayEquals(byteArrayOf(9, 8), unrelated.readBytes())
    }

    @Test fun acceptedOrAmbiguousStreamIsNotReadmittedAfterRevocation() {
        listOf<Pair<DaemonStreamResult, InstallOutcome>>(
            DaemonStreamResult.Reply("OK") to InstallOutcome.Succeeded,
            DaemonStreamResult.Indeterminate to unknownFailure("install outcome unknown: streamed input released"),
        ).forEachIndexed { index, (streamResult, expected) ->
            var admitted = true
            val source = apk("accepted-$index.apk", byteArrayOf(1, 2))
            val directory = temporary.newFolder("accepted-staging-$index")
            val daemon = LongDaemon(DaemonLongResult.Reply("OK"), streamResult, onStream = { _, _, _ ->
                admitted = false
            })

            assertEquals(expected, HelperInstallTransaction(daemon).install(source, directory) {
                if (admitted) null else InstallOutcome.Retryable("PA disconnected")
            })
            assertFalse(admitted)
            assertFalse(source.exists())
            assertEquals(1, daemon.streamCalls.size)
            assertTrue(daemon.calls.isEmpty())
            assertTrue(directory.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun streamSuccessUsesOriginalInputAndNeverCreatesLegacyStaging() {
        val source = apk("stream.apk", byteArrayOf(0x50, 0x4b, 3, 4))
        val directory = temporary.newFolder("stream-staging")
        val daemon = LongDaemon(
            result = DaemonLongResult.Reply("ERR"),
            streamResult = DaemonStreamResult.Reply("OK"),
            onStream = { cmd, input, timeout ->
                assertEquals("INSTALLSTREAM2 4", cmd)
                assertEquals(source, input)
                assertArrayEquals(byteArrayOf(0x50, 0x4b, 3, 4), input.readBytes())
                assertEquals(180_000L, timeout)
            },
        )

        assertEquals(InstallOutcome.Succeeded, HelperInstallTransaction(daemon).install(source, directory))
        assertFalse(source.exists())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(daemon.calls.isEmpty())
    }

    @Test fun streamAdmissionAndStagingFailuresReleaseInput() {
        listOf<Pair<DaemonStreamResult, InstallOutcome>>(
            DaemonStreamResult.Reply("BUSY") to reportedFailure("daemon busy", "daemon_busy"),
            DaemonStreamResult.Reply("STREAMERR") to reportedFailure("daemon stream staging failed", "staging_failed"),
            DaemonStreamResult.NotSubmitted to helperUnreachable(),
        ).forEachIndexed { index, (streamResult, expected) ->
            val source = apk("stream-failed-$index.apk", byteArrayOf(index.toByte(), 7))
            val directory = temporary.newFolder("stream-failed-staging-$index")
            val daemon = LongDaemon(DaemonLongResult.Reply("OK"), streamResult = streamResult)

            assertEquals(expected, HelperInstallTransaction(daemon).install(source, directory))
            assertFalse(source.exists())
            assertTrue(directory.listFiles().orEmpty().isEmpty())
            assertTrue(daemon.calls.isEmpty())
        }
    }

    @Test fun terminalRepliesPreserveRetryabilityAndBoundedReasons() {
        val cases = listOf(
            "OK" to InstallOutcome.Succeeded,
            "BUSY" to reportedFailure("daemon busy", "daemon_busy"),
            "STREAMERR" to reportedFailure("daemon stream staging failed", "staging_failed"),
            "FAIL NO_SPACE" to reportedFailure("insufficient free storage on the panel", "no_space"),
            "FAIL STAGING_FAILED" to reportedFailure("the root helper could not stage the APK", "staging_failed"),
            "FAIL UPLOAD_FAILED" to reportedFailure("the APK upload to the root helper did not complete", "upload_failed"),
            "FAIL SIGNATURE_MISMATCH" to reportedFailure("Android rejected the APK signature", "signature_mismatch", rejected = true),
            "FAIL VERSION_DOWNGRADE" to reportedFailure("Android refused to install an older version", "version_downgrade"),
            "FAIL INVALID_APK" to reportedFailure("Android rejected the APK as invalid", "invalid_apk", rejected = true),
            "FAIL PM_FAILED" to reportedFailure("Android could not install the APK", "pm_failed"),
            "ERR" to reportedFailure("the root helper did not report why", "unknown_reply", mayHaveCommitted = true),
            "new reply" to reportedFailure("the root helper did not report why", "unknown_reply", mayHaveCommitted = true),
            "FAIL INVALID_APK extra" to reportedFailure("the root helper did not report why", "unknown_reply", mayHaveCommitted = true),
        )
        cases.forEachIndexed { index, (reply, expected) ->
            val source = apk("terminal-$index.apk", byteArrayOf(1, 2, 3))
            val directory = temporary.newFolder("terminal-staging-$index")
            val daemon = LongDaemon(DaemonLongResult.Reply("OK"), DaemonStreamResult.Reply(reply))

            assertEquals(reply, expected, HelperInstallTransaction(daemon).install(source, directory))
            assertFalse(source.exists())
            assertEquals(1, daemon.streamCalls.size)
            assertTrue(daemon.calls.isEmpty())
        }
    }

    @Test fun bothStreamProtocolsReportVerifierRefusalsBeforePackageManagerSubmission() {
        val cases = mapOf(
            "FAIL APK_REJECTED" to reportedFailure("the root helper rejected the APK identity or signature", "invalid_apk", rejected = true),
            "FAIL VERIFY_UNAVAILABLE" to reportedFailure("the root helper could not run APK verification", "staging_failed"),
        )
        for ((reply, expected) in cases) {
            for (verb in listOf("INSTALLSTREAM", "INSTALLSTREAMUPGRADE", "INSTALLSTREAM2", "INSTALLSTREAMUPGRADE2")) {
                val source = temporary.newFile().apply { writeBytes(byteArrayOf(1)) }
                lateinit var daemon: LongDaemon
                daemon = LongDaemon(DaemonLongResult.Reply("OK"), onStream = { cmd, _, _ ->
                    daemon.streamResult = if (cmd == "$verb 1") DaemonStreamResult.Reply(reply)
                        else DaemonStreamResult.Unsupported
                })
                val result = HelperInstallTransaction(daemon).install(
                    source, temporary.root, strictUpgrade = "UPGRADE" in verb, component = "apk",
                )
                assertEquals("$verb: $reply", expected, result)
                assertFalse(source.exists())
                assertEquals(if (verb.endsWith("2")) 1 else 2, daemon.streamCalls.size)
                assertTrue(daemon.calls.isEmpty())
            }
        }
    }

    @Test fun legacyTerminalErrRetainsUncertaintyWithoutPathnameFallback() {
        val bytes = byteArrayOf(0x50, 0x4b, 3, 4)
        val staging = temporary.newFolder("legacy-retry-staging")
        val sent = mutableListOf<ByteArray>()
        val responses = ArrayDeque(listOf("READY\nERR\n", "READY\nOK\n"))
        val daemon = object : Daemon by LongDaemon(DaemonLongResult.NotSubmitted) {
            override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult {
                val output = ByteArrayOutputStream()
                val reply = if (cmd.startsWith("INSTALLSTREAM2 ")) "ERR\n" else responses.removeFirst()
                val result = HelperSocketProtocol.sendFile(
                    command = cmd,
                    openSource = source::inputStream,
                    expectedBytes = source.length(),
                    input = ByteArrayInputStream(reply.toByteArray()),
                    output = output,
                    shutdownOutput = {},
                )
                sent += output.toByteArray()
                return result
            }

            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
                throw AssertionError("terminal ERR must not replay the install over the legacy pathname")
        }
        val transaction = HelperInstallTransaction(daemon)
        val first = apk("legacy-first.apk", bytes)
        val failure = transaction.install(first, staging)
        assertEquals(reportedFailure("the root helper did not report why", "unknown_reply", mayHaveCommitted = true), failure)
        assertFalse(first.exists())
        val second = apk("legacy-second.apk", bytes)
        assertEquals(InstallOutcome.Succeeded, transaction.install(second, staging))
        assertFalse(second.exists())
        assertTrue(staging.listFiles().orEmpty().isEmpty())
        assertEquals(4, sent.size)
        for (offset in listOf(0, 2)) {
            assertArrayEquals("INSTALLSTREAM2 4\n".toByteArray(), sent[offset])
            assertArrayEquals("INSTALLSTREAM 4\n".toByteArray() + bytes, sent[offset + 1])
        }
    }

    private fun reportedFailure(
        reason: String,
        code: String,
        rejected: Boolean = false,
        mayHaveCommitted: Boolean = false,
    ): InstallOutcome.Failure {
        val message = if (mayHaveCommitted) "install outcome unknown: $reason" else "install failed: $reason"
        val presentation = InstallPresentation(
            if (rejected) "install-durable-rejection" else "install-retryable-failure",
            mapOf("component" to "apk", "install_reason" to code),
        )
        return if (rejected) InstallOutcome.Rejected(message, presentation)
        else InstallOutcome.Retryable(message, presentation, mayHaveCommitted)
    }

    private fun unknownFailure(message: String) = InstallOutcome.Retryable(
        message,
        InstallPresentation("install-retryable-failure", mapOf("component" to "apk", "install_reason" to "unknown_reply")),
        mayHaveCommitted = true,
    )

    @Test fun indeterminateStreamReleasesSourceBecauseSocketClosureEndsConsumption() {
        val source = apk("stream-indeterminate.apk", byteArrayOf(1, 2, 3))
        val directory = temporary.newFolder("stream-indeterminate-staging")
        val daemon = LongDaemon(
            result = DaemonLongResult.Reply("OK"),
            streamResult = DaemonStreamResult.Indeterminate,
        )

        assertEquals(
            unknownFailure("install outcome unknown: streamed input released"),
            HelperInstallTransaction(daemon).install(source, directory),
        )
        assertFalse(source.exists())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(daemon.calls.isEmpty())
    }

    @Test fun terminalSuccessKeepsClaimedInputUntilReplyThenDeletesIt() {
        val source = apk("source.apk", byteArrayOf(1, 2, 3))
        val staging = temporary.newFolder("staging")
        val daemon = LongDaemon(DaemonLongResult.Reply("OK")) { cmd, timeout ->
            val owned = File(cmd.substringAfter("INSTALL "))
            assertFalse(source.exists())
            assertEquals(staging.canonicalFile, owned.parentFile?.canonicalFile)
            assertArrayEquals(byteArrayOf(1, 2, 3), owned.readBytes())
            assertEquals(180_000L, timeout)
        }

        assertEquals(InstallOutcome.Succeeded, HelperInstallTransaction(daemon).install(source, staging))
        assertTrue(staging.listFiles().orEmpty().isEmpty())
    }

    @Test fun terminalFailureAndDefiniteNonSubmissionReleaseStaging() {
        listOf<Pair<DaemonLongResult, InstallOutcome>>(
            DaemonLongResult.Reply("ERR") to reportedFailure("the root helper did not report why", "unknown_reply", mayHaveCommitted = true),
            DaemonLongResult.NotSubmitted to helperUnreachable(),
        ).forEachIndexed { index, (daemonResult, expected) ->
            val source = apk("failed-$index.apk", byteArrayOf(index.toByte(), 7))
            val staging = temporary.newFolder("failed-staging-$index")
            val daemon = LongDaemon(daemonResult)

            assertEquals(expected, HelperInstallTransaction(daemon).install(source, staging))
            assertFalse(source.exists())
            assertTrue(staging.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun indeterminateSubmissionRetainsUniqueImmutableInput() {
        val staging = temporary.newFolder("retained-staging")
        val firstSource = apk("first.apk", byteArrayOf(1, 1, 1))
        val daemon = LongDaemon(DaemonLongResult.Indeterminate)
        val transaction = HelperInstallTransaction(daemon)

        assertEquals(
            unknownFailure("install outcome unknown: helper staging retained for safety"),
            transaction.install(firstSource, staging),
        )
        val retained = staging.listFiles().orEmpty().single()
        val retainedBytes = retained.readBytes()

        daemon.result = DaemonLongResult.NotSubmitted
        val secondSource = apk("second.apk", byteArrayOf(2, 2, 2))
        assertEquals(helperUnreachable(), transaction.install(secondSource, staging))
        val secondPath = daemon.calls.last().first.substringAfter("INSTALL ")

        assertNotEquals(retained.absolutePath, secondPath)
        assertTrue(retained.exists())
        assertArrayEquals(retainedBytes, retained.readBytes())
        assertEquals(listOf(retained), staging.listFiles().orEmpty().toList())
    }

    @Test fun customTimeoutIsPassedToLongCall() {
        val source = apk("timeout.apk", byteArrayOf(9))
        val staging = temporary.newFolder("timeout-staging")
        val daemon = LongDaemon(DaemonLongResult.NotSubmitted)

        HelperInstallTransaction(daemon, timeoutMs = 42_000L).install(source, staging)

        assertEquals(42_000L, daemon.calls.single().second)
    }

    @Test fun stagingFailureDeletesUnclaimedInputWithoutSubmitting() {
        val source = apk("unstageable.apk", byteArrayOf(4, 5))
        val notDirectory = temporary.newFile("not-a-directory")
        val daemon = LongDaemon(DaemonLongResult.Reply("OK"))

        assertEquals(
            InstallOutcome.Retryable("install failed: could not claim helper staging"),
            HelperInstallTransaction(daemon).install(source, notDirectory),
        )
        assertFalse(source.exists())
        assertTrue(daemon.calls.isEmpty())
    }

    @Test fun reconciliationCannotSelectAnInputOwnedByThisProcess() {
        val source = apk("active.apk", byteArrayOf(1, 2, 3))
        val directory = temporary.newFolder("active-staging")
        val staging = HelperInstallStaging()
        lateinit var daemon: LongDaemon
        daemon = LongDaemon(DaemonLongResult.Reply("OK"), onCall = { _, _ ->
            val result = HelperInstallReconciler(daemon, staging).reconcile(directory)
            assertTrue(result.complete)
            assertTrue(daemon.shortCalls.isEmpty())
        })

        assertEquals(InstallOutcome.Succeeded, HelperInstallTransaction(daemon, staging = staging).install(source, directory))
    }

    @Test fun indeterminateInputIsRemovedOnlyAfterHelperAuthorisesLockedCleanup() {
        val source = apk("indeterminate.apk", byteArrayOf(4, 5, 6))
        val directory = temporary.newFolder("reconcile-staging")
        val staging = HelperInstallStaging()
        val daemon = LongDaemon(
            result = DaemonLongResult.Indeterminate,
            onSend = { cmd ->
                assertTrue(cmd.startsWith("INSTALLGC "))
                assertTrue(File(cmd.substringAfter("INSTALLGC ")).exists())
                "OK"
            },
        )

        assertEquals(
            unknownFailure("install outcome unknown: helper staging retained for safety"),
            HelperInstallTransaction(daemon, staging = staging).install(source, directory),
        )
        assertEquals(1, directory.listFiles().orEmpty().size)

        val result = HelperInstallReconciler(daemon, staging).reconcile(directory)

        assertEquals(1, result.removed)
        assertEquals(0, result.remaining)
        assertTrue(result.complete)
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun busyFailedOrUnreachableCleanupRetainsInputForRetry() {
        listOf("BUSY", "ERR", null).forEachIndexed { index, reply ->
            val source = apk("retained-$index.apk", byteArrayOf(index.toByte(), 9))
            val directory = temporary.newFolder("retained-reconcile-$index")
            val staging = HelperInstallStaging()
            val daemon = LongDaemon(DaemonLongResult.Indeterminate, onSend = { reply })
            HelperInstallTransaction(daemon, staging = staging).install(source, directory)

            val result = HelperInstallReconciler(daemon, staging).reconcile(directory)

            assertEquals(0, result.removed)
            assertEquals(1, result.remaining)
            assertFalse(result.complete)
            assertTrue(directory.listFiles().orEmpty().single().exists())
        }
    }

    @Test fun reconciliationIgnoresFilesOutsideItsOwnedNamePattern() {
        val directory = temporary.newFolder("unrelated-staging")
        File(directory, "user-upload.apk").writeBytes(byteArrayOf(7))
        File(directory, "${HelperInstallTransaction.STAGING_PREFIX}partial.tmp").writeBytes(byteArrayOf(8))
        val daemon = LongDaemon(DaemonLongResult.NotSubmitted)

        val result = HelperInstallReconciler(daemon, HelperInstallStaging()).reconcile(directory)

        assertTrue(result.complete)
        assertTrue(daemon.shortCalls.isEmpty())
        assertEquals(2, directory.listFiles().orEmpty().size)
    }
}
