package io.panelassistant.android

import android.content.ContextWrapper
import android.hardware.ProximitySensorManager
import android.hardware.Sensor
import android.net.LocalSocket
import android.os.SystemClock
import io.panelassistant.android.MdnsResponderTestSupport.LOOPBACK
import io.panelassistant.android.MdnsResponderTestSupport.RUN
import io.panelassistant.android.MdnsResponderTestSupport.SECONDARY_LOOPBACK
import io.panelassistant.android.MdnsResponderTestSupport.readOnlyPreferences
import io.panelassistant.android.bluetooth.PanelBleScanLoopTest
import io.panelassistant.android.control.CountingSuLaunch
import io.panelassistant.android.control.SuShell
import io.panelassistant.android.control.ZigbeeContainmentResult
import io.panelassistant.android.control.ZigbeeGatewayHealthSource
import io.panelassistant.android.control.ZigbeeGatewayLayout
import io.panelassistant.android.control.ZigbeeGatewayObservation
import io.panelassistant.android.control.ZigbeeHealthMonitor
import io.panelassistant.android.device.EvdevButton
import io.panelassistant.android.input.EvdevButtonClient
import io.panelassistant.android.sensors.ExCtlHumanPresenceClient
import io.panelassistant.android.sensors.ExCtlHumanPresenceReader
import io.panelassistant.android.sensors.GpioProximityClient
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.sensors.HaExactEntityConnection
import io.panelassistant.android.sensors.HaExactEntityStreamOwner
import io.panelassistant.android.sensors.HaExactEntityStreamTransport
import io.panelassistant.android.sensors.HaExactSocketMessage
import io.panelassistant.android.sensors.Vi530xProximityClient
import io.panelassistant.android.sensors.proximityReporter
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.util.HelperIdentities
import io.panelassistant.android.util.HelperLogcatOpenResult
import io.panelassistant.android.util.IdentityAdmittingHelperClient
import io.panelassistant.android.util.LocalSocketHelperTransport
import io.panelassistant.android.util.SingleFlightExecutor
import io.panelassistant.android.util.openRootAbstractSocket
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.jmdns.JmDNS
import javax.jmdns.impl.DNSTaskStarter
import javax.jmdns.impl.JmDNSImpl
import javax.jmdns.impl.tasks.state.Announcer
import javax.jmdns.impl.tasks.state.Canceler
import javax.jmdns.impl.tasks.state.Prober
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The long-lived owners that hold threads, sockets, processes or listeners, each cycled through every way it ends. */
internal class ServicesChurnTest : PanelRuntimeRig() {
    @After fun disconnect() { LocalSocket.server = null }

    // ---- mDNS ----

    @Test fun `mDNS responders end with their threads however they close`() {
        val locks = AtomicInteger()
        var latest: JmDNS? = null
        var refuse = false
        val advertiser = MdnsAdvertiser(
            context = ContextWrapper(null),
            config = Config(readOnlyPreferences()),
            runtimePanelId = "services-churn-$RUN",
            runtimeFriendlyName = "Services Churn",
            runtimeHttpPort = 8888,
            acquireMulticastLock = { locks.incrementAndGet(); { locks.decrementAndGet() } },
            discoveryId = { null },
            refreshIntervalMs = TimeUnit.HOURS.toMillis(1),
            createDns = { address, name ->
                if (refuse) throw IOException("no such address")
                MdnsSendRetryDns(address, name).also { latest = it }
            },
        )
        /** Runs [action], which must bring up a new responder, and returns that one. */
        fun starts(action: () -> Unit): JmDNSImpl {
            val before = latest
            action()
            assertTrue("a new responder started", latest !== before)
            return latest as JmDNSImpl
        }
        // JmDNS sends each probe, announcement and goodbye three times. Shorten only the waits between them.
        DNSTaskStarter.Factory.setClassDelegate(::QuickPackets)
        try {
            Churn.assertFlat(25, Churn.threads(), Churn.openFiles(), Churn.Gauge("multicast locks") { locks.get().toLong() }) { index ->
                val secondary = starts { advertiser.start(LOOPBACK, SECONDARY_LOOPBACK) }
                secondary.close() // as JmDNS closes itself when a reply cannot be sent
                starts { advertiser.start(LOOPBACK, SECONDARY_LOOPBACK) }
                starts { advertiser.start(SECONDARY_LOOPBACK) }.close()
                val reopening = starts { advertiser.start(LOOPBACK) }
                // As JmDNS reopens a socket that failed. It takes two seconds, so not every time.
                if (index % 5 == 0) {
                    reopening.recover()
                    awaitReopening(reopening)
                }
                starts { advertiser.start(SECONDARY_LOOPBACK) }
                assertTrue(
                    "the old responder has finished reopening before its successor starts",
                    reopeningThreads(reopening).isEmpty(),
                )
                assertNull("the old responder holds no socket", reopening.socket)
                refuse = true
                advertiser.start(LOOPBACK)
                refuse = false
                starts { advertiser.ensureStarted() }
                advertiser.stop()
            }
        } finally {
            advertiser.stop()
            DNSTaskStarter.Factory.setClassDelegate(null)
        }
    }

