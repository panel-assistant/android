package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.WakeTap
import io.panelassistant.android.device.ScreenOff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ScreenController's never-blank logic — the top invariant — over the seamed collaborators (Backlight,
 * ScreenPower, RootShell, Daemon), no device. Covers looksDark polarity per tier, the intendedOff flag,
 * and the daemon → su → brightness screen-off/on tier selection.
 */
class ScreenControllerTest {

    private val backlight = FakeBacklight()
    private val power = FakeScreenPower()
    private val wakeTap = FakeWakeTap()  // canArm=true by default: overlay available, so real screen-off runs

    private fun controller(
        blPower: String? = null,          // helper BLPOWER read: "4"=off, "0"=on, null=no helper answer
        suRuns: Boolean = true,           // does the su bl_power write succeed
        daemon: Map<String, String> = emptyMap(),
    ): Pair<ScreenController, FakeRootShell> {
        // su could read bl_power too; the controller must never ask it (repeated reads are helper-only).
        val root = FakeRootShell(outputs = mapOf("bl_power" to "4"), runResult = suRuns)
        val replies = blPower?.let { mapOf("BLPOWER" to it) + daemon } ?: daemon
        return ScreenController(backlight, power, root, FakeDaemon(replies), wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {}) to root
    }

    private fun assertRendererWakeAfter(sc: ScreenController, physicalWakeComplete: () -> Boolean) {
        var observedCompleteWake = false
        val listener: (Boolean) -> Unit = { awake ->
            if (awake) observedCompleteWake = physicalWakeComplete() && power.pulses == 1
        }
        BuiltinDashboard.setScreenListener(listener)
        try {
            sc.wake()
        } finally {
            BuiltinDashboard.clearScreenListener(listener)
        }
        assertTrue(observedCompleteWake)
    }

    // --- looksDark polarity ---
    @Test fun daemonBlPowerOffOverridesNonzeroBrightnessAndUnreadableRoot() {
        backlight.level = 120
        val (sc, root) = controller(blPower = null, daemon = mapOf("BLPOWER" to "4"))
        assertTrue(sc.looksDark())
        assertTrue("authoritative daemon read must avoid failed root probing", root.outputRan.isEmpty())
    }

    @Test fun daemonBlPowerOnUsesEffectiveBrightnessToDistinguishVisibleFromZero() {
        backlight.level = 120
        assertFalse(controller(blPower = "4", daemon = mapOf("BLPOWER" to "0")).first.looksDark())
        backlight.level = 0
        assertTrue(controller(blPower = "4", daemon = mapOf("BLPOWER" to "0")).first.looksDark())
    }

    @Test fun daemonBlPowerUnavailableFallsBackToBrightnessNeverRoot() {
        backlight.level = 120
        val (lit, litRoot) = controller(daemon = mapOf("BLPOWER" to "ERR"))
        assertFalse(lit.looksDark())
        backlight.level = 0
        val (dark, darkRoot) = controller(daemon = mapOf("BLPOWER" to "ERR"))
        assertTrue(dark.looksDark())
        assertTrue(litRoot.outputRan.isEmpty() && darkRoot.outputRan.isEmpty())
    }

    @Test fun daemonBlPowerExternalChangeIsObservedWithoutACommand() {
        val replies = mutableMapOf("BLPOWER" to "0")
        backlight.level = 120
        val (sc, _) = controller(daemon = replies)
        assertFalse(sc.looksDark())
        replies["BLPOWER"] = "4"
        assertTrue(sc.looksDark())
    }

    @Test fun looksDarkFalseWhenBlPowerOnAndBrightnessVisible() {
        backlight.level = 120
        assertFalse(controller(blPower = "0").first.looksDark())
    }

    @Test fun looksDarkTrueWhenBlPowerOnButBrightnessZero() {
        backlight.level = 0
        assertTrue(controller(blPower = "0").first.looksDark())
    }

    @Test fun looksDarkFallsBackToBrightnessWhenBlPowerUnreadable() {
        backlight.level = 0
        assertTrue("brightness 0 with unknown bl_power reads dark", controller(blPower = null).first.looksDark())
        backlight.level = 120
        assertFalse("brightness >0 with unknown bl_power reads lit", controller(blPower = null).first.looksDark())
    }

    @Test fun observedDarkPreservesUnknownWhenNeitherTierCanRead() {
        backlight.level = -1
        assertEquals(null, controller(blPower = null).first.observedDark())
        assertFalse("unknown must not trigger never-blank hardware changes", controller(blPower = null).first.looksDark())
    }

    @Test fun neverBlankRecoversDarkInteractivePanelsButNotAndroidSleep() {
        val sc = ScreenController(
            backlight, power, FakeRootShell(), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO,
        )
        backlight.level = 0
        power.interactive = true
        assertTrue(sc.recoverUnexpectedDark())
        assertEquals(1, power.pulses)

        power.interactive = false
        backlight.level = 0
        assertFalse("normal non-interactive Android sleep must not be woken", sc.recoverUnexpectedDark())
    }

    @Test fun neverBlankStillLeavesExplicitScreenOffAlone() {
        val sc = ScreenController(
            backlight, power, FakeRootShell(), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO,
        )
        power.interactive = true
        sc.sleep()

        assertFalse(sc.recoverUnexpectedDark())
        assertTrue(sc.isIntendedOff())
    }

    @Test fun neverBlankRevalidatesInteractivityAfterTheBacklightRead() {
        var reads = 0
        val transitioningPower = object : io.panelassistant.android.platform.ScreenPower {
            override fun isInteractive(): Boolean = ++reads == 1
            override fun pulseWake() = Unit
        }
        val sc = ScreenController(
            FakeBacklight(0), transitioningPower, FakeRootShell(), FakeDaemon(), wakeTap,
            ScreenOff.BRIGHTNESS_ZERO,
        )

        assertFalse(sc.recoverUnexpectedDark())
        assertEquals(2, reads)
    }

    @Test fun explicitScreenOffWinsWhileNeverBlankIsObservingDarkness() {
        val observationStarted = CountDownLatch(1)
        val releaseObservation = CountDownLatch(1)
        var reads = 0
        val blockingBacklight = object : Backlight {
            val calls = Collections.synchronizedList(mutableListOf<String>())
            override fun getBrightness(): Int {
                if (++reads == 1) {
                    observationStarted.countDown()
                    assertTrue(releaseObservation.await(1, TimeUnit.SECONDS))
                    return 0
                }
                return 120
            }
            override fun setBrightness(level: Int) { calls += "set:$level" }
            override fun setBrightnessRaw(level: Int) { calls += "raw:$level" }
        }
        val sc = ScreenController(
            blockingBacklight, power, FakeRootShell(), FakeDaemon(), wakeTap,
            ScreenOff.BRIGHTNESS_ZERO,
        )
        var recovered: Boolean? = null
        val recovery = Thread(
            { recovered = sc.recoverUnexpectedDark() },
            "test-never-blank-recovery",
        ).apply { start() }

        assertTrue(observationStarted.await(1, TimeUnit.SECONDS))
        sc.sleep()
        releaseObservation.countDown()
        recovery.join(TimeUnit.SECONDS.toMillis(2))

        assertFalse("recovery thread must finish", recovery.isAlive)
        assertEquals(false, recovered)
        assertTrue("the explicit screen-off must remain authoritative", sc.isIntendedOff())
        assertEquals(listOf("raw:0"), blockingBacklight.calls)
        assertEquals("the rejected recovery must not pulse wake", 0, power.pulses)
    }

    @Test fun positiveBrightnessWriteWinsWhileNeverBlankIsObservingDarkness() {
        val observationStarted = CountDownLatch(1)
        val releaseObservation = CountDownLatch(1)
        var reads = 0
        val blockingBacklight = object : Backlight {
            @Volatile var level = 0
            val calls = Collections.synchronizedList(mutableListOf<String>())
            override fun getBrightness(): Int {
                if (++reads == 1) {
                    observationStarted.countDown()
                    assertTrue(releaseObservation.await(1, TimeUnit.SECONDS))
                    return 0
                }
                return level
            }
            override fun setBrightness(level: Int) { calls += "set:$level"; this.level = level }
            override fun setBrightnessRaw(level: Int) { calls += "raw:$level"; this.level = level }
        }
        val sc = ScreenController(
            blockingBacklight, power, FakeRootShell(), FakeDaemon(), wakeTap,
            ScreenOff.BRIGHTNESS_ZERO,
        )
        var recovered: Boolean? = null
        val recovery = Thread(
            { recovered = sc.recoverUnexpectedDark() },
            "test-never-blank-recovery",
        ).apply { start() }

        assertTrue(observationStarted.await(1, TimeUnit.SECONDS))
        assertTrue(sc.actuateBrightnessIfOn { blockingBacklight.setBrightness(180) })
        releaseObservation.countDown()
        recovery.join(TimeUnit.SECONDS.toMillis(2))

        assertFalse("recovery thread must finish", recovery.isAlive)
        assertEquals(false, recovered)
        assertEquals(180, blockingBacklight.level)
        assertEquals(listOf("set:180"), blockingBacklight.calls)
        assertEquals("the rejected recovery must not pulse wake", 0, power.pulses)
    }

    @Test fun privilegedRouteNeedsBlPowerReadbackToProveTheScreenLit() {
        backlight.level = 120
        assertEquals(null, controller(blPower = null).first.observedLit())
        assertEquals(true, controller(blPower = "0").first.observedLit())
        assertEquals(false, controller(blPower = "4").first.observedLit())
    }

    @Test fun processExitFailsOpenAfterPermanentPrivilegeLoss() {
        backlight.level = 120
        power.interactive = true
        assertTrue(controller(blPower = null, suRuns = false).first.restoreAndEstablishExitSafety())

        backlight.level = 0
        power.interactive = false
        assertFalse(controller(blPower = null, suRuns = false).first.restoreAndEstablishExitSafety())
    }

    @Test fun processExitExplicitlyFailsOpenWhenPrivilegeIsLostAfterBlPowerOff() {
        val daemon = PrivilegeLossAfterOffDaemon()
        val sc = ScreenController(
            backlight,
            power,
            FakeRootShell(runResult = false),
            daemon,
            wakeTap,
            ScreenOff.DAEMON_BLPOWER,
        )
        backlight.level = 120
        power.interactive = true
        sc.sleep()
        assertTrue(sc.isIntendedOff())
        daemon.privilegeLost = true

        // The earlier bl_power=4 may still be physically dark. With no remaining privileged read or
        // write path, the policy accepts Android's interactive/brightness state to permit process repair.
        assertTrue(sc.restoreAndEstablishExitSafety())
        assertTrue(daemon.sent.contains("SCREEN ON"))
    }

    @Test fun poweredBacklightStillNeedsPositiveBrightnessToProveTheScreenLit() {
        backlight.level = 0
        assertEquals(false, controller(blPower = "0").first.observedLit())
    }

    @Test fun brightnessOnlyRouteCanProveLitFromItsAuthoritativeActuator() {
        val sc = ScreenController(
            backlight, power, FakeRootShell(), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO,
        )
        backlight.level = 120
        assertEquals(true, sc.observedLit())
        backlight.level = 0
        assertEquals(false, sc.observedLit())
    }

