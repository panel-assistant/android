package io.panelassistant.android.util

import io.panelassistant.android.util.BundledHelperShellFixtures.fakeHelper
import io.panelassistant.android.util.BundledHelperShellFixtures.incumbentBuild
import io.panelassistant.android.util.BundledHelperShellFixtures.nowSeconds
import io.panelassistant.android.util.BundledHelperShellFixtures.runCommandWithInput
import io.panelassistant.android.util.BundledHelperShellFixtures.runTakeoverCommand
import io.panelassistant.android.util.BundledHelperShellFixtures.setMode
import io.panelassistant.android.util.BundledHelperShellFixtures.sha256
import io.panelassistant.android.util.BundledHelperShellFixtures.staleJournal
import io.panelassistant.android.util.BundledHelperShellFixtures.stagedBuild
import io.panelassistant.android.util.BundledHelperShellFixtures.withFreshFiles
import io.panelassistant.android.util.BundledHelperShellFixtures.writeExecutable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A panel whose helper socket does not answer gets the bundled helper, unless another authority could run. */
class BundledHelperFreshInstallTest {
    @Test fun `no helper socket is a fresh install and not maintenance owning recovery`() {
        // Issue #182: a fresh install has no helper to answer GUARDSTATUS. That used to read as
        // "maintenance owns recovery", so no panel installed by Panel Assistant ever got a helper.
        assertEquals(
            BundledHelperReplacementMode.FRESH_INSTALL,
            bundledHelperReplacementMode(GuardDbMaintenanceClient.StatusProbe.Unreachable),
        )
    }

