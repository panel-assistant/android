package io.panelassistant.android.camera

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.hardware.camera2.CameraManager
import android.hardware.camera2.TestCamera
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import io.panelassistant.android.Churn
import io.panelassistant.android.camera.CameraRtspServerTest.Client
import io.panelassistant.android.control.LedEffectController
import io.panelassistant.android.hardware.LedController
import io.panelassistant.android.hardware.NoOpLedController
import java.lang.reflect.Proxy
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariant: however viewers, sessions and switches come and go, the camera holds no more afterwards than before. */
class CameraChurnTest {
    private val fixtures = CameraRtspServerTest()

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.hidden(name: String): T = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this) as T

    private fun until(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(1)
        }
    }

    /** What is left once work already ending has had a moment to end; a real leftover never goes. */
    private fun leftover(name: String, read: () -> Int) = Churn.Gauge(name) {
        repeat(100) { if (read() > 0) Thread.sleep(2) }
        read().toLong()
    }

    /** Every accepted connection, including the ones that never asked for the camera; no fact reports those. */
    private fun CameraRtspServer.connections(): Int = synchronized(hidden<Any>("lock")) { hidden<Collection<*>>("clients").size }

    private class Microphone : CameraAudioSource {
        val open = AtomicInteger()
        @Volatile var output: (ByteArray, Long) -> Unit = { _, _ -> }
        @Volatile var stopByItself: () -> Unit = {}
        override fun available() = true
        override fun start(output: (ByteArray, Long) -> Unit, retired: () -> Unit): AutoCloseable {
            this.output = output
            stopByItself = retired
            open.incrementAndGet()
            return AutoCloseable { open.decrementAndGet() }
        }
    }

    @Test fun viewersLeaveNothingBehindHoweverTheyLeave() {
        val source = fixtures.FakeSource()
        val microphone = Microphone()
        val server = CameraRtspServer(port = 0, source = { source }, maxClients = 2, audio = microphone)
        val impatient = CameraRtspServer(port = 0, source = { source }, readTimeoutMs = 5)
        var attempt = 1L
        server.setListening(true)
        impatient.setListening(true)
        server.onParameterSets(fixtures.sets, attempt)

        fun port() = checkNotNull(server.boundPort) { "not listening" }
        fun url() = "rtsp://127.0.0.1:${port()}/live"
        fun Client.watch(): String {
            val before = source.keyFrames.get()
            val session = with(fixtures) { playBoth(url()) }
            until("the viewer to be playing") { source.keyFrames.get() > before }
            return session
        }
        fun frame(bytes: Int) = server.onAccessUnit(listOf(ByteArray(bytes).also { it[0] = 0x65 }), true, 0L, attempt)

        /** A viewer whose connection goes at [stage] of the exchange, with a reset when [abrupt]. */
        fun drop(stage: Int, abrupt: Boolean) = Client(port()).use { viewer ->
            if (abrupt) viewer.socket.setSoLinger(true, 0)
            when (stage) {
                0 -> Unit
                1 -> viewer.socket.getOutputStream().write("DESCR".toByteArray())
                2 -> viewer.send("DESCRIBE", url())
                3 -> assertEquals(200, viewer.request("DESCRIBE", url()).status)
                4 -> assertEquals(200, viewer.request("SETUP", "${url()}/trackID=0", "Transport: RTP/AVP/TCP").status)
                5 -> {
                    val session = viewer.request("SETUP", "${url()}/trackID=0", "Transport: RTP/AVP/TCP").headers["Session"]
                    viewer.send("PLAY", url(), "Session: $session")
                }
                else -> viewer.watch()
            }
        }

        try {
            Churn.assertFlat(
                480, Churn.threads(), Churn.openFiles(allowance = 2),
                leftover("connections") { server.connections() + impatient.connections() },
                leftover("camera leases") { source.acquired.get() - source.released.get() },
                leftover("microphone leases") { microphone.open.get() },
                leftover("viewers being admitted") { server.hidden<Any>("camera").hidden("attaching") },
            ) { index ->
                when (val kind = index % 16) {
                    in 0..6 -> drop(kind, abrupt = index / 16 % 2 == 0)
                    7 -> Client(port()).use { viewer ->
                        val session = viewer.watch()
                        until("the microphone to open") { microphone.open.get() == 1 }
                        frame(100)
                        microphone.output(ByteArray(8), 0L)
                        microphone.stopByItself()
                        assertEquals(0, viewer.readFrame().first)
                        viewer.send("TEARDOWN", url(), "Session: $session")
                        until("the viewer to leave") { server.connections() == 0 }
                    }
                    8 -> Client(port()).use { viewer ->
                        viewer.watch()
                        until("the viewer that stopped reading to be dropped") { frame(200_000); server.connections() == 0 }
                    }
                    9 -> Client(port()).use { first ->
                        Client(port()).use { second ->
                            first.watch()
                            second.watch()
                            Client(port()).use { assertEquals(503, it.request("DESCRIBE", url()).status) }
                        }
                    }
                    10 -> Client(port()).use { viewer ->
                        source.refusal = CameraRefusal.PERMISSION
                        repeat(3) { assertEquals(503, viewer.request("DESCRIBE", url()).status) }
                        source.refusal = null
                    }
                    11 -> Client(port()).use { viewer ->
                        // Another app takes the camera; the next session is a new generation with a new encoder.
                        viewer.watch()
                        server.onEncoderStopped(attempt)
                        server.onStreamEnded(source.session)
                        source.session += 2
                        server.onParameterSets(fixtures.sets, ++attempt)
                    }
                    12 -> Client(port()).use { viewer ->
                        viewer.watch()
                        server.onEncoderStopped(attempt)
                        assertEquals(503, viewer.request("DESCRIBE", url()).status)
                        server.onParameterSets(fixtures.sets, ++attempt)
                        assertEquals(200, viewer.request("DESCRIBE", url()).status)
                    }
                    13 -> Client(port()).use { watching ->
                        watching.watch()
                        Client(port()).use { joining ->
                            joining.send("DESCRIBE", url())
                            server.setListening(false)
                            server.setListening(true)
                        }
                    }
                    14 -> Client(checkNotNull(impatient.boundPort)).use { silent ->
                        assertTrue("a viewer that never sends is dropped", silent.ended())
                    }
                    else -> CameraRtspServer(port = 0, source = { source }).run {
                        setListening(true)
                        if (index / 16 % 2 == 0) checkNotNull(boundPort)
                        stop()
                    }
                }
                until("every viewer to leave") { server.connections() + impatient.connections() == 0 }
                source.requests.clear()
            }
        } finally {
            server.stop()
            impatient.stop()
        }
    }

    @Test fun aPortAlreadyInUseKeepsNoSocketPerTry() {
        ServerSocket(0).use { taken ->
            val server = CameraRtspServer(port = taken.localPort, source = { fixtures.FakeSource() })
            // Garbage collection closes forgotten sockets, so a long run would hide the climb between collections.
            Churn.assertFlat(100, Churn.threads(), Churn.openFiles(allowance = 2)) {
                server.setListening(true)
                assertNull(server.boundPort)
                server.setListening(false)
            }
            server.stop()
        }
    }

    @Test fun sessionsComeAndGoWhileOneRecordingKeepsReturning() {
        val state = CameraSessionState { CameraSessionPolicy(frameIntervalMs = 66L) }
        val binding = StreamBinding(fps = 15, kbps = 2_000)
        val stats = StreamStats()
        var now = 0L
        var attempt = 0L

        fun record() {
            now += 31_000 // past any hold an earlier failure earned
            attempt = (state.acquire(null, now, LeaseKind.STREAM, binding) as CameraSessionState.Admission.Open).attempt
            assertTrue(state.openSucceeded(attempt))
        }
        fun join(kind: LeaseKind) = (state.acquire(null, now, kind, binding) as CameraSessionState.Admission.Join).lease

        record()
        Churn.assertFlat(
            7_000,
            Churn.Gauge("leases") { state.clients.toLong() },
            Churn.Gauge("snapshots waiting") { state.hidden<List<*>>("frameWaiters").size.toLong() },
            Churn.Gauge("callers waiting for the open") { state.hidden<List<*>>("openWaiters").size.toLong() },
            Churn.Gauge("measured frames") { stats.hidden<Collection<*>>("at").size.toLong() },
        ) { index ->
            now += 100
            stats.onFrame(index * 100L, 1_000)
            val waiter = CompletableFuture<ByteArray?>()
            when (index % 7) {
                0 -> join(LeaseKind.SNAPSHOT).let { lease ->
                    state.addWaiter(waiter, now)
                    assertEquals(1, state.frame(attempt, now)?.size)
                    state.release(lease)
                }
                1 -> join(LeaseKind.SNAPSHOT).let { lease ->
                    // Delivered, put back by the pacer, then given up on.
                    state.addWaiter(waiter, now)
                    state.frame(attempt, now)?.forEach(state::requeue)
                    state.frame(attempt, now, exposureSettled = false)
                    state.removeWaiter(waiter)
                    state.release(lease)
                }
                2 -> {
                    // Another app takes the camera and gives it back; a viewer joins meanwhile.
                    state.noteDeviceFault(attempt, CameraFault.DISCONNECTED)
                    assertTrue(state.tick(attempt, now, enabled = true, indicated = true) is CameraSessionPolicy.Decision.Reopen)
                    assertTrue(state.reopening(attempt, 1))
                    val lease = join(LeaseKind.STREAM)
                    val open = checkNotNull(state.awaitOpen())
                    attempt = checkNotNull(state.reopenAttempt(now))
                    assertTrue(state.openSucceeded(attempt))
                    assertTrue(open.isDone)
                    state.frame(attempt, now)
                    state.release(lease)
                }
                3 -> state.release(join(LeaseKind.STREAM))
                4 -> {
                    state.encoderFailed(now)
                    assertTrue(state.acquire(null, now, LeaseKind.STREAM, binding) is CameraSessionState.Admission.Refused)
                    now += 31_000
                }
                5 -> {
                    // The switch goes off under a waiting snapshot; the recorder comes back afterwards.
                    val lease = join(LeaseKind.SNAPSHOT)
                    state.addWaiter(waiter, now)
                    assertTrue(state.disable())
                    assertTrue(waiter.isDone)
                    state.release(lease)
                    record()
                }
                else -> {
                    // Three opens fail in a row and the camera gives up until the hold is over.
                    state.disable()
                    now += 31_000
                    var failing = (state.acquire(null, now) as CameraSessionState.Admission.Open).attempt
                    repeat(2) {
                        state.awaitOpen()
                        state.openFailed(failing, CameraFault.OPEN, CameraRefusal.FAILED, now)
                        failing = checkNotNull(state.reopenAttempt(now))
                    }
                    state.openFailed(failing, CameraFault.OPEN, CameraRefusal.FAILED, now)
                    assertEquals(CameraSessionState.Phase.DEGRADED, state.phase)
                    record()
                }
            }
        }
    }

    @Test fun everyForegroundRequestIsAnsweredOrForgotten() {
        val promotions = CameraForegroundPromotions()
        Churn.assertFlat(
            6_000,
            Churn.Gauge("unanswered starts") { promotions.hidden<Int>("unansweredStarts").toLong() },
            Churn.Gauge("standing holders") { if (promotions.standingHolder != null) 1 else 0 },
        ) { index ->
            val owner = index * 2L
            val promotion = promotions.request(owner) { index % 6 != 0 } // Android refuses every sixth at once
            when (index % 6) {
                0 -> Unit
                1 -> promotions.started(true)
                2 -> promotions.started(false) // Android refuses the camera type
                3 -> { promotions.decide(promotion, null); promotions.release(owner) {}; promotions.started(true) }
                4 -> promotions.destroyed(served = false)
                else -> {
                    promotions.request(owner + 1) { true }
                    promotions.release(owner) {}
                    promotions.started(true)
                    promotions.started(true)
                    promotions.release(owner + 1) {}
                }
            }
            promotions.release(owner) {}
            assertTrue("answered", promotion.future.isDone)
        }
    }

    // ---- the session owner itself ------------------------------------------------------------------------
    //
    // Under the unit-test Android stubs a camera open never answers, and work posted to the camera thread
    // after the open runs at once. A caller whose thread is interrupted gives up as one whose wait ran out does.

    private var enabled = true
    private var permitted = true
    @Volatile private var now = 0L
    @Volatile private var dark = false
    private val led = object : LedController by NoOpLedController() {
        override fun setRgb(r: Int, g: Int, b: Int) = true
        override fun off() = true
    }

    private var promotions = 0

    /** Asked with each request for standing; the last granted request holds it until released. */
    private var promote: (Long) -> Boolean = { false }
    @Volatile private var standing: Long? = null

    /** An Android object whose constructor is not public; every call on it does nothing. */
    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> bare(): T {
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(T::class.java) as T
    }

    private fun newOwner(
        cameras: CameraManager = bare(),
        overlayHeld: () -> Boolean = { false },
        switchedOn: () -> Boolean = { enabled },
        cameraOwnLight: Boolean = false,
    ): CameraSessionOwner {
        val windows = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WindowManager::class.java)) { _, _, _ -> null }
        val context = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = when (name) {
                Context.WINDOW_SERVICE -> windows
                Context.CAMERA_SERVICE -> cameras // the bare one finds no camera
                else -> null
            }
            override fun getPackageName() = "panel"
            @Suppress("DEPRECATION")
            override fun getResources(): Resources = object : Resources(null, null, null) {
                override fun getDisplayMetrics() = DisplayMetrics()
            }
        }
        return CameraSessionOwner(
            context = context, hasCamera = { true }, enabled = switchedOn, permissionGranted = { permitted },
            defaultResolution = { CameraResolution.P480 }, defaultFps = { 15 }, defaultKbps = { 1_000 },
            indicator = CameraIndicator(
                context, LedEffectController(led), restoreLed = {}, screenOff = { dark },
                cameraOwnLight = cameraOwnLight, clock = { 0L }, overlayHeld = overlayHeld,
            ),
            foreground = object : CameraForegroundGate {
                override fun promote(owner: Long, timeoutMs: Long): Boolean {
                    promotions++
                    standing = owner
                    return promote(owner).also { if (!it) standing = null }
                }
                override fun demote(owner: Long) { if (standing == owner) standing = null }
                override fun demoteAll() { standing = null }
            },
            localAddress = { null }, nowMs = { now },
        )
    }

    private fun givingUp(call: () -> Unit) {
        Thread.currentThread().interrupt()
        call()
        assertTrue("the caller waited", !Thread.interrupted())
    }

    @Test fun refusedAndAbandonedRequestsLeaveTheSessionOwnerAsItWas() {
        var owner = newOwner()
        val refused = StreamAdmission.Refused(CameraRefusal.PERMISSION)
        Churn.assertFlat(
            2_000, Churn.Gauge("leases") { owner.hidden<CameraSessionState>("state").clients.toLong() },
        ) { index ->
            when (index % 5) {
                0 -> givingUp { assertNull(owner.acquire(null)) }
                1 -> givingUp { owner.acquireStream(StreamRequest()) }
                2 -> {
                    permitted = false
                    assertEquals(refused, owner.acquireStream(StreamRequest()))
                    permitted = true
                }
                3 -> {
                    enabled = false
                    owner.onEnabledChanged()
                    assertEquals(SnapshotResult.Refused(CameraRefusal.DISABLED), owner.snapshot(null))
                    enabled = true
                    owner.onEnabledChanged()
                }
                else -> {
                    assertTrue(owner.stop().isDone)
                    assertNull(owner.acquire(null))
                    owner = newOwner()
                }
            }
            assertEquals("leases left", 0, owner.hidden<CameraSessionState>("state").clients)
            assertNull("no camera thread is kept", owner.hidden<Any?>("thread"))
        }
    }

    @Test fun callersWhoGiveUpOnAnOpenThatNeverAnswersAreForgotten() {
        val owner = newOwner()
        val state = owner.hidden<CameraSessionState>("state")
        // One caller is always waiting, as overlapping snapshot polls leave it, so the session never ends.
        assertTrue(state.acquire(null, 0L) is CameraSessionState.Admission.Open)
        Churn.assertFlat(
            2_000,
            Churn.Gauge("callers waiting for the open") { state.hidden<List<*>>("openWaiters").size.toLong() },
            Churn.Gauge("leases") { state.clients.toLong() },
        ) { index ->
            givingUp { if (index % 2 == 0) owner.acquire(null) else owner.acquireStream(StreamRequest()) }
        }
        owner.stop()
    }

    /** A caller waiting on its own thread for the open [during] settles; returns the attempt it started. */
    private fun waitingCaller(owner: CameraSessionOwner, during: Thread.(Long) -> Unit): Long {
        val state = owner.hidden<CameraSessionState>("state")
        now += 31_000 // past the hold the last failure earned
        val answer = CompletableFuture<SnapshotResult>()
        val caller = Thread { answer.complete(owner.snapshot(null)) }.apply { start() }
        until("the caller to be waiting") {
            synchronized(owner.hidden<Any>("lock")) { state.hidden<List<*>>("openWaiters").isNotEmpty() }
        }
        val attempt = checkNotNull(state.currentAttempt)
        caller.during(attempt)
        assertTrue("refused", answer.get(5, TimeUnit.SECONDS) is SnapshotResult.Refused)
        caller.join()
        return attempt
    }

    @Test fun aPageIsLentTheCameraOnlyOnceTheSessionUsingItIsGone() = onVirtualTime {
        val owner = newOwner(CameraManager {}, overlayHeld = { true })
        lateinit var stuck: StuckThread
        waitingCaller(owner) {
            stuck = StuckThread(owner)
            assertNull("somebody else is watching", owner.reserveForPage {})
            owner.openOverdue(it)
            SystemClock.advanceSensorTest(0) // the caller is answered on the thread that replaced the stuck one
        }
        assertNull("its camera may still be open", owner.reserveForPage {})
        stuck.letGo()
        SystemClock.advanceSensorTest(1_000)
        val page = owner.reserveForPage {}
        assertTrue("the camera is free", page != null)
        page?.release()
        SystemClock.advanceSensorTest(1_000)
        owner.closeAdmission()
        assertNull("a service that is going away lends it to nobody", owner.reserveForPage {})
        owner.stop()
    }

    @Test fun aCameraSwitchedOffWhileAPageReservesItIsNotLeftWithThePage() = onVirtualTime {
        var on = true
        var asked = {}
        val owner = newOwner(CameraManager {}, overlayHeld = { true }, switchedOn = { on.also { asked() } })
        lateinit var switchOff: Thread
        // The switch goes off just after the reservation has read it as on.
        asked = {
            asked = {}
            switchOff = Thread(SystemClock.onThisTimeline { on = false; owner.onEnabledChanged() }).apply { start() }
            until("the switch to be off, or held up by the reservation") {
                switchOff.state == Thread.State.TERMINATED || switchOff.state == Thread.State.BLOCKED
            }
        }
        var refusals = 0
        val page = owner.reserveForPage { refusals++ }
        switchOff.join()
        SystemClock.advanceSensorTest(1_000)
        assertTrue("refused, or told to stop once: $page, $refusals", page == null || refusals == 1)
        page?.release()
        SystemClock.advanceSensorTest(1_000)
        owner.stop()
    }

    @Test fun aSnapshotWhoseSessionEndsBeforeItStartsToWaitIsAnsweredAtOnce() {
        val owner = newOwner()
        val state = owner.hidden<CameraSessionState>("state")
        val answer = CompletableFuture<SnapshotResult>()
        val caller = Thread { answer.complete(owner.snapshot(null)) }.apply { start() }
        val lock = owner.hidden<Any>("lock")
        until("the caller to be waiting") { synchronized(lock) { state.hidden<List<*>>("openWaiters").isNotEmpty() } }
        synchronized(lock) {
            assertTrue(state.openSucceeded(checkNotNull(state.currentAttempt)))
            until("the caller to have its lease") { caller.state == Thread.State.BLOCKED }
            owner.stop()
        }
        assertEquals(SnapshotResult.Refused(CameraRefusal.STOPPING), answer.get(2, TimeUnit.SECONDS))
    }

    @Test fun anOpenThatNeverAnswersFailsSoTheNextCallerStartsAFreshOne() {
        val owner = newOwner()
        val state = owner.hidden<CameraSessionState>("state")
        var last = 0L
        Churn.assertFlat(
            200, Churn.threads(),
            Churn.Gauge("leases") { state.clients.toLong() },
            Churn.Gauge("callers waiting for the open") { state.hidden<List<*>>("openWaiters").size.toLong() },
        ) {
            last = waitingCaller(owner) { attempt ->
                assertTrue("a fresh open", attempt > last)
                owner.openOverdue(last) // the previous open's deadline has no say in this one
                assertEquals(attempt, state.currentAttempt)
                owner.openOverdue(attempt)
            }
            assertNull("the late answer finds nobody to adopt it", state.currentAttempt)
        }
        owner.stop()
    }

    @Test fun anEarlierServicesAttemptNeverSharesItsNumberWithTheNextOnes() {
        val attempts = List(2) { newOwner().let { owner -> waitingCaller(owner) { owner.open(it) }.also { owner.stop() } } }
        assertEquals("a late release names one attempt only", 2, attempts.toSet().size)
    }

    @Test fun whileAnOverdueOpenStillBlocksItsThreadNoOtherThreadIsRiskedOnTheCamera() {
        val owner = newOwner(overlayHeld = { true })
        val answered = CountDownLatch(1)
        val stuck = object : HandlerThread("stuck camera open") {
            override fun run() = answered.await()
        }.apply { startForReal() }
        waitingCaller(owner) { attempt ->
            owner.javaClass.getDeclaredField("thread").apply { isAccessible = true }.set(owner, stuck)
            owner.openOverdue(attempt)
        }
        repeat(3) {
            waitingCaller(owner) { owner.open(it) }
            assertEquals("open_still_blocked", owner.presentation().faultDetail)
        }
        answered.countDown()
        stuck.join()
        waitingCaller(owner) { owner.open(it) }
        assertEquals("the next open goes ahead again", CameraFault.FOREGROUND, owner.presentation().fault)
        owner.stop()
    }

    @Test fun anOpenOvertakenByItsDeadlineGoesNoFurther() {
        var overtake = {}
        val owner = newOwner(overlayHeld = { overtake(); true })
        waitingCaller(owner) { owner.open(it) }
        assertEquals("an open in time asks for foreground standing", 1, promotions)
        waitingCaller(owner) { attempt ->
            overtake = { owner.openOverdue(attempt) }
            owner.open(attempt)
        }
        assertEquals("an overtaken one does not", 1, promotions)
        owner.stop()
    }

    @Test fun anOpenOvertakenWhileItLooksForACameraNeverAsksForOne() {
        var overtake = {}
        val cameras = CameraManager { overtake() }
        val owner = newOwner(cameras, overlayHeld = { true })
        promote = { true }
        waitingCaller(owner) { attempt ->
            owner.open(attempt)
            assertEquals("an open in time asks for the camera", 1, cameras.opens.get())
            owner.openOverdue(attempt)
        }
        waitingCaller(owner) { attempt ->
            overtake = { owner.openOverdue(attempt) }
            owner.open(attempt)
        }
        assertEquals("an overtaken one does not", 1, cameras.opens.get())
        owner.stop()
    }

    /** The camera thread of [owner] until the overdue open lets go: what is posted to it waits, and then runs in order. */
    private class StuckThread(owner: CameraSessionOwner) : Handler() {
        private val waiting = ArrayDeque<Runnable>()
        private var quit = false
        init {
            val thread = object : HandlerThread("stuck camera open") {
                override fun quitSafely() = true.also { quit = true }
            }
            owner.javaClass.getDeclaredField("thread").apply { isAccessible = true }.set(owner, thread)
            owner.javaClass.getDeclaredField("handler").apply { isAccessible = true }.set(owner, this)
        }
        /** As on Android, a thread told to quit finishes what it was given and takes nothing more. */
        override fun post(runnable: Runnable) = !quit && waiting.add(runnable)
        fun letGo() { while (waiting.isNotEmpty()) waiting.removeFirst().run() }
    }

    private val CameraSessionOwner.light get() = hidden<CameraIndicator>("indicator").route()

    /** Runs [block] with the other threads' posted work, and the light's hold after a close, under this test's clock. */
    private fun onVirtualTime(block: () -> Unit) {
        SystemClock.beginSensorTest()
        try { block() } finally { SystemClock.endSensorTest() }
    }

    @Test fun aSessionThatHoldsTheCameraClosesItBeforeTheNextOneOpens() {
        val owner = newOwner(overlayHeld = { true })
        val state = owner.hidden<CameraSessionState>("state")
        val camera = TestCamera {}
        lateinit var stuck: StuckThread
        waitingCaller(owner) { attempt ->
            stuck = StuckThread(owner)
            val mine = Class.forName("${CameraSessionOwner::class.java.name}\$Attempt").declaredConstructors
                .first { it.parameterCount == 3 }.apply { isAccessible = true }.newInstance(owner, attempt, true)
            mine.javaClass.getDeclaredField("device").apply { isAccessible = true }.set(mine, camera)
            synchronized(owner.hidden<Any>("lock")) {
                owner.javaClass.getDeclaredField("current").apply { isAccessible = true }.set(owner, mine)
                assertTrue(state.openSucceeded(attempt))
            }
            until("the caller to be waiting for a frame") {
                synchronized(owner.hidden<Any>("lock")) { state.hidden<List<*>>("frameWaiters").isNotEmpty() }
            }
            enabled = false
            owner.onEnabledChanged()
        }
        enabled = true
        var closedFirst: Boolean? = null
        waitingCaller(owner) {
            promote = { closedFirst = camera.closed; false }
            stuck.letGo()
        }
        assertEquals("the camera is free for the next open", true, closedFirst)
        owner.stop()
    }

    @Test fun theLightAndTheStandingStayWhileALateOpenMayStillHoldTheCamera() {
        assertLateOpenHoldsLightAndStanding(cameraOwnLight = false, expectedIndication = CameraIndication.OVERLAY)
    }

    @Test fun theOwnLightAndTheStandingStayWhileALateOpenMayStillHoldTheCamera() {
        assertLateOpenHoldsLightAndStanding(cameraOwnLight = true, expectedIndication = CameraIndication.LED)
    }

    private fun assertLateOpenHoldsLightAndStanding(cameraOwnLight: Boolean, expectedIndication: CameraIndication) {
        fun CameraSessionOwner.switchOff() { enabled = false; onEnabledChanged() }
        val endings = listOf<CameraSessionOwner.(Long) -> CompletableFuture<Unit>?>(
            { openOverdue(it); null },
            { openOverdue(it); switchOff(); null },
            { openOverdue(it); stop() },
            { switchOff(); openOverdue(it); stop() }, // the session is over before its deadline
            { switchOff(); null },
            { stop() },
        )
        endings.forEachIndexed { index, end -> onVirtualTime {
            enabled = true
            val owner = newOwner(overlayHeld = { !cameraOwnLight }, cameraOwnLight = cameraOwnLight)
            var stopped: CompletableFuture<Unit>? = null
            fun assertHeld(moment: String) {
                assertEquals("$index, $moment: the room is still told", expectedIndication, owner.light)
                assertTrue("$index, $moment: standing", standing != null)
                assertTrue("$index, $moment: a stop is not done", stopped?.isDone != true)
            }
            waitingCaller(owner) { attempt ->
                val stuck = StuckThread(owner)
                promote = {
                    stopped = owner.end(attempt)
                    // A caller still leaving would earn the session a reopen, which the clock below would fire. One the
                    // ending leaves unanswered waits out its own 8 s; an interrupt ends that wait the same way.
                    interrupt()
                    until("the caller to have left") { owner.hidden<CameraSessionState>("state").clients == 0 }
                    SystemClock.advanceSensorTest(60_000) // the callers are answered, and any hold is long over
                    assertHeld("while the open blocks")
                    // Android answers the late open behind whatever was posted meanwhile.
                    stuck.post { assertHeld("until the late camera is closed") }
                    true
                }
                owner.open(attempt)
                stuck.letGo()
            }
            SystemClock.advanceSensorTest(60_000)
            assertEquals("$index: then the light goes out", CameraIndication.NONE, owner.light)
            assertNull("$index: the standing goes", standing)
            assertTrue("$index: and the stop is done", stopped?.isDone != false)
            if (stopped == null) owner.stop()
        } }
    }

    private val CameraSessionOwner.lightNow get() = hidden<CameraIndicator>("indicator").route()

    /** The screen goes dark while this thread, the camera's, is blocked; where the room is told by the end. */
    private fun CameraSessionOwner.darkWhileBlocked(): CameraIndication {
        assertEquals(CameraIndication.OVERLAY, lightNow)
        dark = true
        val deadline = System.nanoTime() + 5_000_000_000L
        while (lightNow != CameraIndication.LED && System.nanoTime() < deadline) Thread.sleep(10)
        return lightNow
    }

    @Test fun aScreenThatGoesDarkWhileAnOpenBlocksMovesTheLightToTheLed() {
        val owner = newOwner(overlayHeld = { true })
        var told: CameraIndication? = null
        promote = { told = owner.darkWhileBlocked(); false }
        waitingCaller(owner) { owner.open(it) }
        assertEquals("the room is told where it can see it", CameraIndication.LED, told)
        owner.stop()
    }

    @Test fun aScreenThatGoesDarkWhileTheSessionIsConfiguredMovesTheLightToTheLed() {
        val owner = newOwner(overlayHeld = { true })
        var told: CameraIndication? = null
        waitingCaller(owner) { attempt ->
            assertTrue(owner.hidden<CameraIndicator>("indicator").show())
            configure(owner, attempt, TestCamera { told = owner.darkWhileBlocked(); owner.openOverdue(attempt) })
        }
        assertEquals("the room is told where it can see it", CameraIndication.LED, told)
        owner.stop()
    }

    @Test fun aScreenThatGoesDarkBeforeAndroidAnswersMovesTheLightToTheLed() {
        val owner = newOwner(overlayHeld = { true })
        var told: CameraIndication? = null
        waitingCaller(owner) { attempt -> onVirtualTime {
            promote = {
                dark = true
                SystemClock.advanceSensorTest(1_000) // the camera thread is free, and only waiting for its answer
                told = owner.lightNow
                false
            }
            owner.open(attempt)
        } }
        assertEquals("the room is told where it can see it", CameraIndication.LED, told)
        owner.stop()
    }

    /** Hands [camera] to [attempt] as its open's answer. */
    private fun configure(owner: CameraSessionOwner, attempt: Long, camera: TestCamera) {
        val mine = Class.forName("${CameraSessionOwner::class.java.name}\$Attempt").declaredConstructors
            .first { it.parameterCount == 3 }.apply { isAccessible = true }.newInstance(owner, attempt, true)
        mine.javaClass.getDeclaredField("device").apply { isAccessible = true }.set(mine, camera)
        owner.javaClass.getDeclaredField("current").apply { isAccessible = true }.set(owner, mine)
        owner.javaClass.declaredMethods.single { it.name == "configure" }.apply { isAccessible = true }
            .invoke(owner, mine, camera, ImageReader(bare<Surface>()), null, null)
    }

    @Test fun aSessionThatEndedEarlierLeavesTheNextOneItsThread() {
        assertEarlierSessionLeavesNextItsThread(cameraOwnLight = false, expectedIndication = CameraIndication.OVERLAY)
    }

    @Test fun aSessionThatEndedEarlierLeavesTheNextOneItsThreadWithOwnLight() {
        assertEarlierSessionLeavesNextItsThread(cameraOwnLight = true, expectedIndication = CameraIndication.LED)
    }

    private fun assertEarlierSessionLeavesNextItsThread(cameraOwnLight: Boolean, expectedIndication: CameraIndication) = onVirtualTime {
        val owner = newOwner(overlayHeld = { !cameraOwnLight }, cameraOwnLight = cameraOwnLight)
        lateinit var stuck: StuckThread
        waitingCaller(owner) {
            stuck = StuckThread(owner)
            enabled = false
            owner.onEnabledChanged() // its finish is still to run when the next session is admitted
        }
        enabled = true
        var stopped: CompletableFuture<Unit>? = null
        var closed = false
        waitingCaller(owner) {
            promote = {
                stopped = owner.stop()
                stuck.post {
                    assertEquals("the room is told until the late camera is closed", expectedIndication, owner.light)
                    assertTrue("and the stop is not done", stopped?.isDone == false)
                    closed = true
                }
                true
            }
            stuck.letGo()
        }
        assertTrue("the late open was answered", closed)
        assertEquals(CameraIndication.NONE, owner.light)
        assertTrue(checkNotNull(stopped).isDone)
    }

    @Test fun aSessionConfiguredPastItsDeadlineNeverStartsCapturing() {
        for (late in listOf(false, true)) {
            val owner = newOwner()
            lateinit var camera: TestCamera
            waitingCaller(owner) { attempt ->
                camera = TestCamera { if (late) owner.openOverdue(attempt) }
                configure(owner, attempt, camera)
                assertEquals("late $late", if (late) 0 else 1, camera.captures.get())
                assertEquals("late $late", late, camera.closed)
                if (!late) owner.stop()
            }
            owner.stop()
        }
    }
}
