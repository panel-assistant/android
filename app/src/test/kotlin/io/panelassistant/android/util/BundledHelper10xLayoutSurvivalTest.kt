package io.panelassistant.android.util

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.BundledHelperShellFixtures.emptyStatus
import io.panelassistant.android.util.BundledHelperShellFixtures.fakeHelper
import io.panelassistant.android.util.BundledHelperShellFixtures.nowSeconds
import io.panelassistant.android.util.BundledHelperShellFixtures.preCanonicalSystemRegistration
import io.panelassistant.android.util.BundledHelperShellFixtures.runCommandWithInput
import io.panelassistant.android.util.BundledHelperShellFixtures.runTakeoverCommand
import io.panelassistant.android.util.BundledHelperShellFixtures.setMode
import io.panelassistant.android.util.BundledHelperShellFixtures.sha256
import io.panelassistant.android.util.BundledHelperShellFixtures.staleJournal
import io.panelassistant.android.util.BundledHelperShellFixtures.writeExecutable
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Pins every pre-1.0 root-helper layout that a stable 1.0.x panel can still carry on disk when 1.1
 * starts, updates, or reboots, and confirms that unsupported pre-1.0 helpers are left untouched.
 */
class BundledHelper10xLayoutSurvivalTest {
    @get:Rule val temporary = TemporaryFolder()

    private val old09xBuild = "b".repeat(64)
    private val build1011 = "c".repeat(64)
    private val build110 = "d".repeat(64)

    private data class LegacyLayoutFixture(
        val name: String,
        val topology: String,
        val binaryRelativePath: String,
        val registrationRelativePath: String,
        val registrationMode: Int,
        val registrationBytes: String,
        val expectedRegistrationSha: String,
    )

    private val survivingLegacyLayouts = listOf(
        LegacyLayoutFixture(
            name = "0.9.4 standalone /system/bin",
            topology = "system",
            binaryRelativePath = "system/bin/hapaneld-helper",
            registrationRelativePath = "system/etc/init/hapaneld-helper.rc",
            registrationMode = 644,
            registrationBytes = STANDALONE_SYSTEM_RC,
            expectedRegistrationSha = "b42a66ff435a830390c7f04e66ffa252e3bf4027e68c72a29002df4886f8d4f4",
        ),
        LegacyLayoutFixture(
            name = "0.9.4 provisioned /system/bin",
            topology = "system",
            binaryRelativePath = "system/bin/hapaneld-helper",
            registrationRelativePath = "system/etc/init/hapaneld-helper.rc",
            registrationMode = 644,
            registrationBytes = preCanonicalSystemRegistration,
            expectedRegistrationSha = "9b430712c493df177a19e5e893df445f6c2e951fc30ea140dcdbcdb7987de659",
        ),
        LegacyLayoutFixture(
            name = "0.9.4-0.9.6 systemless /data/adb",
            topology = "systemless",
            binaryRelativePath = "data/adb/hapaneld/hapaneld-helper",
            registrationRelativePath = "data/adb/service.d/hapaneld-helper.sh",
            registrationMode = 755,
            registrationBytes = SYSTEMLESS_SERVICE_SH,
            expectedRegistrationSha = "60ff22aa9b38483cbffd95a653d804d0d9abf682e1b952e8b4519d5c0f3f9493",
        ),
        LegacyLayoutFixture(
            name = "0.9.5-0.9.6 hybrid /data/adb + /vendor",
            topology = "hybrid",
            binaryRelativePath = "data/adb/hapaneld/hapaneld-helper",
            registrationRelativePath = "vendor/etc/init/hapaneld-helper.rc",
            registrationMode = 644,
            registrationBytes = HYBRID_VENDOR_RC,
            expectedRegistrationSha = "cf146dd5320fcb017514def6295fdb0c473e150a478d5c2219af2e3f03826ed1",
        ),
    )