    @Test fun `an interrupted stop still closes an mDNS responder that is reopening its socket`() {
        var created: JmDNS? = null
        val advertiser = MdnsAdvertiser(
            context = ContextWrapper(null),
            config = Config(readOnlyPreferences()),
            runtimePanelId = "services-interrupt-$RUN",
            runtimeFriendlyName = "Services Interrupt",
            runtimeHttpPort = 8888,
            acquireMulticastLock = { {} },
            discoveryId = { null },
            refreshIntervalMs = TimeUnit.HOURS.toMillis(1),
            createDns = { address, name -> MdnsSendRetryDns(address, name).also { created = it } },
        )
        val reopen = CountDownLatch(1)
        DNSTaskStarter.Factory.setClassDelegate { QuickPackets(it, hold = { reopen.await() }) }
        try {
            advertiser.start(LOOPBACK)
            val dns = created as JmDNSImpl
            dns.recover()
            awaitReopening(dns)
            val stillInterrupted = AtomicBoolean()
            val stopping = Thread { advertiser.stop(); stillInterrupted.set(Thread.currentThread().isInterrupted) }
            stopping.start()
            await("the stop to wait for JmDNS") {
                val stack = stopping.stackTrace
                stack.any { it.className == Thread::class.java.name && it.methodName == "join" } &&
                    stack.any { it.methodName == "closeResponder" }
            }
            stopping.interrupt()
            await("the stop to take the interrupt") { !stopping.isInterrupted }
            reopen.countDown()
            stopping.join(30_000)
            assertTrue("the stop ended", !stopping.isAlive)
            await("JmDNS to finish reopening") { reopeningThreads(dns).isEmpty() }
            assertNull("the responder holds no socket", dns.socket)
            assertTrue("the interrupt is kept for the caller", stillInterrupted.get())
        } finally {
            reopen.countDown()
            advertiser.stop()
            DNSTaskStarter.Factory.setClassDelegate(null)
        }
    }

    private fun reopeningThreads(dns: JmDNSImpl) =
        Thread.getAllStackTraces().keys.filter { it.name == "${dns.name}.recover()" }

    /** Waits until JmDNS has sent its goodbye and is about to open its socket again. */
    private fun awaitReopening(dns: JmDNSImpl) = await("JmDNS to finish its goodbye") { !dns.isCanceling }

    /** JmDNS's own tasks, with the waits between its probe, announcement and goodbye packets cut to 5 ms. */
    private class QuickPackets(
        private val dns: JmDNSImpl,
        /** What JmDNS waits for as it reopens a socket: long enough here that a close lands in the middle. */
        private val hold: () -> Unit = { Thread.sleep(300) },
        private val tasks: DNSTaskStarter = DNSTaskStarter.DNSTaskStarterImpl(dns),
    ) : DNSTaskStarter by tasks {
        private val quick = object : Timer("quick-packets", true) {
            override fun schedule(task: TimerTask, delay: Long, period: Long) = super.schedule(task, minOf(delay, 5L), 5L)
        }
        // Each is refused once the timer is cancelled, as JmDNS's own timer refuses it.
        override fun startProber() { runCatching { Prober(dns).start(quick) } }
        override fun startAnnouncer() { runCatching { Announcer(dns).start(quick) } }
        override fun startCanceler() { runCatching { Canceler(dns).start(quick) } }
        /** JmDNS calls this as it reopens a socket. */
        override fun purgeStateTimer() = hold()
        override fun cancelStateTimer() {
            quick.cancel()
            tasks.cancelStateTimer()
        }
    }

