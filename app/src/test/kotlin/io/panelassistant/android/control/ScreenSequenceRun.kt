package io.panelassistant.android.control

import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.reportedBacklightDrift
import io.panelassistant.android.state.SyncGate

/**
 * Runs one [SequenceCase] against the real [ScreenController] and asks [rules] after every step.
 *
 * Each step enters the controller the way the app does: a command through [ScreenCommandPolicy], a touch through the
 * armed window, an outside brightness through the setting observer's two branches, and the regular passes in the
 * service's order and at its pace. The run uses one thread and a simulated clock, so it repeats exactly.
 */
internal class ScreenSequenceRun(
    private val case: SequenceCase,
    private val rules: ScreenSequenceRules,
    /** Receives one line for each step; for reading a failure, off in ordinary runs. */
    private val trace: ((String) -> Unit)? = null,
) {
    private val panel = SimulatedPanel(case.traits)
    private lateinit var app: SimulatedPanel.AppProcess
    private lateinit var screen: ScreenController

    // What the state core remembers between its passes.
    private var lastLevel = -1
    private var previousPassLevel = -1
    private var backlightBaseline = -1
    private var reportedOn: Boolean? = null
    private var reportedLevel: Int? = null

    // What Auto-sleep remembers: the off it may undo.
    private var automaticOff: AutomaticOffEpoch? = null

    private var nextVendorCheck = 0L
    private var nextDarkCheck = 0L
    private var nextStatePass = 0L
    private var nextBaselineCapture = Long.MAX_VALUE
    private var adoptionTriesLeft = 0
    private var nextAdoption = Long.MAX_VALUE

    private fun seen() = panel.seen(reportedOn, reportedLevel)

    fun run(): Failure? = try { play() } finally { panel.letGo() }

    private fun play(): Failure? {
        startApp()
        follow()
        panel.takeHappened()
        val first = seen()
        trace?.invoke("start ${brief(first)}")
        rules.begin(case.traits, first)
        case.steps.forEachIndexed { index, step ->
            take(Phase.STEPS, step)?.let { return Failure(Phase.STEPS, index, it) }
        }
        panel.forgetScheduled()
        repairAll()
        for ((phase, steps) in QUESTIONS) {
            steps.forEach { step -> take(phase, step)?.let { return Failure(phase, case.steps.size, it) } }
            rules.phaseEnded(phase, seen())?.let { return Failure(phase, case.steps.size, it) }
        }
        return null
    }

    private fun repairAll() {
        panel.conditions = case.traits.allWorking().copy(stayOnMask = panel.conditions.stayOnMask, pin = panel.conditions.pin)
    }

    private fun take(phase: Phase, step: Step): Broken? {
        val before = seen()
        val throughBefore = panel.touchesThroughDark
        val accepted = whileAlive { perform(step) }
        follow()
        val after = seen()
        val result = StepResult(accepted, panel.takeHappened(), panel.touchesThroughDark - throughBefore)
        trace?.invoke("$phase $step -> $accepted ${brief(after)}" + if (result.during.isEmpty()) "" else " during=${result.during}")
        return rules.check(phase, step, before, after, result)
    }

    private fun brief(s: Seen) =
        "[${if (s.lit) "lit ${s.level}" else "dark"} setting=${s.setting} awake=${s.androidAwake} touch=${s.touch} " +
            "timeout=${s.screenTimeoutMs} stayOn=${s.stayOnMask} dashboard=${if (s.dashboardRuns) "runs" else "frozen"} " +
            "reported=${s.reportedOn}/${s.reportedLevel} t=${panel.nowMs}ms]"

    /** Runs [act] in the living process. Null when the process died first; a new one is then started. */
    private inline fun <T> whileAlive(act: () -> T): T? {
        val result = try { act() } catch (_: ProcessDied) { null }
        if (panel.app != null) return result
        panel.advance(RESTART_MS)
        startApp()
        return null
    }

    /** The work a step sets off on other threads, once the step itself has finished. */
    private fun follow() {
        repeat(MAX_FOLLOW_UPS) {
            whileAlive {
                val waiting = app.waiting.removeFirstOrNull()
                when {
                    waiting != null -> waiting()
                    panel.screenOnAnnounced -> { panel.screenOnAnnounced = false; screenOnAnnounced() }
                    panel.outsideSettings.isNotEmpty() -> outsideSetting(panel.outsideSettings.removeFirst())
                    panel.touchNoticed -> { panel.touchNoticed = false; undoAutomaticOff() }
                    else -> return
                }
            }
        }
        error("the panel never came to rest")
    }

    // --- the app's life ---

    private fun startApp() {
        // A process killed again while it starts is started again; the panel drops a scheduled kill once it lands.
        while (panel.app == null) {
            app = panel.startApp()
            lastLevel = -1; previousPassLevel = -1; backlightBaseline = -1
            automaticOff = null
            try {
                screen = ScreenController(
                    app.backlight, app.power, app.root, app.helper, app.wakeTap, case.traits.route, app::nap, app.saved,
                    vendor = app.vendor, accessibility = app.accessibility, elapsedRealtimeMs = { panel.nowMs },
                )
                screen.onWakeByTap = { publishOn() }
                panel.offGeneration = screen::currentOffGeneration
                val now = panel.nowMs
                nextVendorCheck = now + FIRST_CHECK_MS
                nextDarkCheck = now + FIRST_CHECK_MS
                nextStatePass = now + STATE_PASS_MS
                nextBaselineCapture = Long.MAX_VALUE
                adoptionTriesLeft = ADOPTION_RETRIES
                reportScreen()
                adopt()
                vendorAnswersAgain()
            } catch (_: ProcessDied) {
                // Started again by the loop.
            }
        }
    }

    /** Taking over a dark screen the previous process left on purpose, tried again twice as the app does. */
    private fun adopt() {
        nextAdoption = Long.MAX_VALUE
        if (automaticOff != null) return
        automaticOff = screen.adoptInheritedDark(automatic = case.traits.autoSleepOn) { publishOn() }
        if (screen.isIntendedOff()) publishState()
        else if (adoptionTriesLeft > 0 && screen.looksDark()) {
            adoptionTriesLeft--
            nextAdoption = panel.nowMs + ADOPTION_RETRY_MS
        }
    }

    /** The app looks for the vendor's service at its own start and whenever Android's screen comes on. */
    private fun vendorAnswersAgain() {
        if (panel.conditions.vendor != Vendor.GONE) app.vendor.holdBrightness { screen.restoreLevelOverVendor() }
    }

    private fun screenOnAnnounced() {
        vendorAnswersAgain()
        if (screen.reconcilePhysicalWake()) publishOn()
    }

    private fun outsideSetting(written: SimulatedPanel.OutsideSetting) {
        if (panel.setting != written.level) return // Something newer replaced it before the app looked.
        written.offGeneration?.let { screen.noteBrightnessWhileOff(it, written.level) }
    }

    // --- steps ---

    /** Null for a step that reports nothing; otherwise whether the command was reported as done. */
    private fun perform(step: Step): Boolean? {
        when (step) {
            Step.Off -> return (screen.sleep() == SleepOutcome.APPLIED).also { publishOff() }
            Step.On -> return turnOn(CommandValue.Light(on = true))
            is Step.OnAt -> return turnOn(CommandValue.Light(on = true, brightness = step.level))
            is Step.Slider -> if (panel.lit && panel.touchDoes() == TouchDoes.REACHES_DASHBOARD) {
                panel.happen(Happening.Touch)
                app.trySetBrightness(step.level)
                publishOn()
            }
            is Step.AutoLevel -> screen.actuateBrightnessIfOn { app.backlight.setBrightness(step.level) }
            Step.AutoOff -> if (!screen.isIntendedOff()) {
                val slept = screen.sleepAutomatically()
                automaticOff = slept ?: screen.automaticRecoveryEpoch()
                if (slept != null) publishState()
                return slept != null
            }
            Step.AutoOn -> undoAutomaticOff()
            Step.Approach -> screen.currentOffGeneration()?.let {
                if (screen.wakeIfStillDark(it) == WakeOutcome.WOKEN) publishOn()
            }
            Step.StatePass -> statePass()
            Step.DarkCheck -> darkCheck()
            Step.VendorCheck -> screen.holdAgainstVendor()
            is Step.Wait -> letPass(step.seconds * 1_000L)
            is Step.Happens -> panel.happen(step.what)
            is Step.Later -> panel.scheduleAtCall(step.afterCalls, step.what)
        }
        return null
    }

    private fun turnOn(light: CommandValue.Light): Boolean {
        val command = ScreenCommandPolicy.parse(light)
        return ScreenCommandPolicy.executeOn(
            command,
            ensureOn = { screen.ensureOn(command.brightness) },
            setBrightness = { level -> screen.applyExplicitBrightness(level, app::trySetBrightness) },
            commandedLevel = app.backlight::getCommanded,
            noteLevel = if (command.brightness != null) screen::noteLevel else screen::noteObservedLevel,
            publish = ::publishLevel,
        )
    }

    /** Auto-sleep takes a touch as presence and undoes its own off, a refused one included. */
    private fun undoAutomaticOff() {
        val epoch = automaticOff ?: return
        if (!screen.isIntendedOff()) { automaticOff = null; return }
        val outcome = screen.wakeAutomaticallyIfOwned(epoch)
        if (outcome != WakeOutcome.ACTUATION_FAILED) automaticOff = null
        if (outcome == WakeOutcome.WOKEN) publishState()
    }

    /** Lets time pass with the app's regular passes running in it. */
    private fun letPass(ms: Long) {
        val until = panel.nowMs + ms
        val process = app
        while (true) {
            val next = minOf(nextVendorCheck, nextDarkCheck, nextStatePass, nextAdoption, nextBaselineCapture)
            if (next > until) break
            if (next > panel.nowMs) panel.advance(next - panel.nowMs)
            when {
                nextAdoption <= panel.nowMs -> adopt()
                nextBaselineCapture <= panel.nowMs -> { nextBaselineCapture = Long.MAX_VALUE; captureSettledBaseline() }
                nextVendorCheck <= panel.nowMs -> { nextVendorCheck = panel.nowMs + VENDOR_CHECK_MS; screen.holdAgainstVendor() }
                nextDarkCheck <= panel.nowMs -> { nextDarkCheck = panel.nowMs + DARK_CHECK_MS; darkCheck() }
                else -> { nextStatePass = panel.nowMs + STATE_PASS_MS; statePass() }
            }
            follow()
            if (app !== process) return
        }
        if (until > panel.nowMs) panel.advance(until - panel.nowMs)
    }

    private fun darkCheck() { if (screen.recoverUnexpectedDark()) publishOn() }

    // --- what Home Assistant is told: the screen part of the state core ---

    private fun statePass() {
        app.backlight.invalidateCache()
        screen.maintainBrightnessZeroOff()
        val off = screen.currentOffGeneration()
        val dark = screen.observedDark()
        if (dark == true) screen.noteObservedDark(off)
        val becameOff = dark == true && lastLevel >= 0
        if (becameOff) publishOff()
        else if (dark == false && (lastLevel < 0 || screen.isIntendedOff())) {
            val reconciled = !screen.isIntendedOff() || screen.reconcileObservedLit(off)
            if (reconciled && (lastLevel < 0 || !screen.isIntendedOff())) publishOn()
        }
        if (dark == false && !screen.isConfirmedDark()) screen.ensureDashboardAwake()
        if (!becameOff && (!screen.isIntendedOff() || (!screen.isConfirmedDark() && dark == false)) && lastLevel >= 0) {
            val level = app.backlight.getCommanded()
            if (SyncGate.settled(level, previousPassLevel, lastLevel, LEVEL_DEADBAND, SETTLE_BAND)) publishLevel(level.coerceAtLeast(1))
            previousPassLevel = level
            if (level > 0 && kotlin.math.abs(level - lastLevel) <= LEVEL_DEADBAND) {
                val remaining = app.backlight.settleRemainingMs()
                if (remaining > 0L) {
                    if (backlightBaseline < 0) nextBaselineCapture = panel.nowMs + remaining
                } else {
                    val backlight = app.backlight.getBrightness()
                    if (backlightBaseline < 0) backlightBaseline = backlight
                    else if (kotlin.math.abs(backlight - backlightBaseline) > BACKLIGHT_DRIFT) {
                        publishLevel(reportedBacklightDrift(curved = false, lastLevel, backlight, backlightBaseline))
                        backlightBaseline = backlight
                    }
                }
            }
        }
        reportScreen()
    }

    private fun captureSettledBaseline() {
        val remaining = app.backlight.settleRemainingMs()
        if (remaining > 0L) {
            nextBaselineCapture = panel.nowMs + remaining
            return
        }
        val expectedLast = lastLevel
        if (backlightBaseline >= 0 || expectedLast < 0) return
        if (screen.isIntendedOff() && screen.isConfirmedDark()) return
        val level = app.backlight.getCommanded()
        if (level <= 0 || kotlin.math.abs(level - expectedLast) > LEVEL_DEADBAND) return
        app.backlight.invalidateCache()
        if (screen.observedDark() != false) return
        val backlight = app.backlight.getBrightness()
        if (backlight >= 0 && backlightBaseline < 0 && lastLevel == expectedLast && app.backlight.settleRemainingMs() == 0L) {
            backlightBaseline = backlight
        }
    }

    private fun publishOff() { nextBaselineCapture = Long.MAX_VALUE; lastLevel = -1; backlightBaseline = -1; reportScreen() }

    private fun publishOn() = publishLevel(app.backlight.getCommanded().coerceAtLeast(1))

    private fun publishLevel(level: Int) {
        val changed = level != lastLevel
        if (changed) backlightBaseline = -1
        lastLevel = level
        reportScreen()
        if (changed) {
            val remaining = app.backlight.settleRemainingMs()
            if (remaining > 0L) nextBaselineCapture = panel.nowMs + remaining
        }
    }

    private fun publishState() = if (screen.isIntendedOff()) publishOff() else publishOn()

    private fun reportScreen() {
        when (screen.observedDark() ?: if (screen.isConfirmedDark()) true else null) {
            true -> { lastLevel = -1; backlightBaseline = -1; reportedOn = false; reportedLevel = null }
            false -> {
                if (lastLevel < 0) lastLevel = app.backlight.getCommanded().coerceAtLeast(1)
                reportedOn = true
                reportedLevel = lastLevel
            }
            null -> Unit // Home Assistant keeps what it was last told.
        }
    }

    companion object {
        const val ORDERED_LEVEL = 90
        /** Longer than a vendor check together with the vendor's own late write. */
        private const val SETTLE_S = 8
        private const val VENDOR_CHECK_MS = 5_000L
        private const val DARK_CHECK_MS = 60_000L
        private const val STATE_PASS_MS = 60_000L
        private const val FIRST_CHECK_MS = 15_000L
        private const val ADOPTION_RETRIES = 2
        private const val ADOPTION_RETRY_MS = 4_000L
        private const val RESTART_MS = 2_000L
        private const val LEVEL_DEADBAND = 3
        private const val SETTLE_BAND = 6
        private const val BACKLIGHT_DRIFT = 2
        private const val MAX_FOLLOW_UPS = 50

        /** What every run is asked once its own steps are over. */
        private val QUESTIONS: List<Pair<Phase, List<Step>>> = listOf(
            Phase.SETTLED to List(3) { Step.Wait(60) },
            Phase.TOUCHED to listOf(Step.Happens(Happening.Touch), Step.Wait(SETTLE_S)),
            Phase.ORDERED_ON to listOf(Step.OnAt(ORDERED_LEVEL), Step.Wait(SETTLE_S)),
            Phase.ORDERED_OFF to listOf(Step.Off, Step.Wait(SETTLE_S), Step.StatePass),
            Phase.TOUCHED_AGAIN to listOf(Step.Happens(Happening.Touch), Step.Wait(SETTLE_S)),
        )
    }
}
