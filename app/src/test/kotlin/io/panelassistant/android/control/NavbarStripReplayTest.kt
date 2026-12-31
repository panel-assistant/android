package io.panelassistant.android.control

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.media.ScriptedAudioManager
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.DashboardSnapshotCapture
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.testsupport.UiViews
import io.panelassistant.android.testsupport.UiViewsRunner
import io.panelassistant.android.testsupport.allocateInstance
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Over other apps, the swipe-reveal strip must wait until Android has actually made the strip
 * untouchable before replaying a tap, must never loop a replayed tap back into the strip, must not
 * send a tap twice, must not replay cancelled gestures, and must restore touchability on timeout or
 * refusal.
 */
@RunWith(UiViewsRunner::class)
class NavbarStripReplayTest {
    private val windows = CopyOnWriteArrayList<Pair<View, WindowManager.LayoutParams>>()
    private val layoutUpdates = CopyOnWriteArrayList<Int>()
    private val replays = CopyOnWriteArrayList<Pair<Float, Float>>()
    private var failLayoutUpdates = false
    private var replayGate: CountDownLatch? = null
    private var replayStarted: CountDownLatch? = null
    private var replayFinished: CountDownLatch? = null
    private val tempDir: File = scratchDirectory("navbar-strip-replay").toFile()
    private lateinit var controller: NavbarController

    @Before fun setUp() {
        UiViews.startWith(PanelContext())
        Looper.beginMainLooperTest()
        SystemClock.beginSensorTest()
        OwnScreenForeground.reset()
        BuiltinDashboard.setNavbarRevealHandler(null)
        windows.clear()
        layoutUpdates.clear()
        replays.clear()
        failLayoutUpdates = false
        replayGate = null
        replayStarted = null
        replayFinished = null
        controller = newController()
        assertEquals(
            NavbarModeApplyStatus.APPLIED,
            controller.applyAsync(NavbarController.MODE_SWIPE).get(10, TimeUnit.SECONDS).status,
        )
        assertEquals("strip window added over another app", 1, windows.size)
    }

    @After fun tearDown() {
        replayGate?.countDown()
        controller.cleanup()
        OwnScreenForeground.reset()
        BuiltinDashboard.setNavbarRevealHandler(null)
        SystemClock.endSensorTest()
        Looper.endMainLooperTest()
    }

