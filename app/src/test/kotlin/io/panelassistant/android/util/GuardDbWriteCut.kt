package io.panelassistant.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/** Kills a real Guard record writer part-way through its first write into a directory. */
internal object GuardDbWriteCut {
    /**
     * Runs [publisher] in a child JVM whose libc write() is interposed: the first write into
     * [directory] transfers exactly [bytes] bytes and the process then gets SIGKILL, so the writer never
     * returns or cleans up. [scratch] holds the compiled shim.
     */
    fun run(scratch: File, directory: File, publisher: Class<*>, argument: String, bytes: Int) {
        assumeTrue("the write cut interposes libc and reads /proc: Linux hosts only", File("/proc/self/fd").isDirectory)
        val shim = compileShim(scratch)
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val command = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"),
            publisher.name, directory.absolutePath, argument,
        ).apply {
            environment()["LD_PRELOAD"] = shim.absolutePath
            environment()["CUT_PATH"] = directory.absolutePath + "/"
            environment()["CUT_BYTES"] = bytes.toString()
        }
        // 128 + SIGKILL: the cut happened inside the publisher, before it could return or clean up.
        expectExit(command, "publisher", 137)
    }

    private fun compileShim(scratch: File): File {
        val library = File(scratch, "write-cut.so")
        if (library.isFile) return library
        val source = File(scratch, "write-cut.c").apply { writeText(SHIM) }
        val command = ProcessBuilder("cc", "-shared", "-fPIC", "-o", library.absolutePath, source.absolutePath, "-ldl")
        expectExit(command, "cc", 0)
        return library
    }

    private fun expectExit(command: ProcessBuilder, name: String, expectedExit: Int) {
        val process = command.redirectErrorStream(true).start()
        try {
            assertTrue("$name did not end within 60 s", process.waitFor(60, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals("$name exited unexpectedly: $output", expectedExit, process.exitValue())
        } finally {
            process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
        }
    }

    private val SHIM = """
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
