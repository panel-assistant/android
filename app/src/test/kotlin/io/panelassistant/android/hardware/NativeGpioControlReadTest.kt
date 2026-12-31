package io.panelassistant.android.hardware

import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Compiles the shipped `gpio_control_jni.c` against a simulated driver and reads levels through the function
 * the app calls. Vendor kernels answer a read in one of two ways, and index 1 (IO-2) alone cannot tell them apart.
 */
class NativeGpioControlReadTest {

    @Test fun everyIndexReadsBackItsLevelUnderBothDriverConventions() {
        val expected = listOf("A", "B").flatMap { convention ->
            (0..15).map { levels -> "$convention $levels: " + (0..3).joinToString(" ") { "${levels shr it and 1}" } }
        }
        assertEquals(expected, simulate("levels"))
    }

    @Test fun anUndecidedIndex1StaysUnreadableWhenTheRelayCannotSettleIt() {
        // A failed relay read, then a relay reply that fits neither convention. Neither may become a level.
        val levels = simulate("undecided").map(String::toInt)
        assertEquals(2, levels.size)
        assertTrue("$levels", levels.all { it < 0 })
    }

    private fun simulate(mode: String): List<String> {
        val scratch = scratchDirectory("gpio-control-read").toFile()
        try {
            File(scratch, "jni.h").writeText(JNI_STUB)
            val source = File(scratch, "driver.c").apply { writeText(DRIVER) }
            val program = File(scratch, "driver")
            val shipped = TestSources.appFile("src/main/cpp/gpio_control_jni.c").parentFile
            run("cc", "-I", scratch.path, "-I", shipped.path, "-o", program.path, source.path)
            return run(program.path, mode).lines().filter(String::isNotEmpty)
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        try {
            assertTrue("${command.first()} did not end within 60 s", process.waitFor(60, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals("${command.first()} failed: $output", 0, process.exitValue())
            return output
        } finally {
            process.destroyForcibly()
        }
    }

    private companion object {
        val JNI_STUB = """
            typedef void *JNIEnv;
            typedef void *jobject;
            typedef int jint;
            typedef unsigned char jboolean;
            #define JNIEXPORT
            #define JNICALL
            #define JNI_TRUE 1
            #define JNI_FALSE 0
        """.trimIndent()

        val DRIVER = """
            #include <errno.h>
            #include <fcntl.h>
            #include <stdio.h>
            #include <string.h>
            #include <sys/ioctl.h>
            #include <unistd.h>

            static char convention;
            static int levels;
            static int relay_fault; /* 1: index 2 fails to read; 2: it answers with no valid level */

            static int fake_open(const char *path, int flags) { (void)path; (void)flags; return 7; }
            static int fake_close(int fd) { (void)fd; return 0; }
            static int fake_ioctl(int fd, unsigned long cmd, int *arg) {
                int level = levels >> *arg & 1;
                if (fd != 7 || cmd != 0x80000000UL) { errno = EINVAL; return -1; }
                if (*arg == 2 && relay_fault == 1) { errno = EIO; return -1; }
                if (*arg == 2 && relay_fault == 2) return 9;
                if (convention == 'A') return level;
                *arg = level;
                return 0;
            }
            #define open fake_open
            #define close fake_close
            #define ioctl fake_ioctl
            #include "gpio_control_jni.c"

            static int read_level(int gpio) {
                return Java_io_panelassistant_android_hardware_NativeGpioControl_nativeRead(0, 0, gpio);
            }

            int main(int argc, char **argv) {
                if (argc == 2 && strcmp(argv[1], "undecided") == 0) {
                    convention = 'A';
                    for (relay_fault = 1; relay_fault <= 2; relay_fault++) printf("%d\n", read_level(1));
                    return 0;
                }
                for (const char *c = "AB"; *c; c++) {
                    convention = *c;
                    for (levels = 0; levels < 16; levels++)
                        printf("%c %d: %d %d %d %d\n", convention, levels,
                               read_level(0), read_level(1), read_level(2), read_level(3));
                }
                return 0;
            }
        """.trimIndent()
    }
}