    /** After ACTION_UP, replay starts only after Android completes pre-draw relayout + next frame, and touchability returns only after replay finishes. */
    @Test fun stripWaitsForAndroidRelayoutBeforeReplayingTap() {
        val (strip, lp) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        replayStarted = started
        replayGate = release
        replayFinished = finished

        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))

        assertTrue(
            "strip must be flagged FLAG_NOT_TOUCHABLE immediately on ACTION_UP",
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0,
        )
        val preDrawListeners = UiViews.preDrawListenersOf(strip)
        assertTrue(
            "strip must register an OnPreDrawListener to await Android's relayout before replaying",
            preDrawListeners.isNotEmpty(),
        )
        assertTrue(
            "strip must trigger a traversal/draw so relayoutWindow completes before replay",
            UiViews.invalidations(strip) > 0,
        )
        assertTrue("replay must NOT start before pre-draw relayout completes", replays.isEmpty())

        // Fire pre-draw (relayoutWindow + performDraw frame); replay still waits for postOnAnimation commit.
        preDrawListeners.forEach { assertTrue(it.onPreDraw()) }
        assertTrue("pre-draw listener removes itself once fired", UiViews.preDrawListenersOf(strip).isEmpty())
        assertTrue("replay waits one frame after pre-draw before injecting", replays.isEmpty())

        // Advance past the next frame: replay now starts while strip is untouchable.
        assertEquals(1, UiViews.drainPostAnimations(strip))
        assertTrue("replay must start once Android has committed untouchable relayout", started.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(240f to 460f), replays.toList())
        assertTrue(
            "strip remains FLAG_NOT_TOUCHABLE while replay is executing",
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0,
        )
        // A replayed touch hitting the strip while replay is executing must be ignored (cannot loop back).
        assertFalse(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertFalse(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))

        // Finish replay -> main looper restores strip touchability.
        release.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        // Wait briefly for navDispatcher to run work.finish() and post to main, then drain main.
        waitUntil {
            SystemClock.advanceSensorTest(0)
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0
        }
        assertEquals("strip touchability restored after replay completes", 0, lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertEquals("exactly one replay was sent", 1, replays.size)
    }

    /** A touch reaching the strip while FLAG_NOT_TOUCHABLE is active must be ignored and never replayed. */
    @Test fun touchArrivingWhileUntouchableNeverLoopsBackToStrip() {
        val (strip, _) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))

        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))
        val updatesAfterFirst = layoutUpdates.size

        // Simulate a replayed tap landing on the strip while FLAG_NOT_TOUCHABLE is still set.
        assertFalse(
            "strip must reject touches while untouchable so a replayed tap can never loop back",
            listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)),
        )
        assertFalse(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))
        assertEquals("ignored touch must not schedule another layout update", updatesAfterFirst, layoutUpdates.size)
    }

    /** A cancelled touch gesture on the strip must never replay a tap. */
    @Test fun cancelledGestureNeverReplaysTap() {
        val (strip, lp) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))

        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_CANCEL, 240f, 460f)))

        assertEquals("ACTION_CANCEL must not toggle strip layout or start replay", 0, layoutUpdates.size)
        assertEquals(0, lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertTrue(replays.isEmpty())
    }

    /** If WindowManager rejects FLAG_NOT_TOUCHABLE, the strip restores flags and never replays. */
    @Test fun failedUntouchableUpdateAbortsReplayAndRestoresFlags() {
        val (strip, lp) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))
        failLayoutUpdates = true

        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))

        assertEquals(
            "failed updateViewLayout must restore FLAG_NOT_TOUCHABLE off",
            0,
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        )
        assertTrue(
            "failed updateViewLayout must not arm relayout/replay",
            UiViews.preDrawListenersOf(strip).isEmpty(),
        )
        assertTrue(replays.isEmpty())
    }

    /** Double-firing the relayout callback never sends a tap twice; removing the strip before relayout cancels replay. */
    @Test fun doubleReadyNeverSendsTwiceAndStripRemovalCancelsPendingReplay() {
        controller.cleanup()
        windows.clear()
        replays.clear()

        var readyCallback: (() -> Unit)? = null
        var cancelled = 0
        controller = newController(
            awaitUntouchable = { _, onReady, _ ->
                readyCallback = onReady
                { cancelled++ }
            },
        )
        assertEquals(
            NavbarModeApplyStatus.APPLIED,
            controller.applyAsync(NavbarController.MODE_SWIPE).get(10, TimeUnit.SECONDS).status,
        )

        val (strip1, lp1) = windows.single()
        val listener1 = requireNotNull(UiViews.touchListenerOf(strip1))
        val done = CountDownLatch(1)
        replayFinished = done

        assertTrue(listener1.onTouch(strip1, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 200f, 455f)))
        assertTrue(listener1.onTouch(strip1, UiViews.motionEvent(MotionEvent.ACTION_UP, 200f, 455f)))
        assertTrue(replays.isEmpty())

        // Fire ready twice defensively: replay must still execute exactly once.
        val firstReady = requireNotNull(readyCallback)
        firstReady.invoke()
        firstReady.invoke()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        waitUntil {
            SystemClock.advanceSensorTest(0)
            lp1.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0
        }
        assertEquals("double ready callback must still send tap exactly once", 1, replays.size)

        // Start a second tap, then withdraw the strip (own activity comes in front) before relayout finishes.
        assertTrue(listener1.onTouch(strip1, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 210f, 465f)))
        assertTrue(listener1.onTouch(strip1, UiViews.motionEvent(MotionEvent.ACTION_UP, 210f, 465f)))
        val pendingReady = requireNotNull(readyCallback)

        OwnScreenForeground.setActivityInFront(Any(), true)
        SystemClock.advanceSensorTest(0)
        assertEquals("strip removed when own activity comes in front", 0, windows.size)
        assertEquals("removing strip cancels pending relayout wait", 1, cancelled)

        // Even a late ready callback after removal must not send the stale tap.
        pendingReady.invoke()
        Thread.sleep(50)
        assertEquals("stale tap must never replay after strip removal", 1, replays.size)
    }

    /** If Android never draws the strip (e.g. display slept), timeout abandons the stale tap and restores touchability. */
    @Test fun relayoutTimeoutAbandonsStaleTapAndRestoresTouchability() {
        val (strip, lp) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))

        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))
        assertTrue(lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertTrue(UiViews.preDrawListenersOf(strip).isNotEmpty())

        // Advance past STRIP_UNTOUCHABLE_TIMEOUT_MS (250 ms) without firing onPreDraw.
        SystemClock.advanceSensorTest(300)
        assertTrue("timeout detaches pre-draw listener", UiViews.preDrawListenersOf(strip).isEmpty())
        assertEquals("timeout restores strip touchability", 0, lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertTrue("timed-out stale tap is abandoned and never replayed", replays.isEmpty())
    }

    /** A replay already queued on the nav worker is skipped if the strip is cancelled before the worker executes it. */
    @Test fun queuedReplayCancelledBeforeWorkerRunsNeverInjectsTap() {
        val queued = mutableListOf<Pair<() -> Unit, () -> Unit>>()
        val (strip, lp) = windows.single()
        var readyCallback: (() -> Unit)? = null
        val replay = StripTapReplay(
            wm = PanelContext().getSystemService(Context.WINDOW_SERVICE) as WindowManager,
            main = android.os.Handler(Looper.getMainLooper()),
            postToMain = { it.run(); true },
            isActiveStrip = { true },
            swipeMinPx = { 20 },
            onSwipeUp = {},
            submitReplay = { action, finish -> queued += action to finish },
            performTap = { x, y -> replays += x to y },
            awaitUntouchable = { _, onReady, _ ->
                readyCallback = onReady
                {}
            },
        )
        replay.attach(strip, lp)
        val listener = requireNotNull(UiViews.touchListenerOf(strip))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))
        requireNotNull(readyCallback).invoke()
        assertEquals("replay queued on worker", 1, queued.size)

        // Strip is removed before the queued worker item runs.
        replay.cancel()
        queued.single().first.invoke()
        queued.single().second.invoke()
        assertTrue("cancelled queued replay must never inject a tap", replays.isEmpty())
    }

    /** Ordinary Home Assistant remote taps (tapWithRoute / tapOnceWithRoute) hitting the strip over a foreign app's
     *  bottom 48 dp must be forwarded through the strip, not dropped because InteractiveController.tapping is active. */
    @Test fun ordinaryRemoteTapInjectionInBottomBandIsForwardedByStrip() {
        val (strip, lp) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))

        fun assertRemoteTapForwarded(invokeRemote: (InteractiveController) -> PrivilegeRoute?, expectedX: Float, expectedY: Float) {
            replays.clear()
            val finished = CountDownLatch(1)
            replayFinished = finished
            var downAccepted = false
            var upAccepted = false
            var sawGlobalTapping = false
            val fakeRoot = object : RootShell {
                override fun available() = true
                override fun run(cmd: String): Boolean {
                    sawGlobalTapping = InteractiveController.tapping
                    downAccepted = listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, expectedX, expectedY))
                    upAccepted = listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, expectedX, expectedY))
                    return true
                }
                override fun runOutput(cmd: String): String? = null
                override fun runBytes(cmd: String): ByteArray? = null
            }
            val remote = InteractiveController(
                canSu = true,
                root = fakeRoot,
                daemon = FakeDaemon(),
                accessibility = object : AccessibilityActions {
                    override fun connected() = false
                    override fun back() = false
                    override fun recents() = false
                    override fun tap(x: Int, y: Int) = false
                },
                dashboardSnapshot = object : DashboardSnapshotCapture {
                    override fun canOffer(builtinDashboardConfigured: Boolean?) = false
                    override fun canCapture() = false
                    override fun capturePng(timeoutMs: Long): ByteArray? = null
                },
            )
            assertEquals(PrivilegeRoute.SU, invokeRemote(remote))
            assertTrue("remote injection raised InteractiveController.tapping", sawGlobalTapping)
            assertTrue("strip must accept DOWN during ordinary HA remote injection", downAccepted)
            assertTrue("strip must accept UP during ordinary HA remote injection", upAccepted)
            assertTrue(
                "strip becomes untouchable to forward the remote tap",
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0,
            )
            UiViews.preDrawListenersOf(strip).forEach { assertTrue(it.onPreDraw()) }
            assertEquals(1, UiViews.drainPostAnimations(strip))
            assertTrue("strip forwards remote tap after relayout", finished.await(5, TimeUnit.SECONDS))
            waitUntil {
                SystemClock.advanceSensorTest(0)
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE == 0
            }
            assertEquals(listOf(expectedX to expectedY), replays.toList())
        }

        // Cover both RemoteControlRoutes injection entry points: tapWithRoute (capture=false) and tapOnceWithRoute (capture=true).
        assertRemoteTapForwarded({ it.tapWithRoute(240f, 460f) }, 240f, 460f)
        assertRemoteTapForwarded({ it.tapOnceWithRoute(180f, 470f) }, 180f, 470f)
    }

    /** While a strip replay itself is in flight, even a fresh touchable strip view ignores re-entrant touches. */
    @Test fun stripReplayInFlightRejectsReentrantTouchesEvenOnFreshStripView() {
        val (strip, lp) = windows.single()
        val listener = requireNotNull(UiViews.touchListenerOf(strip))
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        replayStarted = started
        replayGate = release
        replayFinished = finished

        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)))
        assertTrue(listener.onTouch(strip, UiViews.motionEvent(MotionEvent.ACTION_UP, 240f, 460f)))
        UiViews.preDrawListenersOf(strip).forEach { assertTrue(it.onPreDraw()) }
        assertEquals(1, UiViews.drainPostAnimations(strip))
        assertTrue(started.await(5, TimeUnit.SECONDS))

        // Even if the strip is removed and re-added with FLAG_NOT_TOUCHABLE clear while performTap is still executing,
        // the in-flight strip replay itself still suppresses re-entry.
        OwnScreenForeground.setActivityInFront(this, true)
        SystemClock.advanceSensorTest(0)
        OwnScreenForeground.setActivityInFront(this, false)
        SystemClock.advanceSensorTest(0)
        val (freshStrip, freshLp) = windows.single()
        assertEquals(0, freshLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        val freshListener = requireNotNull(UiViews.touchListenerOf(freshStrip))
        assertFalse(
            "in-flight strip replay must reject touches even on a fresh touchable strip",
            freshListener.onTouch(freshStrip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f)),
        )

        release.countDown()
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        waitUntil {
            freshListener.onTouch(freshStrip, UiViews.motionEvent(MotionEvent.ACTION_DOWN, 240f, 460f))
        }
        assertTrue(freshListener.onTouch(freshStrip, UiViews.motionEvent(MotionEvent.ACTION_CANCEL, 240f, 460f)))
        assertEquals("only the original replay executed", 1, replays.size)
    }

    private fun waitUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(10)
        }
        assertTrue("condition did not settle within 5s", predicate())
    }

    private fun newController(
        awaitUntouchable: ((View, () -> Unit, () -> Unit) -> () -> Unit)? = null,
    ) = NavbarController(
        context = PanelContext(),
        system = allocateInstance(SystemController::class.java),
        volume = VolumeController(PanelContext()),
        brightness = BrightnessController(
            PanelContext(),
            FakeDaemon(),
            BacklightScale.IDENTITY,
            object : BrightnessSetting {
                private var value = 128
                override fun write(value: Int): Boolean { this.value = value; return true }
                override fun read() = value
            },
        ),
        launcherPkg = { "" },
        dashboardPkg = { "" },
        appCanSu = true,
        hasRecents = false,
        overlayHeld = { true },
        postModeToMain = { it.run(); true },
        stripTap = { x, y ->
            replays += x to y
            replayStarted?.countDown()
            replayGate?.await(5, TimeUnit.SECONDS)
            replayFinished?.countDown()
        },
        awaitStripUntouchable = awaitUntouchable,
    )

    private inner class PanelContext : ContextWrapper(null) {
        override fun getSystemService(name: String): Any? = when (name) {
            Context.WINDOW_SERVICE -> Proxy.newProxyInstance(javaClass.classLoader, arrayOf(WindowManager::class.java)) { _, method, args ->
                when (method.name) {
                    "addView" -> windows += (args[0] as View) to (args[1] as WindowManager.LayoutParams)
                    "removeView" -> windows.removeIf { it.first === args[0] }
                    "updateViewLayout" -> {
                        if (failLayoutUpdates) throw IllegalArgumentException("window not attached")
                        layoutUpdates += (args[1] as WindowManager.LayoutParams).flags
                    }
                }
                null
            }
            Context.AUDIO_SERVICE -> ScriptedAudioManager()
            else -> null
        }

        override fun getNoBackupFilesDir(): File = tempDir
        override fun getApplicationContext(): Context = this

        @Suppress("DEPRECATION")
        override fun getResources(): Resources = object : Resources(null, null, null) {
            override fun getDisplayMetrics() = DisplayMetrics().apply {
                density = 1f
                widthPixels = 480
                heightPixels = 480
            }
        }

        override fun getPackageName(): String = "io.panelassistant.android"
    }
}