    // --- intendedOff transitions (what the never-blank watchdog keys on) ---
    @Test fun intendedOffSetOnSleepClearedOnWake() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        assertFalse(sc.isIntendedOff())
        sc.sleep(); assertTrue(sc.isIntendedOff())
        sc.wake(); assertFalse(sc.isIntendedOff())
    }

    @Test fun intendedOffOwnsBrightnessAgainstAutoActuation() {
        val sc = ScreenController(
            backlight, power, FakeRootShell(), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO,
        )
        backlight.level = 120
        sc.sleep()
        assertEquals(0, backlight.level)
        assertFalse(sc.actuateBrightnessIfOn { backlight.setBrightness(220) })
        assertEquals(0, backlight.level)
        sc.wake()
        assertTrue(sc.actuateBrightnessIfOn { backlight.setBrightness(220) })
        assertEquals(220, backlight.level)
    }

    @Test fun lockFreeWriteTrackingCannotInvertScreenAndAutomaticOrdering() {
        // ScreenController deliberately holds its transition monitor through backlight actuation. The
        // successful-write tracker must therefore stay lock-free while automatic policy waits for screen.
        val sc = ScreenController(
            backlight, power, FakeRootShell(), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO,
        )
        val writeTracker = BacklightWriteTracker()
        val screenActionEntered = CountDownLatch(1)
        val releaseScreenAction = CountDownLatch(1)
        val trackerMonitorHeld = CountDownLatch(1)
        val screenFinished = CountDownLatch(1)
        val automaticFinished = CountDownLatch(1)
        val screenWrite = Thread({
            sc.actuateBrightnessIfOn {
                screenActionEntered.countDown()
                releaseScreenAction.await()
                writeTracker.record(42L)
            }
            screenFinished.countDown()
        }, "screen-write-tracker-order-test").apply { isDaemon = true }
        val automaticWrite = Thread({
            synchronized(writeTracker) {
                trackerMonitorHeld.countDown()
                sc.actuateBrightnessIfOn { }
            }
            automaticFinished.countDown()
        }, "automatic-screen-order-test").apply { isDaemon = true }

        try {
            screenWrite.start()
            assertTrue(screenActionEntered.await(1, TimeUnit.SECONDS))
            automaticWrite.start()
            assertTrue(trackerMonitorHeld.await(1, TimeUnit.SECONDS))
            val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (automaticWrite.state != Thread.State.BLOCKED && System.nanoTime() < blockedDeadline) Thread.yield()
            assertEquals(Thread.State.BLOCKED, automaticWrite.state)
            releaseScreenAction.countDown()

            assertTrue("screen write must not wait on write-attribution state", screenFinished.await(2, TimeUnit.SECONDS))
            assertTrue("automatic write must then acquire the screen owner", automaticFinished.await(2, TimeUnit.SECONDS))
            screenWrite.join(1_000)
            automaticWrite.join(1_000)
            assertFalse(screenWrite.isAlive)
            assertFalse(automaticWrite.isAlive)
            assertEquals(42L, writeTracker.snapshot())
        } finally {
            releaseScreenAction.countDown()
            screenWrite.interrupt()
            automaticWrite.interrupt()
            screenWrite.join(1_000)
            automaticWrite.join(1_000)
        }
    }

    @Test fun generationSafeWakeRejectsAnObsoleteGesture() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        val stale = sc.currentOffGeneration()!!
        sc.wake()
        sc.sleep()

        assertEquals(WakeOutcome.STALE_GENERATION, sc.wakeIfStillDark(stale))
        assertTrue(sc.isIntendedOff())
    }

    @Test fun generationSafeWakeActsExactlyOnceForTheCurrentOffState() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        val current = sc.currentOffGeneration()!!

        assertEquals(WakeOutcome.WOKEN, sc.wakeIfStillDark(current))
        assertEquals(WakeOutcome.ALREADY_ON, sc.wakeIfStillDark(current))
        assertEquals(1, power.pulses)
    }

    @Test fun generationSafeWakeRevalidatesFeatureAdmissionInsideTheScreenLock() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        val current = sc.currentOffGeneration()!!

        assertEquals(WakeOutcome.STALE_GENERATION, sc.wakeIfStillDark(current) { false })
        assertTrue(sc.isIntendedOff())
        assertEquals(0, power.pulses)
    }

    @Test fun automaticSleepReturnsOwnershipOnlyWhenItCreatesTheOffEpoch() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))

        val owned = sc.sleepAutomatically()

        assertTrue(owned != null)
        assertEquals(null, sc.sleepAutomatically())
        assertEquals(WakeOutcome.WOKEN, sc.wakeAutomaticallyIfOwned(owned!!))
        assertFalse(sc.isIntendedOff())
    }

    @Test fun automaticSleepCannotAdoptOrWakeAManualOff() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))

        sc.sleep()

        assertEquals(null, sc.sleepAutomatically())
        assertTrue(sc.isIntendedOff())
    }

    @Test fun laterManualSleepInvalidatesAutomaticOwnershipWithoutWaking() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        val owned = sc.sleepAutomatically()!!

        sc.sleep()

        assertEquals(WakeOutcome.STALE_GENERATION, sc.wakeAutomaticallyIfOwned(owned))
        assertTrue(sc.isIntendedOff())
        assertEquals(0, power.pulses)
    }

    @Test fun laterWakeAndOffEpochRejectsOldAutomaticOwner() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        val old = sc.sleepAutomatically()!!
        sc.wake()
        val current = sc.sleepAutomatically()!!

        assertEquals(WakeOutcome.STALE_GENERATION, sc.wakeAutomaticallyIfOwned(old))
        assertEquals(WakeOutcome.WOKEN, sc.wakeAutomaticallyIfOwned(current))
    }

    @Test fun automaticWakeRevalidatesPolicyAdmissionInsideScreenLock() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        val owned = sc.sleepAutomatically()!!

        assertEquals(WakeOutcome.STALE_GENERATION, sc.wakeAutomaticallyIfOwned(owned) { false })
        assertTrue(sc.isIntendedOff())
        assertEquals(0, power.pulses)
    }

    @Test fun observedPhysicalWakeClearsIntentAndInvalidatesQueuedGestureWithoutActuation() {
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        val sc = ScreenController(backlight, power, FakeRootShell(), daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {})
        var completed = 0
        sc.onWakeCompleted = { completed++ }
        sc.sleep()
        val queuedGesture = sc.currentOffGeneration()!!

        assertTrue(sc.reconcileObservedLit(queuedGesture))

        assertFalse(sc.isIntendedOff())
        assertFalse(wakeTap.armed)
        assertEquals(1, completed)
        assertEquals(0, power.pulses)
        assertEquals(WakeOutcome.ALREADY_ON, sc.wakeIfStillDark(queuedGesture))
        assertEquals(listOf("SCREEN OFF"), daemon.sent)
    }

    @Test fun staleLitObservationCannotClearANewerOffGeneration() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        val old = sc.currentOffGeneration()!!
        assertTrue(sc.noteObservedDark(old))
        sc.wake()
        sc.sleep()

        assertFalse(sc.reconcileObservedLit(old))
        assertTrue(sc.isIntendedOff())
        assertTrue(wakeTap.armed)
    }

    // --- screen-off tier selection ---
    @Test fun sleepUsesDaemonTierWhenAvailable() {
        val (sc, root) = controller(daemon = mapOf("SCREEN OFF" to "OK"))
        sc.sleep()
        assertTrue("daemon tier won — no su", root.ran.isEmpty())
        assertTrue("daemon tier won — no brightness dim", backlight.calls.isEmpty())
    }

    @Test fun sleepFallsToSuWhenNoDaemon() {
        val (sc, root) = controller(suRuns = true) // no daemon reply -> null; su write succeeds
        sc.sleep()
        assertTrue("expected an su bl_power write, got ${root.ran}", root.ran.any { it.contains("bl_power") })
        assertTrue("su tier won — brightness untouched", backlight.calls.isEmpty())
    }

    @Test fun sleepFallsToBrightnessWhenNoSuNoDaemon() {
        val (sc, _) = controller(suRuns = false) // no daemon, su write fails
        sc.sleep()
        assertTrue("expected a raw dim to 0, got ${backlight.calls}", backlight.calls.contains("raw:0"))
    }

    @Test fun brightnessRouteDoesNotProbePrivilegedActuators() {
        val root = FakeRootShell(runResult = true)
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK"))
        val sc = ScreenController(backlight, power, root, daemon, wakeTap, ScreenOff.BRIGHTNESS_ZERO, nap = {})

        sc.sleep()

        assertTrue(root.ran.isEmpty())
        assertTrue(daemon.sent.isEmpty())
        assertTrue(backlight.calls.contains("raw:0"))
    }

    @Test fun suBlPowerRouteAsksTheHelperBeforeSu() {
        val root = FakeRootShell(runResult = true)
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK"))
        val sc = ScreenController(backlight, power, root, daemon, wakeTap, ScreenOff.SU_BLPOWER, nap = {})

        sc.sleep()

        assertTrue(root.ran.isEmpty())
        assertEquals(ScreenOff.DAEMON_BLPOWER, sc.routeSelection().selected)
        assertEquals(ScreenController.REASON_HELPER_BEFORE_SU, sc.routeSelection().reason)
    }

    // --- declared vs. selected route (Issue #138) ------------------------------------------------
    //
    // routeSelection() is a durable report, not a live probe: it must never touch su/daemon on its
    // own, must survive wake, and must start unexercised before any sleep has run.

    @Test fun routeSelectionIsUnexercisedBeforeAnySleep() {
        val (sc, root) = controller()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.DAEMON_BLPOWER, selection.declared)
        assertNull(selection.selected)
        // A literal, not ScreenController.REASON_UNEXERCISED: comparing the constant against itself
        // could never distinguish a correct default from one whose *definition* silently changed.
        assertEquals(
            "not yet exercised; no screen-off has occurred since this controller was constructed",
            selection.reason,
        )
        assertTrue("reading the selection must never probe hardware", root.outputRan.isEmpty())
    }

    @Test fun routeSelectionMatchesDeclaredWhenTheDeclaredRouteWorks() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK"))
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.DAEMON_BLPOWER, selection.declared)
        assertEquals(ScreenOff.DAEMON_BLPOWER, selection.selected)
        assertEquals(ScreenController.REASON_DECLARED, selection.reason)
    }

    @Test fun routeSelectionReportsTheFallbackWhenTheDeclaredRouteIsUnavailable() {
        val (sc, _) = controller(suRuns = true) // declared DAEMON_BLPOWER; no daemon reply, su works
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.DAEMON_BLPOWER, selection.declared)
        assertEquals(ScreenOff.SU_BLPOWER, selection.selected)
        assertTrue(selection.reason.contains("helper daemon"))
        assertTrue(selection.reason.contains("fell back"))
    }

    @Test fun routeSelectionReportsTheBrightnessDegradeWhenNoPrivilegedTransportIsAvailable() {
        val (sc, _) = controller(suRuns = false) // declared DAEMON_BLPOWER; no daemon, su fails too
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.DAEMON_BLPOWER, selection.declared)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.selected)
        assertTrue(selection.reason.contains("neither"))
    }

    @Test fun routeSelectionExplainsBrightnessZeroNeverProbesEvenWhenItMatchesTheDeclaredRoute() {
        val root = FakeRootShell(runResult = true)
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK"))
        val sc = ScreenController(backlight, power, root, daemon, wakeTap, ScreenOff.BRIGHTNESS_ZERO, nap = {})

        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.declared)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.selected)
        assertTrue(selection.reason.contains("never probes su or the helper daemon"))
    }

    /** A route that worked once can stop working after activation — a later sleep must overwrite the
     *  durable selection, not merely append to it. */
    @Test fun routeSelectionUpdatesWhenARouteBecomesUnavailableAfterActivation() {
        val replies = mutableMapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK")
        val root = FakeRootShell(outputs = mapOf("bl_power" to "4"), runResult = true)
        val daemon = FakeDaemon(replies)
        val sc = ScreenController(backlight, power, root, daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {})

        sc.sleep()
        assertEquals(ScreenOff.DAEMON_BLPOWER, sc.routeSelection().selected)
        sc.wake()

        replies.remove("SCREEN OFF") // the helper daemon route is now gone
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.SU_BLPOWER, selection.selected)
        assertTrue(selection.reason.contains("fell back"))
    }

    /** The mirror case on an su-blpower profile: the helper disappears after it served one off, and the
     *  next sleep reaches the declared su route rather than sticking with the earlier selection. */
    @Test fun routeSelectionReturnsToTheDeclaredSuRouteWhenTheHelperDisappears() {
        val replies = mutableMapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK")
        val root = FakeRootShell(runResult = true)
        val sc = ScreenController(backlight, power, root, FakeDaemon(replies), wakeTap, ScreenOff.SU_BLPOWER, nap = {})

        sc.sleep()
        assertEquals(ScreenOff.DAEMON_BLPOWER, sc.routeSelection().selected)
        sc.wake()

        replies.clear() // no helper reachable before the next sleep
        sc.sleep()
        val second = sc.routeSelection()

        assertEquals(ScreenOff.SU_BLPOWER, second.selected)
        assertEquals(ScreenController.REASON_DECLARED, second.reason)
    }

    @Test fun routeSelectionRecordsTheRefusalReasonWhenTheOverlayCannotArm() {
        wakeTap.canArm = false
        val (sc, _) = controller(blPower = "0", daemon = mapOf("SCREEN OFF" to "OK"))
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.selected)
        assertTrue(selection.reason.contains("no touch-to-wake"))
    }

    @Test fun routeSelectionMatchesDeclaredForASuccessfulKeyeventSleep() {
        val (sc, _, _) = keyeventController()
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.KEYEVENT, selection.declared)
        assertEquals(ScreenOff.KEYEVENT, selection.selected)
        assertEquals(ScreenController.REASON_DECLARED, selection.reason)
    }

    @Test fun routeSelectionRecordsTheRefusalReasonWhenAKeyeventSleepIsUnconfirmed() {
        val root = FakeRootShell(runResult = false)
        val sc = ScreenController(backlight, power, root, FakeDaemon(), wakeTap, ScreenOff.KEYEVENT, nap = {})
        sc.sleep()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.KEYEVENT, selection.declared)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.selected)
        assertTrue(selection.reason.contains("unconfirmed keyevent"))
    }

    @Test fun routeSelectionSurvivesWake() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        sc.wake()
        val selection = sc.routeSelection()

        assertEquals(ScreenOff.DAEMON_BLPOWER, selection.selected)
        assertEquals(ScreenController.REASON_DECLARED, selection.reason)
    }

    @Test fun wakeFallsToBrightnessAndPulses() {
        val (sc, _) = controller(suRuns = false) // no daemon, su fails -> brightness fallback
        sc.wake()
        assertTrue("expected a brightness set, got ${backlight.calls}", backlight.calls.any { it.startsWith("set:") })
        assertEquals(1, power.pulses)
    }

    @Test fun rendererIsNotifiedAfterDaemonWakeAndWakelockPulse() {
        val daemon = FakeDaemon(mapOf("SCREEN ON" to "OK"))
        val sc = ScreenController(backlight, power, FakeRootShell(), daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {})
        assertRendererWakeAfter(sc) { daemon.sent.contains("SCREEN ON") }
    }

    @Test fun rendererIsNotifiedAfterRootWakeAndWakelockPulse() {
        val root = FakeRootShell(runResult = true)
        val sc = ScreenController(backlight, power, root, FakeDaemon(), wakeTap, ScreenOff.SU_BLPOWER, nap = {})
        assertRendererWakeAfter(sc) { root.ran.any { it.contains("bl_power") } }
    }

    @Test fun rendererIsNotifiedAfterBrightnessWakeAndWakelockPulse() {
        val sc = ScreenController(backlight, power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO, nap = {})
        assertRendererWakeAfter(sc) { backlight.calls.any { it.startsWith("set:") } }
    }

    // --- touch-to-wake: a real screen-off arms the tap; wake disarms it ---
    @Test fun sleepArmsWakeTapAndWakeDisarmsIt() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        assertTrue("screen-off must arm touch-to-wake", wakeTap.armed)
        sc.wake()
        assertFalse("wake must disarm touch-to-wake", wakeTap.armed)
    }

    @Test fun tapWhileDarkWakesAndNotifies() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        var notified = false
        var proof: AutomaticOffEpoch? = AutomaticOffEpoch(-1L)
        sc.onWakeByTap = { epoch -> notified = true; proof = epoch }
        sc.sleep()
        assertTrue(sc.isIntendedOff())
        wakeTap.fireTap()                     // simulate a touch on the dark screen
        assertFalse("tap must wake (clear intendedOff)", sc.isIntendedOff())
        assertFalse("tap must disarm the tap", wakeTap.armed)
        assertTrue("tap must notify so HA tracks screen=ON", notified)
        assertNull("a manual OFF never produces automatic policy proof", proof)
    }

    @Test fun automaticTapReportsTheExactOwnedEpoch() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        var proof: AutomaticOffEpoch? = null
        sc.onWakeByTap = { proof = it }
        val epoch = checkNotNull(sc.sleepAutomatically())

        wakeTap.fireTap()

        assertEquals(epoch, proof)
        assertFalse(sc.isIntendedOff())
    }

    @Test fun delayedTapFromAnOlderEpochCannotWakeANewerManualOff() {
        val delayedTap = CapturingWakeTap()
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        val sc = ScreenController(
            backlight,
            power,
            FakeRootShell(),
            daemon,
            delayedTap,
            ScreenOff.DAEMON_BLPOWER,
        )
        var notifications = 0
        sc.onWakeByTap = { notifications++ }
        sc.sleep()
        val oldWorker = delayedTap.callbacks.single()

        // A later manual OFF owns a new generation before the old observer's worker gets CPU time.
        sc.sleep()
        assertEquals(2, delayedTap.callbacks.size)
        oldWorker()

        assertTrue("old tap must not wake the replacement manual OFF", sc.isIntendedOff())
        assertEquals(0, power.pulses)
        assertEquals(0, notifications)
        delayedTap.callbacks.last().invoke()
        assertFalse(sc.isIntendedOff())
        assertEquals(1, power.pulses)
        assertEquals(1, notifications)
    }

    @Test fun delayedTapFromAnOlderEpochCannotWakeANewerAutomaticOff() {
        val delayedTap = CapturingWakeTap()
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        val sc = ScreenController(
            backlight,
            power,
            FakeRootShell(),
            daemon,
            delayedTap,
            ScreenOff.DAEMON_BLPOWER,
        )
        var notifications = 0
        sc.onWakeByTap = { notifications++ }
        sc.sleepAutomatically()
        val oldWorker = delayedTap.callbacks.single()

        sc.wake()
        sc.sleepAutomatically()
        assertEquals(2, delayedTap.callbacks.size)
        oldWorker()

        assertTrue("old tap must not wake the replacement automatic OFF", sc.isIntendedOff())
        assertEquals("only the explicit intervening wake may pulse", 1, power.pulses)
        assertEquals(0, notifications)
        delayedTap.callbacks.last().invoke()
        assertFalse(sc.isIntendedOff())
        assertEquals(2, power.pulses)
        assertEquals(1, notifications)
    }

    // --- guaranteed-wake degradation: no overlay -> dim instead of a true (unwakeable) off ---
    @Test fun sleepDimsInsteadOfDarkWhenNoWakeGuarantee() {
        wakeTap.canArm = false
        val (sc, root) = controller(blPower = "0", daemon = mapOf("SCREEN OFF" to "OK"))
        sc.sleep()
        assertTrue("must dim to a visible floor, got ${backlight.calls}", backlight.calls.any { it.startsWith("set:") })
        assertFalse("must NOT raw-dim to 0 (that's blank)", backlight.calls.contains("raw:0"))
        assertTrue("must NOT power the backlight off via daemon/su", root.ran.isEmpty())
        assertFalse("must not arm a tap it can't arm", wakeTap.armed)
        assertTrue("still an intended off", sc.isIntendedOff())
        assertFalse("visible safety dim is not an external wake", sc.reconcileObservedLit(sc.currentOffGeneration()))
        assertTrue(sc.isIntendedOff())
    }

    @Test fun sleepDimsWhenWakeWatcherCannotConfirmAttachment() {
        wakeTap.armSucceeds = false
        val daemon = FakeDaemon(mapOf("BLPOWER" to "0", "SCREEN OFF" to "OK"))
        val root = FakeRootShell(runResult = true)
        val sc = ScreenController(backlight, power, root, daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {})

        sc.sleep()

        assertEquals(listOf("set:10"), backlight.calls)
        assertFalse("an unacknowledged watcher must block daemon screen-off", "SCREEN OFF" in daemon.sent)
        assertTrue("an unacknowledged watcher must block su screen-off", root.ran.isEmpty())
        assertFalse(wakeTap.armed)
    }

    @Test fun closeRestoresAnIntentionallyDarkScreenBeforeReleasingWakeTap() {
        val (sc, _) = controller(daemon = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"))
        sc.sleep()
        assertTrue(wakeTap.armed)

        sc.close()

        assertFalse(sc.isIntendedOff())
        assertFalse(wakeTap.armed)
        assertEquals(1, power.pulses)
    }

    @Test fun closeAdmissionRejectsLateScreenOffAndBrightnessMutation() {
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "OK"))
        val sc = ScreenController(backlight, power, FakeRootShell(), daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {})

        sc.closeAdmission()
        sc.sleep()

        assertFalse(sc.isIntendedOff())
        assertTrue(daemon.sent.isEmpty())
        assertFalse(sc.actuateBrightnessIfOn { backlight.setBrightness(0) })
        assertEquals(160, backlight.level)
    }

    /** Retains callbacks after disarm to model an OverlayWakeTap worker already queued on another thread. */
    private class CapturingWakeTap : WakeTap {
        val callbacks = mutableListOf<() -> Unit>()
        override fun canArm() = true
        override fun arm(onTap: () -> Unit): Boolean {
            callbacks += onTap
            return true
        }
        override fun disarm() = Unit
    }

    @Test fun exitRecoveryRetriesWakeUntilPrivilegedReadbackIsAffirmativelyLit() {
        val daemon = ExitRecoveryDaemon()
        val sc = ScreenController(
            backlight,
            power,
            FakeRootShell(runResult = false),
            daemon,
            wakeTap,
            ScreenOff.DAEMON_BLPOWER,
        )
        backlight.level = 120

        assertFalse(sc.restoreAndEstablishExitSafety())
        daemon.wakeSucceeds = true
        assertTrue(sc.restoreAndEstablishExitSafety())
        assertEquals(2, daemon.sent.count { it == "SCREEN ON" })
    }

    @Test fun concurrentWakeWaitsForTheInFlightSleepTransition() {
        val daemon = BlockingScreenDaemon()
        val sc = ScreenController(backlight, power, FakeRootShell(), daemon, wakeTap, ScreenOff.DAEMON_BLPOWER, nap = {})
        val sleep = Thread({ sc.sleep() }, "test-screen-sleep").apply { start() }
        assertTrue(daemon.offEntered.await(1, TimeUnit.SECONDS))
        val wakeStarted = CountDownLatch(1)
        val wake = Thread({ wakeStarted.countDown(); sc.wake() }, "test-screen-wake").apply { start() }
        assertTrue(wakeStarted.await(1, TimeUnit.SECONDS))

        assertFalse("wake actuator must not overlap the blocked off actuator", daemon.onEntered.await(100, TimeUnit.MILLISECONDS))
        daemon.releaseOff.countDown()
        sleep.join(1_000)
        wake.join(1_000)

        assertFalse(sleep.isAlive)
        assertFalse(wake.isAlive)
        assertEquals(listOf("SCREEN OFF", "SCREEN ON"), daemon.sent.filter { it.startsWith("SCREEN ") })
        assertFalse(sc.isIntendedOff())
    }

    private class BlockingScreenDaemon : Daemon {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val offEntered = CountDownLatch(1)
        val onEntered = CountDownLatch(1)
        val releaseOff = CountDownLatch(1)

        override fun available() = true

        override fun send(cmd: String): String? {
            sent += cmd
            if (cmd == "SCREEN OFF") {
                offEntered.countDown()
                assertTrue(releaseOff.await(1, TimeUnit.SECONDS))
            } else if (cmd == "SCREEN ON") {
                onEntered.countDown()
            }
            return "OK"
        }

        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    private class ExitRecoveryDaemon : Daemon {
        val sent = mutableListOf<String>()
        var wakeSucceeds = false
        private var blPower = 4

        override fun available() = true

        override fun send(cmd: String): String? {
            sent += cmd
            return when (cmd) {
                "BLPOWER" -> blPower.toString()
                "SCREEN ON" -> if (wakeSucceeds) {
                    blPower = 0
                    "OK"
                } else {
                    null
                }
                else -> null
            }
        }

        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    /**
     * `recoverUnexpectedDark` checks interactivity twice: once cheaply before the potentially slow
     * privileged read, and again inside the transition monitor. The inner check is what makes the
     * decision, so the outer one changes no outcome and only the ABSENCE of the probe distinguishes
     * it — without this, removing it is unfalsifiable and the whole guard is unproven.
     */
    @Test fun neverBlankDoesNotProbeHardwareOnANonInteractiveDevice() {
        power.interactive = false
        val root = FakeRootShell(outputs = mapOf("bl_power" to "4"))
        val sc = ScreenController(backlight, power, root, FakeDaemon(), wakeTap, ScreenOff.SU_BLPOWER, nap = {})
        assertFalse("Android's own sleep is not ha-paneld's to undo", sc.recoverUnexpectedDark())
        assertTrue("a sleeping device must not be probed at all, got ${root.outputRan}", root.outputRan.isEmpty())
    }

    // --- ScreenOff.KEYEVENT: Android's own sleep, for panels with no backlight class -------------
    //
    // This route differs from bl_power in kind, not degree: it leaves Android noninteractive, so the
    // state read-back, the never-blank guarantee and the watchdog's reach all change with it.

    /**
     * Build a KEYEVENT-route controller. [rootInjects]/[daemonInjects] say what that transport
     * ANSWERED; [rootEffective]/[daemonEffective] say what it actually DID to Android. The two axes
     * are fully independent, and every one of the four combinations is reachable on real hardware:
     * `input` is an app_process wrapper that has been reported exiting zero without acting, and the
     * daemon's reply is routinely abandoned by the client's own read timeout while the injection it
     * asked for goes on to succeed.
     */
    private fun keyeventController(
        rootInjects: Boolean = true,
        rootEffective: Boolean = true,
        daemonInjects: Boolean = false,
        daemonEffective: Boolean = true,
        nap: (Long) -> Unit = {},
    ): Triple<ScreenController, FakeRootShell, FakeDaemon> {
        val apply = { cmd: String, effective: Boolean ->
            if (effective) {
                if (cmd.contains("223") || cmd.endsWith("SLEEP")) power.interactive = false
                if (cmd.contains("224") || cmd.endsWith("WAKEUP")) power.interactive = true
            }
        }
        val root = FakeRootShell(
            runResult = rootInjects,
            onRun = { cmd -> apply(cmd, rootEffective) },
        )
        val daemon = FakeDaemon(
            replies = if (daemonInjects) mapOf("KEYEVENT SLEEP" to "OK", "KEYEVENT WAKEUP" to "OK") else emptyMap(),
            onSend = { cmd -> apply(cmd, daemonEffective) },
        )
        val sc = ScreenController(
            backlight, power, root, daemon, wakeTap, ScreenOff.KEYEVENT, nap = nap,
        )
        return Triple(sc, root, daemon)
    }

    @Test fun keyeventSleepInjectsThroughRootAndProvesAndroidWentNoninteractive() {
        val (sc, root, daemon) = keyeventController()
        sc.sleep()
        assertEquals(listOf("input keyevent 223"), root.ran)
        assertTrue("a working root injection must not also consult the daemon", daemon.sent.isEmpty())
        assertTrue(sc.isIntendedOff())
        assertTrue("noninteractive IS this route's dark", sc.looksDark())
        assertTrue("a confirmed off must not degrade to the dim floor", backlight.calls.isEmpty())
    }

    @Test fun keyeventSleepFallsToTheDaemonWhenRootCannotInject() {
        val (sc, root, daemon) = keyeventController(
            rootInjects = false, rootEffective = false, daemonInjects = true,
        )
        sc.sleep()
        assertEquals(listOf("input keyevent 223"), root.ran)
        assertEquals(listOf("KEYEVENT SLEEP"), daemon.sent)
        assertTrue(sc.looksDark())
    }

    /** A submitted request is not a state change. An injector that reports success while Android stays
     *  interactive must be treated as failed, so the next transport is tried. */
    @Test fun keyeventSleepRejectsAnInjectorThatOnlyClaimedToWork() {
        val (sc, root, daemon) = keyeventController(rootEffective = false, daemonInjects = true)
        sc.sleep()
        assertEquals(listOf("input keyevent 223"), root.ran)
        assertEquals(listOf("KEYEVENT SLEEP"), daemon.sent)
        assertFalse("the daemon actually slept the panel", power.interactive)
    }

    /**
     * The mirror case, and the one that actually bites on a daemon-only panel: the transport reports
     * failure while its injection lands anyway. A lost reply is indistinguishable from a refusal, so
     * the answer is read for nothing and the state is read after every submitted attempt. Getting this
     * wrong dims a panel that is already asleep and records the wrong route to undo.
     */
    @Test fun keyeventSleepIsConfirmedWhenTheInjectorActedButItsAnswerWasLost() {
        backlight.level = 200
        val (sc, root, daemon) = keyeventController(
            rootInjects = false, rootEffective = true,
            daemonInjects = false, daemonEffective = false,
        )
        sc.sleep()
        assertEquals(listOf("input keyevent 223"), root.ran)
        assertTrue("a confirmed sleep must not be re-submitted anywhere", daemon.sent.isEmpty())
        assertTrue(sc.isIntendedOff())
        assertTrue("Android is noninteractive, whatever the transport claimed", sc.looksDark())
        assertTrue("an actuated sleep must not be recorded as a failed one", backlight.calls.isEmpty())
    }

    /**
     * A confirmation window must be at least as long as its transport's actuation bound. The helper
     * lets a wedged `input` run for four seconds before killing it, so a daemon injection can still
     * land long after this client abandoned its half-second read. Confirming for any less would dim a
     * panel that was about to sleep on its own, then record a route that never ran.
     */
    @Test fun keyeventDaemonConfirmationOutlastsTheHelperInjectionDeadline() {
        backlight.level = 200
        var naps = 0
        val (sc, _, daemon) = keyeventController(
            rootInjects = false, rootEffective = false,
            daemonInjects = false, daemonEffective = false,
            nap = { naps++; if (naps == 25) power.interactive = false },
        )
        sc.sleep()
        assertEquals(listOf("KEYEVENT SLEEP"), daemon.sent)
        assertTrue("root's shorter window must not be the one that gave up on the daemon", naps > 10)
        assertTrue("a sleep that landed inside the helper's own deadline is still a sleep", sc.looksDark())
        assertTrue("no dim floor is warranted for a slow but successful sleep", backlight.calls.isEmpty())
    }

    /** When no transport can prove the state changed, the panel must end visibly lit at the floor
     *  rather than recorded as dark — never-blank, and never a claimed off nobody can see. */
    @Test fun keyeventSleepDegradesToTheDimFloorWhenNothingProvesTheStateChanged() {
        backlight.level = 200
        val (sc, _, _) = keyeventController(
            rootEffective = false, daemonInjects = true, daemonEffective = false,
        )
        sc.sleep()
        assertEquals(listOf("set:10"), backlight.calls)
        assertTrue("the panel is still interactive, so it is not dark", power.interactive)
        assertFalse(sc.looksDark())
    }

    /**
     * The overlay must never be armed on this route. A noninteractive device does not dispatch touches
     * to windows, so an armed overlay would be a never-blank guarantee that cannot fire — and, worse,
     * a reason to go dark that was never true.
     */
    @Test fun keyeventSleepNeverArmsTheTouchOverlay() {
        wakeTap.canArm = true
        val (sc, _, _) = keyeventController()
        sc.sleep()
        assertFalse("this route's way back is the wakelock pulse, not a touch overlay", wakeTap.armed)
    }

    /** ...and its absence must not block the off either: an unavailable overlay is irrelevant here. */
    @Test fun keyeventSleepProceedsWithoutAnyOverlayPermission() {
        wakeTap.canArm = false
        val (sc, _, _) = keyeventController()
        sc.sleep()
        assertTrue(sc.looksDark())
        assertTrue("no dim-floor degradation is warranted", backlight.calls.isEmpty())
    }

    /** Waking into a credential screen strands a wall panel exactly as a locked reboot does, so a
     *  secured device is refused rather than slept. */
    @Test fun keyeventSleepRefusesASecuredDeviceAndDimsInstead() {
        backlight.level = 200
        power.deviceSecure = true
        val (sc, root, daemon) = keyeventController()
        sc.sleep()
        assertTrue("no key may be injected on a secured device", root.ran.isEmpty())
        assertTrue(daemon.sent.isEmpty())
        assertEquals(listOf("set:10"), backlight.calls)
        assertTrue("the device stays interactive", power.interactive)
    }

    @Test fun keyeventWakeInjectsWakeupAndPulses() {
        val (sc, root, _) = keyeventController()
        sc.sleep()
        sc.wake()
        assertEquals(listOf("input keyevent 223", "input keyevent 224"), root.ran)
        assertTrue(power.interactive)
        assertEquals(1, power.pulses)
        assertFalse(sc.isIntendedOff())
    }

    /**
     * The guarantee that this route can always undo its own off: the wakelock pulse needs no privilege,
     * so a wake still happens when root and the helper have both gone. It must also leave brightness
     * alone — this route never changed it, and restoring a remembered level would move it for nothing.
     */
    @Test fun keyeventWakeStillPulsesWhenEveryPrivilegedInjectorIsGone() {
        val (sc, root, _) = keyeventController()
        sc.sleep()
        assertTrue(sc.looksDark())
        root.ran.clear()
        backlight.calls.clear()
        root.runResult = false          // root and the helper have both gone since the panel slept
        sc.wake()
        assertEquals(listOf("input keyevent 224"), root.ran)
        assertEquals("the unprivileged wakelock pulse is what guarantees this wake", 1, power.pulses)
        assertTrue("wake must not rewrite a brightness this route never touched", backlight.calls.isEmpty())
        assertFalse(sc.isIntendedOff())
    }

    /** A degraded off DID move the brightness, so the wake after it has to move it back — the dim floor
     *  must not be a one-way trip on the route that returns before the brightness restore. */
    @Test fun keyeventDimFloorIsRestoredByTheNextWake() {
        backlight.level = 200
        val (sc, _, _) = keyeventController(
            rootEffective = false, daemonInjects = true, daemonEffective = false,
        )
        sc.sleep()
        assertEquals(listOf("set:10"), backlight.calls)
        backlight.calls.clear()
        sc.wake()
        assertEquals(listOf("set:200"), backlight.calls)
    }

    /** The never-blank watchdog exists to undo a backlight ha-paneld blanked behind the framework's
     *  back. On this route "dark" IS Android's own sleep, so the guard must stay out of it entirely. */
    @Test fun neverBlankGuardDoesNotFightAndroidSleepOnTheKeyeventRoute() {
        val (sc, root, daemon) = keyeventController()
        sc.sleep()
        root.ran.clear()
        daemon.sent.clear()
        assertFalse("an intended off is left alone", sc.recoverUnexpectedDark())
        // ...and so is a noninteractive state ha-paneld never asked for.
        val fresh = keyeventController().first
        power.interactive = false
        assertFalse(fresh.recoverUnexpectedDark())
        assertEquals(0, power.pulses)
    }

    @Test fun keyeventRouteReadsAndroidInteractivityRatherThanProbingBacklightPower() {
        val (sc, root, daemon) = keyeventController()
        backlight.level = 0
        power.interactive = true
        assertFalse("a zero brightness is not this route's off state", sc.looksDark())
        assertEquals(true, sc.observedLit())
        power.interactive = false
        assertTrue(sc.looksDark())
        assertEquals(false, sc.observedLit())
        assertTrue("no bl_power probe belongs on a panel with no backlight class",
            root.outputRan.isEmpty() && daemon.sent.isEmpty())
    }

    /**
     * A wake nobody here performed has to be adopted without a broker.
     *
     * On this route Android can be woken by its power key or a wake-capable touchscreen with ha-paneld
     * uninvolved, and until this seam existed the only place that adopted such a wake was the legacy
     * sync tick. This test constructs no bridge, no broker and no publisher at all: if the recovery
     * needed any of them, the renderer would still be frozen at the end of it, which on a lit panel
     * means a stale dashboard nobody can tap.
     */
    @Test fun physicalWakeIsAdoptedWithNoBrokerInvolvement() {
        val awakeStates = mutableListOf<Boolean>()
        val listener: (Boolean) -> Unit = { awakeStates.add(it) }
        val (sc, _, _) = keyeventController()
        BuiltinDashboard.setScreenListener(listener)
        try {
            sc.sleep()
            assertEquals("the renderer freezes with the panel", listOf(false), awakeStates)
            power.interactive = true          // a person pressed the power key
            assertTrue(sc.reconcilePhysicalWake())
            assertEquals("and must thaw again the moment the panel is lit", listOf(false, true), awakeStates)
        } finally {
            BuiltinDashboard.clearScreenListener(listener)
        }
        assertFalse("the off intent dies with the wake that ended it", sc.isIntendedOff())
        assertNull("nothing is left owning an off epoch", sc.currentOffGeneration())
    }

    /** The adoption is evidence-led, not signal-led: a screen-on announcement for a panel that is
     *  still observably dark must not clear the off intent and strand it dark-but-not-intended. */
    @Test fun physicalWakeIsRefusedWhileThePanelIsStillObservablyDark() {
        val (sc, _, _) = keyeventController()
        sc.sleep()
        assertFalse("still noninteractive, so nothing was woken", sc.reconcilePhysicalWake())
        assertTrue(sc.isIntendedOff())
    }

    /** And with no deliberate off in flight there is nothing to adopt, so a spurious announcement is
     *  inert rather than a generation bump. */
    @Test fun physicalWakeIsInertWhenNothingIsIntentionallyOff() {
        val (sc, _, _) = keyeventController()
        assertFalse(sc.reconcilePhysicalWake())
        assertFalse(sc.isIntendedOff())
    }

    /** Epoch ownership is route-independent, so an automatic off on this route must still refuse a
     *  wake owned by an older generation. */
    @Test fun keyeventAutomaticOffKeepsItsEpochOwnership() {
        val (sc, _, _) = keyeventController()
        val epoch = requireNonNull(sc.sleepAutomatically())
        sc.wake()
        power.interactive = false
        sc.sleep()
        assertEquals(WakeOutcome.STALE_GENERATION, sc.wakeAutomaticallyIfOwned(epoch))
        assertTrue("the newer manual off still owns the panel", sc.isIntendedOff())
    }

    private fun <T : Any> requireNonNull(value: T?): T = value ?: throw AssertionError("expected an epoch")

    private class PrivilegeLossAfterOffDaemon : Daemon {
        val sent = mutableListOf<String>()
        var privilegeLost = false

        override fun available() = !privilegeLost

        override fun send(cmd: String): String? {
            sent += cmd
            if (privilegeLost) return null
            return when (cmd) {
                "SCREEN OFF" -> "OK"
                "BLPOWER" -> "4"
                else -> null
            }
        }

        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    // --- ensureOn: a bare Home Assistant ON on a lit panel changes nothing ---

    private fun brightnessZero(backlight: Backlight = this.backlight) =
        ScreenController(backlight, power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap, ScreenOff.BRIGHTNESS_ZERO, nap = {})

    /** The reporter's panel: the last off remembered a tiny level, and every later wake floors it. */
    private fun cycleOffOnLeavingStaleSavedLevel(sc: ScreenController, staleLevel: Int) {
        backlight.level = staleLevel
        sc.sleep()
        sc.wake()
        assertEquals("restore floors the stale level to 4%", "set:10", backlight.calls.last())
        backlight.calls.clear()
        power.pulses = 0
        backlight.level = 200   // the person then raised it by hand; savedLevel did not follow
    }

    @Test fun bareOnOnLitPanelTouchesNoActuatorAndKeepsTheLevel() {
        val sc = brightnessZero()
        cycleOffOnLeavingStaleSavedLevel(sc, staleLevel = 5)
        var rendererWoken = 0
        val listener: (Boolean) -> Unit = { if (it) rendererWoken++ }
        BuiltinDashboard.setScreenListener(listener)
        try {
            assertEquals(WakeOutcome.ALREADY_ON, sc.ensureOn())
        } finally {
            BuiltinDashboard.clearScreenListener(listener)
        }
        assertEquals("no brightness write at all", emptyList<String>(), backlight.calls)
        assertEquals(200, backlight.level)
        assertEquals("no wakelock pulse", 0, power.pulses)
        assertEquals("no renderer wake", 0, rendererWoken)
        assertFalse(sc.isIntendedOff())
    }

    @Test fun bareOnEndsAScreensaverInFrontOfALitPanelAndTouchesNothingElse() {
        val accessibility = FakeDreamAccessibility(dreaming = true)
        val sc = ScreenController(backlight, power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap,
            ScreenOff.BRIGHTNESS_ZERO, accessibility = accessibility)
        backlight.level = 200
        assertEquals(WakeOutcome.ALREADY_ON, sc.ensureOn())
        assertEquals(listOf("back"), accessibility.events)
        assertEquals("no brightness write", emptyList<String>(), backlight.calls)
        assertEquals(0, power.pulses)
        assertEquals("no Back once the screensaver is gone", WakeOutcome.ALREADY_ON, sc.ensureOn())
        assertEquals(listOf("back"), accessibility.events)
    }

    @Test fun plainWakeWithNoOffInForceUsesCurrentPositiveSettingInsteadOfStaleLevel() {
        // Previously pinned stale savedLevel ("set:10") when waking without an off in force;
        // with no off in force, wake now uses Android's current positive setting (200).
        val sc = brightnessZero()
        cycleOffOnLeavingStaleSavedLevel(sc, staleLevel = 5)
        sc.wake()
        assertEquals(listOf("set:200"), backlight.calls)
    }

    @Test fun ensureOnAfterATrueOffRestoresAndPulsesLikeWake() {
        val sc = brightnessZero()
        backlight.level = 150
        sc.sleep()
        assertTrue(sc.isIntendedOff())
        assertEquals("raw:0", backlight.calls.last())
        backlight.calls.clear()
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(listOf("set:150"), backlight.calls)
        assertEquals(1, power.pulses)
        assertFalse(sc.isIntendedOff())
        assertFalse("wake must disarm touch-to-wake", wakeTap.armed)
    }

    @Test fun ensureOnAfterAnOffThatClampedVisibleStillWakes() {
        // A brightness-zero panel that clamps a minimum reads lit after a deliberate off; the lit
        // read alone must not turn ON-after-OFF into a permanent no-op.
        val sc = brightnessZero()
        backlight.level = 150
        sc.sleep()
        backlight.level = 12   // the driver clamped the raw zero to something visible
        backlight.calls.clear()
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(listOf("set:150"), backlight.calls)
    }

    @Test fun ensureOnRelightsAnUnexpectedlyDarkPanel() {
        val sc = brightnessZero()
        backlight.level = 0    // dark without ha-paneld asking for it
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertTrue(backlight.calls.any { it.startsWith("set:") })
        assertEquals(1, power.pulses)
    }

    @Test fun ensureOnReportsRefusalWhenTheWakePulseLeavesAndroidNoninteractive() {
        val sc = brightnessZero()
        backlight.level = 200
        power.interactive = false   // Android slept on its own; the node still reads powered
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertEquals("a wake pulse was attempted", 1, power.pulses)
    }

    @Test fun ensureOnTreatsAnUnknownReadingAsDark() {
        val sc = brightnessZero()
        backlight.level = -1   // read-back unavailable: never-blank fails toward light
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(1, power.pulses)
    }

    @Test fun ensureOnOnPrivilegedRouteReadsBacklightPowerNotJustBrightness() {
        backlight.level = 120
        val (lit, _) = controller(daemon = mapOf("BLPOWER" to "0", "SCREEN ON" to "OK"))
        assertEquals(WakeOutcome.ALREADY_ON, lit.ensureOn())
        assertEquals(0, power.pulses)

        val (dark, _) = controller(daemon = mapOf("BLPOWER" to "4", "SCREEN ON" to "OK"))
        assertEquals("an acknowledged wake that leaves bl_power off is refused", WakeOutcome.ACTUATION_FAILED, dark.ensureOn())
        assertEquals(1, power.pulses)
    }

    @Test fun ensureOnReportsAFailedActuatorInsteadOfClaimingOn() {
        val failing = object : Backlight {
            override fun getBrightness() = 0
            override fun setBrightness(level: Int) = throw IllegalStateException("backlight write refused")
            override fun setBrightnessRaw(level: Int) = throw IllegalStateException("backlight write refused")
        }
        val sc = brightnessZero(failing)
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
    }

    @Test(timeout = 10_000)
    fun aSleepArrivingDuringTheLitReadWaitsForEnsureOnToFinish() {
        val insideRead = CountDownLatch(1)
        val sleepFinished = CountDownLatch(1)
        lateinit var sc: ScreenController
        var sleepCompletedDuringRead = false
        val observed = object : Backlight {
            override fun getBrightness(): Int {
                if (insideRead.count > 0) {
                    insideRead.countDown()
                    Thread { sc.sleep(); sleepFinished.countDown() }.start()
                    // Give the competing sleep a real chance to run; the monitor must hold it back.
                    sleepCompletedDuringRead = sleepFinished.await(300, TimeUnit.MILLISECONDS)
                }
                return 200
            }
            override fun setBrightness(level: Int) { backlight.setBrightness(level) }
            override fun setBrightnessRaw(level: Int) { backlight.setBrightnessRaw(level) }
        }
        sc = brightnessZero(observed)

        val outcome = sc.ensureOn()

        assertTrue(insideRead.await(1, TimeUnit.SECONDS))
        assertFalse("the sleep must not interleave with the read-and-act", sleepCompletedDuringRead)
        assertTrue(sleepFinished.await(5, TimeUnit.SECONDS))
        assertEquals("the panel was lit when ON was judged", WakeOutcome.ALREADY_ON, outcome)
        assertTrue("the later sleep wins once ensureOn has released the monitor", sc.isIntendedOff())
        assertEquals("the sleep, not the ON, made the only write", listOf("raw:0"), backlight.calls)
    }

    // --- screen-timeout and device-admin: unprivileged Android sleep ---

    private val displaced = InMemoryDisplacedScreenTimeout()
    private var touches = 0L

    private fun androidSleepController(
        route: ScreenOff = ScreenOff.SCREEN_TIMEOUT,
        nap: (Long) -> Unit = {},
    ) = ScreenController(
        backlight, power, FakeRootShell(runResult = false), FakeDaemon(), wakeTap, route,
        nap = nap, displacedTimeout = displaced, touchCount = { touches },
    )

    @Test fun slowAndroidSleepIsConfirmedWithinFiftyMillisecondsAndRepeatedWakesRestoreKeepAwake() {
        power.canWrite = true
        power.shortTimeoutSleeps = false
        power.timeoutMs = Int.MAX_VALUE
        var elapsed = 0L
        val sc = androidSleepController { ms ->
            elapsed += ms
            if (elapsed >= 10_001L) power.interactive = false
        }

        repeat(2) {
            elapsed = 0L
            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertTrue("confirmed after $elapsed ms", elapsed in 10_001L..10_051L)
            power.interactive = true
            assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
            assertEquals(Int.MAX_VALUE, power.timeoutMs)
            assertFalse(BuiltinDashboard.keepScreenOnReleased)
        }
    }

    @Test fun aTimeoutRestoreRefusedWhileAsleepGetsAnotherChanceWhenAndroidWakes() {
        power.canWrite = true
        power.timeoutMs = Int.MAX_VALUE
        val sc = androidSleepController {
            if (power.pulses > 0) {
                power.interactive = true
                power.canWrite = true
            }
        }
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        power.canWrite = false
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals("the wake must not leave Android on the sleep timeout", Int.MAX_VALUE, power.timeoutMs)
        assertEquals(-1, displaced.displacedMs)
    }

    /** A touch while Android counts down means someone is using the panel. The off is cancelled: the
     *  panel stays awake at its brightness, the timeout goes back, and nothing locks or dims it. */
    @Test fun aTouchDuringTheScreenTimeoutWaitCancelsTheOffInsteadOfLockingOrDimming() {
        power.canWrite = true
        power.shortTimeoutSleeps = false     // Android is still counting down
        power.adminActive = true
        power.timeoutMs = 300_000
        backlight.level = 200
        var naps = 0
        val sc = androidSleepController(nap = { if (++naps == 3) touches++ })

        assertNull("a cancelled off owns no automatic epoch", sc.sleepAutomatically())
        assertEquals("a person at the panel must never be locked out", 0, power.locks)
        assertTrue("nor dimmed", backlight.calls.isEmpty())
        assertTrue(power.interactive)
        assertFalse(sc.isIntendedOff())
        assertEquals(300_000, power.timeoutMs)
        assertFalse(BuiltinDashboard.keepScreenOnReleased)
        assertEquals(ScreenController.REASON_CANCELLED_BY_TOUCH, sc.routeSelection().reason)
        assertTrue("the wait ends at the touch, not after the full window", naps < 10)
    }

    /** The primary route: the renderer stops holding the screen on, a short timeout lets Android sleep,
     *  and the wake puts back exactly the timeout that was there before. */
    @Test fun screenTimeoutSleepsThroughAShortTimeoutAndRestoresThePreviousOneOnWake() {
        power.canWrite = true
        power.timeoutMs = 300_000
        backlight.level = 200
        val sc = androidSleepController()

        sc.sleep()
        assertFalse("Android itself is asleep", power.interactive)
        assertTrue(sc.looksDark())
        assertTrue("the short timeout is in force while asleep", power.timeoutMs < 60_000)
        assertTrue("the renderer must stop holding the screen on", BuiltinDashboard.keepScreenOnReleased)
        assertEquals(RouteSelection(ScreenOff.SCREEN_TIMEOUT, ScreenOff.SCREEN_TIMEOUT, ScreenController.REASON_DECLARED), sc.routeSelection())
        assertTrue("a true sleep never touches the brightness", backlight.calls.isEmpty())

        power.interactive = true // model Android responding to the wake pulse
        sc.wake()
        assertEquals("the displaced timeout is back", 300_000, power.timeoutMs)
        assertEquals(1, power.pulses)
        assertFalse("the renderer holds the screen on again", BuiltinDashboard.keepScreenOnReleased)
        assertFalse(sc.isIntendedOff())
        assertTrue("wake must not rewrite a brightness this route never touched", backlight.calls.isEmpty())
    }

    /** A process that dies while the panel sleeps must not leave the short timeout behind for good:
     *  the next controller puts the remembered value back as it is constructed. */
    @Test fun screenTimeoutIsRestoredByTheNextProcessAfterARestartWhileAsleep() {
        power.canWrite = true
        power.timeoutMs = Int.MAX_VALUE
        androidSleepController().sleep()
        assertTrue(power.timeoutMs < 60_000)

        androidSleepController()          // the replacement process; nobody called wake()
        assertEquals(Int.MAX_VALUE, power.timeoutMs)
        assertEquals("nothing is left to restore twice", -1, displaced.displacedMs)
    }

    /** A wake Android performed itself (double-tap, Meta presence) is adopted, and must also put the
     *  timeout back, or the panel would fall asleep again moments after someone woke it. */
    @Test fun screenTimeoutPhysicalWakeRestoresTheTimeout() {
        power.canWrite = true
        power.timeoutMs = 600_000
        val sc = androidSleepController()
        sc.sleep()
        power.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertEquals(600_000, power.timeoutMs)
        assertFalse(BuiltinDashboard.keepScreenOnReleased)
        assertEquals("the platform woke it; no pulse is needed", 0, power.pulses)
    }

    @Test fun screenTimeoutFallsBackToTheDeviceAdminLockWithoutWriteSettings() {
        power.canWrite = false
        power.adminActive = true
        power.timeoutMs = 300_000
        val sc = androidSleepController()

        sc.sleep()
        assertEquals(1, power.locks)
        assertFalse(power.interactive)
        assertEquals("the timeout was never touched", 300_000, power.timeoutMs)
        val selection = sc.routeSelection()
        assertEquals(ScreenOff.DEVICE_ADMIN, selection.selected)
        assertTrue(selection.reason, selection.reason.contains("WRITE_SETTINGS"))

        power.interactive = true // model Android responding to the wake pulse
        sc.wake()
        assertEquals(1, power.pulses)
        assertFalse(sc.isIntendedOff())
    }

    /** A timeout Android ignores (stay-on-while-plugged, a wakelock elsewhere) is not a sleep: the
     *  original timeout goes back before the lock is tried. */
    @Test fun screenTimeoutThatDoesNotSleepRestoresTheTimeoutAndLocksInstead() {
        power.canWrite = true
        power.shortTimeoutSleeps = false
        power.adminActive = true
        power.timeoutMs = 300_000
        val sc = androidSleepController()

        sc.sleep()
        assertEquals(300_000, power.timeoutMs)
        assertEquals(1, power.locks)
        assertEquals(ScreenOff.DEVICE_ADMIN, sc.routeSelection().selected)
        assertTrue(sc.looksDark())
    }

    /** Neither grant: never-blank holds, so the off is a visible dim and the renderer keeps the screen. */
    @Test fun screenTimeoutDegradesToTheDimFloorWhenNeitherGrantIsPresent() {
        backlight.level = 200
        val sc = androidSleepController()

        sc.sleep()
        assertEquals(listOf("set:10"), backlight.calls)
        assertTrue("the device stays interactive", power.interactive)
        assertFalse(BuiltinDashboard.keepScreenOnReleased)
        val selection = sc.routeSelection()
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.selected)
        assertTrue(selection.reason, selection.reason.contains("no active device admin"))

        backlight.calls.clear()
        sc.wake()
        assertEquals(listOf("set:200"), backlight.calls)
    }

    /** Stay-on-while-plugged-in defeats any timeout. With WRITE_SECURE_SETTINGS the route clears it
     *  for the sleep and puts back exactly the mask that was there on wake. */
    @Test fun stayOnWhilePluggedInIsClearedForTheSleepAndRestoredOnWake() {
        power.canWrite = true
        power.canWriteSecure = true
        power.stayOnMask = 7
        power.timeoutMs = 300_000
        val sc = androidSleepController()

        sc.sleep()
        assertFalse("Android sleeps once stay-on no longer holds it", power.interactive)
        assertEquals(0, power.stayOnMask)
        assertEquals("recorded durably before the write", 7, displaced.displacedStayOnMask)
        assertEquals(ScreenOff.SCREEN_TIMEOUT, sc.routeSelection().selected)

        sc.wake()
        assertEquals(7, power.stayOnMask)
        assertEquals(300_000, power.timeoutMs)
        assertEquals("nothing is left to restore twice", -1, displaced.displacedStayOnMask)
    }

    /** A wake Android performed itself must put stay-on back too. */
    @Test fun stayOnWhilePluggedInIsRestoredOnAPhysicalWake() {
        power.canWrite = true
        power.canWriteSecure = true
        power.stayOnMask = 3
        val sc = androidSleepController()
        sc.sleep()
        assertEquals(0, power.stayOnMask)

        power.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertEquals(3, power.stayOnMask)
    }

    /** A process that dies while the panel sleeps must not leave stay-on cleared for good: the next
     *  controller restores it as it is constructed, from the durable record alone. */
    @Test fun stayOnWhilePluggedInIsRestoredByTheNextProcessAfterARestartWhileAsleep() {
        power.canWrite = true
        power.canWriteSecure = true
        power.stayOnMask = 7
        androidSleepController().sleep()
        assertEquals(0, power.stayOnMask)

        androidSleepController()          // the replacement process; nobody called wake()
        assertEquals(7, power.stayOnMask)
        assertEquals(-1, displaced.displacedStayOnMask)
    }

    /** Without the grant the timeout cannot work, so the route does not wait the confirmation window
     *  out: it goes straight to the lock, leaves the timeout and the renderer's hold alone, and names
     *  the setting in the selection reason. */
    @Test fun stayOnWithoutTheGrantGoesStraightToTheLockAndSaysWhy() {
        power.canWrite = true
        power.stayOnMask = 7
        power.adminActive = true
        power.timeoutMs = 300_000
        var naps = 0
        var released = false
        val listener: () -> Unit = { if (BuiltinDashboard.keepScreenOnReleased) released = true }
        BuiltinDashboard.setKeepScreenOnListener(listener)
        try {
            val sc = androidSleepController(nap = { naps++ })
            sc.sleep()

            assertEquals("no pointless wait", 0, naps)
            assertEquals("the timeout was never touched", 0, power.timeoutWrites)
            assertFalse("the renderer kept its hold", released)
            assertEquals(1, power.locks)
            assertEquals(7, power.stayOnMask)
            val selection = sc.routeSelection()
            assertEquals(ScreenOff.DEVICE_ADMIN, selection.selected)
            assertTrue(selection.reason, selection.reason.contains("stay_on_while_plugged_in"))
        } finally {
            BuiltinDashboard.clearKeepScreenOnListener(listener)
        }
    }

    /** Neither the grant nor a device admin: the visible dim, at once, with the reason. */
    @Test fun stayOnWithoutTheGrantOrAnAdminDimsAtOnceAndSaysWhy() {
        power.canWrite = true
        power.stayOnMask = 1
        backlight.level = 200
        var naps = 0
        val sc = androidSleepController(nap = { naps++ })
        sc.sleep()

        assertEquals(0, naps)
        assertEquals(listOf("set:10"), backlight.calls)
        val selection = sc.routeSelection()
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, selection.selected)
        assertTrue(selection.reason, selection.reason.contains("stay_on_while_plugged_in"))
    }

    /** The overlay cannot fire on a noninteractive device, so neither route arms it, whatever the outcome. */
    @Test fun androidSleepRoutesNeverArmTheTouchOverlay() {
        wakeTap.canArm = true
        power.canWrite = true
        androidSleepController().sleep()
        assertFalse(wakeTap.armed)

        power.interactive = true
        power.canWrite = false
        power.adminActive = true
        androidSleepController(ScreenOff.DEVICE_ADMIN).sleep()
        assertFalse(wakeTap.armed)

        power.interactive = true
        power.adminActive = false
        androidSleepController(ScreenOff.DEVICE_ADMIN).sleep()
        assertFalse("not even to justify a degraded off", wakeTap.armed)
    }

    /** Unlike keyevent, a configured credential is reported rather than refused. */
    @Test fun androidSleepRoutesSleepASecuredDeviceAndReportThePin() {
        power.deviceSecure = true
        power.adminActive = true
        val sc = androidSleepController(ScreenOff.DEVICE_ADMIN)
        sc.sleep()
        assertFalse(power.interactive)
        assertTrue(sc.routeSelection().reason, sc.routeSelection().reason.contains("PIN"))
    }

    @Test fun blPowerSecondOffWithoutTouchWindowStillWakesByTapAndPowersOn() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var blPower = 0
            val localBacklight = FakeBacklight(level = 150)
            val localPower = FakeScreenPower()
            val localTap = FakeWakeTap()
            val daemon = FakeDaemon(
                replies = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"),
                onSend = { cmd ->
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                    }
                },
            )
            val liveDaemon = object : io.panelassistant.android.platform.Daemon by daemon {
                override fun send(cmd: String): String? =
                    if (cmd == "BLPOWER") blPower.toString() else daemon.send(cmd)
            }
            val root = FakeRootShell(
                runResult = route == ScreenOff.SU_BLPOWER,
                onRun = { cmd ->
                    if ("echo 4" in cmd) blPower = 4
                    else if ("echo 0" in cmd) blPower = 0
                },
            )
            val sc = ScreenController(localBacklight, localPower, root, liveDaemon, localTap, route, nap = {})

            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertEquals("$route: first off powers backlight down", 4, blPower)
            assertTrue(localTap.armed)

            // Second off while overlay cannot attach (either canArm=false or arm() fails mid-call)
            // must not advance the generation or strand the powered-off backlight.
            localTap.armSucceeds = false
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            localTap.armSucceeds = true
            localTap.canArm = false
            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            localTap.canArm = true

            localTap.fireTap()
            assertEquals("$route: tap wakes bl_power back to 0", 0, blPower)
            assertEquals("$route: tap restores visible brightness", 150, localBacklight.level)
            assertFalse("$route: intendedOff cleared", sc.isIntendedOff())
            assertFalse("$route: wake tap disarmed", localTap.armed)
        }
    }

    @Test fun blPowerOffWithoutTouchWindowOnAlreadyDarkPanelLeavesWatchdogFreeToRecover() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var blPower = 4 // inherited dark from a replaced process
            val localBacklight = FakeBacklight(level = 150)
            val localPower = FakeScreenPower()
            val localTap = FakeWakeTap(canArm = false)
            val daemon = FakeDaemon(
                replies = mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK"),
                onSend = { cmd ->
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                    }
                },
            )
            val liveDaemon = object : io.panelassistant.android.platform.Daemon by daemon {
                override fun send(cmd: String): String? =
                    if (cmd == "BLPOWER") blPower.toString() else daemon.send(cmd)
            }
            val sc = ScreenController(localBacklight, localPower, FakeRootShell(runResult = true), liveDaemon, localTap, route, nap = {})

            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertFalse("$route: must not set intendedOff on an already-dark panel without a wake tap", sc.isIntendedOff())
            assertEquals("$route: brightness unchanged", 150, localBacklight.level)

            assertTrue("$route: never-blank watchdog recovers the unowned dark panel", sc.recoverUnexpectedDark())
            assertEquals("$route: backlight powered back on", 0, blPower)
        }
    }

    @Test fun blPowerLostReplyOffStillPowersBacklightOnAndRestoresLevel() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var blPower = 0
            var loseReply = true
            val localBacklight = FakeBacklight(level = 150)
            val localPower = FakeScreenPower()
            val localTap = FakeWakeTap()
            val daemon = object : io.panelassistant.android.platform.Daemon {
                override fun available() = route == ScreenOff.DAEMON_BLPOWER
                override fun send(cmd: String): String? {
                    if (route != ScreenOff.DAEMON_BLPOWER) return null
                    if (cmd == "BLPOWER") return if (loseReply) null else blPower.toString()
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                    }
                    return if (loseReply) null else "OK"
                }
                override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
                override fun sendBytes(cmd: String): ByteArray? = null
            }
            val root = object : io.panelassistant.android.platform.RootShell {
                override fun available() = route == ScreenOff.SU_BLPOWER
                override fun run(cmd: String): Boolean {
                    if (route != ScreenOff.SU_BLPOWER) return false
                    if ("echo 4" in cmd) blPower = 4
                    else if ("echo 0" in cmd) blPower = 0
                    return !loseReply
                }
                override fun runOutput(cmd: String): String? = if (route == ScreenOff.SU_BLPOWER && !loseReply) "$blPower\n" else null
                override fun runBytes(cmd: String): ByteArray? = null
            }
            val sc = ScreenController(localBacklight, localPower, root, daemon, localTap, route, nap = {})

            sc.sleep()
            assertEquals("$route: lost reply still powered backlight off", 4, blPower)
            assertTrue("$route: touch wake armed", localTap.armed)

            loseReply = false
            localTap.fireTap()
            assertEquals("$route: wake powers backlight on after brightness fallback", 0, blPower)
            assertEquals("$route: wake restores visible brightness", 150, localBacklight.level)
            assertFalse("$route: intendedOff cleared", sc.isIntendedOff())
        }
    }

    @Test fun blPowerRestartAfterBrightnessZeroFallbackPowersOnAndRestoresVisibleLevel() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var blPower = 0
            var loseReply = true
            val localBacklight = FakeBacklight(level = 150)
            val localPower = FakeScreenPower()
            val saved = InMemoryDisplacedScreenTimeout()
            val daemon = object : io.panelassistant.android.platform.Daemon {
                override fun available() = true
                override fun send(cmd: String): String? {
                    if (cmd == "BLPOWER") return if (loseReply) null else blPower.toString()
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                    }
                    return if (loseReply) null else "OK"
                }
                override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
                override fun sendBytes(cmd: String): ByteArray? = null
            }
            val root = FakeRootShell(
                runResult = false,
                onRun = { cmd ->
                    if ("echo 4" in cmd) blPower = 4
                    else if ("echo 0" in cmd) blPower = 0
                },
            )
            // Process 1: lost reply on off degrades to brightness-zero (setting=0, displacedOnLevel=150).
            val sc1 = ScreenController(localBacklight, localPower, root, daemon, FakeWakeTap(), route, displacedTimeout = saved, nap = {})
            sc1.sleep()
            assertEquals(4, blPower)
            assertEquals(0, localBacklight.level)
            assertEquals(150, saved.displacedOnLevel)

            // Helper recovers, state pass maintains brightness-zero, then process restarts.
            loseReply = false
            sc1.maintainBrightnessZeroOff()
            assertEquals(0, localBacklight.level)

            // Process 2 adopts the dark bl_power=4 screen with setting still at 0.
            val tap2 = FakeWakeTap()
            val sc2 = ScreenController(localBacklight, localPower, root, daemon, tap2, route, displacedTimeout = saved, nap = {})
            sc2.adoptInheritedDark(automatic = false)
            assertTrue("$route: adopted inherited dark", sc2.isIntendedOff())
            assertEquals(4, blPower)
            assertEquals(0, localBacklight.level)

            tap2.fireTap()
            assertEquals("$route: restart wake powers backlight on", 0, blPower)
            assertEquals("$route: restart wake restores saved level 150", 150, localBacklight.level)
            assertFalse("$route: intendedOff cleared after restart wake", sc2.isIntendedOff())
        }
    }

    @Test fun blPowerRepeatOffWhenHelperGoneAndSaveFailsKeepsTouchWake() {
        var blPower = 0
        var helperWorking = true
        var savesWork = true
        val localBacklight = FakeBacklight(level = 150)
        val localPower = FakeScreenPower()
        val localTap = FakeWakeTap()
        val saved = object : DisplacedScreenTimeout {
            override var displacedMs = -1
            override var displacedStayOnMask = -1
            override var displacedOnLevel = -1
            override fun recordDisplacedOnLevel(level: Int): Boolean {
                if (!savesWork) return false
                displacedOnLevel = level
                return true
            }
        }
        val daemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = helperWorking
            override fun send(cmd: String): String? {
                if (!helperWorking) return null
                if (cmd == "BLPOWER") return blPower.toString()
                when (cmd) {
                    "SCREEN OFF" -> blPower = 4
                    "SCREEN ON" -> blPower = 0
                }
                return "OK"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, localPower, FakeRootShell(runResult = false), daemon, localTap,
            ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)
        assertTrue(localTap.armed)

        helperWorking = false
        savesWork = false
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals("still powered off", 4, blPower)
        assertTrue("touch wake must never be disarmed while bl_power is 4", localTap.armed)
        assertEquals("brightness not dimmed to floor/0", 150, localBacklight.level)

        helperWorking = true
        savesWork = true
        localTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(150, localBacklight.level)
        assertFalse(sc.isIntendedOff())
    }

    @Test fun blPowerLostReplyWithUnsavedLevelKeepsTouchWakeEvenIfHelperVanishes() {
        val unsaved = object : DisplacedScreenTimeout {
            override var displacedMs = -1
            override var displacedStayOnMask = -1
            override var displacedOnLevel = -1
            override fun recordDisplacedOnLevel(level: Int): Boolean = false
        }

        // Applied off loses reply and the helper vanishes immediately (available() becomes false, no su):
        // bl_power is uncertain (actually 4), so touch wake must stay armed until the helper returns.
        var blPower = 0
        var helperAlive = true
        var loseReply = true
        val lostBacklight = FakeBacklight(level = 150)
        val lostTap = FakeWakeTap()
        val lostDaemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = helperAlive
            override fun send(cmd: String): String? {
                if (!helperAlive) return null
                if (cmd == "BLPOWER") return if (loseReply) null else blPower.toString()
                when (cmd) {
                    "SCREEN OFF" -> {
                        blPower = 4
                        if (loseReply) {
                            helperAlive = false
                            return null
                        }
                        return "OK"
                    }
                    "SCREEN ON" -> { blPower = 0; return "OK" }
                    else -> return null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val lostSc = ScreenController(
            lostBacklight, FakeScreenPower(), FakeRootShell(runResult = false), lostDaemon, lostTap,
            ScreenOff.DAEMON_BLPOWER, displacedTimeout = unsaved,
        )
        assertEquals(SleepOutcome.REFUSED, lostSc.sleep())
        assertEquals(4, blPower)
        assertFalse("helper vanished after applying off", helperAlive)
        assertTrue("uncertain bl_power must keep touch wake even after helper vanishes without su", lostTap.armed)

        // A repeat off while overlay is unavailable and power is still uncertain must not
        // invalidate the armed wake tap's generation.
        lostTap.canArm = false
        assertEquals(SleepOutcome.REFUSED, lostSc.sleep())
        lostTap.canArm = true

        helperAlive = true
        loseReply = false
        lostTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(150, lostBacklight.level)
        assertFalse(lostSc.isIntendedOff())

        // Confirmed on (BLPOWER == 0) with failed save: safe to disarm touch wake on dim-to-floor.
        val confirmedLitTap = FakeWakeTap()
        val confirmedLitDaemon = FakeDaemon(mapOf("SCREEN OFF" to "ERR", "BLPOWER" to "0"))
        val confirmedLitSc = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), FakeRootShell(runResult = false),
            confirmedLitDaemon, confirmedLitTap, ScreenOff.DAEMON_BLPOWER, displacedTimeout = unsaved,
        )
        assertEquals(SleepOutcome.REFUSED, confirmedLitSc.sleep())
        assertFalse("confirmed bl_power=0 on a lit panel disarms the touch window on dim-to-floor", confirmedLitTap.armed)
    }

    @Test fun adoptInheritedDarkWhenHelperRefusesOffWakesAndClearsIntendedOff() {
        var blPower = 4
        val localTap = FakeWakeTap()
        val daemon = object : io.panelassistant.android.platform.Daemon {
            override fun available() = true
            override fun send(cmd: String): String? = when (cmd) {
                "BLPOWER" -> blPower.toString()
                "SCREEN OFF" -> "ERR"
                "SCREEN ON" -> { blPower = 0; "OK" }
                else -> null
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), FakeRootShell(runResult = false), daemon, localTap,
            ScreenOff.DAEMON_BLPOWER,
        )
        var wokenNotified = false
        assertNull("refused takeover returns no automatic epoch", sc.adoptInheritedDark(automatic = true) { wokenNotified = true })
        assertTrue("failed takeover notifies caller when rollback wakes the panel", wokenNotified)
        assertEquals("failed takeover wakes the inherited dark backlight", 0, blPower)
        assertFalse("failed takeover leaves intendedOff clear", sc.isIntendedOff())
        assertFalse("failed takeover disarms wake tap", localTap.armed)
    }

    @Test fun blPowerRestartDarkWithHelperAbsentAndNoTouchWindowLeavesPanelUnownedForRecovery() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var blPower = 4 // inherited dark after restart; setting still reads 150
            var helperPresent = false
            val localBacklight = FakeBacklight(level = 150)
            val localTap = FakeWakeTap(canArm = false)
            val daemon = object : io.panelassistant.android.platform.Daemon {
                override fun available() = helperPresent
                override fun send(cmd: String): String? {
                    if (!helperPresent) return null
                    return when (cmd) {
                        "BLPOWER" -> blPower.toString()
                        "SCREEN OFF" -> { blPower = 4; "OK" }
                        "SCREEN ON" -> { blPower = 0; "OK" }
                        else -> null
                    }
                }
                override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
                override fun sendBytes(cmd: String): ByteArray? = null
            }
            val sc = ScreenController(
                localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
                daemon, localTap, route,
            )

            assertEquals(SleepOutcome.REFUSED, sc.sleep())
            assertFalse("$route: uncertain bl_power off must stay unowned", sc.isIntendedOff())
            assertEquals("$route: setting must not be dimmed to floor", 150, localBacklight.level)

            // Once the helper returns, the never-blank watchdog recovers the unowned dark panel.
            helperPresent = true
            assertTrue("$route: watchdog recovers dark panel after helper returns", sc.recoverUnexpectedDark())
            assertEquals("$route: backlight powered back on", 0, blPower)
            assertEquals("$route: visible level preserved", 150, localBacklight.level)
        }
    }

    @Test fun blPowerBrightnessZeroFallbackFollowedByRepeatOffWhenSettingsAndSavesFailKeepsTouchWake() {
        var settingsWritable = true
        var savesWork = true
        val localBacklight = object : Backlight {
            var level = 150
            override fun getBrightness() = level
            override fun setBrightness(level: Int) { if (settingsWritable) this.level = level.coerceIn(1, 255) }
            override fun setBrightnessRaw(level: Int) { if (settingsWritable) this.level = level.coerceIn(0, 255) }
            override fun getCommanded() = level
        }
        val saved = object : DisplacedScreenTimeout {
            override var displacedMs = -1
            override var displacedStayOnMask = -1
            override var displacedOnLevel = -1
            override fun recordDisplacedOnLevel(level: Int): Boolean {
                if (!savesWork) return false
                displacedOnLevel = level
                return true
            }
        }
        val localTap = FakeWakeTap()
        val daemon = FakeDaemon(mapOf("SCREEN OFF" to "ERR", "SCREEN ON" to "ERR", "BLPOWER" to "0"))
        val sc = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )

        // First off falls back to brightness 0 (dark) with bl_power still 0.
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(0, localBacklight.level)
        assertTrue(localTap.armed)

        // Second off while both settings writes and durable saves fail: dimToFloor cannot lift
        // the dark backlight from 0, so the touch wake must stay armed rather than disarming on BLPOWER=0.
        settingsWritable = false
        savesWork = false
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals("backlight stayed dark because dim write failed", 0, localBacklight.level)
        assertTrue("touch wake must stay armed until the panel is actually proven lit", localTap.armed)

        // A tap while settings are still unwritable fails cleanly and keeps the tap armed.
        localTap.fireTap()
        assertEquals(0, localBacklight.level)
        assertTrue(localTap.armed)

        // Once settings are writable again, the next tap restores the saved level and disarms the tap.
        settingsWritable = true
        localTap.fireTap()
        assertEquals(150, localBacklight.level)
        assertFalse(sc.isIntendedOff())
        assertFalse(localTap.armed)
    }

    @Test fun blPowerUnprovenTapWakeWhenHelperGoneKeepsOffTouchAndRelightsOnHelperReturn() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var blPower = 0
            var helperPresent = true
            val localBacklight = FakeBacklight(level = 150)
            val localTap = FakeWakeTap()
            val daemon = object : Daemon {
                override fun available() = helperPresent
                override fun send(cmd: String): String? {
                    if (!helperPresent) return null
                    return when (cmd) {
                        "BLPOWER" -> blPower.toString()
                        "SCREEN OFF" -> { blPower = 4; "OK" }
                        "SCREEN ON" -> { blPower = 0; "OK" }
                        else -> null
                    }
                }
                override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
                override fun sendBytes(cmd: String): ByteArray? = null
            }
            var tapWakes = 0
            var completedWakes = 0
            val sc = ScreenController(
                localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
                daemon, localTap, route,
            ).apply {
                onWakeByTap = { tapWakes++ }
                onWakeCompleted = { completedWakes++ }
            }

            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertEquals(4, blPower)
            assertTrue(localTap.armed)

            helperPresent = false
            localTap.fireTap()
            assertEquals("$route: backlight still dark while helper is gone", 4, blPower)
            assertTrue("$route: unproven wake keeps intendedOff", sc.isIntendedOff())
            assertTrue("$route: unproven wake keeps touch window armed", localTap.armed)
            assertEquals("$route: unproven wake does not fire tap callback", 0, tapWakes)
            assertEquals("$route: unproven wake does not fire wake completed", 0, completedWakes)
            assertFalse("$route: watchdog stays quiet while helper is still gone", sc.recoverUnexpectedDark())

            // When the helper returns, the dark check automatically relights the panel.
            helperPresent = true
            assertTrue("$route: watchdog automatically relights after helper returns", sc.recoverUnexpectedDark())
            assertEquals("$route: backlight powered back on", 0, blPower)
            assertFalse("$route: intendedOff cleared after automatic relight", sc.isIntendedOff())
            assertFalse("$route: wake tap disarmed after automatic relight", localTap.armed)
            assertEquals(1, completedWakes)
        }
    }

    @Test fun blPowerUnprovenOnWhenHelperRefusesAllKeepsOffAndExplicitOffCancelsPendingRelight() {
        var blPower = 0
        var refuseAll = false
        val localBacklight = FakeBacklight(level = 150)
        val localTap = FakeWakeTap()
        val daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String? {
                if (refuseAll) return "ERR"
                return when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN OFF" -> { blPower = 4; "OK" }
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER,
        )
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)

        refuseAll = true
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertTrue("refused-all wake keeps intendedOff", sc.isIntendedOff())
        assertTrue("refused-all wake keeps touch window armed", localTap.armed)

        // A deliberate owner Off after the failed wake cancels the pending automatic relight.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertTrue(sc.isIntendedOff())
        assertTrue(localTap.armed)

        refuseAll = false
        assertFalse("later owner Off cancels automatic relight on helper return", sc.recoverUnexpectedDark())
        assertEquals(4, blPower)
        localTap.fireTap()
        assertEquals(0, blPower)
        assertFalse(sc.isIntendedOff())
        assertFalse(localTap.armed)
    }

    @Test fun blPowerUnprovenOnAfterRestartWhenHelperGoneReturnsActuationFailed() {
        var blPower = 4 // inherited dark after restart
        var helperPresent = false
        val daemon = object : Daemon {
            override fun available() = helperPresent
            override fun send(cmd: String): String? {
                if (!helperPresent) return null
                return when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER, displacedTimeout = InMemoryDisplacedScreenTimeout(displacedBlPowerOff = true),
        )
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertEquals(4, blPower)

        helperPresent = true
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(0, blPower)
    }

    @Test fun blPowerUnprovenTapWakeDoesNotOverwriteOwnerBrightnessSettingWhileDark() {
        var blPower = 0
        var helperPresent = true
        val localBacklight = FakeBacklight(level = 150)
        val localTap = FakeWakeTap()
        val daemon = object : Daemon {
            override fun available() = helperPresent
            override fun send(cmd: String): String? {
                if (!helperPresent) return null
                return when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN OFF" -> { blPower = 4; "OK" }
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER,
        )
        sc.noteLevel(150)
        localBacklight.level = 60 // slider moved to 60 before off
        assertEquals(SleepOutcome.APPLIED, sc.sleep())

        helperPresent = false
        localTap.fireTap()
        assertEquals("unproven wake must not clobber brightness setting while bl_power is off", 60, localBacklight.level)
        assertTrue(sc.isIntendedOff())
        assertTrue(localTap.armed)
    }

    @Test fun blPowerBrightnessFallbackOverDarkBacklightKeepsTouchWakeUntilHelperConfirmsWake() {
        // Covers both lost-reply fallback (seed 1384) and post-restart fallback over bl_power=4 (seed 5805).
        var blPower = 0
        var helperMode = "LOSES_REPLY"
        val localBacklight = FakeBacklight(level = 150)
        val localTap = FakeWakeTap()
        val daemon = object : Daemon {
            override fun available() = helperMode != "GONE"
            override fun send(cmd: String): String? = when (helperMode) {
                "GONE" -> null
                "LOSES_REPLY" -> {
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                    }
                    null
                }
                else -> when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN OFF" -> { blPower = 4; "OK" }
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER,
        )

        // Lost-reply off sets bl_power=4 and degrades to brightness-zero (setting=0).
        sc.sleep()
        assertEquals(4, blPower)
        assertEquals(0, localBacklight.level)
        assertTrue(localTap.armed)

        // Helper vanishes; On cannot confirm bl_power=0, so it must fail and keep the touch wake.
        helperMode = "GONE"
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertEquals(4, blPower)
        assertEquals("brightness fallback wrote 150 while bl_power is still 4", 150, localBacklight.level)
        assertTrue("unproven wake over brightness-zero fallback keeps intendedOff", sc.isIntendedOff())
        assertTrue("unproven wake over brightness-zero fallback keeps touch wake", localTap.armed)

        // A state sync tick before the helper returns must treat the restored 150 as unknown,
        // not lit, so PanelStateCore neither reconciles ON nor disarms the touch window.
        assertNull("positive level while pending wake without helper must read unknown", sc.observedDark())
        assertFalse("reconcileObservedLit must not disarm touch before helper confirms lit", sc.reconcileObservedLit(sc.currentOffGeneration()))
        assertTrue(sc.isIntendedOff())
        assertTrue(localTap.armed)

        // Helper returns: maintainBrightnessZeroOff must not re-blank, and watchdog automatically relights.
        helperMode = "WORKS"
        sc.maintainBrightnessZeroOff()
        assertTrue(sc.recoverUnexpectedDark())
        assertEquals(0, blPower)
        assertEquals(150, localBacklight.level)
        assertFalse(sc.isIntendedOff())
        assertFalse(localTap.armed)
    }

    @Test fun blPowerBrightnessFallbackUnconfirmedWakeWhileNoninteractiveStillRelightsWhenAndroidAndHelperRecover() {
        var blPower = 0
        var helperMode = "LOSES_REPLY"
        val localBacklight = FakeBacklight(level = 150)
        val localPower = FakeScreenPower(interactive = true)
        val localTap = FakeWakeTap()
        val daemon = object : Daemon {
            override fun available() = helperMode != "GONE"
            override fun send(cmd: String): String? = when (helperMode) {
                "GONE" -> null
                "LOSES_REPLY" -> {
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                    }
                    null
                }
                else -> when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN OFF" -> { blPower = 4; "OK" }
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, localPower, FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER, nap = {},
        )

        // Lost-reply off blanks bl_power=4 and falls back to brightness-zero (setting=0).
        sc.sleep()
        assertEquals(4, blPower)
        assertEquals(0, localBacklight.level)
        assertTrue(localTap.armed)

        // Helper vanishes and Android stays noninteractive through ensureOn(): fallback writes 150
        // and completeWake returns early on !awaitInteractive, yet pendingWakeGeneration must
        // already be set so sync stays unknown and recovery relights once Android and helper recover.
        helperMode = "GONE"
        localPower.interactive = false
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertEquals(150, localBacklight.level)
        assertNull("restored 150 must read unknown while pending even after noninteractive wake failure", sc.observedDark())
        assertTrue(sc.isIntendedOff())
        assertTrue(localTap.armed)

        // Android wakes while helper is still gone: state stays unknown and touch stays armed.
        localPower.interactive = true
        assertNull(sc.observedDark())
        assertFalse(sc.reconcileObservedLit(sc.currentOffGeneration()))
        assertTrue(localTap.armed)

        // Helper returns: watchdog automatically powers bl_power on.
        helperMode = "WORKS"
        assertTrue("watchdog must relight once Android is interactive and helper returns", sc.recoverUnexpectedDark())
        assertEquals(0, blPower)
        assertEquals(150, localBacklight.level)
        assertFalse(sc.isIntendedOff())
        assertFalse(localTap.armed)
    }

    @Test fun adoptInheritedDarkGivingUpAfterUnconfirmedWakeResumesDashboard() {
        // Seed 1810: restart over poweredOffReadsZero=true dark panel while helper loses replies.
        // adoptInheritedDark's inner wake powers bl_power on but loses its reply, so completeWake
        // rejects it; giving up must still unfreeze the dashboard it just froze.
        var blPower = 4
        var loseReply = true
        val localBacklight = object : Backlight {
            var setting = 150
            override fun getBrightness() = if (blPower != 0) 0 else setting
            override fun setBrightness(level: Int) { setting = level.coerceIn(1, 255) }
            override fun setBrightnessRaw(level: Int) { setting = level.coerceIn(0, 255) }
            override fun getCommanded() = setting
        }
        val daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String? {
                when (cmd) {
                    "SCREEN OFF" -> blPower = 4
                    "SCREEN ON" -> blPower = 0
                }
                if (loseReply) return null
                return if (cmd == "BLPOWER") blPower.toString() else "OK"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        BuiltinDashboard.onScreenAwake(true)
        try {
            val sc = ScreenController(
                localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
                daemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER,
            )
            assertNull(sc.adoptInheritedDark(automatic = true))
            assertEquals("lost-reply wake actually powered backlight on", 0, blPower)
            assertFalse(sc.isIntendedOff())
            assertTrue("giving up adoption must unfreeze the dashboard", BuiltinDashboard.screenAwakeNow)
        } finally {
            BuiltinDashboard.onScreenAwake(true)
        }
    }

    private fun wakingPower(inner: FakeScreenPower): io.panelassistant.android.platform.ScreenPower =
        object : io.panelassistant.android.platform.ScreenPower by inner {
            override fun pulseWake() { inner.pulseWake(); inner.interactive = true }
        }

    @Test fun deviceAdminWakeAfterRefusedThenSuccessfulOffRestoresOwnerBrightnessAndRespectsLaterSlider() {
        val localBacklight = FakeBacklight(level = 150)
        val localPower = FakeScreenPower(interactive = true)
        val sc = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.DEVICE_ADMIN, nap = {},
        )

        // First off refused (no device admin) -> dims to floor (10), second off succeeds -> sleeps Android.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.level)
        localPower.adminActive = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertFalse(localPower.interactive)

        // Physical wake (touch / power key) reconciles and restores owner's 150.
        localPower.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertEquals(150, localBacklight.level)

        // Same sequence woken by explicit On (ensureOn) also restores 150.
        localPower.adminActive = false
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.level)
        localPower.adminActive = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(150, localBacklight.level)

        // If the owner moved the slider to 80 while held at the floor before the second off,
        // the second off records 80 and the next wake keeps 80 instead of reverting to 150.
        localPower.adminActive = false
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.level)
        localBacklight.setBrightness(80)
        localPower.adminActive = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        localPower.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertEquals(80, localBacklight.level)
    }

    @Test fun keyeventWakeAfterRefusedThenSuccessfulOffRestoresOwnerBrightness() {
        val localBacklight = FakeBacklight(level = 150)
        val localPower = FakeScreenPower(interactive = true, deviceSecure = true)
        val daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String {
                if (cmd == "KEYEVENT SLEEP") localPower.interactive = false
                if (cmd == "KEYEVENT WAKEUP") localPower.interactive = true
                return "OK"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            daemon, FakeWakeTap(), ScreenOff.KEYEVENT, nap = {},
        )

        // PIN refuses keyevent off -> dims to 10; PIN cleared -> second off sleeps Android.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.level)
        localPower.deviceSecure = false
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertFalse(localPower.interactive)

        // Explicit On restores 150.
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(150, localBacklight.level)

        // Physical wake restores 150 too.
        localPower.deviceSecure = true
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.level)
        localPower.deviceSecure = false
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        localPower.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertEquals(150, localBacklight.level)
    }

    @Test fun screenTimeoutAndAccessibilityLockRestoreOwnerBrightnessAfterRefusedThenSuccessfulOff() {
        // SCREEN_TIMEOUT: stay-on refuses first off -> dims to 10; secure settings allow second off.
        val timeoutBacklight = FakeBacklight(level = 150)
        val timeoutPower = FakeScreenPower(interactive = true).apply {
            canWrite = true; timeoutMs = 600_000; stayOnMask = 1; canWriteSecure = false
        }
        val timeoutSc = ScreenController(
            timeoutBacklight, wakingPower(timeoutPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.SCREEN_TIMEOUT, nap = {},
        )
        assertEquals(SleepOutcome.REFUSED, timeoutSc.sleep())
        assertEquals(10, timeoutBacklight.level)
        timeoutPower.canWriteSecure = true
        assertEquals(SleepOutcome.APPLIED, timeoutSc.sleep())
        assertFalse(timeoutPower.interactive)
        timeoutPower.interactive = true
        assertTrue(timeoutSc.reconcilePhysicalWake())
        assertEquals(150, timeoutBacklight.level)

        // ACCESSIBILITY_LOCK: unavailable first off -> dims to 10; available second off sleeps Android.
        val a11yBacklight = FakeBacklight(level = 150)
        val a11yPower = FakeScreenPower(interactive = true)
        var canLock = false
        val a11y = object : io.panelassistant.android.platform.AccessibilityActions {
            override fun canLockScreen() = canLock
            override fun lockScreen(): Boolean {
                if (!canLock) return false
                a11yPower.interactive = false
                return true
            }
            override fun back() = false
            override fun recents() = false
            override fun tap(x: Int, y: Int) = false
        }
        val a11ySc = ScreenController(
            a11yBacklight, wakingPower(a11yPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.ACCESSIBILITY_LOCK, accessibility = a11y, nap = {},
        )
        assertEquals(SleepOutcome.REFUSED, a11ySc.sleep())
        assertEquals(10, a11yBacklight.level)
        canLock = true
        assertEquals(SleepOutcome.APPLIED, a11ySc.sleep())
        assertEquals(WakeOutcome.WOKEN, a11ySc.ensureOn())
        assertEquals(150, a11yBacklight.level)
    }

    @Test fun daemonBlPowerAfterRefusedOffThenSuccessfulOffRestoresOwnerBrightnessAndRespectsLaterSlider() {
        var blPower = 0
        var refuseWrites = false
        val localBacklight = object : Backlight {
            var setting = 150
            override fun getBrightness() = maxOf(setting, 1) // Android clamps raw 0 to 1
            override fun getCommanded() = setting
            override fun setBrightness(level: Int) { setting = level.coerceIn(1, 255) }
            override fun setBrightnessRaw(level: Int) { setting = level.coerceIn(0, 255) }
        }
        val localTap = FakeWakeTap(canArm = true)
        val daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String = when (cmd) {
                "BLPOWER" -> blPower.toString()
                "SCREEN OFF" -> if (refuseWrites) "ERR" else { blPower = 4; "OK" }
                "SCREEN ON" -> if (refuseWrites) "ERR" else { blPower = 0; "OK" }
                else -> "ERR"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER, nap = {},
        )

        // 1. Clamped brightness-zero fallback (helper refuses writes), then working second off,
        //    then external wake (reconcileObservedLit) must still restore 150 rather than leaving setting=0.
        refuseWrites = true
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(0, localBacklight.setting)
        refuseWrites = false
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)
        blPower = 0
        assertTrue(sc.reconcileObservedLit(sc.currentOffGeneration()))
        assertEquals(150, localBacklight.setting)

        // 2. Floor dim (no wake window), then owner drags slider to 80, then working second off,
        //    then touch wake must wake at 80 instead of reverting to 150.
        localTap.canArm = false
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.setting)
        localBacklight.setBrightness(80)
        localTap.canArm = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)
        localTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(80, localBacklight.setting)

        // 3. Clamped brightness-zero fallback (persists displacedOnLevel=80 with fromFloor=false),
        //    then working second off (setting still 0), then owner sets brightness to 10 AFTER
        //    the successful off while dark: tap must keep 10 instead of treating 80 as a floor dim.
        refuseWrites = true
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(0, localBacklight.setting)
        refuseWrites = false
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)
        localBacklight.setBrightness(10)
        localTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(10, localBacklight.setting)

        // 4. Clamped brightness-zero fallback, then owner sets 10 BEFORE working second off:
        //    second off clears the stale record and tap keeps 10.
        localBacklight.setBrightness(80)
        refuseWrites = true
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(0, localBacklight.setting)
        localBacklight.setBrightness(10)
        refuseWrites = false
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)
        localTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(10, localBacklight.setting)
    }

    @Test fun vendorRpcAndroidSleepFallbackAfterRefusedOffRestoresOwnerBrightness() {
        val localBacklight = FakeBacklight(level = 150)
        val localPower = FakeScreenPower(interactive = true).apply { canWrite = false; adminActive = false }
        val goneVendor = object : io.panelassistant.android.platform.VendorScreen {
            override fun set(on: Boolean) = false
            override fun reachable() = false
            override fun lit() = true
            override fun level() = localBacklight.level
            override fun relight(level: Int) = false
            override fun holdBrightness() = true
            override fun vendorDimmerActive() = false
        }
        val sc = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = goneVendor, nap = {},
        )

        // Vendor gone + no Android sleep route -> dims to 10; device admin enabled -> second off sleeps Android.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.level)
        localPower.adminActive = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertFalse(localPower.interactive)

        // Physical wake restores 150.
        localPower.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertEquals(150, localBacklight.level)
    }

    @Test fun deviceAdminRestartAfterRefusedThenSuccessfulOffRestoresOwnerBrightnessOnWakeOrTouch() {
        // Seed 4368: refused off dims to 10, second off sleeps Android, app restarts while asleep;
        // both explicit On and physical Touch wake in the new process must restore 150.
        for (wakeByTouch in listOf(false, true)) {
            val store = InMemoryDisplacedScreenTimeout()
            val localBacklight = FakeBacklight(level = 150)
            val localPower = FakeScreenPower(interactive = true)
            val first = ScreenController(
                localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
                FakeDaemon(), FakeWakeTap(), ScreenOff.DEVICE_ADMIN, displacedTimeout = store, nap = {},
            )
            assertEquals(SleepOutcome.REFUSED, first.sleep())
            assertEquals(10, localBacklight.level)
            localPower.adminActive = true
            assertEquals(SleepOutcome.APPLIED, first.sleep())
            assertFalse(localPower.interactive)
            assertEquals(150, store.displacedOnLevel)

            // New process after AppKilled while Android is asleep.
            val replaced = ScreenController(
                localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
                FakeDaemon(), FakeWakeTap(), ScreenOff.DEVICE_ADMIN, displacedTimeout = store, nap = {},
            )
            if (wakeByTouch) {
                localPower.interactive = true
                assertTrue("physical wake after restart must restore 150", replaced.reconcilePhysicalWake())
            } else {
                assertEquals(WakeOutcome.WOKEN, replaced.ensureOn())
            }
            assertEquals("wakeByTouch=$wakeByTouch", 150, localBacklight.level)
            assertEquals(-1, store.displacedOnLevel)
            assertFalse(store.displacedOnLevelFromFloor)
        }
    }

    @Test fun blPowerRestartAdoptionAfterRefusedFloorDimPreservesOwnerBrightness() {
        // bl_power 150 -> refused dim 10 -> successful off -> restart -> adoptInheritedDark -> tap.
        // Adoption sleeps again in the new process; floor ownership must survive adoption so tap restores 150.
        var blPower = 0
        val store = InMemoryDisplacedScreenTimeout()
        val localBacklight = object : Backlight {
            var setting = 150
            override fun getBrightness() = maxOf(setting, 1)
            override fun getCommanded() = setting
            override fun setBrightness(level: Int) { setting = level.coerceIn(1, 255) }
            override fun setBrightnessRaw(level: Int) { setting = level.coerceIn(0, 255) }
        }
        val daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String = when (cmd) {
                "BLPOWER" -> blPower.toString()
                "SCREEN OFF" -> { blPower = 4; "OK" }
                "SCREEN ON" -> { blPower = 0; "OK" }
                else -> "ERR"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }

        val firstTap = FakeWakeTap(canArm = false)
        val first = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, firstTap, ScreenOff.DAEMON_BLPOWER, displacedTimeout = store, nap = {},
        )
        assertEquals(SleepOutcome.REFUSED, first.sleep())
        assertEquals(10, localBacklight.setting)
        firstTap.canArm = true
        assertEquals(SleepOutcome.APPLIED, first.sleep())
        assertEquals(4, blPower)
        assertEquals(150, store.displacedOnLevel)
        assertTrue(store.displacedOnLevelFromFloor)

        // New process after restart adopts the dark screen (AutoSleepController calls adoptInheritedDark).
        val secondTap = FakeWakeTap(canArm = true)
        val replaced = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, secondTap, ScreenOff.DAEMON_BLPOWER, displacedTimeout = store, nap = {},
        )
        assertTrue(replaced.adoptInheritedDark(automatic = true) != null)
        assertTrue(replaced.isIntendedOff())
        assertEquals(150, store.displacedOnLevel)
        assertTrue(store.displacedOnLevelFromFloor)
        assertTrue(secondTap.armed)

        // Tap wakes and restores the owner's 150, clearing the durable floor record.
        secondTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(150, localBacklight.setting)
        assertEquals(-1, store.displacedOnLevel)
        assertFalse(store.displacedOnLevelFromFloor)
    }

    @Test fun vendorRpcAndroidSleepFallbackRestartPrefersNewerSettingOverSavedFloorLevel() {
        // VENDOR_RPC (vendor gone) with shared store: 150 -> refused 10 -> optional edit to 90
        // before admin sleep -> optional edit to 80 while dark -> restart -> ensureOn().
        // Restoring from the floor prefers a newer non-floor setting over saved 150, and a fallback
        // Android sleep after editing to 90 clears the speculative vendor record so an edit to 80
        // while dark still wins after restart.
        for (editBeforeSleep in listOf(null, 90)) for (editWhileDark in listOf(null, 80)) {
            val store = InMemoryDisplacedScreenTimeout()
            val localBacklight = FakeBacklight(level = 150)
            val localPower = FakeScreenPower(interactive = true).apply { canWrite = false; adminActive = false }
            val goneVendor = object : io.panelassistant.android.platform.VendorScreen {
                override fun set(on: Boolean) = false
                override fun reachable() = false
                override fun lit() = true
                override fun level() = localBacklight.level
                override fun relight(level: Int) = false
                override fun holdBrightness() = true
                override fun vendorDimmerActive() = false
            }
            val first = ScreenController(
                localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
                FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = goneVendor,
                displacedTimeout = store, nap = {},
            )
            assertEquals(SleepOutcome.REFUSED, first.sleep())
            assertEquals(10, localBacklight.level)
            if (editBeforeSleep != null) localBacklight.setBrightness(editBeforeSleep)
            localPower.adminActive = true
            assertEquals(SleepOutcome.APPLIED, first.sleep())
            assertFalse(localPower.interactive)
            if (editBeforeSleep == null) {
                assertEquals(150, store.displacedOnLevel)
                assertTrue(store.displacedOnLevelFromFloor)
            } else {
                assertEquals(-1, store.displacedOnLevel)
                assertFalse(store.displacedOnLevelFromFloor)
            }

            if (editWhileDark != null) localBacklight.setBrightness(editWhileDark)

            // New process after restart: appliedOffRoute is null, so wakeInternal selects VENDOR_RPC.
            val replaced = ScreenController(
                localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
                FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = goneVendor,
                displacedTimeout = store, nap = {},
            )
            assertEquals(WakeOutcome.WOKEN, replaced.ensureOn())
            val expected = editWhileDark ?: editBeforeSleep ?: 150
            assertEquals("editBeforeSleep=$editBeforeSleep editWhileDark=$editWhileDark", expected, localBacklight.level)
            assertEquals(-1, store.displacedOnLevel)
            assertFalse(store.displacedOnLevelFromFloor)
        }
    }

    @Test fun blPowerWakeAfterRefusedFloorDimPrefersNewerSettingEvenWhenNodeStillReadsFloor() {
        // BrightnessController reads Android's setting (getCommanded) and sysfs actual_brightness
        // (getFreshBrightness) separately. After 150 -> refused floor dim 10 -> bl_power off, if the
        // setting moves to 80 while the hardware node still reads 10, wake must drive 80, not saved 150.
        var blPower = 0
        val localBacklight = object : Backlight {
            var setting = 150
            var node = 150
            override fun getBrightness() = node
            override fun getCommanded() = setting
            override fun setBrightness(level: Int) {
                val clamped = level.coerceIn(1, 255)
                setting = clamped
                node = clamped
            }
            override fun setBrightnessRaw(level: Int) {
                val clamped = level.coerceIn(0, 255)
                setting = clamped
                node = clamped
            }
        }
        val localTap = FakeWakeTap(canArm = false)
        val daemon = object : Daemon {
            override fun available() = true
            override fun send(cmd: String): String = when (cmd) {
                "BLPOWER" -> blPower.toString()
                "SCREEN OFF" -> { blPower = 4; "OK" }
                "SCREEN ON" -> { blPower = 0; "OK" }
                else -> "ERR"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, localTap, ScreenOff.DAEMON_BLPOWER, nap = {},
        )

        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(10, localBacklight.setting)
        assertEquals(10, localBacklight.node)

        localTap.canArm = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(4, blPower)

        // Setting moves to 80 while dark, leaving sysfs node reading 10.
        localBacklight.setting = 80
        assertEquals(10, localBacklight.node)

        localTap.fireTap()
        assertEquals(0, blPower)
        assertEquals(80, localBacklight.setting)
        assertEquals(80, localBacklight.node)
    }

    @Test fun brightnessZeroWakeWithNoOffInForceUsesLatestSettingAfterAndroidSleepAndUnexpectedDark() {
        val localBacklight = object : Backlight {
            var setting = 150
            var node = 150
            override fun getBrightness() = node
            override fun getCommanded() = setting
            override fun setBrightness(level: Int) {
                setting = level.coerceIn(1, 255)
                node = setting
            }
            override fun setBrightnessRaw(level: Int) {
                setting = level.coerceIn(0, 255)
                node = setting
            }
        }
        val localPower = FakeScreenPower(interactive = true)
        val sc = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.BRIGHTNESS_ZERO, nap = {},
        )

        // 1. On remembers 150, slider moves to 60, Android sleeps, On wakes at 60 (not 150).
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        localPower.interactive = false
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, localBacklight.node)

        // 2. On remembers 150, slider moves to 60, firmware zeroes backlight node, dark check relights at 60.
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        localBacklight.node = 0
        assertTrue(sc.recoverUnexpectedDark())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, localBacklight.node)
    }

    @Test fun vendorRpcWakeWithNoOffInForceAndOffWhileAsleepUseLatestSetting() {
        val localPower = FakeScreenPower(interactive = true)
        var vendorReachable = false
        var vendorNode = 150
        val localBacklight = object : Backlight {
            var setting = 150
            var cachedEffective: Int? = null
            override fun getBrightness() = cachedEffective ?: getFreshBrightness()
            override fun getFreshBrightness(): Int {
                val live = if (localPower.interactive) vendorNode else 0
                cachedEffective = live
                return live
            }
            override fun getCommanded() = setting
            override fun setBrightness(level: Int) {
                setting = level.coerceIn(1, 255)
                if (localPower.interactive) vendorNode = setting
                cachedEffective = null
            }
            override fun setBrightnessRaw(level: Int) {
                setting = level.coerceIn(0, 255)
                if (localPower.interactive) vendorNode = setting
                cachedEffective = null
            }
        }
        val vendor = object : io.panelassistant.android.platform.VendorScreen {
            override fun set(on: Boolean): Boolean {
                if (!vendorReachable) return false
                vendorNode = if (on) localBacklight.setting else 0
                return true
            }
            override fun reachable() = vendorReachable
            override fun lit() = vendorNode > 0
            override fun level() = vendorNode
            override fun relight(level: Int): Boolean {
                if (!vendorReachable) return false
                vendorNode = level
                return true
            }
            override fun holdBrightness() = true
            override fun vendorDimmerActive() = false
        }
        val sc = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = vendor, nap = {},
        )

        // 1. Vendor gone + backlight zeroed while no off is in force: dark check relights at slider's 60.
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        vendorNode = 0
        assertTrue(sc.recoverUnexpectedDark())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, vendorNode)

        // 2. Android sleeps while no off is in force: ensureOn wakes at slider's 60.
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        localPower.interactive = false
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, vendorNode)

        // 3. Off while Android is asleep (node reads 0, setting is 60) must save 60, not stale 150.
        vendorReachable = true
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        localPower.interactive = false
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, vendorNode)

        // 4. Fresh vendor OFF within 5 s of a cached 150 read after an external setting move to 60
        //    and backlight node drop to 0 must bypass the warm cache via getFreshBrightness(), save 60,
        //    and restore 60 on wake (not stale cached 150).
        sc.noteObservedLevel(150)
        localBacklight.cachedEffective = 150
        localBacklight.setting = 60
        vendorNode = 0
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, vendorNode)

        // 5. Restart over inherited off (150), panel already lit from vendor restart, slider to 60,
        //    Android sleeps: ensureOn dismisses any vendor off and wakes at 60.
        val store = InMemoryDisplacedScreenTimeout(displacedOnLevel = 150)
        vendorNode = 60
        localBacklight.setting = 60
        localPower.interactive = false
        val replaced = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = vendor, displacedTimeout = store, nap = {},
        )
        assertEquals(WakeOutcome.WOKEN, replaced.ensureOn())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, vendorNode)

        // 6. Seed 1734: after an inherited fade is cleared and AutoLevel sets 60, if a late vendor
        //    tick zeroes both node and setting, recoverUnexpectedDark relights at 60 (not stale 150).
        replaced.noteObservedLevel(150)
        assertTrue(replaced.actuateBrightnessIfOn { localBacklight.setBrightness(60) })
        localBacklight.setting = 0
        vendorNode = 0
        assertTrue(replaced.recoverUnexpectedDark())
        assertEquals(60, localBacklight.setting)
        assertEquals(60, vendorNode)

        // 7. Repeat OFF before recovery on an inherited dark vendor panel (displacedOnLevel=130,
        //    node=0, stale setting=90) must preserve saved 130 instead of adopting setting 90.
        val inheritedDarkStore = InMemoryDisplacedScreenTimeout(displacedOnLevel = 130)
        vendorReachable = true
        vendorNode = 0
        localBacklight.setting = 90
        localPower.interactive = true
        val inheritedDark = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            FakeDaemon(), FakeWakeTap(), ScreenOff.VENDOR_RPC, vendor = vendor,
            displacedTimeout = inheritedDarkStore, nap = {},
        )
        assertEquals(SleepOutcome.APPLIED, inheritedDark.sleep())
        assertEquals(130, inheritedDarkStore.displacedOnLevel)
        assertEquals(WakeOutcome.WOKEN, inheritedDark.ensureOn())
        assertEquals(130, localBacklight.setting)
        assertEquals(130, vendorNode)
    }

    @Test fun daemonBlPowerFallbackWakeWithNoOffInForceUsesLatestSettingWhenHelperRefusesOrAbsent() {
        var helperMode = "REFUSES_WRITES"
        val localPower = FakeScreenPower(interactive = true)
        val localBacklight = FakeBacklight(level = 150)
        val daemon = object : Daemon {
            override fun available() = helperMode != "GONE"
            override fun send(cmd: String): String? = when (helperMode) {
                "GONE" -> null
                "REFUSES_WRITES" -> if (cmd == "BLPOWER") "0" else "ERR"
                else -> if (cmd == "BLPOWER") "0" else "OK"
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }
        val sc = ScreenController(
            localBacklight, wakingPower(localPower), FakeRootShell(available = false, runResult = false),
            daemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER, nap = {},
        )

        // 1. On remembers 150, slider moves to 60, Android sleeps, helper refuses SCREEN ON (BLPOWER=0):
        //    fallback wake must use current positive setting 60, not stale 150.
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        localPower.interactive = false
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(60, localBacklight.level)

        // 2. On remembers 150, slider moves to 60, helper vanishes while lit, On falls through to
        //    brightness fallback and must not overwrite setting 60 with stale 150.
        sc.noteObservedLevel(150)
        localBacklight.setBrightness(60)
        helperMode = "GONE"
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertEquals(60, localBacklight.level)
    }
}