    // ---- the root helper's socket ----

    /** One connection to the helper: [answer] gives the bytes for each line, or null to close. */
    private inner class HelperPeer(private val answer: (String) -> String?) : LocalSocket.Peer {
        /** Bytes, or the exception that reading them raises. */
        private val replies = LinkedBlockingQueue<Any>()
        private val line = StringBuilder()

        private val reader = object : InputStream() {
            override fun read(): Int {
                // An interrupt does not end a socket read, so it must not end this one either.
                val next = uninterruptibly { replies.take() }
                if (next == END || next is IOException) replies.offer(next) // an ended stream stays ended
                return if (next is IOException) throw next else next as Int
            }
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                val first = read()
                if (first == END) return END
                bytes[offset] = first.toByte()
                return 1
            }
        }
        private val writer = object : OutputStream() {
            override fun write(value: Int) {
                if (value != '\n'.code) { line.append(value.toChar()); return }
                val command = line.toString()
                line.setLength(0)
                try {
                    val reply = answer(command)
                    if (reply == null) replies.offer(END) else reply.forEach { replies.offer(it.code) }
                } catch (failure: IOException) {
                    replies.offer(failure)
                }
            }
        }
        override fun input() = reader
        override fun output() = writer
        override fun close() { replies.offer(END) }
    }

    private fun <T> uninterruptibly(wait: () -> T): T {
        var interrupted = false
        try {
            while (true) try { return wait() } catch (_: InterruptedException) { interrupted = true }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun serve(answer: (String) -> String?) { LocalSocket.server = LocalSocket.Server { HelperPeer(answer) } }

    private fun openSockets(): Churn.Gauge {
        val before = LocalSocket.open.get()
        return Churn.Gauge("helper sockets") { (LocalSocket.open.get() - before).toLong() }
    }

    @Test fun `helper commands close their socket whatever the helper does`() {
        val client = IdentityAdmittingHelperClient(
            LocalSocketHelperTransport({ deadline -> openRootAbstractSocket("hapaneld-helper", deadline) }, "churn"),
            identities = HelperIdentities(),
        )
        val file = File.createTempFile("services-churn", ".bin").apply { writeText("one line\n") }
        fun healthy(command: String): String? = when (command) {
            "VERSION" -> "HELPER version=1.0.0 proto=1.21\n"
            "PUT" -> "READY\n"
            "one line" -> "DONE\n"
            "LOGCATCAPS" -> "LOGCATCAPS 1\n"
            else -> "OK\n"
        }
        try {
            Churn.assertFlat(200, Churn.threads(), openSockets()) {
                serve(::healthy)
                assertEquals("OK", client.send("PING"))
                assertEquals(io.panelassistant.android.platform.DaemonStreamResult.Reply("DONE"), client.sendFile("PUT", file, 5_000L))
                (client.openLogcat() as HelperLogcatOpenResult.Open).stream.close()
                serve { if (it == "LOGCATCAPS") "ERR\n" else healthy(it) }
                assertTrue(client.openLogcat() is HelperLogcatOpenResult.Unsupported)
                serve { if (it == "LOGCAT") "BUSY\n" else healthy(it) }
                assertEquals(HelperLogcatOpenResult.Failed, client.openLogcat())
                serve { if (it == "VERSION") "nonsense\n" else healthy(it) }
                assertNull("a helper with an unreadable identity is refused", client.send("PING"))

                val failures = listOf<() -> String?>(
                    { null },
                    { throw IOException("Connection reset by peer") },
                    { throw SocketTimeoutException("Read timed out") },
                )
                for (failure in failures) {
                    // In reply to the command, and before that in reply to the identity question.
                    for (at in listOf("PING", "PUT", "VERSION")) {
                        serve { if (it == at) failure() else healthy(it) }
                        client.send("PING")
                        client.sendFile("PUT", file, 5_000L)
                    }
                }
                LocalSocket.server = LocalSocket.Server { throw IOException("Connection refused") }
                assertNull(client.send("PING"))
            }
        } finally {
            file.delete()
        }
    }

    @Test fun `helper streams end with their thread and socket whenever they are stopped`() {
        val buttons = listOf(EvdevButton("/dev/input/event0", 116, grab = true, eventType = "KEYCODE_POWER"))
        fun live(command: String): String? = when (command) {
            "GPIOSUBSCRIBE" -> "OK\nGPIO 5 1\n"
            "VI530X" -> "D=120 S=0 C=5\n"
            else -> "OK\n"
        }
        val refused = LocalSocket.Server { throw IOException("Connection refused") }
        fun server(answer: (String) -> String?) = LocalSocket.Server { HelperPeer(answer) }
        /** What the helper does, and whether the streams come up before they are stopped. */
        val endings = listOf(
            server(::live) to true,
            server { if (it.endsWith("SUBSCRIBE")) null else live(it) } to false, // the helper goes away
            server { if (it.endsWith("SUBSCRIBE")) throw IOException("Connection reset") else live(it) } to false,
            server { "NO\n" } to false,
            refused to false,
        )
        Churn.assertFlat(60, Churn.threads(), openSockets()) {
            for ((server, up) in endings) {
                LocalSocket.server = server
                val heard = CountDownLatch(2)
                val lost = CountDownLatch(if (up) 0 else 1)
                val gpio = GpioProximityClient(5, onValue = { heard.countDown() }, onUnavailable = { lost.countDown() })
                val range = Vi530xProximityClient(onValue = { heard.countDown() })
                EvdevButtonClient.start(buttons)
                gpio.start()
                range.start()
                val expected = if (up) EvdevButtonClient.State.ACTIVE else EvdevButtonClient.State.RETRYING
                await("evdev $expected") { EvdevButtonClient.snapshot().state == expected }
                if (up) assertTrue("both proximity streams delivered", heard.await(10, TimeUnit.SECONDS))
                assertTrue("the GPIO stream reported its loss", lost.await(10, TimeUnit.SECONDS))
                EvdevButtonClient.stop()
                gpio.stop()
                range.stop()
            }
            // Stopped while the helper is still silent in the handshake.
            LocalSocket.server = server { "" }
            val gpio = GpioProximityClient(5, onValue = {})
            EvdevButtonClient.start(buttons)
            gpio.start()
            EvdevButtonClient.stop()
            gpio.stop()
        }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            assertTrue("waited for $what", System.nanoTime() < deadline)
            Thread.sleep(1)
        }
    }

    // ---- Bluetooth ----

    @Test fun `Bluetooth scans stop with their timers however the proxy ends`() {
        var rig = PanelBleScanLoopTest.Rig()
        Churn.assertFlat(
            200,
            Churn.Gauge("running scans") { rig.running.size.toLong() },
            Churn.Gauge("timers") { rig.delayed.size.toLong() },
            Churn.Gauge("queued work") { rig.queue.size.toLong() },
        ) { index ->
            // One proxy lives for ten cycles; then it is closed and replaced, as a service restart does.
            rig.started.clear()
            rig.recorded.clear()
            rig.switchOn = true
            rig.bluetoothOn = true
            rig.startError = null
            rig.loop.retry(); rig.drain()
            rig.advance(60_000)
            rig.running.toList().forEach { rig.loop.result(it, "advert") }
            rig.advance(31 * 60_000L) // Android downgrades an old scan, so it is restarted
            assertEquals("one scan at a time", 1, rig.running.size)
            rig.loop.failed(rig.scanning(), "radio reset")
            rig.drain()
            rig.startError = "too many scans"
            rig.loop.retry(); rig.drain()
            rig.startError = null
            rig.permissionsHeld = false
            rig.loop.grantChanged(false); rig.drain()
            rig.advance(20_000)
            rig.permissionsHeld = true
            rig.loop.grantChanged(true); rig.drain()
            rig.bluetoothOn = false
            rig.loop.retry(); rig.drain()
            rig.switchOn = false
            rig.loop.refresh(); rig.drain()
            assertEquals("no scan while off", 0, rig.running.size)
            if (index % 10 == 9) {
                rig.switchOn = true
                rig.bluetoothOn = true
                rig.loop.refresh() // still queued when the service stops
                rig.loop.close()
                rig.drain()
                assertEquals(0, rig.running.size + rig.delayed.size + rig.queue.size)
                rig = PanelBleScanLoopTest.Rig()
            }
        }
    }

    // ---- su ----

    /** A root command that never finishes by itself. */
    private class HungCommand : Process() {
        private val ended = CountDownLatch(1)
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int { ended.await(); return 137 }
        override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 137
        override fun isAlive(): Boolean = ended.count > 0
        override fun destroy() = ended.countDown()
    }

    @Test fun `root shells and commands leave no process behind when they die, hang or are refused`() {
        val su = CountingSuLaunch()
        val processes = mutableListOf<Process>()
        var shellDiesAtOnce = false
        val launch = { argv: Array<String> ->
            val process = when {
                argv.last() == "hang" -> HungCommand()
                argv.size == 1 && shellDiesAtOnce -> {
                    su.mode = CountingSuLaunch.Mode.DEAD
                    su.launch(argv).also { su.mode = CountingSuLaunch.Mode.WORKING }
                }
                else -> su.launch(argv)
            }
            synchronized(processes) { processes += process }
            process
        }
        fun running() = synchronized(processes) { processes.removeAll { !it.isAlive }; processes.toList() }
        val now = AtomicLong()
        val shell = SuShell(launch, nowMs = now::get, sleepMs = { now.addAndGet(it) })
        try {
            Churn.assertFlat(60, Churn.threads(), Churn.Gauge("root processes") { running().size.toLong() }) {
                now.addAndGet(TimeUnit.HOURS.toMillis(1))
                assertTrue(shell.run("true"))
                assertEquals("the shell stays open", 1, running().size)
                running().forEach { it.destroy() }
                assertTrue("a new shell replaces a dead one", shell.run("true"))
                assertTrue(!shell.runSingleAttempt("hang", 10L))

                running().forEach { it.destroy() }
                shellDiesAtOnce = true
                shell.run("true")
                shellDiesAtOnce = false

                su.mode = CountingSuLaunch.Mode.DEAD
                now.addAndGet(TimeUnit.HOURS.toMillis(1))
                running().forEach { it.destroy() }
                assertTrue(!shell.run("true"))
                // A panel without su: its own shell, because that verdict lasts for the process.
                su.mode = CountingSuLaunch.Mode.ABSENT
                assertTrue(!SuShell(launch, nowMs = now::get).run("true"))
                su.mode = CountingSuLaunch.Mode.WORKING
            }
        } finally {
            running().forEach { it.destroy() }
        }
    }

    // ---- the Home Assistant entity stream ----

    @Test fun `entity stream connections close when dropped, refused, silent or withdrawn`() = runTest {
        val open = AtomicInteger()
        class Connection : HaExactEntityConnection {
            private val messages = Channel<HaExactSocketMessage>(Channel.UNLIMITED)
            private var closed = false
            init { open.incrementAndGet() }
            fun drop() { messages.close(IOException("Connection reset")) }
            override suspend fun receive() = messages.receive()
            override suspend fun ping(id: Int) = Unit // never answered, so the stream finds the path dead
            override suspend fun close() {
                if (!closed) open.decrementAndGet()
                closed = true
                messages.close()
            }
        }
        lateinit var owner: HaExactEntityStreamOwner
        var latest: Connection? = null
        var step = 0
        owner = HaExactEntityStreamOwner(
            scope = this,
            auth = HaApiSessionProvider { HaApiSession("https://ha.example", "token", owner = HA) },
            transport = object : HaExactEntityStreamTransport {
                override suspend fun subscribe(baseUrl: String, accessToken: String, entityIds: Set<String>): HaExactEntityConnection {
                    when (step++ % 6) {
                        3 -> throw IOException("Connection refused")
                        4 -> awaitCancellation()
                        5 -> owner.replaceAmbientSource(null)
                    }
                    return Connection().also { latest = it }
                }
                override suspend fun state(baseUrl: String, accessToken: String, entityId: String) = JSONObject()
                    .put("entity_id", entityId).put("state", "1").put("last_updated", "2026-07-17T10:00:00Z")
                    .put("attributes", JSONObject().put("device_class", "illuminance").put("unit_of_measurement", "lx"))
            },
            // A dispatcher of its own, as in the app: a cancel can drop a connection as it is handed back.
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime },
        )
        Churn.assertFlat(200, Churn.Gauge("connections") { open.get().toLong() }) {
            step = 0
            owner.replaceAmbientSource("sensor.room"); runCurrent()
            assertEquals("connected", 1, open.get())
            checkNotNull(latest).drop()
            advanceTimeBy(61_000L); runCurrent() // reconnects, then gets no pong
            advanceTimeBy(120_000L); runCurrent()
            owner.replaceAmbientSource("sensor.hall"); runCurrent()
            // Every remaining way, up to the request withdrawn as its connection opens.
            var waited = 0
            while (step < 6) {
                assertTrue("all endings ran", ++waited < 100)
                advanceTimeBy(61_000L); runCurrent()
            }
            owner.replaceAmbientSource(null); runCurrent()
        }
        assertEquals(0, open.get())
        owner.close()
    }

    // ---- sensors and small workers ----

    @Test fun `sensor and health workers end with the service`() {
        val human = File.createTempFile("services-churn", ".human").apply { writeText("1\n") }
        SystemClock.beginSensorTest()
        try {
            Churn.assertFlat(60, Churn.threads(), Churn.openFiles()) { index ->
                val sensors = ProximitySensorManager(Sensor.REPORTING_MODE_ON_CHANGE, withLight = true)
                sensors.acceptsRegistration = index % 3 != 0
                val reporter = proximityReporter(sensors)
                reporter.start(onLux = {}, onProximity = { _, _, _ -> }, onPresenceApproach = {})
                SystemClock.advanceSensorTest(0)
                sensors.emit((index % 2).toFloat())
                SystemClock.advanceSensorTest(65_000)
                reporter.stop().get()

                val sampled = CountDownLatch(2)
                val presence = ExCtlHumanPresenceClient(
                    ExCtlHumanPresenceReader(human), pollIntervalMs = 1L,
                    onSample = { _, _ -> sampled.countDown() }, onUnavailable = { sampled.countDown() }, clock = { 0L },
                )
                presence.start()
                presence.requestFreshRead()
                assertTrue(sampled.await(10, TimeUnit.SECONDS))
                presence.stop()

                val observed = CountDownLatch(2)
                val zigbee = ZigbeeHealthMonitor(
                    configuredOn = { true },
                    source = object : ZigbeeGatewayHealthSource {
                        override fun observe(): ZigbeeGatewayObservation {
                            observed.countDown()
                            if (index % 2 == 0) error("su timed out")
                            return ZigbeeGatewayObservation(
                                present = true, layout = ZigbeeGatewayLayout.VENDOR_NATIVE, packageVersion = null,
                                productVersion = null, gatewayPid = 10, gatewayCpu = 1.0, guardPid = 11, guardCpu = 0.1,
                                role = null, netInfo = null, recursiveWatchdogAssignment = false,
                            )
                        }
                        override fun contain(layout: ZigbeeGatewayLayout) = ZigbeeContainmentResult.NONE
                    },
                    onContain = {}, onSnapshot = { _, _ -> }, nowMs = { 0L }, sampleIntervalMs = 1L,
                )
                zigbee.start()
                zigbee.explicitRetry()
                assertTrue(observed.await(10, TimeUnit.SECONDS))
                assertTrue(zigbee.stop())

                val flight = SingleFlightExecutor("churn-flight")
                val entered = CountDownLatch(1)
                assertTrue(flight.execute { entered.countDown(); runCatching { Thread.sleep(60_000) } })
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                assertTrue("one at a time", !flight.execute {})
                assertTrue(flight.closeAndJoin(5_000L))

                val recovery = LatestScheduledTask("churn-recovery")
                recovery.schedule({}, 60_000L)
                recovery.schedule({}, 0L)
                assertTrue(recovery.closeAndJoin(5_000L))
            }
        } finally {
            SystemClock.endSensorTest()
            human.delete()
        }
    }

    // ---- the service's own runtime ----

    @Test fun `starting and stopping the panel runtime leaves no thread or file`() {
        Churn.assertFlat(40, Churn.threads(), Churn.openFiles()) { index ->
            val rig = rig(hasCamera = index % 2 == 0)
            rig.start()
            submitNative(rig, "navigate", "/lovelace/$index")
            if (index % 3 == 0) rig.start() // a second start must not double what the first one holds
            rig.close()
        }
    }

    private companion object {
        const val END = -1
        val HA = HaAuthOwner("https://ha.example", "refresh", "client", "")
    }
}
