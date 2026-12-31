package io.panelassistant.android.util

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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
 * A startup-marker publication cut by a process kill, reopened through the process admission that
 * Application.attachBaseContext primes.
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

    @After fun resetAdmission() {
        GuardDbProcessAdmission.update(GuardDbSentinelLoad.Absent)
        GuardDbProcessAdmission.updateTerminalRetirement(GuardDbTerminalRetirementLoad.Absent)
    }

    @Test fun `publisher killed before any bytes reach the file reopens to the dashboard`() {
        val directory = temporary.newFolder("cut-empty")
        cutPublisher(directory, "intent", bytes = 0)
        assertEquals(listOf(0L), residueSizes(directory))

        assertEquals(Outcome.ORDINARY, reopen(directory))
        assertArmsAgain(directory)
    }

    @Test fun `publisher killed after a short write reopens to the dashboard`() {
        val directory = temporary.newFolder("cut-short")
        cutPublisher(directory, "intent", bytes = 64)
        assertEquals(listOf(64L), residueSizes(directory))

        assertEquals(Outcome.ORDINARY, reopen(directory))
        assertArmsAgain(directory)
    }

    @Test fun `promotion killed after a short write keeps the INTENT record`() {
        val directory = temporary.newFolder("cut-promotion")
        assertTrue(store(directory).write(GuardDbPublishCutMain.intent))
        cutPublisher(directory, "promote", bytes = 64)
        assertEquals(listOf(64L), residueSizes(directory))

        assertEquals(Outcome.MAINTENANCE_SERVICE, reopen(directory))
        assertEquals(GuardDbPublishCutMain.intent, (GuardDbProcessAdmission.current() as GuardDbSentinelLoad.Valid).sentinel)
        assertEquals(listOf<Long>(), residueSizes(directory))
    }

    @Test fun `records at the record and pending names keep their admission outcome`() {
        val rows = listOf<Triple<String, (File, File) -> Unit, Outcome>>(
            Triple("no residue", { _, _ -> }, Outcome.ORDINARY),
            Triple("complete fsynced pending record resumes", { _, pending ->
                writeFsynced(pending, encodeGuardDbSentinel(GuardDbPublishCutMain.intent))
            }, Outcome.MAINTENANCE_SERVICE),
            Triple("unreadable pending record stays fail closed", { _, pending ->
                writeFsynced(pending, "malformed\n".toByteArray())
            }, Outcome.STRANDED),
            Triple("link at the pending record is neither followed nor deleted", { directory, pending ->
                Files.createSymbolicLink(pending.toPath(), File(directory, "missing").toPath())
            }, Outcome.STRANDED),
        )
        rows.forEachIndexed { index, (name, prepare, expected) ->
            val directory = temporary.newFolder("record-$index")
            val pending = File(directory, ".guard-db-maintenance.v1.pending")
            prepare(directory, pending)
            assertEquals(name, expected, reopen(directory))
            assertEquals(name, expected == Outcome.STRANDED, Files.exists(pending.toPath(), LinkOption.NOFOLLOW_LINKS))
            if (expected == Outcome.ORDINARY) assertArmsAgain(directory)
        }
    }

    @Test fun `a link at the staging name is removed at startup and never followed`() {
        val directory = temporary.newFolder("staging-link")
        val target = File(directory, "target").apply { writeText("kept") }
        Files.createSymbolicLink(File(directory, STAGING).toPath(), target.toPath())

        assertEquals(Outcome.ORDINARY, reopen(directory))
        assertEquals("kept", target.readText())
        assertArmsAgain(directory)
        assertEquals("kept", target.readText())
    }

    @Test fun `a failed directory sync after the move leaves a successor's staging file alone`() {
        val directory = temporary.newFolder("post-move-sync")
        val successor = File(directory, STAGING)
        // The sync runs after the move released the staging name; a successor publication takes it first.
        val store = GuardDbSentinelStore(
            directory,
            syncDirectory = { successor.createNewFile(); false },
            validateMarker = { it.isFile },
        )

        assertEquals(false, store.write(GuardDbPublishCutMain.intent))
        assertTrue("the successor's staging file was deleted", successor.exists())
    }

    private fun reopen(directory: File): Outcome {
        // The new process: one fresh store over the same directory, primed as attachBaseContext does.
        GuardDbProcessAdmission.prime(store(directory), GuardDbTerminalRetirementStore(directory, { true }, { it.isFile }))
        return when {
            GuardDbProcessAdmission.ordinaryMutationsAllowed() -> Outcome.ORDINARY
            GuardDbProcessAdmission.current() is GuardDbSentinelLoad.Valid -> Outcome.MAINTENANCE_SERVICE
            else -> Outcome.STRANDED
        }
    }

    /** The owner can arm again, and backup and staging no longer see a maintenance record. */
    private fun assertArmsAgain(directory: File) {
        val reopened = store(directory)
        assertEquals(false, reopened.present())
        assertEquals(listOf<Long>(), residueSizes(directory))
        assertTrue(reopened.write(GuardDbPublishCutMain.intent))
        assertEquals(GuardDbPublishCutMain.intent, (reopened.load() as GuardDbSentinelLoad.Valid).sentinel)
    }

    /** Sizes of every Guard marker file other than the record itself, whatever name the writer used. */
    private fun residueSizes(directory: File): List<Long> = directory.listFiles()!!
        .filter { it.name.startsWith(".guard-db-maintenance.v1.") }
        .map { it.length() }

    /**
     * Runs the real publisher in a child JVM whose libc write() is interposed: the first write into
     * [directory] transfers exactly [bytes] bytes and the process then gets SIGKILL, so the writer never
     * returns or cleans up.
     */
    private fun cutPublisher(directory: File, mode: String, bytes: Int) {
        assumeTrue("the write cut interposes libc and reads /proc: Linux hosts only", File("/proc/self/fd").isDirectory)
        val shim = compileWriteCutShim()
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
        try {
            assertTrue("publisher did not end within 60 s", process.waitFor(60, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText()
            // 128 + SIGKILL: the cut happened inside the publisher, before it could return or clean up.
            assertEquals("publisher was not cut: $output", 137, process.exitValue())
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    private fun compileWriteCutShim(): File {
        val library = File(temporary.root, "write-cut.so")
        if (library.isFile) return library
        val source = File(temporary.root, "write-cut.c").apply { writeText(WRITE_CUT_SHIM) }
        val compile = ProcessBuilder("cc", "-shared", "-fPIC", "-o", library.absolutePath, source.absolutePath, "-ldl")
            .redirectErrorStream(true).start()
        try {
            assertTrue("cc did not end within 60 s", compile.waitFor(60, TimeUnit.SECONDS))
            val output = compile.inputStream.bufferedReader().readText()
            assertEquals("cc failed: $output", 0, compile.exitValue())
        } finally {
            compile.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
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
        const val STAGING = ".guard-db-maintenance.v1.staging"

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
                    size_t done = 0;
                    if (keep > count) _exit(3); /* the record is shorter than the requested cut */
                    while (done < keep) {
                        ssize_t n = real_write(fd, (const char *) buf + done, keep - done);
                        if (n <= 0) _exit(4);
                        done += (size_t) n;
                    }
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
        hardened = true,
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
