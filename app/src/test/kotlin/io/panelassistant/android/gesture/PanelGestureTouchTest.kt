package io.panelassistant.android.gesture

import android.view.MotionEvent
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettings
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore
import io.panelassistant.android.topPullArms
import io.panelassistant.android.topPullRefreshed
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The dashboard container's gestures, fed event by event as `DashboardGestureFrame.onInterceptTouchEvent`
 * forwards each MotionEvent (`PanelTouch.of`), resolved through the applied fleet map and dispatched through
 * the process's gesture runtime to the registered dashboard and service primitives. MotionEvent cannot be
 * built on the JVM (the SDK stub returns null), so the frame's one-line forward is the seam.
 *
 * Pure px at density 2: 48px side bands (24 dp), 40px travel (20 dp), 96px corners (48 dp), a 16px slop.
 */
class PanelGestureTouchTest {
    private val calls = mutableListOf<String>()
    private val page = object : PanelGestureDispatcher.Page {
        override fun back() { calls += "back" }
        override fun defaultDashboard() { calls += "default_dashboard" }
        override fun reload() { calls += "reload" }
        override fun dashboard(urlPath: String) { calls += "dashboard:$urlPath" }
        override fun settings() { calls += "settings" }
        override fun view(step: Int) { calls += "view($step)" }
        override fun search() { calls += "search" }
        override fun guide(detectsWave: Boolean) { calls += "guide" }
        override fun camera(entityId: String) { calls += "camera:$entityId" }
    }
    private val service = object : PanelGestureDispatcher.Service {
        override fun wake() { calls += "wake" }
        override fun screenOff() { calls += "screen_off" }
        override fun brightness(up: Boolean) { calls += if (up) "brightness_up" else "brightness_down" }
        override fun navbar(wakeFirst: Boolean) { if (wakeFirst) wake(); calls += "navbar" }
        override fun launcher(wakeFirst: Boolean) { if (wakeFirst) wake(); calls += "launcher" }
        override fun lock() { calls += "lock" }
        override fun assist() { calls += "assist" }
        override fun assistStop() { calls += "assist_stop" }
        override fun playPause() { calls += "play_pause" }
        override fun detectsWave() = false
        override fun report(trigger: String, action: String) { calls += "report:$trigger:$action" }
    }

    @Before fun register() {
        PanelGestureRuntime.setPage(OWNER, page)
        PanelGestureRuntime.setService(service)
    }

    @After fun unregister() {
        PanelGestureRuntime.clearPage(OWNER)
        PanelGestureRuntime.clearService(service)
    }

    /** An installed panel's store: an earlier build wrote its schema and its Wake on wave switch. */
    private fun config(wakeOnWave: Boolean = true) =
        Config(fakePreferences(mapOf("wake_on_wave" to wakeOnWave, "config_schema" to 18)).instance)

