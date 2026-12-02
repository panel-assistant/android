package io.panelassistant.android.util

import io.panelassistant.android.util.BundledHelperShellFixtures.preCanonicalSystemRegistration
import io.panelassistant.android.util.BundledHelperShellFixtures.runCommand
import io.panelassistant.android.util.BundledHelperShellFixtures.writeExecutable
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

/** A panel updated in place, its helper serving, stops init's retry of the deleted provisioner's rc. */
class BundledHelperLeftoverBootServiceTest {
    // Byte for byte the rc the deleted provisioner installed (131 bytes, sha256 33055e49), as on the panels.
    private val provisionedRegistration = """
        service hapaneld_helper /data/local/hapaneld-helper --supervise
            class main
            user root
            group root
            seclabel u:r:su:s0
    """.trimIndent() + "\n"

    private class Panel(val root: File) {
        val calls = File(root, "stop-calls")
        val state = File(root, "svc-state")
        val registration = File(root, "system/etc/init/hapaneld-helper.rc")
        fun stopCalls(): List<String> = if (calls.isFile) calls.readLines() else emptyList()
        fun run(): Int = runCommand(leftoverBootServiceStopCommand(root.absolutePath)).exitCode
    }

    /**
     * A fake init: getprop prints the next line of svc-state each call (the last line repeats), and stop
     * records its argument and, when [stopTakes], leaves the service stopped.
     */
    private fun withPanel(vararg states: String, stopTakes: Boolean = true, block: (Panel) -> Unit) {
        val root = Files.createTempDirectory("leftover-boot-service").toFile()
        try {
            val panel = Panel(root)
            panel.state.writeText(states.joinToString("\n", postfix = "\n"))
            val bin = File(root, "system/bin").apply { mkdirs() }
            writeExecutable(File(bin, "getprop"), """
                #!/bin/sh
                [ "${'$'}1" = init.svc.hapaneld_helper ] || exit 0
                f='${panel.state.absolutePath}'
                head -n 1 "${'$'}f"
                [ "${'$'}(wc -l < "${'$'}f")" -le 1 ] || { tail -n +2 "${'$'}f" > "${'$'}f.next"; mv "${'$'}f.next" "${'$'}f"; }
            """.trimIndent() + "\n", 755)
            writeExecutable(File(bin, "stop"), """
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> '${panel.calls.absolutePath}'
                ${if (stopTakes) "echo stopped > '${panel.state.absolutePath}'" else ":"}
            """.trimIndent() + "\n", 755)
            panel.registration.parentFile!!.mkdirs()
            block(panel)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun `the exact leftover rc retried by init is stopped and confirmed stopped`() {
        withPanel("restarting") { panel ->
            writeExecutable(panel.registration, provisionedRegistration, 644)
            // A later provisioner run left an identical copy beside it on some panels.
            writeExecutable(File(panel.registration.path + ".new"), provisionedRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `a fork caught mid-start is waited out and then stopped`() {
        withPanel("running", "restarting") { panel ->
            writeExecutable(panel.registration, provisionedRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `a service init keeps running is never stopped`() {
        // If init could exec the rc on some panel, its service would be the working helper.
        withPanel("running") { panel ->
            writeExecutable(panel.registration, provisionedRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
    }

    @Test fun `an already stopped service and a panel without the rc need nothing`() {
        withPanel("stopped") { panel ->
            writeExecutable(panel.registration, provisionedRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
        withPanel("restarting") { panel ->
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
    }

    @Test fun `any rc other than the exact leftover may boot the working helper and is left alone`() {
        val layouts: List<Pair<String, (Panel) -> Unit>> = listOf(
            "system copy rc" to { p -> writeExecutable(p.registration, preCanonicalSystemRegistration, 644) },
            "same size, other bytes" to { p ->
                writeExecutable(p.registration, provisionedRegistration.replace("class main", "class core"), 644)
            },
            "different mode" to { p -> writeExecutable(p.registration, provisionedRegistration, 755) },
            "different sibling" to { p ->
                writeExecutable(p.registration, provisionedRegistration, 644)
                writeExecutable(File(p.registration.path + ".new"), preCanonicalSystemRegistration, 644)
            },
            "vendor copy" to { p ->
                writeExecutable(p.registration, provisionedRegistration, 644)
                val vendor = File(p.root, "vendor/etc/init/hapaneld-helper.rc").apply { parentFile!!.mkdirs() }
                writeExecutable(vendor, provisionedRegistration, 644)
            },
            "link to the exact bytes" to { p ->
                val target = File(p.root, "elsewhere.rc")
                writeExecutable(target, provisionedRegistration, 644)
                Files.createSymbolicLink(p.registration.toPath(), target.toPath())
            },
        )
        layouts.forEach { (name, layout) ->
            withPanel("restarting") { panel ->
                layout(panel)
                assertEquals(name, 0, panel.run())
                assertEquals(name, emptyList<String>(), panel.stopCalls())
            }
        }
    }

    @Test fun `a stop init does not carry out is reported so the next check tries again`() {
        withPanel("restarting", stopTakes = false) { panel ->
            writeExecutable(panel.registration, provisionedRegistration, 644)
            assertEquals(1, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `the stop runs once per process behind a serving helper and again after an in-process replacement`() {
        val outcomes = ArrayDeque(listOf(false, true, true))
        var runs = 0
        val latch = LeftoverBootServiceLatch { runs++; outcomes.removeFirst() }
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("first serving check runs it", 1, runs)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("unconfirmed, so the next check tries again", 2, runs)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("settled, so it is not repeated", 2, runs)
        BundledHelperInstaller.Result.values()
            .filter { it != BundledHelperInstaller.Result.ALREADY_CURRENT && it != BundledHelperInstaller.Result.INSTALLED }
            .forEach { latch.afterCheck(it) }
        assertEquals("no serving helper, no stop", 2, runs)
        latch.afterCheck(BundledHelperInstaller.Result.INSTALLED)
        assertEquals("a helper replaced in this process re-arms it", 3, runs)
    }

    @Test fun `a fresh install is followed by the stop too`() {
        var runs = 0
        LeftoverBootServiceLatch { runs++; true }.afterCheck(BundledHelperInstaller.Result.INSTALLED)
        assertEquals(1, runs)
    }
}
