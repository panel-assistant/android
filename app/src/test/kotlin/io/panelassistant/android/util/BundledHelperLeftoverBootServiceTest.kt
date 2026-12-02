package io.panelassistant.android.util

import io.panelassistant.android.util.BundledHelperShellFixtures.preCanonicalSystemRegistration
import io.panelassistant.android.util.BundledHelperShellFixtures.runCommand
import io.panelassistant.android.util.BundledHelperShellFixtures.writeExecutable
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    // The imports a Sonoff panel's /init.rc carries (Android 8.1, read from init's view on the panels).
    private val stockInitRc = """
        import /init.environ.rc
        import /init.usb.rc
        import /init.${'$'}{ro.hardware}.rc
        import /vendor/etc/init/hw/init.${'$'}{ro.hardware}.rc
        import /init.usb.configfs.rc
        import /init.${'$'}{ro.zygote}.rc

        service ueventd /sbin/ueventd
            class core
    """.trimIndent() + "\n"

    /** The su shell's view is [root]; init's is [init], a separate tree, as on a panel with its own namespace. */
    private class Panel(val root: File) {
        val init = File(root, "proc/1/root")
        val calls = File(root, "stop-calls")
        val state = File(root, "svc-state")
        val props = File(root, "props")
        val registration = File(init, "system/etc/init/hapaneld-helper.rc")
        fun initFile(path: String) = File(init, path).apply { parentFile!!.mkdirs() }
        fun stopCalls(): List<String> = if (calls.isFile) calls.readLines() else emptyList()
        fun run(): Int = runCommand(leftoverBootServiceStopCommand(root.absolutePath)).exitCode
    }

    /**
     * A fake init: getprop prints the next line of svc-state for the service (the last line repeats) and
     * `name=value` lines of props for anything else; stop records its argument and, when [stopTakes],
     * leaves the service stopped.
     */
    private fun withPanel(vararg states: String, stopTakes: Boolean = true, block: (Panel) -> Unit) {
        val root = Files.createTempDirectory("leftover-boot-service").toFile()
        try {
            val panel = Panel(root)
            panel.state.writeText(states.joinToString("\n", postfix = "\n"))
            panel.props.writeText("ro.hardware=rk30board\nro.zygote=zygote64_32\n")
            val bin = File(root, "system/bin").apply { mkdirs() }
            writeExecutable(File(bin, "getprop"), """
                #!/bin/sh
                if [ "${'$'}1" != init.svc.hapaneld_helper ]; then
                  sed -n "s/^${'$'}1=//p" '${panel.props.absolutePath}'; exit 0
                fi
                f='${panel.state.absolutePath}'
                head -n 1 "${'$'}f"
                [ "${'$'}(wc -l < "${'$'}f")" -le 1 ] || { tail -n +2 "${'$'}f" > "${'$'}f.next"; mv "${'$'}f.next" "${'$'}f"; }
            """.trimIndent() + "\n", 755)
            writeExecutable(File(bin, "stop"), """
                #!/bin/sh
                printf '%s\n' "${'$'}*" >> '${panel.calls.absolutePath}'
                ${if (stopTakes) "echo stopped > '${panel.state.absolutePath}'" else ":"}
            """.trimIndent() + "\n", 755)
            panel.initFile("init.rc").writeText(stockInitRc)
            panel.initFile("init.rk30board.rc").writeText("on boot\n    write /proc/sys/x 1\n")
            panel.initFile("vendor/etc/init/hw/init.rk30board.rc").writeText("service vendor_thing /vendor/bin/x\n")
            panel.initFile("system/etc/init/bootstat.rc").writeText("service bootstat /system/bin/bootstat\n")
            block(panel)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun Panel.leftover() = writeExecutable(registration, provisionedRegistration, 644)

    @Test fun `the exact leftover rc retried by init is stopped and confirmed stopped`() {
        withPanel("restarting") { panel ->
            panel.leftover()
            // A later provisioner run left an identical copy beside it on some panels.
            writeExecutable(File(panel.registration.path + ".new"), provisionedRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `a fork caught mid-start is waited out and then stopped`() {
        withPanel("running", "restarting") { panel ->
            panel.leftover()
            assertEquals(0, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `a service init keeps running is never stopped`() {
        // If init could exec the rc on some panel, its service would be the working helper.
        withPanel("running") { panel ->
            panel.leftover()
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
    }

    @Test fun `an already stopped service and a panel without the rc need nothing`() {
        withPanel("stopped") { panel ->
            panel.leftover()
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
                p.leftover()
                writeExecutable(File(p.registration.path + ".new"), preCanonicalSystemRegistration, 644)
            },
            "link to the exact bytes" to { p ->
                val target = p.initFile("elsewhere.txt")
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

    @Test fun `another definition of the service anywhere init reads leaves it alone`() {
        // Android 8.1 keeps the first definition it parses, and /init.rc comes first: that one may be a working helper.
        val elsewhere = listOf(
            "init.rc" to stockInitRc + preCanonicalSystemRegistration,
            "init.rk30board.rc" to preCanonicalSystemRegistration,
            "system/etc/init/other-helper.rc" to preCanonicalSystemRegistration,
            "vendor/etc/init/hapaneld-helper.rc" to provisionedRegistration,
            "vendor/etc/init/hw/init.rk30board.rc" to "  service  hapaneld_helper /vendor/bin/helper\n",
            "odm/etc/init/helper.rc" to preCanonicalSystemRegistration,
            "product/etc/init/helper.rc" to preCanonicalSystemRegistration,
        )
        elsewhere.forEach { (path, text) ->
            withPanel("restarting") { panel ->
                panel.leftover()
                panel.initFile(path).writeText(text)
                assertEquals(path, 0, panel.run())
                assertEquals(path, emptyList<String>(), panel.stopCalls())
            }
        }
    }

    @Test fun `an import from outside the places this reads leaves the service alone`() {
        val imports = listOf(
            "import /data/local/extra.rc",
            "import /system/etc/other/extra.rc",
            "import /system/etc/init/../../../data/extra.rc",
            // A property can carry a path anywhere: resolved as init would, not as a wildcard.
            "import /init.${'$'}{ro.board.platform}.rc",
        )
        imports.forEach { line ->
            withPanel("restarting") { panel ->
                panel.leftover()
                panel.props.appendText("ro.board.platform=x/../../data/extra\n")
                panel.initFile("init.rc").appendText("$line\n")
                assertEquals(line, 0, panel.run())
                assertEquals(line, emptyList<String>(), panel.stopCalls())
            }
        }
        // The stock imports, root-level and vendor hw, resolve inside and do not hold the stop back.
        withPanel("restarting") { panel ->
            panel.leftover()
            panel.props.appendText("ro.board.platform=rk3326\n")
            panel.initFile("init.rc").appendText("import init.${'$'}{ro.board.platform}.rc\n")
            assertEquals(0, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `only init's view counts, not the su shell's`() {
        withPanel("restarting") { panel ->
            // The su shell sees the exact leftover; init sees another canonical rc at the same path.
            writeExecutable(File(panel.root, "system/etc/init/hapaneld-helper.rc").apply { parentFile!!.mkdirs() },
                provisionedRegistration, 644)
            writeExecutable(panel.registration, preCanonicalSystemRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
        withPanel("restarting") { panel ->
            // Only the su shell has the rc: init has no such service, nothing to stop.
            writeExecutable(File(panel.root, "system/etc/init/hapaneld-helper.rc").apply { parentFile!!.mkdirs() },
                provisionedRegistration, 644)
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
    }

    @Test fun `an unreadable state or init view is tried again, not settled`() {
        listOf("", "stopping").forEach { state ->
            withPanel(state) { panel ->
                panel.leftover()
                assertEquals("state '$state'", 1, panel.run())
                assertEquals(emptyList<String>(), panel.stopCalls())
            }
        }
        withPanel("restarting") { panel ->
            panel.init.deleteRecursively()
            assertEquals("no init view", 1, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
    }

    @Test fun `a stop init does not carry out is reported so the next check tries again`() {
        withPanel("restarting", stopTakes = false) { panel ->
            panel.leftover()
            assertEquals(1, panel.run())
            assertEquals(listOf("hapaneld_helper"), panel.stopCalls())
        }
    }

    @Test fun `no root settles at once, a su that does not answer is tried again`() {
        var stops = 0
        assertTrue(stopLeftoverBootService({ true }, { error("not probed") }) { stops++; false })
        assertFalse(stopLeftoverBootService({ false }, { false }) { stops++; true })
        assertEquals(0, stops)
        assertTrue(stopLeftoverBootService({ false }, { true }) { stops++; true })
        assertEquals(1, stops)
    }

    @Test fun `the stop runs once per process behind a serving helper and again after an in-process replacement`() {
        val outcomes = ArrayDeque(listOf(false, true, true))
        var runs = 0
        val latch = LeftoverBootServiceLatch { runs++; outcomes.removeFirst() }
        val excluded = BundledHelperInstaller.Result.values().filter {
            it != BundledHelperInstaller.Result.ALREADY_CURRENT && it != BundledHelperInstaller.Result.INSTALLED
        }
        excluded.forEach { latch.afterCheck(it) }
        assertEquals("no serving helper, no stop, even while unsettled", 0, runs)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("first serving check runs it", 1, runs)
        excluded.forEach { latch.afterCheck(it) }
        assertEquals("still unsettled, but no serving helper", 1, runs)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("unconfirmed, so the next serving check tries again", 2, runs)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("settled, so it is not repeated", 2, runs)
        latch.afterCheck(BundledHelperInstaller.Result.INSTALLED)
        assertEquals("a helper replaced in this process re-arms it", 3, runs)
    }

    @Test fun `a fresh install is followed by the stop too`() {
        var runs = 0
        LeftoverBootServiceLatch { runs++; true }.afterCheck(BundledHelperInstaller.Result.INSTALLED)
        assertEquals(1, runs)
    }
}