    @Test fun `fresh install publishes and supervises the bundled helper and repeats after a reboot`() {
        withFreshFiles { fixture ->
            val command = bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )
            assertEquals(0, runTakeoverCommand(command))
            assertEquals(fixture.candidateBytes, fixture.live.readText())
            assertFalse(fixture.stage.exists())
            assertFalse(File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())

            // A reboot keeps the /data/local file but not the process; the next start restages and relaunches.
            writeExecutable(fixture.stage, fixture.candidateBytes, 700)
            assertEquals(0, runTakeoverCommand(command))
            assertEquals(fixture.candidateBytes, fixture.live.readText())
            assertFalse(fixture.stage.exists())
            // Staging may also find nothing to stage when the exact live copy is already there.
            assertEquals(0, runTakeoverCommand(command))
        }
    }

    @Test fun `first start on a panel with no helper stages then installs it`() {
        // The root-side sequence ensureCurrent issues when no helper answers: stage, then fresh install.
        withFreshFiles { fixture ->
            fixture.stage.delete()
            val hash = sha256(fixture.candidateBytes)
            val staged = runCommandWithInput(
                bundledHelperStageCommand(hash, filesystemRoot = fixture.root.absolutePath),
                fixture.candidateBytes,
            )
            assertEquals(staged.output, 0, staged.exitCode)
            assertTrue(staged.output, bundledHelperStaged(staged.output))
            assertEquals(0, runTakeoverCommand(bundledFreshHelperInstallCommand(
                hash, stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )))
            assertEquals(fixture.candidateBytes, fixture.live.readText())
        }
    }

    @Test fun `fresh install replaces an earlier build left at data local by a reboot`() {
        withFreshFiles { fixture ->
            writeExecutable(fixture.live, fakeHelper(incumbentBuild, candidate = true, starts = true), 700)
            assertEquals(0, runTakeoverCommand(bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )))
            assertEquals(fixture.candidateBytes, fixture.live.readText())
            assertFalse(fixture.stage.exists())
        }
    }

    @Test fun `fresh install refuses beside any provisioned helper or journal or takeover authority`() {
        val authorities = listOf(
            "system/bin/hapaneld-helper",
            "system/etc/init/hapaneld-helper.rc",
            "vendor/etc/init/hapaneld-helper.rc",
            "data/adb/hapaneld",
            "data/adb/service.d/hapaneld-helper.sh",
            "system/bin/hapaneld-ledd",
            "system/etc/init/hapaneld-ledd.rc",
            "data/local/.hapaneld-guard-db/replacement.v1",
            "data/local/.hapaneld-guard-db/.replacement.v1.tmp",
            "system/bin/.hapaneld-helper-upgrade",
            "system/bin/.hapaneld-helper-manual-upgrade",
            "data/adb/hapaneld/.helper-upgrade.marker",
            "data/adb/hapaneld/.helper-hybrid-upgrade.marker",
            "data/adb/hapaneld/.helper-manual-upgrade.marker",
            "data/local/.hapaneld-helper-manual-upgrade",
            "data/local/.hapaneld-helper.legacy-takeover",
            "data/local/.hapaneld-helper.legacy-takeover.tmp",
            "data/local/.hapaneld-helper.previous",
            "data/local/.hapaneld-helper.previous.tmp",
            "data/local/.hapaneld-guard-db/manifest.v1",
            "data/local/.hapaneld-guard-db/journal.v1",
            "data/local/.hapaneld-guard-db/draft.v1",
            "data/local/.hapaneld-guard-db/capture.v1",
            "data/local/.hapaneld-guard-db/.journal.v1.tmp",
            "data/local/.hapaneld-guard-db/a.apk",
            "data/local/.hapaneld-guard-db/unrecognised",
        )
        authorities.forEach { path ->
            withFreshFiles { fixture ->
                val authority = File(fixture.root, path).apply { parentFile!!.mkdirs(); writeText("kept\n") }
                assertEquals(path, 1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                assertFalse(path, fixture.live.exists())
                assertFalse(path, fixture.stage.exists())
                assertEquals(path, "kept\n", authority.readText())
                assertFalse(path, File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
            }
        }
    }

    @Test fun `a panel the deleted provisioner set up gets the bundled helper back and keeps its files`() {
        // Rooted panels the provisioner set up: init cannot exec the /data/local helper it registered, so
        // the helper is gone after every reboot, and its rc and journal refused the app's. Some panels
        // carry the rc without a journal.
        listOf(false, true).forEach { journals ->
            withFreshFiles { fixture ->
                fixture.stage.delete()
                val kept = provisionedLayout(fixture.root, journals)
                val hash = sha256(fixture.candidateBytes)
                val staged = runCommandWithInput(
                    bundledHelperStageCommand(hash, fixture.root.absolutePath, appInstalledAtEpochSeconds = nowSeconds()),
                    fixture.candidateBytes,
                )
                assertEquals("journals=$journals " + staged.output, 0, staged.exitCode)
                assertEquals("journals=$journals", 0, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    hash, stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                    appInstalledAtEpochSeconds = nowSeconds(),
                )))
                assertEquals(fixture.candidateBytes, fixture.live.readText())
                assertFalse(fixture.stage.exists())
                kept.forEach { (file, bytes) -> assertEquals(file.path, bytes, file.readText()) }
                assertFalse(File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
            }
        }
    }

    @Test fun `a provisioned layout that could start another helper still refuses a fresh install`() {
        val cases: List<Pair<String, (File) -> Unit>> = listOf(
            "rc naming the system copy" to { root ->
                writeExecutable(File(root, "system/etc/init/hapaneld-helper.rc"), systemCopyRegistration, 644)
            },
            "rc of the same length naming another binary" to { root ->
                writeExecutable(
                    File(root, "system/etc/init/hapaneld-helper.rc"),
                    provisionedDataLocalRegistration.replace("/data/local/hapaneld-helper", "/data/local/hapaneld-helpex"),
                    644,
                )
            },
            "rc with this path but writable" to { root ->
                writeExecutable(File(root, "system/etc/init/hapaneld-helper.rc"), provisionedDataLocalRegistration, 755)
            },
            "rc that is a link" to { root ->
                val target = File(root, "data/local/tmp/rc").apply { parentFile!!.mkdirs(); writeText(provisionedDataLocalRegistration) }
                setMode(target, 644)
                val registration = File(root, "system/etc/init/hapaneld-helper.rc").apply { assertTrue(delete()) }
                Files.createSymbolicLink(registration.toPath(), target.toPath())
            },
            "system copy without the rc" to { root -> File(root, "system/etc/init/hapaneld-helper.rc").delete() },
            "rc owned by another user" to { root ->
                val registration = File(root, "system/etc/init/hapaneld-helper.rc")
                assertEquals(0, ProcessBuilder("chown", "1000:1000", registration.path).start().waitFor())
            },
            "rc with a second link" to { root ->
                Files.createLink(File(root, "data/local/rc-copy").toPath(), File(root, "system/etc/init/hapaneld-helper.rc").toPath())
            },
            "a leftover rc beside it naming the system copy" to { root ->
                writeExecutable(File(root, "system/etc/init/hapaneld-helper.rc.hapaneld-recovery"), systemCopyRegistration, 644)
            },
            "a vendor rc beside the vendor path" to { root ->
                val sibling = File(root, "vendor/etc/init/hapaneld-helper.rc.new").apply { parentFile!!.mkdirs() }
                writeExecutable(sibling, provisionedDataLocalRegistration, 644)
            },
            "custody directory that is a link" to { root ->
                val custody = File(root, "data/adb/hapaneld")
                val moved = File(root, "data/adb/moved").also { custody.renameTo(it) }
                Files.createSymbolicLink(custody.toPath(), moved.toPath())
            },
            "systemless binary in the custody directory" to { root ->
                writeExecutable(File(root, "data/adb/hapaneld/hapaneld-helper"), "old helper\n", 755)
            },
            "a journal written this boot" to { root ->
                assertTrue(File(root, "system/bin/.hapaneld-helper-upgrade").setLastModified(System.currentTimeMillis()))
            },
        )
        cases.forEach { (name, arrange) ->
            withFreshFiles { fixture ->
                provisionedLayout(fixture.root)
                arrange(fixture.root)
                assertEquals(name, 1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                    appInstalledAtEpochSeconds = nowSeconds() - 3600,
                )))
                assertFalse(name, fixture.live.exists())
                assertFalse(name, fixture.stage.exists())
            }
        }
    }

    @Test fun `a running system copy beside the provisioned rc still refuses a fresh install`() {
        listOf(false, true).forEach { linked ->
            withFreshFiles { fixture ->
                provisionedLayout(fixture.root)
                val systemCopy = File(fixture.root, "system/bin/hapaneld-helper").apply { delete() }
                val binary = if (linked) File(fixture.root, "data/local/tmp/running-helper") else systemCopy
                binary.parentFile!!.mkdirs()
                File("/bin/sleep").copyTo(binary)
                setMode(binary, 755)
                if (linked) Files.createSymbolicLink(systemCopy.toPath(), binary.toPath())
                val running = ProcessBuilder(binary.absolutePath, "60").start()
                try {
                    assertEquals("linked=$linked", 1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                        sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                        appInstalledAtEpochSeconds = nowSeconds(),
                    )))
                    assertTrue(running.isAlive)
                    assertFalse(fixture.live.exists())
                } finally {
                    running.destroyForcibly()
                }
            }
        }
    }

    @Test fun `a helper process whose executable cannot be read keeps the system copy from being replaced`() {
        // stat of another process's executable can be refused; a process named like the helper is then
        // treated as the system copy. Any other unreadable process is not.
        listOf("hapaneld-helper" to 1, "unrelated" to 0).forEach { (name, expected) ->
            withFreshFiles { fixture ->
                provisionedLayout(fixture.root)
                val binary = File(fixture.root, "data/local/tmp/$name").apply { parentFile!!.mkdirs() }
                File("/bin/sleep").copyTo(binary)
                setMode(binary, 755)
                val pidFile = File(fixture.root, "running.pid")
                val running = ProcessBuilder(
                    "bash", "-c", "echo ${'$'}${'$'} > '${pidFile.absolutePath}'; exec '${binary.absolutePath}' 60",
                ).start()
                repeat(50) { if (pidFile.length() == 0L) Thread.sleep(100) }
                val pid = pidFile.readText().trim()
                val fakeBin = File(fixture.root, "fake-bin").apply { mkdirs() }
                // One stat call covers every process; this one's executable is left out as unreadable.
                writeExecutable(File(fakeBin, "stat"), """
                    #!/bin/bash
                    /usr/bin/stat "${'$'}@" | grep -v "^/proc/$pid/exe "
                """.trimIndent() + "\n", 755)
                try {
                    assertEquals(name, expected, runTakeoverCommand(
                        bundledFreshHelperInstallCommand(
                            sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                            appInstalledAtEpochSeconds = nowSeconds(),
                        ),
                        mapOf("PATH" to "${fakeBin.absolutePath}:${System.getenv("PATH")}"),
                    ))
                    assertTrue(name, running.isAlive)
                } finally {
                    running.destroyForcibly()
                }
            }
        }
    }

    // An older rc that boots the /system/bin copy itself.
    private val systemCopyRegistration = """
        service hapaneld_helper /system/bin/hapaneld-helper
            class main
            user root
            group root
            seclabel u:r:su:s0
    """.trimIndent() + "\n"

    // Byte for byte the rc the deleted provisioner installed, as read back from rooted panels.
    private val provisionedDataLocalRegistration = """
        service hapaneld_helper /data/local/hapaneld-helper --supervise
            class main
            user root
            group root
            seclabel u:r:su:s0
    """.trimIndent() + "\n"

    @Test fun `once the helper runs, init stops retrying the provisioner's registration it cannot exec`() {
        // init forks for this rc every 5 s for the whole boot, and every exec of it is refused.
        listOf(true, false).forEach { provisioned ->
            withFreshFiles { fixture ->
                if (provisioned) provisionedLayout(fixture.root, journals = false)
                val calls = File(fixture.root, "stop-calls")
                writeExecutable(
                    File(fixture.root, "system/bin/stop").apply { parentFile!!.mkdirs() },
                    "#!/bin/sh\nprintf '%s\\n' \"$*\" >> '${calls.absolutePath}'\n",
                    755,
                )
                assertEquals("provisioned=$provisioned", 0, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                assertEquals(fixture.candidateBytes, fixture.live.readText())
                if (provisioned) {
                    assertTrue("init's retried service is stopped", calls.exists())
                    assertEquals("hapaneld_helper\n", calls.readText())
                } else {
                    assertFalse("no rc, so no init service to stop", calls.exists())
                }
            }
        }
    }

    @Test fun `a helper that cannot prove itself leaves init's service alone`() {
        withFreshFiles { fixture ->
            provisionedLayout(fixture.root, journals = false)
            val calls = File(fixture.root, "stop-calls")
            writeExecutable(
                File(fixture.root, "system/bin/stop"),
                "#!/bin/sh\nprintf '%s\\n' \"$*\" >> '${calls.absolutePath}'\n",
                755,
            )
            val wrongBuild = "0".repeat(64)
            assertEquals(1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                sha256(fixture.stage), wrongBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )))
            assertFalse(calls.exists())
        }
    }

    /** The deleted provisioner's leftovers as found on the panels; returns each file with its bytes. */
    private fun provisionedLayout(root: File, journals: Boolean = true): Map<File, String> {
        val registration = File(root, "system/etc/init/hapaneld-helper.rc").apply { parentFile!!.mkdirs() }
        writeExecutable(registration, provisionedDataLocalRegistration, 644)
        // A later provisioner run left an identical copy beside it on some panels.
        val leftover = File(root, "system/etc/init/hapaneld-helper.rc.new")
        writeExecutable(leftover, provisionedDataLocalRegistration, 644)
        val systemCopy = File(root, "system/bin/hapaneld-helper").apply { parentFile!!.mkdirs() }
        writeExecutable(systemCopy, "provisioned helper 1.3.0\n", 755)
        val custody = File(root, "data/adb/hapaneld/.helper-recovery-0123456789abcdef.sysbin").apply { parentFile!!.mkdirs() }
        writeExecutable(custody, "previous helper\n", 600)
        val journalFiles = if (journals) listOf(
            staleJournal(root, "system/bin/.hapaneld-helper-upgrade"),
            staleJournal(root, "data/adb/hapaneld/.helper-upgrade.marker"),
        ) else emptyList()
        File(root, "data/local/.hapaneld-guard-db").mkdirs()
        File(root, "data/local/.hapaneld-guard-db/.owner.lock").createNewFile()
        return (listOf(registration, leftover, systemCopy, custody) + journalFiles).associateWith { it.readText() }
    }

    @Test fun `fresh install stops an earlier data local helper that is still running`() {
        withFreshFiles { fixture ->
            File("/bin/sleep").copyTo(fixture.live)
            setMode(fixture.live, 700)
            val running = ProcessBuilder(fixture.live.absolutePath, "60").start()
            try {
                assertEquals(0, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                assertTrue(running.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals(fixture.candidateBytes, fixture.live.readText())
            } finally {
                running.destroyForcibly()
            }
        }
    }

    @Test fun `fresh install without its candidate leaves a running data local helper alone`() {
        withFreshFiles { fixture ->
            fixture.stage.delete()
            File("/bin/sleep").copyTo(fixture.live)
            setMode(fixture.live, 700)
            val running = ProcessBuilder(fixture.live.absolutePath, "60").start()
            try {
                assertEquals(1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.candidateBytes), stagedBuild,
                    filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                assertTrue(running.isAlive)
            } finally {
                running.destroyForcibly()
            }
        }
    }

    @Test fun `fresh install accepts a Guard directory holding only its owner lock`() {
        withFreshFiles { fixture ->
            File(fixture.root, "data/local/.hapaneld-guard-db").apply { mkdirs() }
                .resolve(".owner.lock").writeText("")
            assertEquals(0, runTakeoverCommand(bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )))
            assertEquals(fixture.candidateBytes, fixture.live.readText())
        }
    }

    @Test fun `fresh install refuses a Guard directory that is a link`() {
        withFreshFiles { fixture ->
            val elsewhere = File(fixture.root, "elsewhere").apply { mkdirs() }
            Files.createSymbolicLink(File(fixture.root, "data/local/.hapaneld-guard-db").toPath(), elsewhere.toPath())
            assertEquals(1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )))
            assertFalse(fixture.live.exists())
        }
    }

    @Test fun `fresh install refuses when a stopped copy leaves Guard custody behind`() {
        withFreshFiles { fixture ->
            File("/bin/bash").copyTo(fixture.live)
            setMode(fixture.live, 700)
            val guard = File(fixture.root, "data/local/.hapaneld-guard-db").apply { mkdirs() }
            val earlier = fixture.live.readBytes()
            // Start the install only once the copy has installed its TERM trap.
            val trapped = File(fixture.root, "trap-installed")
            val running = ProcessBuilder(
                fixture.live.absolutePath, "-c",
                "trap 'echo held > \"${guard.absolutePath}/journal.v1\"; exit 0' TERM; : > '${trapped.absolutePath}'; while :; do sleep 0.1; done",
            ).start()
            try {
                val deadline = System.nanoTime() + 10_000_000_000L
                while (!trapped.exists()) {
                    assertTrue("stopped copy never installed its TERM trap", System.nanoTime() < deadline && running.isAlive)
                    Thread.sleep(5)
                }
                assertEquals(1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                assertTrue(File(guard, "journal.v1").isFile)
                assertTrue(earlier.contentEquals(fixture.live.readBytes()))
                assertFalse(fixture.stage.exists())
            } finally {
                running.destroyForcibly()
            }
        }
    }

    @Test fun `fresh install waits for a live transaction owner`() {
        withFreshFiles { fixture ->
            File(fixture.root, "dev/.hapaneld-helper-transaction.lock").apply { mkdirs() }
                .resolve("pid").writeText("${ProcessHandle.current().pid()}\n")
            assertEquals(75, runTakeoverCommand(bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )))
            assertFalse(fixture.live.exists())
            assertEquals(fixture.candidateBytes, fixture.stage.readText())
        }
    }

    @Test fun `fresh install reclaims only a lock no writer can still own`() {
        // A writer killed between its mkdir and its pid write leaves an empty lock. It used to refuse every
        // retry until a reboot cleared /dev; past the longest a transaction shell may run it is reclaimed.
        val bound = HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS
        val reaped = ProcessBuilder("sh", "-c", "echo \$\$").start().let { it.inputStream.bufferedReader().readText().trim().also { _ -> it.waitFor() } }
        data class Row(val name: String, val pid: String?, val ageSeconds: Long, val exit: Int, val shape: String? = null)
        listOf(
            Row("no lock", pid = null, ageSeconds = -1, exit = 0),
            Row("young empty lock", pid = null, ageSeconds = 5, exit = 75),
            Row("young empty pid file", pid = "", ageSeconds = 5, exit = 75),
            Row("empty lock just inside the bound", pid = null, ageSeconds = bound - 10, exit = 75),
            Row("abandoned empty lock", pid = null, ageSeconds = bound + 10, exit = 0),
            Row("abandoned empty pid file", pid = "", ageSeconds = bound + 10, exit = 0),
            Row("old lock with a live owner", pid = "${ProcessHandle.current().pid()}\n", ageSeconds = bound + 10, exit = 75),
            Row("old lock with a dead owner", pid = "$reaped\n", ageSeconds = bound + 10, exit = 0),
            Row("old lock with an unreadable owner", pid = "abc\n", ageSeconds = bound + 10, exit = 75),
            Row("old lock whose pid is a directory", pid = null, ageSeconds = bound + 10, exit = 75, shape = "pid-directory"),
            Row("old empty lock beside another entry", pid = null, ageSeconds = bound + 10, exit = 75, shape = "sibling"),
            Row("old empty pid file beside a hidden entry", pid = "", ageSeconds = bound + 10, exit = 75, shape = "hidden"),
        ).forEach { row ->
            withFreshFiles { fixture ->
                val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
                if (row.ageSeconds >= 0) {
                    lock.mkdirs()
                    row.pid?.let { lock.resolve("pid").writeText(it) }
                    when (row.shape) {
                        "pid-directory" -> lock.resolve("pid").mkdir()
                        "sibling" -> lock.resolve("foreign").writeText("foreign custody")
                        "hidden" -> lock.resolve(".foreign").writeText("foreign custody")
                    }
                    assertTrue(row.name, lock.setLastModified(System.currentTimeMillis() - row.ageSeconds * 1_000L))
                }
                assertEquals(row.name, row.exit, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                if (row.exit == 0) {
                    assertEquals(row.name, fixture.candidateBytes, fixture.live.readText())
                    assertFalse(row.name, lock.exists())
                } else {
                    assertFalse(row.name, fixture.live.exists())
                    assertTrue(row.name, lock.isDirectory)
                }
            }
        }
    }

    @Test fun `a reclaim leaves anything but a real lock directory and a plain marker untouched`() {
        // Each entry is old enough to reclaim if it were an abandoned lock directory with a plain marker.
        val old = nowSeconds() - HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS - 10
        val reaped = ProcessBuilder("sh", "-c", "echo \$\$").start().let { it.inputStream.bufferedReader().readText().trim().also { _ -> it.waitFor() } }
        data class Row(val name: String, val exit: Int, val prepare: (lock: File, marker: File, target: File) -> Unit)
        listOf(
            Row("a regular file at the lock name", 75) { lock, _, _ ->
                lock.writeText("foreign\n")
            },
            Row("a dangling link at the lock name", 75) { lock, _, target ->
                Files.createSymbolicLink(lock.toPath(), target.toPath())
            },
            Row("a link to an old empty directory at the lock name", 75) { lock, _, target ->
                target.mkdirs()
                assertTrue(target.setLastModified(old * 1_000L))
                Files.createSymbolicLink(lock.toPath(), target.toPath())
            },
            Row("a dead holder's pid recorded through a link", 75) { lock, _, target ->
                lock.mkdirs()
                target.writeText("$reaped\n")
                Files.createSymbolicLink(lock.resolve("pid").toPath(), target.toPath())
            },
            Row("a dead holder beside another entry", 75) { lock, _, _ ->
                lock.mkdirs()
                lock.resolve("pid").writeText("$reaped\n")
                lock.resolve("foreign").writeText("foreign custody")
            },
            Row("a link at the marker name", 75) { lock, marker, target ->
                lock.mkdirs()
                target.writeText("foreign\n")
                Files.createSymbolicLink(marker.toPath(), target.toPath())
            },
            Row("a directory at the marker name", 75) { lock, marker, _ ->
                lock.mkdirs()
                marker.mkdirs()
            },
            Row("a plain marker another reclaim left", 0) { lock, marker, _ ->
                lock.mkdirs()
                marker.writeText("kept\n")
            },
        ).forEach { row ->
            withFreshFiles { fixture ->
                val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
                val marker = File(fixture.root, "dev/.hapaneld-helper-transaction.lock.reclaim")
                val target = File(fixture.root, "outside-target")
                row.prepare(lock, marker, target)
                val touch = ProcessBuilder("touch", "-h", "-d", "@$old", lock.absolutePath).start()
                assertEquals(row.name, 0, touch.waitFor())
                val before = listOf(lock, marker, target).associateWith(::snapshot)

                assertEquals(row.name, row.exit, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                if (row.exit == 0) {
                    assertEquals(row.name, fixture.candidateBytes, fixture.live.readText())
                    assertEquals(row.name, before.getValue(marker), snapshot(marker))
                } else {
                    assertFalse(row.name, fixture.live.exists())
                    assertEquals(row.name, before.getValue(lock), snapshot(lock))
                    assertEquals(row.name, before.getValue(target), snapshot(target))
                    // Like the helper's O_CREAT open, an absent marker may be created empty; nothing else changes.
                    val markerBefore = before.getValue(marker)
                    assertEquals(row.name, if (markerBefore == "absent") "file:" else markerBefore, snapshot(marker))
                }
            }
        }
    }

    /** Type and content of [file] without following a link at its name. */
    private fun snapshot(file: File): String {
        val path = file.toPath()
        return when {
            Files.isSymbolicLink(path) -> "link:" + Files.readSymbolicLink(path)
            Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> "dir:" + file.list()!!.sorted()
            Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) -> "file:" + file.readText()
            else -> "absent"
        }
    }

    @Test fun `a retry cannot reclaim a new owner after the previous owner exits`() {
        withFreshFiles { fixture ->
            val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
            val read = File(fixture.root, "owner-read")
            val acquire = "lock='${lock.absolutePath}'\n" + helperTransactionLockAcquireShell()
            val resume = File(fixture.root, "resume")
            // Pause the retry after reading the first owner until the next owner has acquired the lock.
            val pause = """
                cat() {
                  command cat "${'$'}@" || return 1
                  : > '${read.absolutePath}'
                  while [ ! -e '${resume.absolutePath}' ]; do sleep 0.02; done
                }
            """.trimIndent()
            val command = bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )
            val first = ProcessBuilder("bash", "-c", acquire + """

                while [ ! -e '${read.absolutePath}' ]; do sleep 0.02; done
                rm -rf "${'$'}lock"
            """).start()
            try {
                val pid = lock.resolve("pid")
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (pid.length() == 0L && System.nanoTime() < deadline) Thread.sleep(20)
                assertTrue(pid.length() > 0L)
                val retry = ProcessBuilder("bash", "-c", pause + "\n" + command).start()
                try {
                    assertTrue(first.waitFor(10, TimeUnit.SECONDS))
                    assertEquals(0, first.exitValue())
                    // The fast path takes a free lock while the retry still holds the reclaim flock.
                    val successor = ProcessBuilder("bash", "-c", acquire +
                        "\necho \$\$ > '${resume.absolutePath}'\nread -r done").start()
                    try {
                        assertTrue(retry.waitFor(15, TimeUnit.SECONDS))
                        assertEquals(75, retry.exitValue())
                        assertEquals(resume.readText(), pid.readText())
                        assertFalse(fixture.live.exists())
                    } finally {
                        successor.outputStream.close()
                        successor.destroyForcibly().waitFor()
                    }
                } finally {
                    resume.createNewFile()
                    retry.destroyForcibly().waitFor()
                }
            } finally {
                first.destroyForcibly().waitFor()
            }
        }
    }

    @Test fun `a release still running after installer exit keeps the retry out`() {
        withFreshFiles { fixture ->
            val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
            val bin = File(fixture.root, "release-bin").apply { mkdir() }
            val waiting = File(fixture.root, "releasing")
            val go = File(fixture.root, "finish")
            val done = File(fixture.root, "released")
            // Pause the release child, then let its parent die before the child removes anything.
            writeExecutable(File(bin, "rm"), """
                #!/bin/sh
                for path; do
                  if [ "${'$'}path" = "${lock.absolutePath}" ] || [ "${'$'}path" = "${lock.absolutePath}/pid" ]; then
                    : > '${waiting.absolutePath}'
                    while [ ! -e '${go.absolutePath}' ]; do sleep 0.02; done
                  fi
                done
                /bin/rm "${'$'}@" && : > '${done.absolutePath}'
            """.trimIndent() + "\n")
            val command = bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, fixture.root.absolutePath, polls = 1,
            )
            val owner = ProcessBuilder("bash", "-c", command).apply {
                environment()["PATH"] = "${bin.absolutePath}:${System.getenv("PATH")}"
            }.start()
            fun await(file: File) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
                while (!file.exists() && System.nanoTime() < deadline) Thread.sleep(20)
                assertTrue(file.name, file.exists())
            }
            try {
                await(waiting)
                owner.destroyForcibly().waitFor()
                val pid = lock.resolve("pid").readText()
                assertEquals(75, runTakeoverCommand(command))
                assertEquals(pid, lock.resolve("pid").readText())
            } finally {
                go.createNewFile()
                owner.destroyForcibly().waitFor()
                if (waiting.exists()) await(done)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (lock.exists() && System.nanoTime() < deadline) Thread.sleep(20)
            assertFalse(lock.exists())
            assertEquals(0, runTakeoverCommand(command))
        }
    }

    @Test fun `a malformed reclaim marker refuses acquisition without stranding a lock`() {
        for (form in listOf("symlink", "directory")) {
            withFreshFiles { fixture ->
                val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
                val marker = File(fixture.root, "dev/.hapaneld-helper-transaction.lock.reclaim")
                val target = File(fixture.root, "reclaim-target").apply { writeText("keep") }
                if (form == "symlink") Files.createSymbolicLink(marker.toPath(), target.toPath()) else marker.mkdir()
                val command = bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, fixture.root.absolutePath, polls = 1,
                )
                assertEquals(form, 75, runTakeoverCommand(command))
                assertFalse(form, lock.exists())
                assertEquals(form, "keep", target.readText())
                assertTrue(form, if (form == "symlink") Files.isSymbolicLink(marker.toPath()) else marker.isDirectory)
            }
        }
        // A regular marker that cannot be opened on fd 9 must also fail closed before acquiring the lock.
        withFreshFiles { fixture ->
            val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
            File(fixture.root, "dev/.hapaneld-helper-transaction.lock.reclaim").writeText("")
            val command = bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, fixture.root.absolutePath, polls = 1,
            )
            assertEquals(75, runTakeoverCommand("ulimit -n 9\n$command"))
            assertFalse(lock.exists())
        }
    }

    @Test fun `two reclaims of one abandoned lock never both own it`() {
        withFreshFiles { fixture ->
            val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock").apply { mkdirs() }
            assertTrue(lock.setLastModified(System.currentTimeMillis() - (HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS + 10) * 1_000L))
            // The install pauses inside its reclaim, after it has judged the lock abandoned (date is read last).
            val bin = File(fixture.root, "pause-bin").apply { mkdirs() }
            val waiting = File(fixture.root, "install-waiting")
            val go = File(fixture.root, "install-go")
            writeExecutable(File(bin, "date"), """
                #!/bin/sh
                : > '${waiting.absolutePath}'
                while [ ! -e '${go.absolutePath}' ]; do sleep 0.05; done
                exec ${'$'}(command -v -p date) "${'$'}@"
            """.trimIndent() + "\n", 700)
            val install = ProcessBuilder("bash", "-c", bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )).redirectErrorStream(true).apply {
                environment()["PATH"] = "${bin.absolutePath}:${System.getenv("PATH")}"
            }.start()
            // A second writer reclaims the same lock and keeps it while the install is paused.
            val acquired = File(fixture.root, "other-acquired")
            val other = ProcessBuilder("bash", "-c", "lock='${lock.absolutePath}'\n" +
                helperTransactionLockAcquireShell() + "\n: > '${acquired.absolutePath}'\nsleep 30")
                .redirectErrorStream(true).start()
            try {
                val deadline = System.currentTimeMillis() + 20_000
                while (!waiting.exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
                assertTrue("the install never reached its reclaim", waiting.exists())
                while (!acquired.exists() && other.isAlive && System.currentTimeMillis() < deadline) Thread.sleep(20)
                assertTrue(go.createNewFile())
                assertTrue("the install did not end", install.waitFor(30, TimeUnit.SECONDS))
                val otherOwns = acquired.exists()
                // Exactly one owner: the other writer was refused while the install's reclaim was in progress.
                assertFalse("both writers took the lock", otherOwns && install.exitValue() == 0)
                assertFalse(otherOwns)
                assertEquals(0, install.exitValue())
                assertEquals(fixture.candidateBytes, fixture.live.readText())
            } finally {
                install.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
                other.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
            }
        }
    }

    @Test fun `an empty lock is reclaimed only once whole seconds prove the bound has passed`() {
        val bound = HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS
        listOf(
            // stat reads whole seconds: a lock 119.1 s old reads 120 s, so 120 must still refuse.
            Triple("120 whole seconds (119.1 s real)", bound, 75),
            Triple("121 whole seconds (120.1 s real)", bound + 1, 0),
        ).forEach { (name, wholeSeconds, exit) ->
            withFreshFiles { fixture ->
                val now = 2_000_000_000L
                val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock").apply { mkdirs() }
                assertTrue(name, lock.setLastModified((now - wholeSeconds) * 1_000L + 900))
                val bin = File(fixture.root, "clock-bin").apply { mkdirs() }
                writeExecutable(File(bin, "date"), "#!/bin/sh\necho $now\n", 700)
                assertEquals(name, exit, runTakeoverCommand(
                    bundledFreshHelperInstallCommand(
                        sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                    ),
                    mapOf("PATH" to "${bin.absolutePath}:${System.getenv("PATH")}"),
                ))
            }
        }
    }

    @Test fun `the helper reclaims an abandoned lock at the same age and under the same reclaim lock as the app`() {
        val header = listOf(File("../helper/src/guard_maintenance_internal.h"), File("helper/src/guard_maintenance_internal.h"))
            .first { it.isFile }.readText()
        val native = Regex("""#define HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS (\d+)""").find(header)!!.groupValues[1]
        assertEquals(HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS, native.toLong())
        // Both serialise reclaims on the same file next to the lock.
        assertTrue(header.contains("#define HELPER_TRANSACTION_LOCK_RECLAIM HELPER_TRANSACTION_LOCK_NAME \".reclaim\""))
        assertTrue(helperTransactionLockAcquireShell().contains("9>>\"\$lock.reclaim\""))
    }

    @Test fun `a writer killed between taking the lock and recording its pid blocks retries only until the bound`() {
        withFreshFiles { fixture ->
            val lock = File(fixture.root, "dev/.hapaneld-helper-transaction.lock")
            // A mkdir stand-in that kills the calling shell the moment it has created the lock: the real cut.
            val bin = File(fixture.root, "cut-bin").apply { mkdirs() }
            writeExecutable(File(bin, "mkdir"), """
                #!/bin/sh
                ${'$'}(command -v -p mkdir) "${'$'}@" || exit ${'$'}?
                for target; do [ "${'$'}target" = "${lock.absolutePath}" ] && kill -9 ${'$'}PPID; done
                exit 0
            """.trimIndent() + "\n", 700)
            val command = bundledFreshHelperInstallCommand(
                sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
            )
            assertEquals(137, runTakeoverCommand(command, mapOf("PATH" to "${bin.absolutePath}:${System.getenv("PATH")}")))
            assertTrue(lock.isDirectory)
            assertEquals(emptyList<String>(), lock.list()!!.toList())

            assertEquals(75, runTakeoverCommand(command))
            assertFalse(fixture.live.exists())

            assertTrue(lock.setLastModified(System.currentTimeMillis() - (HELPER_TRANSACTION_LOCK_ABANDONED_SECONDS + 10) * 1_000L))
            assertEquals(0, runTakeoverCommand(command))
            assertEquals(fixture.candidateBytes, fixture.live.readText())
            assertFalse(lock.exists())
        }
    }

    @Test fun `fresh candidate that cannot prove its build or Guard surface fails`() {
        listOf(
            fakeHelper(incumbentBuild, candidate = true, starts = true),
            fakeHelper(stagedBuild, candidate = true, starts = false),
        ).forEach { bytes ->
            withFreshFiles(candidateBytes = bytes) { fixture ->
                assertEquals(1, runTakeoverCommand(bundledFreshHelperInstallCommand(
                    sha256(fixture.stage), stagedBuild, filesystemRoot = fixture.root.absolutePath, polls = 1,
                )))
                assertFalse(File(fixture.root, "dev/.hapaneld-helper-transaction.lock").exists())
            }
        }
    }
}
