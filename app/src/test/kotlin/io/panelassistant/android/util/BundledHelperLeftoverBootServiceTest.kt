package io.panelassistant.android.util

import io.panelassistant.android.util.BundledHelperShellFixtures.preCanonicalSystemRegistration
import io.panelassistant.android.util.BundledHelperShellFixtures.runCommand
import io.panelassistant.android.util.BundledHelperShellFixtures.writeExecutable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

    // The 17 imports of a Sonoff panel's root rc files (Android 8.1, read from init's view on two
    // panels), relative and two-property ones included; several name files that do not exist.
    private val stockImports = listOf(
        "/init.DOL{ro.hardware}.rc", "/init.DOL{ro.zygote}.rc", "/init.debug.rc", "/init.environ.rc",
        "/init.usb.configfs.rc", "/init.usb.rc", "/vendor/etc/init/hw/init.DOL{ro.hardware}.rc",
        "init.DOL{ro.board.platform}.rc", "init.DOL{ro.hardware}.bootmode.DOL{ro.boot.storagemedia}.rc",
        "init.DOL{ro.hardware}.environment.rc", "init.DOL{ro.hardware}.usb.rc", "init.DOL{ro.target.product}.rc",
        "init.box.samba.rc", "init.car.rc", "init.connectivity.rc", "init.optee.rc", "init.rockchip.rc",
    ).map { it.replace("DOL", "$") }
    private val stockRootFiles = listOf(
        "init.rk30board.rc", "init.zygote64_32.rc", "init.environ.rc", "init.usb.configfs.rc", "init.usb.rc",
        "init.rk3326.rc", "init.rk30board.bootmode.emmc.rc", "init.rk30board.environment.rc",
        "init.rk30board.usb.rc", "init.connectivity.rc", "init.optee.rc", "init.rockchip.rc",
    )
    private val stockInitRc = stockImports.joinToString("\n", postfix = "\n") { "import $it" } + """

        service ueventd /sbin/ueventd
            class core
            critical
            seclabel u:r:ueventd:s0 \
                     # a continuation line, as nine stock lines are
    """.trimIndent() + "\n"

    /** The su shell's view is [root]; init's is [init], a separate tree, as on a panel with its own namespace. */
    private class Panel(val root: File) {
        val init = File(root, "proc/1/root")
        val calls = File(root, "stop-calls")
        val propReads = File(root, "prop-calls")
        val state = File(root, "svc-state")
        val props = File(root, "props")
        val registration = File(init, "system/etc/init/hapaneld-helper.rc")
        fun initFile(path: String) = File(init, path).apply { parentFile!!.mkdirs() }
        fun stopCalls(): List<String> = if (calls.isFile) calls.readLines() else emptyList()
        fun propCalls(): List<String> = if (propReads.isFile) propReads.readLines() else emptyList()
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
            panel.props.writeText(
                "ro.hardware=rk30board\nro.zygote=zygote64_32\nro.board.platform=rk3326\n" +
                    "ro.boot.storagemedia=emmc\nro.target.product=tablet\n",
            )
            val bin = File(root, "system/bin").apply { mkdirs() }
            writeExecutable(File(bin, "getprop"), """
                #!/bin/sh
                printf '%s\n' "${'$'}1" >> '${panel.propReads.absolutePath}'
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
            stockRootFiles.forEach { panel.initFile(it).writeText("on boot\n    write /proc/sys/x 1\n") }
            panel.initFile("vendor/etc/init/vendor-thing.rc").writeText("service vendor_thing /vendor/bin/x\n")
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
        withPanel("running", "running", "restarting") { panel ->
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
            assertEquals(
                "already stopped leaves without reading boot or import properties",
                listOf("init.svc.hapaneld_helper"),
                panel.propCalls(),
            )
        }
        withPanel("restarting", "stopped") { panel ->
            panel.leftover()
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
        withPanel("restarting") { panel ->
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
            assertEquals(emptyList<String>(), panel.propCalls())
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
            // init's tokenizer drops quotes, resolves backslash escapes and joins continuation lines.
            "init.optee.rc" to "service \"hapaneld_helper\" /system/bin/helper\n",
            "init.rockchip.rc" to "service hapaneld\\_helper /system/bin/helper\n",
            "init.connectivity.rc" to "service hapaneld_\\\n        helper /system/bin/helper\n",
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

    @Test fun `an import this cannot account for leaves the service alone`() {
        val cases = listOf<Pair<String, (Panel) -> Unit>>(
            "import /data/local/extra.rc" to { p -> p.initFile("data/local/extra.rc").writeText("on boot\n") },
            "import /system/etc/other/extra.rc" to { p -> p.initFile("system/etc/other/extra.rc").writeText("on boot\n") },
            "import /init.extra.conf" to { p -> p.initFile("init.extra.conf").writeText("on boot\n") },
            "import /system/etc/init/../../../data/extra.rc" to { _ -> },
            // A property can carry a path anywhere: resolved as init would, never as a wildcard.
            "import /init.DOL{ro.board.platform}.rc" to { p ->
                p.props.appendText("ro.board.platform=x/../../data/extra\n")
            },
            "import /init.DOL{ro.unset:-rk3326}.rc" to { _ -> },
            "import /init.DOLro.hardware.rc" to { _ -> },
            "import \"/data/local/extra.rc\"" to { _ -> },
            "imp\\ort /data/local/extra.rc" to { _ -> },
            // A carriage return, bare or after a backslash, joins or splits tokens for init.
            "imp\\\rort /data/local/extra.rc" to { p -> p.initFile("data/local/extra.rc").writeText("on boot\n") },
            "imp\rort /data/local/extra.rc" to { p -> p.initFile("data/local/extra.rc").writeText("on boot\n") },
            // A comment ends at its line's end: a trailing backslash does not carry it onto the next line.
            "# a note ending in a backslash \\\nimport /data/local/extra.rc" to { p ->
                p.initFile("data/local/extra.rc").writeText("on boot\n")
            },
            "on boot # a note \\\nimport /data/local/extra.rc" to { p ->
                p.initFile("data/local/extra.rc").writeText("on boot\n")
            },
            "import /vendor/etc/init/hw/helper.rc" to { p ->
                // A linked directory: the file is regular, but the path resolves outside what this listed.
                val elsewhere = p.initFile("data/hw/helper.rc").apply { writeText("on boot\n") }.parentFile!!
                Files.createSymbolicLink(p.initFile("vendor/etc/init/hw").toPath(), elsewhere.toPath())
            },
        ).map { (line, setUp) -> line.replace("DOL", "$") to setUp }
        cases.forEach { (line, setUp) ->
            withPanel("restarting") { panel ->
                panel.leftover()
                setUp(panel)
                panel.initFile("init.rc").appendText("$line\n")
                assertEquals(line, 0, panel.run())
                assertEquals(line, emptyList<String>(), panel.stopCalls())
            }
        }
    }

    @Test fun `a boot configuration this does not read leaves the service alone`() {
        withPanel("restarting") { panel ->
            panel.leftover()
            panel.props.appendText("ro.boot.init_rc=/init.alt.rc\n")
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
        withPanel("restarting") { panel ->
            panel.leftover()
            val real = panel.initFile("data/vendor-init").apply { mkdirs() }
            val vendorInit = panel.initFile("vendor/etc/init")
            vendorInit.deleteRecursively()
            Files.createSymbolicLink(vendorInit.toPath(), real.toPath())
            assertEquals(0, panel.run())
            assertEquals(emptyList<String>(), panel.stopCalls())
        }
    }

    @Test fun `the stock imports resolve inside and the stop goes ahead`() {
        // Every stock import is a listed file, or names one that does not exist and so defines nothing.
        withPanel("restarting") { panel ->
            panel.leftover()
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
        val latch = LeftoverBootServiceLatch(dispatch = Runnable::run) { runs++; outcomes.removeFirst() }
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
        LeftoverBootServiceLatch(dispatch = Runnable::run) { runs++; true }
            .afterCheck(BundledHelperInstaller.Result.INSTALLED)
        assertEquals(1, runs)
    }

    @Test fun `afterCheck returns without waiting for the leftover service check to finish`() {
        val callerReturned = AtomicBoolean(false)
        val allowFinish = CountDownLatch(1)
        val finished = CountDownLatch(1)
        var ranOffCallerThread = false
        var workerThread: Thread? = null
        var runs = 0
        val latch = LeftoverBootServiceLatch {
            runs++
            workerThread = Thread.currentThread()
            allowFinish.await(2, TimeUnit.SECONDS)
            ranOffCallerThread = callerReturned.get()
            finished.countDown()
            true
        }
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        callerReturned.set(true)
        allowFinish.countDown()
        assertTrue("background check finishes", finished.await(5, TimeUnit.SECONDS))
        workerThread!!.join(5_000)
        assertFalse("worker thread exited after settling", workerThread!!.isAlive)
        assertTrue("caller must not wait for the check to finish", ranOffCallerThread)
        assertEquals("ha-paneld-leftover-boot-service", workerThread!!.name)
        assertEquals(1, runs)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("settled check is not repeated", 1, runs)
    }

    @Test fun `concurrent checks coalesce while a replacement in flight runs again afterwards`() {
        val queued = ArrayDeque<Runnable>()
        var runs = 0
        var latchRef: LeftoverBootServiceLatch? = null
        val latch = LeftoverBootServiceLatch(dispatch = { queued.addLast(it) }) {
            runs++
            if (runs == 1) {
                // While the first check is in flight, another ALREADY_CURRENT coalesces and INSTALLED re-arms.
                latchRef!!.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
                latchRef!!.afterCheck(BundledHelperInstaller.Result.INSTALLED)
            }
            true
        }
        latchRef = latch
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("at most one worker is dispatched while a run is queued", 1, queued.size)
        queued.removeFirst().run()
        assertEquals("first run plus the re-armed run behind INSTALLED", 2, runs)
        assertEquals("re-armed run ran on the same worker without a second dispatch", 0, queued.size)
        latch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("settled after the re-armed run", 0, queued.size)
    }

    @Test fun `a throwing check or dispatch leaves the latch retryable`() {
        var stopCalls = 0
        val throwingStop = LeftoverBootServiceLatch(dispatch = Runnable::run) {
            stopCalls++
            if (stopCalls == 1) throw IllegalStateException("boom")
            true
        }
        throwingStop.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals(1, stopCalls)
        throwingStop.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("a check that threw stays unsettled and retries", 2, stopCalls)
        throwingStop.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("settled once the retry succeeds", 2, stopCalls)

        var dispatchCalls = 0
        var runCalls = 0
        val throwingDispatch = LeftoverBootServiceLatch(dispatch = { task ->
            dispatchCalls++
            if (dispatchCalls == 1) throw IllegalStateException("cannot start thread")
            task.run()
        }) {
            runCalls++
            true
        }
        throwingDispatch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals(1, dispatchCalls)
        assertEquals(0, runCalls)
        throwingDispatch.afterCheck(BundledHelperInstaller.Result.ALREADY_CURRENT)
        assertEquals("a failed dispatch clears running so the next check retries", 2, dispatchCalls)
        assertEquals(1, runCalls)
    }
}