    /** The shared map arrives as Panel Assistant sends it, through the real apply and store. */
    private fun Config.applyFleet(bindings: Map<String, String>, revision: Long = 1): Config = apply {
        val args = JSONObject().put("id", "rev").put("revision", revision).put(
            "settings", JSONObject().put("gestures", JSONObject().put("bindings", JSONObject(bindings))),
        )
        val reply = PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(this), false) { true }
        assertEquals("applied", reply.outcome)
    }

    private inner class Frame(config: Config, var screenOn: Boolean = true) {
        val recognizer = PanelGestureRecognizer(METRICS, { PanelGestureRuntime.action(config, it) }) { trigger, action ->
            PanelGestureRuntime.dispatch(trigger, action)
        }

        /** One event, as the container's intercept sees it; true = the container takes the stream. */
        fun feed(touch: PanelTouch): Boolean =
            recognizer.onTouch(touch, W, H, enabled = touch.action == MotionEvent.ACTION_DOWN && screenOn)

        fun feedAll(vararg touches: PanelTouch): List<Boolean> = touches.map(::feed)
    }

    // ---- with no fleet map: exactly today's behaviour ----

    @Test fun withNoFleetMapTheTopPullReloads() {
        val config = config()
        val action = PanelGestureRuntime.action(config, PanelGestures.EDGE_TOP)
        assertTrue("a DOWN in the top band arms the pull", topPullArms(10f, EDGE, action))
        assertFalse("below the band it never arms", topPullArms(EDGE + 1f, EDGE, action))
        val refreshed = mutableListOf<String>()
        topPullRefreshed(action, { refreshed += "reload" }, { refreshed += "spinner off" }) { t, a -> refreshed += "$t=$a" }
        assertEquals("the page load owns the spinner", listOf("reload"), refreshed)
    }

    @Test fun withNoFleetMapNoOtherTriggerTakesAnyTouch() {
        val frame = Frame(config())
        // A left-edge swipe, a right-edge swipe, a two-finger swipe, a two-finger double tap, a held corner.
        val sequences = listOf(
            edgeSwipe(fromX = 10f, toX = 80f),
            edgeSwipe(fromX = W - 10f, toX = W - 80f),
            twoFingerSwipe(dy = 80f),
            twoFingerTap(0) + twoFingerTap(200),
        )
        sequences.forEach { touches ->
            assertEquals(List(touches.size) { false }, frame.feedAll(*touches.toTypedArray()))
            assertFalse(frame.recognizer.tracking)
        }
        frame.feed(down(10f, 10f, 0))
        assertFalse("an unbound corner is never timed", frame.recognizer.holdArmed)
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun withNoFleetMapAWaveDoesNothingUnlessWakeOnWaveWasOnBeforeTheUpdate() {
        assertEquals(PanelGestures.NONE, PanelGestureRuntime.waveAction(config(wakeOnWave = false), proximityReady = true))
        val on = config(wakeOnWave = true).also { it.migrateWaveSwitch() }
        assertEquals(PanelGestures.WAKE, PanelGestureRuntime.waveAction(on, proximityReady = true))
        assertEquals(PanelGestures.NONE, PanelGestureRuntime.waveAction(on, proximityReady = false))
    }

    @Test fun aOneFingerCardTouchReachesThePageUnconsumedWhateverIsBound() {
        val frame = Frame(config().applyFleet(PanelGestures.TRIGGERS.associateWith { "back" }))
        val card = listOf(
            down(400f, 300f, 0), move(400f, 340f, 50), move(470f, 330f, 100), move(300f, 330f, 150), up(300f, 330f, 200),
            down(400f, 300f, 400), up(400f, 300f, 450),
        )
        card.forEach { touch ->
            assertFalse("the page keeps ${touch.action}", frame.feed(touch))
            assertFalse("nothing holds the page's disallow-intercept", frame.recognizer.tracking)
        }
        assertEquals(emptyList<String>(), calls)
    }

    // ---- a fleet map changes the action ----

    @Test fun theFleetMapRebindsTheTopPull() {
        val back = config().applyFleet(mapOf(PanelGestures.EDGE_TOP to "back"))
        val action = PanelGestureRuntime.action(back, PanelGestures.EDGE_TOP)
        val refreshed = mutableListOf<String>()
        topPullRefreshed(action, { refreshed += "reload" }, { refreshed += "spinner off" }) { t, a ->
            PanelGestureRuntime.dispatch(t, a)
        }
        assertEquals("no reload, the spinner put away", listOf("spinner off"), refreshed)
        assertEquals(listOf("back"), calls)

        val none = config().applyFleet(mapOf(PanelGestures.EDGE_TOP to PanelGestures.NONE))
        assertFalse("Nothing: the pull never arms", topPullArms(0f, EDGE, PanelGestureRuntime.action(none, PanelGestures.EDGE_TOP)))
    }

    @Test fun aLeftEdgeSwipeInwardRunsItsBindingAndTakesTheStreamOnlyOnceRecognised() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.EDGE_LEFT to "back")))
        assertFalse(frame.feed(down(10f, 300f, 0)))
        assertTrue("an edge candidate holds off the page's disallow-intercept", frame.recognizer.tracking)
        assertFalse("under the travel threshold the page still has it", frame.feed(move(45f, 305f, 30)))
        assertTrue(frame.feed(move(60f, 310f, 60)))
        assertEquals(listOf("back"), calls)
        // Vertical travel from the same band is a page scroll, not the gesture.
        assertEquals(List(4) { false }, frame.feedAll(down(10f, 300f, 500), move(20f, 360f, 530), move(55f, 420f, 560), up(55f, 420f, 590)))
        // A touch that starts outside the band is never a candidate.
        assertEquals(List(3) { false }, frame.feedAll(down(60f, 300f, 800), move(200f, 300f, 830), up(200f, 300f, 860)))
        assertEquals(listOf("back"), calls)
    }

    @Test fun theSharedChoiceAndThisPanelsOwnBothRunTheNewActions() {
        val config = config().applyFleet(mapOf(PanelGestures.EDGE_LEFT to "camera:camera.front_door"))
        val swipe = arrayOf(down(10f, 300f, 0), move(60f, 310f, 60), up(60f, 310f, 90))
        Frame(config).feedAll(*swipe)
        assertEquals(listOf("camera:camera.front_door"), calls)
        Frame(config.override("{\"edge_left\":\"play_pause\"}")).feedAll(*swipe)
        assertEquals(listOf("camera:camera.front_door", "play_pause"), calls)
    }

    @Test fun aRightEdgeSwipeInward() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.EDGE_RIGHT to "navbar")))
        assertEquals(listOf(false, true), frame.feedAll(down(W - 5f, 300f, 0), move(W - 50f, 300f, 40)))
        assertEquals(listOf("navbar"), calls)
    }

    @Test fun aTwoFingerSwipeRunsTheBindingForItsDirection() {
        val frame = Frame(
            config().applyFleet(
                mapOf(PanelGestures.TWO_DOWN to "script:script.goodnight", PanelGestures.TWO_LEFT to "dashboard:dashboard-energy"),
            ),
        )
        val down = twoFingerSwipe(dy = 60f)
        assertEquals(List(down.size - 1) { false } + true, frame.feedAll(*down.toTypedArray()))
        val left = twoFingerSwipe(dx = -60f, start = 1_000)
        assertEquals(List(left.size - 1) { false } + true, frame.feedAll(*left.toTypedArray()))
        assertEquals("a Home Assistant action is reported as the trigger", listOf("report:two_down:script:script.goodnight", "dashboard:dashboard-energy"), calls)
    }

    @Test fun anUnboundDirectionAPinchOrALateSecondFingerTakesNothing() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.TWO_DOWN to "back")))
        val up = twoFingerSwipe(dy = -60f)
        assertEquals(List(up.size) { false }, frame.feedAll(*up.toTypedArray()))
        val pinch = listOf(
            down(300f, 300f, 1_000), pointerDown(300f, 300f, 400f, 300f, 1_020),
            move2(300f, 360f, 400f, 240f, 1_060), move2(300f, 380f, 400f, 220f, 1_080),
        )
        assertEquals(List(pinch.size) { false }, frame.feedAll(*pinch.toTypedArray()))
        val late = listOf(
            down(300f, 300f, 2_000), pointerDown(300f, 300f, 400f, 300f, 2_000 + METRICS.secondPointerMs + 1),
            move2(300f, 380f, 400f, 380f, 2_400),
        )
        assertEquals(List(late.size) { false }, frame.feedAll(*late.toTypedArray()))
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun aTwoFingerDoubleTapFiresOnTheSecondTapsLift() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.TWO_DOUBLE_TAP to "screen_off")))
        val first = twoFingerTap(0)
        assertEquals(List(first.size) { false }, frame.feedAll(*first.toTypedArray()))
        val second = twoFingerTap(200)
        assertEquals("the lift is cancelled for the page", List(second.size - 1) { false } + true, frame.feedAll(*second.toTypedArray()))
        assertEquals(listOf("screen_off"), calls)
        // Two taps too far apart are two single taps.
        assertEquals(List(8) { false }, frame.feedAll(*(twoFingerTap(5_000) + twoFingerTap(5_000 + 120 + METRICS.doubleTapMs + 1)).toTypedArray()))
        assertEquals(listOf("screen_off"), calls)
    }

    @Test fun aHeldCornerFiresAfterTheHoldAndTakesTheNextEventSoNothingUnderTheFingerClicks() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.HOLD_TOP_RIGHT to "settings")))
        assertFalse(frame.feed(down(W - 20f, 20f, 0)))
        assertTrue("the container times the hold", frame.recognizer.holdArmed)
        frame.recognizer.onHoldElapsed(frame.recognizer.holdSeq, enabled = true)
        assertEquals(listOf("settings"), calls)
        assertTrue("the lift reaches the page as a cancel", frame.feed(up(W - 20f, 20f, 1_100)))
    }

    @Test fun aCornerHoldIsCancelledByMovementAStaleTimerOrADarkScreen() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.HOLD_BOTTOM_LEFT to "lock")))
        frame.feedAll(down(20f, H - 20f, 0), move(20f + METRICS.touchSlopPx + 1, H - 20f, 300))
        assertFalse(frame.recognizer.holdArmed)
        frame.recognizer.onHoldElapsed(frame.recognizer.holdSeq, enabled = true)
        frame.feed(up(40f, H - 20f, 400))

        frame.feed(down(20f, H - 20f, 1_000))
        val stale = frame.recognizer.holdSeq
        frame.feedAll(up(20f, H - 20f, 1_200), down(20f, H - 20f, 1_300))
        frame.recognizer.onHoldElapsed(stale, enabled = true)
        frame.recognizer.onHoldElapsed(frame.recognizer.holdSeq, enabled = false)
        assertFalse("a hold never arms while the screen is off", Frame(config().applyFleet(mapOf(PanelGestures.HOLD_BOTTOM_LEFT to "lock")), screenOn = false)
            .also { it.feed(down(20f, H - 20f, 0)) }.recognizer.holdArmed)
        assertEquals(emptyList<String>(), calls)
    }

    @Test fun aWaveRunsTheFleetBindingUnlessThisPanelSetItsOwn() {
        val bound = mapOf(PanelGestures.WAVE to "script:script.hello")
        assertEquals("script:script.hello", PanelGestureRuntime.waveAction(config(wakeOnWave = false).override("{}").applyFleet(bound), proximityReady = true))
        val kept = config(wakeOnWave = true).also { it.migrateWaveSwitch() }.applyFleet(bound)
        assertEquals(PanelGestures.WAKE, PanelGestureRuntime.waveAction(kept, proximityReady = true))
    }

    @Test fun anUnknownActionKeepsTheDefaultAndAnUnperformedOneIsAcceptedAndLogged() {
        val config = config().applyFleet(mapOf(PanelGestures.EDGE_TOP to "launch_rockets", PanelGestures.EDGE_LEFT to "screensaver"))
        assertEquals(PanelGestures.RELOAD, PanelGestureRuntime.action(config, PanelGestures.EDGE_TOP))
        val frame = Frame(config)
        assertEquals("its gesture is still recognised", listOf(false, true), frame.feedAll(down(5f, 300f, 0), move(60f, 300f, 40)))
        assertEquals("and performs nothing", emptyList<String>(), calls)
    }

    @Test fun twoFingerSwipesStepTheDashboardsViews() {
        val frame = Frame(config().applyFleet(mapOf(PanelGestures.TWO_LEFT to "next_view", PanelGestures.TWO_RIGHT to "previous_view")))
        val left = twoFingerSwipe(dx = -60f)
        assertEquals(List(left.size - 1) { false } + true, frame.feedAll(*left.toTypedArray()))
        val right = twoFingerSwipe(dx = 60f, start = 1_000)
        assertEquals(List(right.size - 1) { false } + true, frame.feedAll(*right.toTypedArray()))
        assertEquals(listOf("view(1)", "view(-1)"), calls)
    }

    // ---- this panel's own choices ----

    private fun Config.override(value: String): Config = apply {
        setRaw(requireNotNull(SettingsRegistry.spec(PanelGestures.OVERRIDES_KEY)), value)
    }

    @Test fun thePanelsOwnChoiceBeatsTheFleetMapAndNothingSwitchesABindingOff() {
        val config = config()
            .applyFleet(mapOf(PanelGestures.TWO_DOWN to "back", PanelGestures.TWO_LEFT to "back"))
            .override("{\"two_down\":\"launcher\",\"two_left\":\"none\"}")
        val frame = Frame(config)
        val down = twoFingerSwipe(dy = 60f)
        assertEquals(List(down.size - 1) { false } + true, frame.feedAll(*down.toTypedArray()))
        val left = twoFingerSwipe(dx = -60f, start = 1_000)
        assertEquals("an override of Nothing takes no touch", List(left.size) { false }, frame.feedAll(*left.toTypedArray()))
        assertEquals(listOf("launcher"), calls)
        // A trigger the panel does not override still follows the shared map, then the default.
        assertEquals(PanelGestures.RELOAD, PanelGestureRuntime.action(config, PanelGestures.EDGE_TOP))
    }

    @Test fun nothingCatchesTheGestureSoThePageNeverSeesItAndRunsNoAction() {
        val config = config().applyFleet(mapOf(PanelGestures.TWO_DOWN to PanelGestures.IGNORE, PanelGestures.EDGE_LEFT to PanelGestures.IGNORE))
        val frame = Frame(config)
        val down = twoFingerSwipe(dy = 60f)
        assertEquals("the container takes the stream once recognised", List(down.size - 1) { false } + true, frame.feedAll(*down.toTypedArray()))
        assertEquals(listOf(false, true), frame.feedAll(down(5f, 300f, 1_000), move(60f, 300f, 1_040)))
        // The top pull arms and is put away without a reload.
        val top = config.override("{\"edge_top\":\"ignore\"}")
        val action = PanelGestureRuntime.action(top, PanelGestures.EDGE_TOP)
        assertTrue(topPullArms(0f, EDGE, action))
        val refreshed = mutableListOf<String>()
        topPullRefreshed(action, { refreshed += "reload" }, { refreshed += "spinner off" }) { t, a -> PanelGestureRuntime.dispatch(t, a) }
        assertEquals(listOf("spinner off"), refreshed)
        assertEquals("nothing ran", emptyList<String>(), calls)
        // Not offered for the wave, which takes no touch: there it does nothing, as Off does.
        val wave = config().override("{\"wave\":\"ignore\"}")
        assertEquals(PanelGestures.NONE, PanelGestureRuntime.waveAction(wave, proximityReady = true))
        assertFalse(PanelGestureRuntime.waveEnabled(wave))
    }

    private fun Config.switchWave(on: Boolean): Config = apply {
        setRaw(requireNotNull(SettingsRegistry.spec("wake_on_wave")), on.toString())
    }

    private fun Config.own(): String = gestureOverrides

    @Test fun wakeOnWaveIsTheWaveSeenAsASwitch() {
        // All panels: Nothing (the default). On is this panel's own Wake; off removes it.
        val config = config(wakeOnWave = false).override("{}")
        assertFalse(config.wakeOnWave)
        config.switchWave(true)
        assertEquals("{\"wave\":\"wake\"}", config.own())
        assertTrue(config.wakeOnWave)
        assertEquals(PanelGestures.WAKE, PanelGestureRuntime.waveAction(config, proximityReady = true))
        config.switchWave(false)
        assertEquals("{}", config.own())
        assertEquals(PanelGestures.NONE, PanelGestureRuntime.waveAction(config, proximityReady = true))

        // All panels: Wake. Off is this panel's own Nothing; on again removes it.
        val waking = config(wakeOnWave = false).override("{}").applyFleet(mapOf(PanelGestures.WAVE to PanelGestures.WAKE))
        assertTrue(waking.wakeOnWave)
        waking.switchWave(false)
        assertEquals("{\"wave\":\"none\"}", waking.own())
        waking.switchWave(true)
        assertEquals("{}", waking.own())

        // All panels: Nothing caught on the wave, which is the same as off. On is this panel's own Wake.
        val ignoring = config(wakeOnWave = false).override("{}").applyFleet(mapOf(PanelGestures.WAVE to PanelGestures.IGNORE))
        assertFalse(ignoring.wakeOnWave)
        ignoring.switchWave(true)
        assertEquals("{\"wave\":\"wake\"}", ignoring.own())
        ignoring.switchWave(false)
        assertEquals("{}", ignoring.own())
    }

    @Test fun thePanelsOwnWaveRunsAndResetFollowsAllPanels() {
        val config = config(wakeOnWave = false).override("{\"wave\":\"event\"}")
            .applyFleet(mapOf(PanelGestures.WAVE to PanelGestures.WAKE))
        assertEquals("event", PanelGestureRuntime.waveAction(config, proximityReady = true))
        assertTrue(config.wakeOnWave)
        // Reset: no choice of its own, so the wave does what All panels says, whatever the old switch held.
        config.override("{}")
        assertEquals(PanelGestures.WAKE, PanelGestureRuntime.waveAction(config, proximityReady = true))
        assertTrue(PanelGestureRuntime.waveEnabled(config))
    }

    @Test fun aNewPanelHasNoWaveOfItsOwnAndFollowsAllPanels() {
        val fresh = Config(fakePreferences(emptyMap()).instance).applyFleet(mapOf(PanelGestures.WAVE to PanelGestures.WAKE))
        assertEquals("{}", fresh.own())
        fresh.migrateWaveSwitch()
        assertEquals("{}", fresh.own())
        assertEquals(PanelGestures.WAKE, PanelGestureRuntime.waveAction(fresh, proximityReady = true))
    }

    @Test fun theStartupMigrationReadsInstallEvidenceBeforeItWritesTheSchema() {
        val fresh = Config(fakePreferences(emptyMap()).instance)
        fresh.migrateLiveStore()
        fresh.applyFleet(mapOf(PanelGestures.WAVE to PanelGestures.WAKE))
        assertEquals("a new panel follows All panels", "{}", fresh.own())
        assertEquals(PanelGestures.WAKE, PanelGestureRuntime.waveAction(fresh, proximityReady = true))

        val installedOff = Config(fakePreferences(mapOf("config_schema" to 18)).instance)
        installedOff.migrateLiveStore()
        assertEquals("{\"wave\":\"none\"}", installedOff.own())
        val installedOn = Config(fakePreferences(mapOf("config_schema" to 18, "wake_on_wave" to true)).instance)
        installedOn.migrateLiveStore()
        assertEquals("{\"wave\":\"wake\"}", installedOn.own())
        installedOn.migrateLiveStore()
        assertEquals("{\"wave\":\"wake\"}", installedOn.own())
    }

    @Test fun anUpdateKeepsAWaveThatWasOnAsThisPanelsOwnWakeOnce() {
        val on = config(wakeOnWave = true)
        assertEquals("before the migration it already reads as its own Wake", "{\"wave\":\"wake\"}", on.own())
        on.migrateWaveSwitch()
        assertEquals("{\"wave\":\"wake\"}", on.own())
        on.override("{}")
        on.migrateWaveSwitch()
        assertEquals("once only", "{}", on.own())
        // Off stays off even where All panels says Wake (as a store saved with every default does).
        val off = config(wakeOnWave = false).applyFleet(mapOf(PanelGestures.WAVE to PanelGestures.WAKE))
        assertEquals("{\"wave\":\"none\"}", off.own())
        assertEquals(PanelGestures.NONE, PanelGestureRuntime.waveAction(off, proximityReady = true))
        off.migrateWaveSwitch()
        assertEquals("{\"wave\":\"none\"}", off.own())
        off.override("{}")
        assertEquals("reset follows All panels", PanelGestures.WAKE, PanelGestureRuntime.waveAction(off, proximityReady = true))
        val chosen = config(wakeOnWave = true).override("{\"wave\":\"event\"}").also { it.migrateWaveSwitch() }
        assertEquals("{\"wave\":\"event\"}", chosen.own())
    }

    @Test fun aPanelsOwnChoicesAreValidatedAndStoredInTheContractsOrder() {
        val spec = requireNotNull(SettingsRegistry.spec(PanelGestures.OVERRIDES_KEY))
        assertEquals("{}", spec.default)
        assertEquals(
            Validation.Ok("{\"edge_top\":\"back\",\"wave\":\"none\"}"),
            spec.validate("{\"wave\":\"none\",\"edge_top\":\"back\"}"),
        )
        listOf(
            "[]", "not json", "{\"three_up\":\"back\"}", "{\"two_up\":\"launch_rockets\"}",
            "{\"two_up\":7}", "{\"two_up\":\"script:light.porch\"}",
        ).forEach { raw -> assertTrue(raw, spec.validate(raw) is Validation.Bad) }
    }

    private companion object {
        const val OWNER = 9_001L
        const val W = 800
        const val H = 600
        const val EDGE = 48
        val METRICS = PanelGestureRecognizer.Metrics(
            edgeBandPx = 48f, edgeTravelPx = 40f, cornerPx = 96f, touchSlopPx = 16f, twoFingerTravelPx = 40f,
            secondPointerMs = 300, doubleTapMs = 300, tapMs = 500, holdMs = PanelGestureRecognizer.CORNER_HOLD_MS,
        )

        fun one(action: Int, x: Float, y: Float, t: Long) = PanelTouch(action, t, floatArrayOf(x), floatArrayOf(y))
        fun down(x: Float, y: Float, t: Long) = one(MotionEvent.ACTION_DOWN, x, y, t)
        fun move(x: Float, y: Float, t: Long) = one(MotionEvent.ACTION_MOVE, x, y, t)
        fun up(x: Float, y: Float, t: Long) = one(MotionEvent.ACTION_UP, x, y, t)
        fun two(action: Int, x0: Float, y0: Float, x1: Float, y1: Float, t: Long) =
            PanelTouch(action, t, floatArrayOf(x0, x1), floatArrayOf(y0, y1))
        fun pointerDown(x0: Float, y0: Float, x1: Float, y1: Float, t: Long) = two(MotionEvent.ACTION_POINTER_DOWN, x0, y0, x1, y1, t)
        fun move2(x0: Float, y0: Float, x1: Float, y1: Float, t: Long) = two(MotionEvent.ACTION_MOVE, x0, y0, x1, y1, t)
        fun pointerUp(x0: Float, y0: Float, x1: Float, y1: Float, t: Long) = two(MotionEvent.ACTION_POINTER_UP, x0, y0, x1, y1, t)

        fun edgeSwipe(fromX: Float, toX: Float) = listOf(
            down(fromX, 300f, 0), move((fromX + toX) / 2, 300f, 30), move(toX, 300f, 60), up(toX, 300f, 90),
        )

        /** Two fingers 100px apart, both moving by ([dx], [dy]) in two steps. */
        fun twoFingerSwipe(dx: Float = 0f, dy: Float = 0f, start: Long = 0) = listOf(
            down(300f, 300f, start), pointerDown(300f, 300f, 400f, 300f, start + 20),
            move2(300f + dx / 2, 300f + dy / 2, 400f + dx / 2, 300f + dy / 2, start + 60),
            move2(300f + dx, 300f + dy, 400f + dx, 300f + dy, start + 100),
        )

        /** Two fingers down and up in place, 120 ms in all. */
        fun twoFingerTap(start: Long) = listOf(
            down(300f, 300f, start), pointerDown(300f, 300f, 400f, 302f, start + 20),
            pointerUp(301f, 300f, 400f, 302f, start + 100), up(301f, 300f, start + 120),
        )
    }
}