    @Test fun `every 0_9_4 to 0_9_6 layout that survived 1_0_x updates to 1_1 and resumes after reboot`() {
        for (layout in survivingLegacyLayouts) {
            assertEquals(layout.name, layout.expectedRegistrationSha, sha256(layout.registrationBytes))
            val root = scratchDirectory("helper-10x-survival-${layout.topology}-").toFile()
            try {
                val dataLocal = File(root, "data/local").apply { mkdirs() }
                File(root, "dev").mkdirs()
                val oldBin = File(root, layout.binaryRelativePath).apply { parentFile!!.mkdirs() }
                val registration = File(root, layout.registrationRelativePath).apply { parentFile!!.mkdirs() }
                val incumbentReady = File(dataLocal, ".incumbent-serving").apply { writeText("ready\n") }
                val oldBytes = fakeHelper(old09xBuild, candidate = false, starts = true, incumbentReadyMarker = incumbentReady)
                val helper1011Bytes = fakeHelper(build1011, candidate = true, starts = true)
                val helper110Bytes = fakeHelper(build110, candidate = true, starts = true)
                writeExecutable(oldBin, oldBytes, 755)
                writeExecutable(registration, layout.registrationBytes, layout.registrationMode)
                if (layout.topology != "systemless") {
                    File(root, "system/bin").mkdirs()
                    writeExecutable(
                        File(root, "system/bin/stop"),
                        "#!/bin/sh\n[ \"${'$'}1\" = hapaneld_helper ] || exit 2\nrm -f '${incumbentReady.absolutePath}'\n",
                        755,
                    )
                    writeExecutable(
                        File(root, "system/bin/start"),
                        "#!/bin/sh\n[ \"${'$'}1\" = hapaneld_helper ] || exit 2\n'${oldBin.absolutePath}' >/dev/null 2>&1\n",
                        755,
                    )
                }

                // 1.0.11 initial takeover leaves the 0.9.x binary and boot registration untouched.
                val stage = File(dataLocal, ".hapaneld-helper.new")
                val live = File(dataLocal, "hapaneld-helper")
                writeExecutable(stage, helper1011Bytes, 700)
                assertEquals(
                    "${layout.name}: 1.0.11 takeover failed",
                    0,
                    runTakeoverCommand(
                        bundledLegacyHelperTakeoverCommand(
                            sha256(helper1011Bytes), build1011, old09xBuild,
                            filesystemRoot = root.absolutePath, polls = 1,
                        ),
                    ),
                )
                val recordFile = File(dataLocal, ".hapaneld-helper.legacy-takeover")
                val record1011 = requireNotNull(parseBundledLegacyTakeoverRecord(recordFile.readText()))
                assertEquals(layout.name, layout.topology, record1011.topology)
                assertEquals(layout.name, build1011, record1011.stagedBuildId)

                // Hot update from 1.0.11 to 1.1: stages with retained record, swaps live bytes, rebinds record.
                val identity1011 = GuardDbMaintenanceProtocol.SelfIdentity(
                    bytes = helper1011Bytes.toByteArray().size.toLong(),
                    sha256 = sha256(helper1011Bytes),
                    buildId = build1011,
                )
                assertEquals(
                    layout.name,
                    BundledLegacyPriorRecordDisposition.KEEP,
                    bundledLegacyPriorRecordDisposition(build110, record1011, identity1011),
                )
                val stageResult = runCommandWithInput(
                    bundledHelperStageCommand(
                        sha256(helper110Bytes),
                        filesystemRoot = root.absolutePath,
                        retainedRecord = record1011,
                    ),
                    helper110Bytes,
                )
                assertEquals(layout.name, 0, stageResult.exitCode)
                assertTrue(layout.name, bundledHelperStaged(stageResult.output))
                // Guard retirement swaps staged 1.1 bytes into /data/local/hapaneld-helper.
                assertTrue(stage.renameTo(live))
                setMode(live, 700)
                val rebound = record1011.copy(
                    stagedBuildId = build110,
                    candidateSha256 = sha256(helper110Bytes),
                    candidateBytes = helper110Bytes.toByteArray().size.toLong(),
                )
                assertEquals(
                    "${layout.name}: 1.1 rebind failed",
                    0,
                    runTakeoverCommand(
                        bundledLegacyTakeoverRecordCleanupCommand(
                            record1011.recordSha256,
                            record1011.recordBytes,
                            filesystemRoot = root.absolutePath,
                            preserveIfOldAuthorityExact = rebound,
                        ),
                    ),
                )
                val record110 = requireNotNull(parseBundledLegacyTakeoverRecord(recordFile.readText()))
                assertEquals(layout.name, build110, record110.stagedBuildId)

                // Reboot restarts the untouched 0.9.x boot helper; 1.1 resumes its /data/local helper.
                incumbentReady.writeText("ready\n")
                assertEquals(
                    "${layout.name}: 1.1 post-reboot resume failed",
                    0,
                    runTakeoverCommand(
                        bundledLegacyHelperResumeCommand(
                            record110.candidateSha256,
                            record110.stagedBuildId,
                            record110.incumbentBuildId,
                            filesystemRoot = root.absolutePath,
                            polls = 1,
                        ),
                    ),
                )
                assertEquals(layout.name, helper110Bytes, live.readText())
                assertEquals(layout.name, oldBytes, oldBin.readText())
                assertEquals(layout.name, layout.registrationBytes, registration.readText())
                assertFalse(layout.name, File(root, "dev/.hapaneld-helper-transaction.lock").exists())
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test fun `0_9_7 to 0_9_11 leftover system rc survives reboot into 1_1 fresh install and stops init retry`() {
        assertEquals(PROVISIONED_DATA_LOCAL_REGISTRATION_SHA256, sha256(PROVISIONED_DATA_LOCAL_RC))
        val root = scratchDirectory("helper-10x-survival-fresh-").toFile()
        try {
            val dataLocal = File(root, "data/local").apply { mkdirs() }
            File(root, "dev").mkdirs()
            File(dataLocal, ".hapaneld-guard-db").mkdirs()
            File(dataLocal, ".hapaneld-guard-db/.owner.lock").createNewFile()
            val registration = File(root, "system/etc/init/hapaneld-helper.rc").apply { parentFile!!.mkdirs() }
            writeExecutable(registration, PROVISIONED_DATA_LOCAL_RC, 644)
            val stale = staleJournal(root, "system/bin/.hapaneld-helper-upgrade")
            val live = File(dataLocal, "hapaneld-helper")
            writeExecutable(live, fakeHelper(build1011, candidate = true, starts = true), 700)
            val stopCalls = File(root, "stop-calls")
            File(root, "system/bin").mkdirs()
            writeExecutable(
                File(root, "system/bin/stop"),
                "#!/bin/sh\nprintf '%s\\n' \"${'$'}*\" >> '${stopCalls.absolutePath}'\n",
                755,
            )

            val helper110Bytes = fakeHelper(build110, candidate = true, starts = true)
            val appInstalledAt = nowSeconds()
            val staged = runCommandWithInput(
                bundledHelperStageCommand(
                    sha256(helper110Bytes),
                    filesystemRoot = root.absolutePath,
                    appInstalledAtEpochSeconds = appInstalledAt,
                ),
                helper110Bytes,
            )
            assertEquals(0, staged.exitCode)
            assertTrue(bundledHelperStaged(staged.output))

            assertEquals(
                0,
                runTakeoverCommand(
                    bundledFreshHelperInstallCommand(
                        sha256(helper110Bytes),
                        build110,
                        filesystemRoot = root.absolutePath,
                        polls = 1,
                        appInstalledAtEpochSeconds = appInstalledAt,
                    ),
                ),
            )
            assertEquals(helper110Bytes, live.readText())
            assertEquals(PROVISIONED_DATA_LOCAL_RC, registration.readText())
            assertTrue(stale.isFile)
            assertEquals(listOf("hapaneld_helper"), stopCalls.readLines())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `0_9_8 to 1_0_0_rc1 proto 3 helper is deferred on direct su and keeps working for installs`() {
        var staged = false
        val admission = GuardedRetireAdmission(
            capability = { GuardDbMaintenanceProtocol.parseAppRetireCapability("ERR ARGS retire") },
            releasedLeavesAdbAsIs = {
                releasedRetirementLeavesAdbAsIs(
                    HelperIdentityStatus.Compatible(HelperIdentity("1.3.0", 1, 3)),
                ) { true }
            },
            stage = { staged = true; true },
        )
        assertEquals(BundledHelperReplacementSettlement.DEFERRED_LEGACY, admission())
        assertFalse("proto 3 helper must not be staged for released hot retirement", staged)

        val commands = mutableListOf<String>()
        val proto3Daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String? = null
            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult =
                error("path-based INSTALL must not run for proto 3")
            override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult {
                commands += cmd
                return if (cmd.startsWith("INSTALLSTREAM ")) DaemonStreamResult.Reply("OK")
                else DaemonStreamResult.Unsupported
            }
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val apk = temporary.newFile("update.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val outcome = HelperInstallTransaction(proto3Daemon).install(
            apk,
            temporary.newFolder("staging"),
            replacingSelf = true,
            beforeSubmit = { null },
        )
        assertEquals(InstallOutcome.Succeeded, outcome)
        assertEquals(
            listOf("INSTALLSTREAMUPGRADE2 4", "INSTALLSTREAMUPGRADE 4", "INSTALLSTREAM 4"),
            commands,
        )
        assertFalse(apk.exists())
    }

    @Test fun `pre_0_9_4 without buildid and running 0_9_7 with guardstatus are refused untouched`() {
        data class Case(val name: String, val buildReply: String, val statusReply: String)
        val cases = listOf(
            Case("pre-0.9.4 no BUILDID", "ERR\n", "ERR\n"),
            Case("running 0.9.7 old-id Guard helper", "BUILDID $old09xBuild\n", "$emptyStatus\n"),
        )
        for (case in cases) {
            val root = scratchDirectory("helper-unsupported-probe-").toFile()
            try {
                val local = File(root, "data/local").apply {
                    mkdirs()
                    Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwxr-x--x"))
                }
                val asset = File(root, "asset").apply {
                    writeText(
                        """
                        #!/bin/sh
                        [ "${'$'}#" = 2 ] && [ "${'$'}1" = --request ] || exit 9
                        case "${'$'}2" in
                          BUILDID) printf '%s' '${case.buildReply}' ;;
                          GUARDSTATUS) printf '%s' '${case.statusReply}' ;;
                          *) exit 9 ;;
                        esac
                        """.trimIndent() + "\n",
                    )
                }
                val recovery = File(local, ".hapaneld-helper.recovery-${sha256(asset)}").apply {
                    writeBytes(asset.readBytes())
                    Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwx------"))
                }
                val probe = probeBundledLegacyHelper(
                    asset, sha256(asset), build110, root.absolutePath,
                ) { command, _ ->
                    val res = runCommandWithInput(command, "")
                    res.output.takeIf { res.exitCode == 0 }
                }
                assertEquals(case.name, BundledHelperLegacyProbe.Refused, probe)
                assertNull(
                    case.name,
                    bundledHelperReplacementProbe(GuardDbMaintenanceClient.StatusProbe.Unreachable) { probe },
                )
                assertFalse(case.name, File(local, "hapaneld-helper").exists())
                assertFalse(case.name, File(local, ".hapaneld-helper.legacy-takeover").exists())
                assertEquals(case.name, asset.readText(), recovery.readText())
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test fun `unreleased dev supervise registrations on old paths are refused without touching disk`() {
        val unreleasedLayouts = listOf(
            LegacyLayoutFixture(
                name = "dev supervised /system/bin",
                topology = "system",
                binaryRelativePath = "system/bin/hapaneld-helper",
                registrationRelativePath = "system/etc/init/hapaneld-helper.rc",
                registrationMode = 644,
                registrationBytes = DEV_SUPERVISED_SYSTEM_RC,
                expectedRegistrationSha = "1ec2c7baef1b3961f3d8a4c20222fe63c358896238022f4d87bbb5b8b51bdf8e",
            ),
            LegacyLayoutFixture(
                name = "dev supervised /data/adb service.d",
                topology = "systemless",
                binaryRelativePath = "data/adb/hapaneld/hapaneld-helper",
                registrationRelativePath = "data/adb/service.d/hapaneld-helper.sh",
                registrationMode = 755,
                registrationBytes = DEV_SUPERVISED_SERVICE_SH,
                expectedRegistrationSha = "cc3eb30416693865345eb241493efaf846c803b9c7370883d0e7eed8101d1411",
            ),
            LegacyLayoutFixture(
                name = "dev supervised /vendor hybrid",
                topology = "hybrid",
                binaryRelativePath = "data/adb/hapaneld/hapaneld-helper",
                registrationRelativePath = "vendor/etc/init/hapaneld-helper.rc",
                registrationMode = 644,
                registrationBytes = DEV_SUPERVISED_HYBRID_RC,
                expectedRegistrationSha = "0bdc270e81edee3af5150dd6fe599cb5f3dd0571a7df5214be13ccbbbca33eba",
            ),
        )
        for (layout in unreleasedLayouts) {
            assertEquals(layout.name, layout.expectedRegistrationSha, sha256(layout.registrationBytes))
            val root = scratchDirectory("helper-dev-supervise-refused-").toFile()
            try {
                val dataLocal = File(root, "data/local").apply { mkdirs() }
                File(root, "dev").mkdirs()
                val oldBin = File(root, layout.binaryRelativePath).apply { parentFile!!.mkdirs() }
                val registration = File(root, layout.registrationRelativePath).apply { parentFile!!.mkdirs() }
                val incumbentReady = File(dataLocal, ".incumbent-serving").apply { writeText("ready\n") }
                val oldBytes = fakeHelper(old09xBuild, candidate = false, starts = true, incumbentReadyMarker = incumbentReady)
                val helper110Bytes = fakeHelper(build110, candidate = true, starts = true)
                writeExecutable(oldBin, oldBytes, 755)
                writeExecutable(registration, layout.registrationBytes, layout.registrationMode)
                val stage = File(dataLocal, ".hapaneld-helper.new")
                writeExecutable(stage, helper110Bytes, 700)
                if (layout.topology != "systemless") {
                    File(root, "system/bin").mkdirs()
                    writeExecutable(
                        File(root, "system/bin/stop"),
                        "#!/bin/sh\necho stopped > '${File(root, "stopped").absolutePath}'\n",
                        755,
                    )
                }

                val exit = runTakeoverCommand(
                    bundledLegacyHelperTakeoverCommand(
                        sha256(helper110Bytes), build110, old09xBuild,
                        filesystemRoot = root.absolutePath, polls = 1,
                    ),
                )
                assertEquals("${layout.name}: must be refused", 1, exit)
                assertEquals(layout.name, oldBytes, oldBin.readText())
                assertEquals(layout.name, layout.registrationBytes, registration.readText())
                assertEquals(layout.name, helper110Bytes, stage.readText())
                assertFalse(layout.name, File(dataLocal, "hapaneld-helper").exists())
                assertFalse(layout.name, File(dataLocal, ".hapaneld-helper.legacy-takeover").exists())
                assertFalse(layout.name, File(root, "stopped").exists())
                assertFalse(layout.name, File(root, "dev/.hapaneld-helper-transaction.lock").exists())
            } finally {
                root.deleteRecursively()
            }
        }
    }

    companion object {
        private val DEV_SUPERVISED_SYSTEM_RC = """
            service hapaneld_helper /system/bin/hapaneld-helper --supervise
                class main
                user root
                group root
                seclabel u:r:su:s0
        """.trimIndent() + "\n"

        private val DEV_SUPERVISED_SERVICE_SH = """
            #!/system/bin/sh
            while [ "${'$'}(getprop sys.boot_completed)" != "1" ]; do sleep 3; done
            /system/bin/stop hapaneld_helper 2>/dev/null
            /system/bin/stop hapaneld_ledd 2>/dev/null
            /system/bin/pkill -x hapaneld-helper 2>/dev/null
            /system/bin/pkill -x hapaneld-ledd 2>/dev/null
            /data/adb/hapaneld/hapaneld-helper --supervise >/dev/null 2>&1 &
        """.trimIndent() + "\n"

        private val DEV_SUPERVISED_HYBRID_RC = """
            service hapaneld_helper /data/adb/hapaneld/hapaneld-helper --supervise
                class main
                user root
                group root
                seclabel u:r:su:s0
        """.trimIndent() + "\n"

        private val STANDALONE_SYSTEM_RC = """
            # ha-paneld root helper — boot-persistent control daemon (LED, screen backlight, buttons, sysctls).
            #
            # Installed to /system/etc/init/hapaneld-helper.rc (auto-imported by init at boot). Runs in the `su`
            # domain so it can write the root-only sysfs nodes (sysfs_lights, backlight bl_power) on a
            # userdebug panel — the same domain a manual `su 0 shell uses. `class main` auto-starts it during
            # boot. See helper/install-daemon.sh and helper/README.md.
            #
            # DO NOT add `critical` — it causes a reboot-loop if the daemon crashes at boot (7-second cycle,
            # recovery-mode only). Without it, Android init's built-in backoff disables the service after
            # 4 rapid crashes rather than rebooting, which is the safe behaviour we want.
            service hapaneld_helper /system/bin/hapaneld-helper
                class main
                user root
                group root
                seclabel u:r:su:s0
        """.trimIndent() + "\n"

        private val SYSTEMLESS_SERVICE_SH = """
            #!/system/bin/sh
            while [ "${'$'}(getprop sys.boot_completed)" != "1" ]; do sleep 3; done
            /system/bin/stop hapaneld_helper 2>/dev/null
            /system/bin/stop hapaneld_ledd 2>/dev/null
            /system/bin/pkill -x hapaneld-helper 2>/dev/null
            /system/bin/pkill -x hapaneld-ledd 2>/dev/null
            /data/adb/hapaneld/hapaneld-helper >/dev/null 2>&1 &
        """.trimIndent() + "\n"

        private val HYBRID_VENDOR_RC = """
            service hapaneld_helper /data/adb/hapaneld/hapaneld-helper
                class main
                user root
                group root
                seclabel u:r:su:s0
        """.trimIndent() + "\n"

        private val PROVISIONED_DATA_LOCAL_RC = """
            service hapaneld_helper /data/local/hapaneld-helper --supervise
                class main
                user root
                group root
                seclabel u:r:su:s0
        """.trimIndent() + "\n"
    }
}
