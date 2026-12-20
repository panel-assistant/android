package io.panelassistant.android.util

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.io.IOException
import java.net.SocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class HelperStreamInstallContractTest {
    @Test(timeout = 120_000)
    fun ordinaryInstallUsesNativeStreamContract() = checkInstall(strictUpgrade = false, verb = "INSTALLSTREAM2")

    @Test(timeout = 120_000)
    fun strictUpgradeUsesNativeUpgradeStreamContract() = checkInstall(strictUpgrade = true, verb = "INSTALLSTREAMUPGRADE2")

    @Test(timeout = 120_000)
    fun nativePackageManagerStorageFailureAllowsTheSameApkToBeRetried() = checkInstall(
        strictUpgrade = false,
        verb = "INSTALLSTREAM2",
        pmFirstFailure = "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]\n",
    )

    @Test(timeout = 120_000)
    fun nativeMidUploadStorageFailureIsDefiniteAndAllowsAnExplicitRetry() = checkInstall(
        strictUpgrade = false,
        verb = "INSTALLSTREAM2",
        pmFirstFailure = "Failure [INSTALL_FAILED_VERSION_DOWNGRADE]\n",
        stageFirstFailureAfter = 4096,
    )

    private fun checkInstall(
        strictUpgrade: Boolean,
        verb: String,
        pmFirstFailure: String? = null,
        stageFirstFailureAfter: Int? = null,
    ) {
        val executable = System.getProperty("hapaneld.helper.socketTestServer")
        assumeTrue("native socket contract requires a Linux host", executable != null)
        assertTrue(File(requireNotNull(executable)).isFile, "native socket server was not built")
        // The native stream receiver has one staging path shared with other socket fixtures.
        val lockPath = Path.of("/tmp/hapaneld-helper-socket-composition.lock")
        FileChannel.open(
            lockPath,
            StandardOpenOption.CREATE, StandardOpenOption.WRITE,
        ).use { lockChannel ->
            lockChannel.lock().use {
                runCatching { Files.setPosixFilePermissions(lockPath, PosixFilePermissions.fromString("rw-rw-rw-")) }
                val root = scratchDirectory("helper-stream-contract-")
                val socket = Path.of(System.getProperty("java.io.tmpdir"), "helper-stream-${UUID.randomUUID()}.sock")
                val nativeStage = Path.of("/tmp/.hapaneld-helper-test/hapaneld-install.apk")
                var server: Process? = null
                try {
                    server = ProcessBuilder(executable, socket.toString(), root.toString())
                        .apply {
                            pmFirstFailure?.let { environment()["HAPANELD_TEST_PM_FIRST_FAILURE"] = it }
                            stageFirstFailureAfter?.let {
                                environment()["HAPANELD_TEST_STREAM_STAGE_ENOSPC_AFTER"] = it.toString()
                            }
                        }
                        .redirectErrorStream(true).start()
                    assertEquals("READY", server.inputStream.bufferedReader().readLine())
                    // The inert upload exceeds the host client's send buffer so the failure occurs during upload.
                    val payload = if (stageFirstFailureAfter != null) ByteArray(2 * 1024 * 1024)
                    else byteArrayOf(0x50, 0x4b, 0, 4, 0x7f)
                    val source = root.resolve("input.apk").toFile()
                    val staging = root.resolve("caller-staging").toFile().apply { mkdir() }
                    val daemon = StreamDaemon(socket, expectFirstUploadDrain = stageFirstFailureAfter != null)
                    val install = HelperInstallTransaction(daemon)
                    val expectedCommands = mutableListOf<String>()
                    fun submit(expected: InstallOutcome) {
                        source.writeBytes(payload)
                        expectedCommands += "$verb ${source.length()}"
                        val outcome = install.install(
                            source, staging, strictUpgrade = strictUpgrade, retainSource = strictUpgrade,
                        )
                        assertEquals(expectedCommands, daemon.streamCommands)
                        assertEquals(emptyList(), daemon.legacyCommands, "stream submission must not use pathname fallback")
                        if (strictUpgrade) {
                            assertTrue(source.readBytes().contentEquals(payload), "upgrade caller still owns the staged APK")
                        } else {
                            assertFalse(source.exists(), "terminal stream reply releases installer-owned input")
                        }
                        assertEquals(emptyList(), staging.listFiles()?.toList())
                        assertFalse(Files.exists(nativeStage), "terminal stream reply releases native staging")
                        assertEquals(expected, outcome)
                    }

                    if (stageFirstFailureAfter != null) {
                        submit(InstallOutcome.Retryable(
                            "install failed: insufficient free storage on the panel",
                            InstallPresentation("install-retryable-failure", mapOf("component" to "apk", "install_reason" to "no_space")),
                            mayHaveCommitted = false,
                        ))
                        // The first Package Manager failure is still available to the explicit retry.
                        submit(InstallOutcome.Retryable(
                            "install failed: Android refused to install an older version",
                            InstallPresentation("install-retryable-failure", mapOf("component" to "apk", "install_reason" to "version_downgrade")),
                        ))
                    } else if (pmFirstFailure != null) {
                        submit(InstallOutcome.Retryable(
                            "install failed: insufficient free storage on the panel",
                            InstallPresentation("install-retryable-failure", mapOf("component" to "apk", "install_reason" to "no_space")),
                        ))
                    }
                    submit(InstallOutcome.Succeeded)
                } finally {
                    server?.let {
                        it.destroy()
                        if (!it.waitFor(5, TimeUnit.SECONDS)) it.destroyForcibly().waitFor()
                    }
                    Files.deleteIfExists(socket)
                    Files.deleteIfExists(nativeStage)
                    root.toFile().deleteRecursively()
                }
            }
        }
    }

    private class StreamDaemon(
        private val socket: Path,
        private val expectFirstUploadDrain: Boolean,
    ) : Daemon {
        val streamCommands = mutableListOf<String>()
        val legacyCommands = mutableListOf<String>()

        override fun available(): Boolean = error("not used by install transaction")
        override fun send(cmd: String): String? = withConnection { channel ->
            HelperSocketProtocol.sendLine(cmd, Channels.newInputStream(channel), Channels.newOutputStream(channel))
        }
        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
            legacyCommands += cmd
            return send(cmd)?.let(DaemonLongResult::Reply) ?: DaemonLongResult.Indeterminate
        }
        override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult {
            streamCommands += cmd
            return withConnection { channel ->
                channel.setOption(StandardSocketOptions.SO_SNDBUF, 32 * 1024)
                StreamDeadline(timeoutMs.coerceAtMost(5_000)) { channel.close() }.use {
                    try {
                        HelperSocketProtocol.sendFile(
                            command = cmd,
                            openSource = source::inputStream,
                            expectedBytes = source.length(),
                            input = Channels.newInputStream(channel),
                            output = Channels.newOutputStream(channel),
                            shutdownOutput = {
                                if (expectFirstUploadDrain && streamCommands.size == 1) {
                                    // More than a send buffer was written after the fault. The helper
                                    // must still be waiting for the upload's terminating half-close.
                                    channel.configureBlocking(false)
                                    try {
                                        assertEquals(
                                            0,
                                            channel.read(ByteBuffer.allocate(1)),
                                            "terminal reply must wait for upload EOF",
                                        )
                                    } finally {
                                        channel.configureBlocking(true)
                                    }
                                }
                                channel.shutdownOutput()
                            },
                        )
                    } catch (_: IOException) {
                        DaemonStreamResult.Indeterminate
                    }
                }
            }
        }
        override fun sendBytes(cmd: String): ByteArray? = error("not used by install transaction")

        private fun <T> withConnection(block: (SocketChannel) -> T): T {
            val address = Class.forName("java.net.UnixDomainSocketAddress")
                .getMethod("of", Path::class.java).invoke(null, socket) as SocketAddress
            return SocketChannel.open(address).use(block)
        }
    }
}
