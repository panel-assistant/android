package io.panelassistant.android.control

import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.AccessibilityTapResult
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DashboardSnapshotCapture
import io.panelassistant.android.platform.RootShell
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class InteractiveControllerTest {
    private class Root(
        private val calls: MutableList<String>,
        runResults: List<Boolean> = emptyList(),
        byteResults: List<ByteArray?> = emptyList(),
        private val usable: Boolean = false,
    ) : RootShell {
        private val runs = runResults.toMutableList()
        private val bytes = byteResults.toMutableList()

        override fun available() = false
        override fun observedUsable() = usable
        var singleAttemptCalls = 0
        override fun run(cmd: String): Boolean {
            calls += "su:$cmd"
            return if (runs.isEmpty()) false else runs.removeAt(0)
        }
        override fun runSingleAttempt(cmd: String, timeoutMs: Long): Boolean {
            singleAttemptCalls++
            return run(cmd)
        }
        override fun runOutput(cmd: String): String? = null
        override fun runBytes(cmd: String): ByteArray? {
            calls += "su-bytes:$cmd"
            return if (bytes.isEmpty()) null else bytes.removeAt(0)
        }
    }

    private class Helper(
        private val calls: MutableList<String>,
        byteResults: List<ByteArray?> = emptyList(),
        private val answers: Boolean = false,
    ) : Daemon {
        private val bytes = byteResults.toMutableList()

        override fun available() = answers
        override fun send(cmd: String): String? = null
        override fun sendLong(cmd: String, timeoutMs: Long) = DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? {
            calls += "helper-bytes:$cmd"
            return if (bytes.isEmpty()) null else bytes.removeAt(0)
        }
    }

    private class Accessibility(
        private val calls: MutableList<String>,
        results: List<Boolean> = emptyList(),
        private val capture: ByteArray? = null,
        private val isConnected: Boolean = false,
        private val tapOutcomes: MutableList<AccessibilityTapResult> = mutableListOf(),
    ) : AccessibilityActions {
        private val remaining = results.toMutableList()

        override fun connected() = isConnected
        override fun back() = result("a11y:back")
        override fun recents() = result("a11y:recents")
        override fun tap(x: Int, y: Int) = result("a11y:tap:$x:$y")
        override fun tapDispatch(x: Int, y: Int): AccessibilityTapResult {
            if (tapOutcomes.isEmpty()) return super.tapDispatch(x, y)
            calls += "a11y:tapDispatch:$x:$y"
            return tapOutcomes.removeAt(0)
        }
        override fun canScreenshot() = capture != null
        override fun screenshot(timeoutMs: Long): ByteArray? {
            calls += "a11y:screenshot"
            return capture
        }

        private fun result(call: String): Boolean {
            calls += call
            return if (remaining.isEmpty()) false else remaining.removeAt(0)
        }
    }

    private class Snapshot(
        private val calls: MutableList<String>,
        private var offered: Boolean = false,
        private var ready: Boolean = false,
        private val capture: ByteArray? = null,
    ) : DashboardSnapshotCapture {
        override fun canOffer(builtinDashboardConfigured: Boolean?) = offered || ready
        override fun canCapture() = ready
        override fun capturePng(timeoutMs: Long): ByteArray? {
            calls += "app:pixelcopy"
            return capture
        }
        fun setForeground(foreground: Boolean) { ready = foreground }
    }

    private fun controller(
        canSu: Boolean,
        calls: MutableList<String>,
        rootRuns: List<Boolean> = emptyList(),
        rootBytes: List<ByteArray?> = emptyList(),
        helperBytes: List<ByteArray?> = emptyList(),
        accessibilityResults: List<Boolean> = emptyList(),
    ) = InteractiveController(
        canSu = canSu,
        root = Root(calls, rootRuns, rootBytes),
        daemon = Helper(calls, helperBytes),
        accessibility = Accessibility(calls, accessibilityResults),
    )

    @Test fun screenshotPrefersSuAndStopsOnNonemptyBytes() {
        val calls = mutableListOf<String>()
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47)
        val result = controller(
            canSu = true,
            calls = calls,
            rootBytes = listOf(png),
            helperBytes = listOf(byteArrayOf(1)),
        ).screenshot()

        assertArrayEquals(png, result)
        assertEquals(listOf("su-bytes:screencap -p"), calls)
    }

    @Test fun screenshotFallsFromEmptySuBytesToHelper() {
        val calls = mutableListOf<String>()
        val png = byteArrayOf(1, 2, 3)
        val result = controller(
            canSu = true,
            calls = calls,
            rootBytes = listOf(byteArrayOf()),
            helperBytes = listOf(png),
        ).screenshot()

        assertArrayEquals(png, result)
        assertEquals(listOf("su-bytes:screencap -p", "helper-bytes:SCREENCAP"), calls)
    }

    @Test fun screenshotFallsFromRawHelperEofToSu() {
        val calls = mutableListOf<String>()
        val png = byteArrayOf(4, 5, 6)
        val result = controller(
            canSu = false,
            calls = calls,
            rootBytes = listOf(png),
            helperBytes = listOf(byteArrayOf()),
        ).screenshot()

        assertArrayEquals(png, result)
        assertEquals(listOf("helper-bytes:SCREENCAP", "su-bytes:screencap -p"), calls)
    }

    @Test fun screenshotReturnsNullAfterEveryRouteFails() {
        val calls = mutableListOf<String>()
        assertNull(controller(canSu = false, calls = calls).screenshot())
        assertEquals(listOf("helper-bytes:SCREENCAP", "su-bytes:screencap -p", "a11y:screenshot"), calls)
    }

    @Test fun aMissingPictureIsLoggedOnceWithItsRoutesUntilOneSucceeds() {
        val lines = mutableListOf<String>()
        val png = byteArrayOf(1)
        val controller = InteractiveController(
            canSu = true,
            root = Root(mutableListOf(), emptyList(), listOf(null, null, png, null)),
            daemon = Helper(mutableListOf(), emptyList()),
            accessibility = Accessibility(mutableListOf(), emptyList()),
            log = { lines += it },
        )
        assertNull(controller.screenshot())
        assertNull(controller.screenshot())
        assertEquals(1, lines.size)
        assertTrue(lines[0], Regex("no picture of the screen: SU \\d+ ms, DAEMON \\d+ ms, ACCESSIBILITY \\d+ ms, APP \\d+ ms").matches(lines[0]))
        assertArrayEquals(png, controller.screenshot())
        assertNull(controller.screenshot())
        assertEquals("a new failure after a success is news", 2, lines.size)
    }

    @Test fun aPanelKnownToHaveSuIsAskedForAPictureBeforeRootHasBeenSeen() {
        assertTrue(controller(canSu = true, calls = mutableListOf()).screenshotReady(rootReady = false))
        assertFalse(controller(canSu = false, calls = mutableListOf()).screenshotReady(rootReady = false))
    }

    @Test fun concurrentScreenshotsAreSingleFlight() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val invocations = AtomicInteger()
        val root = object : RootShell {
            override fun available() = true
            override fun run(cmd: String) = false
            override fun runOutput(cmd: String): String? = null
            override fun runBytes(cmd: String): ByteArray? {
                invocations.incrementAndGet()
                entered.countDown()
                release.await(2, TimeUnit.SECONDS)
                return byteArrayOf(1, 2, 3)
            }
        }
        val controller = InteractiveController(
            canSu = true,
            root = root,
            daemon = Helper(mutableListOf()),
            accessibility = Accessibility(mutableListOf()),
        )
        var first: ByteArray? = null
        val worker = Thread { first = controller.screenshot() }.apply { start() }
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        assertNull(controller.screenshot())
        assertEquals(1, invocations.get())
        release.countDown()
        worker.join(2_000)
        assertArrayEquals(byteArrayOf(1, 2, 3), first)
    }

    @Test fun postTapScreenshotCanWaitBehindTheCaptureAlreadyInFlight() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val invocations = AtomicInteger()
        val root = object : RootShell {
            override fun available() = true
            override fun run(cmd: String) = false
            override fun runOutput(cmd: String): String? = null
            override fun runBytes(cmd: String): ByteArray? {
                val invocation = invocations.incrementAndGet()
                if (invocation == 1) {
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                }
                return byteArrayOf(invocation.toByte())
            }
        }
        val controller = InteractiveController(
            canSu = true,
            root = root,
            daemon = Helper(mutableListOf()),
            accessibility = Accessibility(mutableListOf()),
        )
        val first = Thread { controller.screenshot() }.apply { start() }
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        var waited: RoutedValue<ByteArray>? = null
        val second = Thread { waited = controller.screenshotWithRoute(2_000) }.apply { start() }
        Thread.sleep(25)
        assertTrue("the post-tap capture must wait rather than barge or fail", second.isAlive)
        release.countDown()
        first.join(2_000)
        second.join(2_000)
        assertEquals(2, invocations.get())
        assertEquals(PrivilegeRoute.SU, waited?.route)
        assertArrayEquals(byteArrayOf(2), waited?.value)
    }

    @Test fun backFallsFromPreferredSuToAccessibility() {
        val calls = mutableListOf<String>()
        assertTrue(controller(
            canSu = true,
            calls = calls,
            rootRuns = listOf(false),
            accessibilityResults = listOf(true),
        ).back())
        assertEquals(listOf("su:input keyevent 4", "a11y:back"), calls)
    }

    @Test fun recentsFallsFromPreferredAccessibilityToSu() {
        val calls = mutableListOf<String>()
        assertTrue(controller(
            canSu = false,
            calls = calls,
            rootRuns = listOf(true),
            accessibilityResults = listOf(false),
        ).recents())
        assertEquals(listOf("a11y:recents", "su:input keyevent 187"), calls)
    }

    @Test fun navigationStopsAfterPreferredRouteSucceeds() {
        val calls = mutableListOf<String>()
        assertTrue(controller(
            canSu = false,
            calls = calls,
            rootRuns = listOf(true),
            accessibilityResults = listOf(true),
        ).back())
        assertEquals(listOf("a11y:back"), calls)
    }

    @Test fun navigationReportsAllRoutesFailed() {
        val calls = mutableListOf<String>()
        assertFalse(controller(canSu = true, calls = calls).back())
        assertEquals(listOf("su:input keyevent 4", "a11y:back"), calls)
    }

    @Test fun tapFallsAcrossRoutesAndUsesIntegralCoordinates() {
        val calls = mutableListOf<String>()
        assertTrue(controller(
            canSu = false,
            calls = calls,
            rootRuns = listOf(true),
            accessibilityResults = listOf(false),
        ).tap(12.9f, 34.1f))
        assertEquals(listOf("a11y:tap:12:34", "su:input tap 12 34"), calls)
    }

    @Test fun tapReportsTheRouteThatActuallyCompleted() {
        val calls = mutableListOf<String>()
        val route = controller(
            canSu = false,
            calls = calls,
            accessibilityResults = listOf(true),
        ).tapWithRoute(12f, 34f)
        assertEquals(PrivilegeRoute.ACCESSIBILITY, route)
        assertEquals(listOf("a11y:tap:12:34"), calls)
    }

    @Test fun combinedTapUsesExactlyOneSelectedRouteAndNeverFallsThrough() {
        val calls = mutableListOf<String>()
        val route = controller(
            canSu = false,
            calls = calls,
            rootRuns = listOf(true),
            accessibilityResults = listOf(false),
        ).tapOnceWithRoute(12f, 34f)

        assertNull(route)
        assertEquals(listOf("a11y:tap:12:34"), calls)
    }

    @Test fun combinedTapUsesOneRootCommandAttemptOnRootProfiles() {
        val calls = mutableListOf<String>()
        val route = controller(
            canSu = true,
            calls = calls,
            rootRuns = listOf(true),
            accessibilityResults = listOf(true),
        ).tapOnceWithRoute(12f, 34f)

        assertEquals(PrivilegeRoute.SU, route)
        assertEquals(listOf("su:input tap 12 34"), calls)
    }

    @Test fun tapRejectsInvalidCoordinatesBeforeEitherBoundary() {
        listOf(
            Float.NaN to 1f,
            Float.POSITIVE_INFINITY to 1f,
            -1f to 1f,
            1f to -1f,
        ).forEach { (x, y) ->
            val calls = mutableListOf<String>()
            assertFalse(controller(canSu = true, calls = calls).tap(x, y))
            assertTrue(calls.isEmpty())
        }
    }

    @Test fun screenshotReportsTheRouteThatProducedBytes() {
        val calls = mutableListOf<String>()
        val result = controller(
            canSu = false,
            calls = calls,
            helperBytes = listOf(byteArrayOf(1, 2, 3)),
        ).screenshotWithRoute()
        assertEquals(PrivilegeRoute.DAEMON, result?.route)
        assertArrayEquals(byteArrayOf(1, 2, 3), result?.value)
    }

    @Test fun combinedScreenshotUsesExactlyOneSelectedRoute() {
        val calls = mutableListOf<String>()
        val result = InteractiveController(
            canSu = false,
            root = Root(calls, byteResults = listOf(byteArrayOf(9))),
            daemon = Helper(calls, byteResults = listOf(null)),
            accessibility = Accessibility(calls),
        ).screenshotOnceWithRoute(0)

        assertNull(result)
        assertEquals(listOf("helper-bytes:SCREENCAP"), calls)
    }

    @Test fun screenshotFallsToTheAccessibilityCaptureOnlyAfterBothRootRoutes() {
        val calls = mutableListOf<String>()
        val result = InteractiveController(
            canSu = false,
            root = Root(calls),
            daemon = Helper(calls),
            accessibility = Accessibility(calls, capture = byteArrayOf(7)),
        ).screenshotWithRoute()

        assertEquals(PrivilegeRoute.ACCESSIBILITY, result?.route)
        assertArrayEquals(byteArrayOf(7), result?.value)
        assertEquals(listOf("helper-bytes:SCREENCAP", "su-bytes:screencap -p", "a11y:screenshot"), calls)
    }

    @Test fun aRootCaptureNeverReachesTheAccessibilityCapture() {
        val calls = mutableListOf<String>()
        val result = InteractiveController(
            canSu = true,
            root = Root(calls, byteResults = listOf(byteArrayOf(1))),
            daemon = Helper(calls),
            accessibility = Accessibility(calls, capture = byteArrayOf(7)),
        ).screenshotWithRoute()

        assertEquals(PrivilegeRoute.SU, result?.route)
        assertEquals(listOf("su-bytes:screencap -p"), calls)
    }

    @Test fun combinedScreenshotUsesTheAccessibilityCaptureWhenNoHelperAnswers() {
        val calls = mutableListOf<String>()
        val result = InteractiveController(
            canSu = false,
            root = Root(calls, byteResults = listOf(byteArrayOf(9))),
            daemon = Helper(calls, byteResults = listOf(byteArrayOf(8))),
            accessibility = Accessibility(calls, capture = byteArrayOf(7)),
        ).screenshotOnceWithRoute(0)

        assertEquals(PrivilegeRoute.ACCESSIBILITY, result?.route)
        assertEquals(listOf("a11y:screenshot"), calls)
    }

    @Test fun combinedScreenshotKeepsTheHelperWhereItAnswers() {
        val calls = mutableListOf<String>()
        val result = InteractiveController(
            canSu = false,
            root = Root(calls),
            daemon = Helper(calls, byteResults = listOf(byteArrayOf(8)), answers = true),
            accessibility = Accessibility(calls, capture = byteArrayOf(7)),
        ).screenshotOnceWithRoute(0)

        assertEquals(PrivilegeRoute.DAEMON, result?.route)
        assertEquals(listOf("helper-bytes:SCREENCAP"), calls)
    }

    @Test fun failedAccessibilityFallsThroughToSpeculativeSu() {
        val calls = mutableListOf<String>()
        assertTrue(controller(canSu = false, calls = calls, rootRuns = listOf(true)).back())
        assertEquals(listOf("a11y:back", "su:input keyevent 4"), calls)
    }

    @Test fun rootlessApi26To29AdvertisesViewWhileBackgroundedAndCapturesOnceForeground() {
        val calls = mutableListOf<String>()
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 26)
        val snapshot = Snapshot(calls, offered = true, ready = false, capture = png)
        val ic = InteractiveController(
            canSu = false,
            root = Root(calls),
            daemon = Helper(calls),
            accessibility = Accessibility(calls, capture = null, isConnected = true),
            dashboardSnapshot = snapshot,
        )

        // Background state: view/card is advertised from stable support, while capture stays gated.
        assertTrue(ic.screenshotReady(rootReady = false))
        assertTrue(ic.canView(builtinDashboard = true))
        assertTrue(ic.canControl())
        assertNull(ic.screenshotWithRoute())
        assertFalse("backgrounded PixelCopy must not attempt capture", "app:pixelcopy" in calls)

        // Same controller after dashboard resumes: PixelCopy serves live and post-tap captures.
        calls.clear()
        snapshot.setForeground(true)
        val result = ic.screenshotWithRoute()
        assertEquals(PrivilegeRoute.APP, result?.route)
        assertArrayEquals(png, result?.value)
        assertEquals(listOf("helper-bytes:SCREENCAP", "su-bytes:screencap -p", "a11y:screenshot", "app:pixelcopy"), calls)
    }

    @Test fun combinedScreenshotUsesInAppPixelCopyOnRootlessApi26To29WhenAccessibilityCannotCapture() {
        val calls = mutableListOf<String>()
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 28)
        val result = InteractiveController(
            canSu = false,
            root = Root(calls),
            daemon = Helper(calls, answers = false),
            accessibility = Accessibility(calls, capture = null, isConnected = true),
            dashboardSnapshot = Snapshot(calls, ready = true, capture = png),
        ).screenshotOnceWithRoute(0)

        assertEquals(PrivilegeRoute.APP, result?.route)
        assertArrayEquals(png, result?.value)
        assertEquals(listOf("app:pixelcopy"), calls)
    }

    @Test fun fullDisplayAccessibilityAndRootCapturesAlwaysPrecedeInAppPixelCopy() {
        val a11yCalls = mutableListOf<String>()
        val a11yPng = byteArrayOf(30)
        val a11yController = InteractiveController(
            canSu = false,
            root = Root(a11yCalls),
            daemon = Helper(a11yCalls),
            accessibility = Accessibility(a11yCalls, capture = a11yPng, isConnected = true),
            dashboardSnapshot = Snapshot(a11yCalls, ready = true, capture = byteArrayOf(28)),
        )
        assertTrue(a11yController.canView(builtinDashboard = false))
        assertTrue(a11yController.canControl())
        assertEquals(PrivilegeRoute.ACCESSIBILITY, a11yController.screenshotWithRoute()?.route)
        assertFalse("in-app PixelCopy must not run when accessibility takeScreenshot succeeded", "app:pixelcopy" in a11yCalls)
        assertEquals(PrivilegeRoute.ACCESSIBILITY, a11yController.screenshotOnceWithRoute(0)?.route)
        assertFalse("post-tap capture must prefer accessibility takeScreenshot over PixelCopy", "app:pixelcopy" in a11yCalls)

        val rootCalls = mutableListOf<String>()
        val rootController = InteractiveController(
            canSu = true,
            root = Root(rootCalls, byteResults = listOf(byteArrayOf(1))),
            daemon = Helper(rootCalls),
            accessibility = Accessibility(rootCalls),
            dashboardSnapshot = Snapshot(rootCalls, ready = true, capture = byteArrayOf(28)),
        )
        assertEquals(PrivilegeRoute.SU, rootController.screenshotWithRoute()?.route)
        assertEquals(listOf("su-bytes:screencap -p"), rootCalls)
    }

    @Test fun suFreePolicySkipsSuFallbackForScreenshotsNavigationAndCapabilityChecks() {
        val calls = mutableListOf<String>()
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val controller = InteractiveController(
            canSu = false,
            allowSuFallback = false,
            root = Root(calls, runResults = listOf(true, true, true), byteResults = listOf(byteArrayOf(9)), usable = true),
            daemon = Helper(calls, answers = false),
            accessibility = Accessibility(calls, capture = png, isConnected = false, results = listOf(false, false, false)),
            dashboardSnapshot = Snapshot(calls, ready = false, capture = null),
        )
        assertFalse("su-free profile must not treat root as a back route", controller.canBack())
        assertFalse("su-free profile must not invoke su when back fails", controller.back())
        assertFalse("su-free profile must not invoke su when recents fails", controller.recents())
        assertNull("su-free profile must not invoke su when tap fails", controller.tapWithRoute(10f, 20f))
        val shot = controller.screenshotWithRoute()
        assertEquals(PrivilegeRoute.ACCESSIBILITY, shot?.route)
        assertArrayEquals(png, shot?.value)
        assertTrue("su-free policy must never dispatch su: $calls", calls.none { it.startsWith("su") })
    }

    @Test fun stripReplayUsesAccessibilityFirstWhenConnectedAndNeverSendsTwice() {
        // Connected accessibility on a rooted panel: uses accessibility first and never touches su.
        val connectedCalls = mutableListOf<String>()
        var observedTapping = false
        val connectedController = InteractiveController(
            canSu = true,
            root = Root(connectedCalls, runResults = listOf(true), usable = true),
            daemon = Helper(connectedCalls),
            accessibility = object : AccessibilityActions {
                override fun connected() = true
                override fun back() = false
                override fun recents() = false
                override fun tap(x: Int, y: Int) = false
                override fun tapDispatch(x: Int, y: Int): AccessibilityTapResult {
                    observedTapping = InteractiveController.tapping
                    connectedCalls += "a11y:tapDispatch:$x:$y"
                    return AccessibilityTapResult.COMPLETED
                }
            },
            dashboardSnapshot = Snapshot(connectedCalls),
        )
        assertEquals(PrivilegeRoute.ACCESSIBILITY, connectedController.replayStripTapWithRoute(240f, 460f))
        assertTrue("InteractiveController.tapping must be true while strip tap is in flight", observedTapping)
        assertFalse("InteractiveController.tapping clears after strip tap finishes", InteractiveController.tapping)
        assertEquals(listOf("a11y:tapDispatch:240:460"), connectedCalls)

        // Accepted-but-unconfirmed accessibility gesture (timed out or cancelled): MUST NOT fall back to root.
        val unconfirmedCalls = mutableListOf<String>()
        val unconfirmedController = InteractiveController(
            canSu = true,
            root = Root(unconfirmedCalls, runResults = listOf(true), usable = true),
            daemon = Helper(unconfirmedCalls),
            accessibility = Accessibility(
                unconfirmedCalls,
                isConnected = true,
                tapOutcomes = mutableListOf(AccessibilityTapResult.SUBMITTED_UNCONFIRMED),
            ),
            dashboardSnapshot = Snapshot(unconfirmedCalls),
        )
        assertNull(unconfirmedController.replayStripTapWithRoute(240f, 460f))
        assertEquals(
            "accepted accessibility gesture must never fall back to root (prevents double tap)",
            listOf("a11y:tapDispatch:240:460"),
            unconfirmedCalls,
        )

        // Synchronous pre-dispatch refusal (NOT_DISPATCHED): safe to fall back to a single root attempt.
        val refusedCalls = mutableListOf<String>()
        val refusedRoot = Root(refusedCalls, runResults = listOf(true), usable = true)
        val refusedController = InteractiveController(
            canSu = true,
            root = refusedRoot,
            daemon = Helper(refusedCalls),
            accessibility = Accessibility(
                refusedCalls,
                isConnected = true,
                tapOutcomes = mutableListOf(AccessibilityTapResult.NOT_DISPATCHED),
            ),
            dashboardSnapshot = Snapshot(refusedCalls),
        )
        assertEquals(PrivilegeRoute.SU, refusedController.replayStripTapWithRoute(240f, 460f))
        assertEquals(1, refusedRoot.singleAttemptCalls)
        assertEquals(listOf("a11y:tapDispatch:240:460", "su:input tap 240 460"), refusedCalls)

        // Disconnected accessibility: skips accessibility and runs a single root attempt.
        val disconnectedCalls = mutableListOf<String>()
        val disconnectedRoot = Root(disconnectedCalls, runResults = listOf(true), usable = true)
        val disconnectedController = InteractiveController(
            canSu = true,
            root = disconnectedRoot,
            daemon = Helper(disconnectedCalls),
            accessibility = Accessibility(disconnectedCalls, isConnected = false, results = listOf(true)),
            dashboardSnapshot = Snapshot(disconnectedCalls),
        )
        assertEquals(PrivilegeRoute.SU, disconnectedController.replayStripTapWithRoute(100f, 450f))
        assertEquals(1, disconnectedRoot.singleAttemptCalls)
        assertEquals(listOf("su:input tap 100 450"), disconnectedCalls)

        // Disconnected accessibility with su fallback disallowed: runs neither.
        val suFreeCalls = mutableListOf<String>()
        val suFreeController = InteractiveController(
            canSu = false,
            allowSuFallback = false,
            root = Root(suFreeCalls, runResults = listOf(true), usable = true),
            daemon = Helper(suFreeCalls),
            accessibility = Accessibility(suFreeCalls, isConnected = false),
            dashboardSnapshot = Snapshot(suFreeCalls),
        )
        assertNull(suFreeController.replayStripTapWithRoute(100f, 450f))
        assertTrue(suFreeCalls.isEmpty())
    }

    @Test fun stripReplayLeavesBackRecentsAndHomeAssistantTapRoutesUnchanged() {
        val calls = mutableListOf<String>()
        val controller = InteractiveController(
            canSu = true,
            root = Root(calls, runResults = listOf(true, true, true, true), usable = true),
            daemon = Helper(calls),
            accessibility = Accessibility(calls, results = listOf(true, true, true, true), isConnected = true),
            dashboardSnapshot = Snapshot(calls),
        )
        assertTrue(controller.back())
        assertTrue(controller.recents())
        assertEquals(PrivilegeRoute.SU, controller.tapWithRoute(50f, 60f))
        assertEquals(PrivilegeRoute.SU, controller.tapOnceWithRoute(70f, 80f))
        assertEquals(
            listOf(
                "su:input keyevent 4",
                "su:input keyevent 187",
                "su:input tap 50 60",
                "su:input tap 70 80",
            ),
            calls,
        )
    }
}
