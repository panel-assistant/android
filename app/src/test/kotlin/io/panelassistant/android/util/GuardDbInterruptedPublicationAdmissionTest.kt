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
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * A process cut during the real startup-marker publisher, reopened through the process admission that
 * Application.attachBaseContext primes. The publisher runs in a child JVM whose libc write() is interposed:
 * the first write into the fixture directory transfers only a prefix of its bytes and the process then
 * receives SIGKILL, so nothing in the writer gets to clean up.
 *
 * PaneldService redirects whenever maintenance is required and GuardDbMaintenanceService starts only on a
 * Valid marker (it then runs its own startup decision, which may still resume ordinary startup). The outcome
 * here is that admission decision, not whether the maintenance listener binds: MAINTENANCE_SERVICE means the
 * service starts, and STRANDED (maintenance required without a Valid marker) is a panel with neither its
 * dashboard nor the maintenance service.
 */
class GuardDbInterruptedPublicationAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    private enum class Outcome { ORDINARY, MAINTENANCE_SERVICE, STRANDED }

    private class Row(
        val name: String,
        val prepare: (directory: File, pending: File) -> Unit,
        val expected: Outcome,
        val pendingAfter: Boolean,
    )

    @After fun resetAdmission() {
        GuardDbProcessAdmission.update(GuardDbSentinelLoad.Absent)
        GuardDbProcessAdmission.updateTerminalRetirement(GuardDbTerminalRetirementLoad.Absent)
    }

    @Test fun `a cut marker publication reopens to the dashboard or the maintenance service`() {
        val shim = compileWriteCutShim()
        val rows = listOf(
            Row("no residue", { _, _ -> }, Outcome.ORDINARY, false),
            Row("publisher killed after create, before any bytes reach the file", { directory, _ ->
                cutPublisher(shim, directory, "intent", bytes = 0)
            }, Outcome.ORDINARY, false),
            Row("publisher killed after a short write of 64 bytes", { directory, _ ->
                cutPublisher(shim, directory, "intent", bytes = 64)
            }, Outcome.ORDINARY, false),
            Row("promotion killed after a short write: the INTENT record stands", { directory, _ ->
                assertTrue(store(directory).write(GuardDbPublishCutMain.intent))
                cutPublisher(shim, directory, "promote", bytes = 64)
            }, Outcome.MAINTENANCE_SERVICE, false),
            Row("complete fsynced pending record resumes", { _, pending ->
                writeFsynced(pending, encodeGuardDbSentinel(GuardDbPublishCutMain.intent))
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
            row.prepare(directory, pending)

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
            assertEquals(row.name, listOf<String>(), directory.list()!!.filter { it.endsWith(".staging") })
            if (row.expected == Outcome.ORDINARY) {
                // The owner can arm again, and backup/staging no longer see a maintenance record.
                assertEquals(row.name, false, reopened.present())
                assertTrue(row.name, reopened.write(GuardDbPublishCutMain.intent))
                assertEquals(row.name, GuardDbPublishCutMain.intent, (reopened.load() as GuardDbSentinelLoad.Valid).sentinel)
            }
        }
    }

    @Test fun `a link at the staging name is removed at startup and never followed`() {
        val directory = temporary.newFolder("staging-link")
        val target = File(directory, "target").apply { writeText("kept") }
        Files.createSymbolicLink(File(directory, ".guard-db-maintenance.v1.staging").toPath(), target.toPath())
        val reopened = store(directory)

        GuardDbProcessAdmission.prime(reopened, GuardDbTerminalRetirementStore(directory, { true }, { it.isFile }))

        assertTrue(GuardDbProcessAdmission.ordinaryMutationsAllowed())
        assertEquals("kept", target.readText())
        assertTrue(reopened.write(GuardDbPublishCutMain.intent))
        assertEquals("kept", target.readText())
    }

    private fun cutPublisher(shim: File, directory: File, mode: String, bytes: Int) {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"),
            GuardDbPublishCutMain::class.java.name, directory.absolutePath, mode,
        ).apply {
            environment()["LD_PRELOAD"] = shim.absolutePath
            environment()["CUT_PATH"] = directory.absolutePath + "/"
            environment()["CUT_BYTES"] = bytes.toString()
            redirectErrorStream(true)
        }.start()
        assertTrue("publisher did not end", process.waitFor(60, TimeUnit.SECONDS))
        val output = process.inputStream.bufferedReader().readText()
        // 128 + SIGKILL: the cut happened inside the publisher, before it could return or clean up.
        assertEquals("publisher was not cut: $output", 137, process.exitValue())
    }

    private fun compileWriteCutShim(): File {
        val source = temporary.newFile("write-cut.c").apply { writeText(WRITE_CUT_SHIM) }
        val library = File(temporary.root, "write-cut.so")
        val compile = ProcessBuilder("cc", "-shared", "-fPIC", "-o", library.absolutePath, source.absolutePath, "-ldl")
            .redirectErrorStream(true).start()
        val output = compile.inputStream.bufferedReader().readText()
        assertEquals("cc failed: $output", 0, compile.waitFor())
        return library
    }

    private fun store(directory: File) =
        GuardDbSentinelStore(directory, syncDirectory = { true }, validateMarker = { it.isFile })

    private fun writeFsynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { output ->
            output.write(bytes)
            output.fd.sync()
        }
    }

    private companion object {
        val WRITE_CUT_SHIM = """
            #define _GNU_SOURCE
            #include <dlfcn.h>
            #include <signal.h>
            #include <stdio.h>
            #include <stdlib.h>
            #include <string.h>
            #include <unistd.h>

            static int under_cut_path(int fd) {
                const char *want = getenv("CUT_PATH");
                char link[64], path[4096];
                if (!want) return 0;
                snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
                ssize_t n = readlink(link, path, sizeof path - 1);
                if (n <= 0) return 0;
                path[n] = 0;
                return strncmp(path, want, strlen(want)) == 0;
            }

            ssize_t write(int fd, const void *buf, size_t count) {
                static ssize_t (*real_write)(int, const void *, size_t);
                if (!real_write) real_write = (ssize_t (*)(int, const void *, size_t)) dlsym(RTLD_NEXT, "write");
                if (under_cut_path(fd)) {
                    size_t keep = (size_t) atoi(getenv("CUT_BYTES"));
                    if (keep > count) keep = count;
                    if (keep > 0) real_write(fd, buf, keep);
                    kill(getpid(), SIGKILL);
                    pause();
                }
                return real_write(fd, buf, count);
            }
        """.trimIndent()
    }
}

/** The child JVM: runs the real publisher against the fixture directory until the write shim kills it. */
object GuardDbPublishCutMain {
    internal val intent = GuardDbStartupSentinel(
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

    @JvmStatic fun main(args: Array<String>) {
        val store = GuardDbSentinelStore(File(args[0]), syncDirectory = { true }, validateMarker = { it.isFile })
        val published = when (args[1]) {
            "intent" -> store.write(intent)
            "promote" -> store.promoteBaselineReady(intent.session)
            else -> error("unknown mode ${args[1]}")
        }
        println("publisher returned $published without being cut")
    }
}
