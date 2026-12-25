package io.panelassistant.android.control

import android.content.Context
import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.util.Cached
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ln1p

/** One complete, replayable run: the same case always gives the same result. */
internal data class BrightnessCase(val traits: BrightnessTraits, val steps: List<BrightnessStep>) {
    override fun toString(): String = "$traits\n" + steps.joinToString("\n") { "  $it" }
}

internal data class BrightnessFailure(val step: BrightnessStep, val broken: BrokenBrightness)

/**
 * Runs one [BrightnessCase] against the real automatic brightness, brightness, screen and setting-observer classes
 * on a [SimulatedPanel], and asks [AutoBrightnessModel] after every step.
 *
 * Each step enters the app where the service would enter it. Everything runs on one thread on a simulated clock, so
 * a run repeats exactly. Work the app puts off, however briefly, waits for the next step that lets time pass; steps
 * with no time between them therefore reach the gap between a decision and its write.
 *
 * The panel's stored week of light is fixed for a run: what a run itself measures is not learned from.
 */
internal class AutoBrightnessSequenceRun(
    private val case: BrightnessCase,
    private val known: Set<KnownBrightnessFault> = KnownBrightnessFault.entries.toSet(),
    /** Receives one line for each step; for reading a failure, off in ordinary runs. */
    private val trace: ((String) -> Unit)? = null,
    /** Receives what the owner sees after each step. */
    private val watch: ((BrightnessSeen) -> Unit)? = null,
) {
    private val panel = SimulatedPanel(
        PanelTraits(route = if (case.traits.offIsLevelZero) ScreenOff.BRIGHTNESS_ZERO else ScreenOff.SU_BLPOWER),
    )
    private val saved = fakePreferences(mapOf(
        "auto_brightness" to true, SettingsRegistry.RESPONSE_PERCENT_KEY to case.traits.sensitivity,
    )).instance
    private val config = Config(saved)
    private val storedChoice = object : ManualBrightnessPreferenceStore {
        private var record: ManualBrightnessPreferenceRecord? = null
        override fun load() = record
        override fun save(record: ManualBrightnessPreferenceRecord) { this.record = record }
        override fun clear() { record = null }
    }

    // The room and what surrounds the panel.
    private var lux = AutoBrightnessModel.START_LUX
    private var panelReports = true
    private var homeAssistantLive = false
    private var place: Int? = null
    private var clockMovedMs = 0L
    private var permission = true

    // The living app process.
    private lateinit var app: SimulatedPanel.AppProcess
    private lateinit var brightness: BrightnessController
    private lateinit var screen: ScreenController
    private lateinit var automatic: AutoBrightnessController
    private lateinit var observer: BrightnessSettingObserver
    private lateinit var work: LaterWork
    private var nextPass = 0L
    /** When Android last accepted each value the app wrote. */
    private val accepted = HashMap<Int, Long>()

    // What the step in progress has done.
    private var stepStart = 0L
    private var inAutomaticLevel = false
    private val ownLevels = mutableListOf<OwnLevel>()
    private var offArmed = false
    private var offLanded = false
    private var darkAtMs: Long? = null
    /** When the app last read the backlight for a reason of its own. */
    private var lookedMs = 0L

    private fun elapsed() = BOOTED_MS + panel.nowMs
    private fun wallClock() = STARTED_WALL_MS + panel.nowMs + clockMovedMs

    /** The first broken rule, or null. */
    fun run(): BrightnessFailure? = try { play() } finally { panel.letGo() }

    private fun play(): BrightnessFailure? {
        set(case.traits.startLevel)
        startApp()
        val model = AutoBrightnessModel(case.traits, seen(), known)
        trace?.invoke("start ${seen()}")
        for (step in case.steps) {
            stepStart = panel.nowMs
            ownLevels.clear()
            offLanded = false
            darkAtMs = null
            val looked = (panel.nowMs - lookedMs) / 1000
            perform(step)
            look()
            val result = BrightnessResult(
                seen(), ownLevels.toList(), (panel.nowMs - stepStart) / 1000, offLanded, darkAtMs?.let { (it - stepStart) / 1000 }, looked,
            )
            trace?.invoke("$step -> ${brief(result)}")
            watch?.invoke(result.seen)
            model.check(step, result)?.let { return BrightnessFailure(step, it) }
        }
        return null
    }

    /** The level after the last step, for comparing two runs. */
    fun finalLevel(): Int { run()?.let { error("$it") }; return panel.setting }

    private fun look() { if (darkAtMs == null && !panel.lit) darkAtMs = panel.nowMs }

    private fun brief(result: BrightnessResult) = with(result.seen) {
        "[${if (lit) "lit" else "dark"} $level, limits $minimum to $maximum, ${if (automaticOn) "automatic" else "by hand only"}" +
            (if (handChosen) ", chosen by hand" else "") + "] t=${panel.nowMs / 1000}s" +
            (if (result.ownLevels.isEmpty()) "" else " wrote " + result.ownLevels.let { if (it.size > 6) it.take(3) + "..." + it.takeLast(2) else it })
    }

    private fun seen() = BrightnessSeen(
        lit = panel.lit,
        level = panel.setting,
        automaticOn = config.autoBrightness,
        minimum = config.autoBrightnessMinimumPercent,
        maximum = config.autoBrightnessMaximumPercent,
        handChosen = automatic.status().manualPreference.active,
    )

    // --- the app's life ---

    private fun startApp() {
        app = panel.startApp()
        work = LaterWork { panel.nowMs }
        val history = LaterWork { panel.nowMs }
        brightness = BrightnessController(CONTEXT, backlightHelper, BacklightScale.IDENTITY, brightnessSetting)
        // The app reads the backlight from the machine it runs on and remembers it for a few seconds of real time. Here
        // it reads the simulated panel, and remembers for as long on the simulated clock.
        val reading = BrightnessController::class.java.getDeclaredField("effective").apply { isAccessible = true }
        val kept = Cached::class.java.getDeclaredField("ttlMs").apply { isAccessible = true }.getLong(reading.get(brightness))
        reading.set(brightness, Cached(kept, { panel.nowMs }) { panel.level })
        screen = ScreenController(
            brightness, app.power, app.root, app.helper, app.wakeTap, panel.traits.route, app::nap, app.saved,
            vendor = app.vendor, accessibility = app.accessibility,
        )
        automatic = AutoBrightnessController(
            CONTEXT, brightness, config,
            actuationGate = ::automaticLevel,
            wallClockMs = ::wallClock,
            elapsedRealtimeMs = ::elapsed,
            history = AmbientHistoryRuntime(
                CONTEXT, ::wallClock, executor = history,
                readRows = { context, source, from, to -> if (case.traits.knowsRoom) storedWeek(context, source, from, to) else emptyList() },
                deleteRows = { _, _ -> },
            ),
            preference = ManualBrightnessAuthority(
                storedChoice, ::wallClock, ::elapsed, bootCount = { 1 }, visibleFloor = brightness.minVisibleLevel,
            ),
            canWriteBrightness = { permission },
        )
        // The app builds its own timer; without this one a run would last as long as the hours it covers.
        val timer = AutoBrightnessController::class.java.getDeclaredField("scheduler").apply { isAccessible = true }
        (timer.get(automatic) as ScheduledThreadPoolExecutor).shutdownNow()
        timer.set(automatic, work)
        historyWork = history

        observer = BrightnessSettingObserver(
            handler = null,
            initialLevel = brightness.getCommanded(),
            readSetting = { panel.setting },
            levelFromSetting = brightness::levelFromSetting,
            consumeOwnedWrite = { setting ->
                // Outside a device Android's clock stands still, so accepted writes never age by themselves: a
                // reading past the window forgets them, as the seconds in between would have.
                val recent = accepted[setting]?.let { panel.nowMs - it <= OWN_WRITE_MS } == true
                brightness.consumeOwnedSettingChange(setting, nowMs = if (recent) 0 else OWN_WRITE_MS + 1)
            },
            observedDark = screen::observedDark,
            noteExternal = { level, prior -> automatic.noteExternalBrightness(level, BrightnessPreferenceOrigin.ANDROID_SYSTEM, prior) },
            background = { it() },
            captureOffGeneration = screen::currentOffGeneration,
            handleWhileOff = screen::noteBrightnessWhileOff,
        )
        screen.onWakeCompleted = { work.execute { automatic.reapplyLatest() } }
        nextPass = panel.nowMs + PASS_MS

        refreshInputs()
        automatic.activate()
        screen.adoptInheritedDark(automatic = false)
        if (panelReports) automatic.submitPanelLux(lux.toDouble())
        // Nobody can act on the panel before the app has looked at its own settings once.
        pass(0)
    }

    private lateinit var historyWork: LaterWork

    private fun automaticLevel(write: () -> Unit): Boolean {
        if (offArmed) {
            offArmed = false
            offLanded = true
            screen.sleep()
            lookedMs = panel.nowMs
        }
        inAutomaticLevel = true
        return try { screen.actuateBrightnessIfOn(write) } finally { inAutomaticLevel = false }
    }

    /** Android's brightness setting as the app reaches it; Android announces a change before the write returns. */
    private val brightnessSetting = object : BrightnessSetting {
        override fun read(): Int = panel.setting
        override fun write(value: Int): Boolean {
            val before = panel.setting
            if (!permission) throw SecurityException("the permission to change settings is gone")
            val stored = panel.conditions.settingsWritable
            if (stored) set(value)
            if (inAutomaticLevel) ownLevels += OwnLevel((panel.nowMs - stepStart) / 1000, value, stored)
            if (stored) {
                accepted[value] = panel.nowMs
                if (value != before) observer.onChange(false)
            }
            return stored
        }
    }

    /** The root helper reads and moves the backlight itself. A step that refuses the app's writes refuses these too. */
    private val backlightHelper = object : Daemon {
        override fun available() = true
        override fun send(cmd: String): String? = when {
            cmd == "BLREAD" -> "${panel.level} 255"
            !cmd.startsWith("BLSET ") || !permission || !panel.conditions.settingsWritable -> null
            else -> "OK".also { panel.happen(Happening.BacklightWritten(cmd.removePrefix("BLSET ").toInt())) }
        }
        override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.NotSubmitted
        override fun sendBytes(cmd: String): ByteArray? = null
    }

    /** Changes Android's setting, whoever asked. The run announces the change itself. */
    private fun set(level: Int) {
        panel.happen(Happening.OtherAppBrightness(level))
        panel.outsideSettings.clear()
    }

    // --- steps ---

    private fun perform(step: BrightnessStep) {
        when (step) {
            is BrightnessStep.Light -> light(step.lux)
            is BrightnessStep.LightDrifts -> {
                val from = ln1p(lux.toDouble())
                val to = ln1p(step.lux.toDouble())
                val parts = step.minutes * DRIFT_PARTS_PER_MINUTE
                for (part in 1..parts) {
                    pass(60_000L / DRIFT_PARTS_PER_MINUTE)
                    light(if (part == parts) step.lux else Math.expm1(from + (to - from) * part / parts).toInt())
                }
            }
            is BrightnessStep.Flash -> {
                val usual = lux
                light(step.lux)
                pass(step.seconds * 1000L)
                light(usual)
            }
            is BrightnessStep.PanelSensor -> { panelReports = step.reports; light(lux) }
            is BrightnessStep.ChooseSensor -> {
                config.setAutoBrightnessHaEntity(if (step.homeAssistant) "sensor.room_light" else "")
                refreshInputs()
                automatic.reapplyLatest()
            }
            is BrightnessStep.HomeAssistantSensor -> {
                homeAssistantLive = step.live
                if (step.live) light(lux) else if (subscribed()) automatic.setHaSourceAvailable(false)
            }
            is BrightnessStep.HomeIs -> { place = step.place; if (config.autoBrightness) statePlace() }
            is BrightnessStep.Slider -> if (panel.lit) slide(step)
            is BrightnessStep.HomeAssistantSets -> turnOn(step.level)
            is BrightnessStep.OtherApp -> outside(step.level)
            is BrightnessStep.OtherAppFades -> stairs(panel.setting, step.level).forEach(::outside)
            is BrightnessStep.Firmware -> if (panel.lit) panel.happen(Happening.BacklightWritten(step.level))
            is BrightnessStep.WritesAccepted -> panel.happen(Happening.SettingsWritable(step.yes))
            is BrightnessStep.Permission -> permission = step.held
            BrightnessStep.ScreenOff -> { screen.sleep(); lookedMs = panel.nowMs }
            BrightnessStep.ScreenOn -> turnOn(null)
            BrightnessStep.OffDuringNextLevel -> offArmed = true
            is BrightnessStep.Automatic -> {
                config.setAutoBrightness(step.on)
                automatic.reapplyLatest()
                refreshInputs()
                pass(0)
            }
            is BrightnessStep.Minimum -> save("auto_brightness_minimum_percent" to step.percent)
            is BrightnessStep.Maximum -> save("auto_brightness_maximum_percent" to step.percent)
            is BrightnessStep.Limits -> {
                val both = listOf("auto_brightness_minimum_percent" to step.minimum, "auto_brightness_maximum_percent" to step.maximum)
                (if (step.minimumFirst) both else both.reversed()).forEach { save(it) }
            }
            BrightnessStep.ResumeFullAutomatic -> automatic.resumeFullAuto()
            is BrightnessStep.Wait -> pass(step.seconds * 1000L)
            BrightnessStep.Restart -> {
                panel.happen(Happening.AppKilled)
                offArmed = false
                place = null
                startApp()
            }
            is BrightnessStep.ClockMoves -> clockMovedMs += step.minutes * 60_000L
        }
    }

    private fun subscribed() = config.autoBrightness && config.autoBrightnessHaEntity.isNotEmpty()

    private fun light(now: Int) {
        lux = now
        if (panelReports) automatic.submitPanelLux(now.toDouble())
        if (homeAssistantLive && subscribed()) {
            automatic.setHaSourceAvailable(true)
            automatic.submitHaLux(now.toDouble())
        }
    }

    /** The service binds the chosen sensor and states the home again whenever one of these settings changes. */
    private fun refreshInputs() {
        automatic.setHaSourceAvailable(false)
        if (config.autoBrightness) statePlace()
        automatic.reapplyLatest()
        if (homeAssistantLive && subscribed()) light(lux)
    }

    private fun statePlace() {
        when (place) {
            null -> Unit
            0 -> automatic.updateSite(51.5, -0.1, "Europe/London")
            else -> automatic.updateSite(40.7, -74.0, "America/New_York")
        }
    }

    /** The settings page saves a limit only if the pair it would leave is valid. */
    private fun save(limit: Pair<String, Int>) {
        val (key, percent) = limit
        val spec = requireNotNull(SettingsRegistry.spec(key))
        if (SettingValue.validate(spec, percent.toString()) !is Validation.Ok) return
        val error = SettingsRegistry.automaticBrightnessBoundsError(
            mapOf(key to percent.toString()), config.autoBrightnessMinimumPercent, config.autoBrightnessMaximumPercent,
        )
        if (error != null) return
        if (key == "auto_brightness_minimum_percent") config.setAutoBrightnessMinimumPercent(percent)
        else config.setAutoBrightnessMaximumPercent(percent)
        automatic.reapplyLatest()
    }

    private fun slide(step: BrightnessStep.Slider) {
        if (step.landsOn != null && step.durationMs > 0L) {
            val frames = (step.durationMs / FRAME_MS).toInt().coerceAtLeast(1)
            for (i in 0..frames) {
                val level = step.landsOn + ((step.level - step.landsOn) * i) / frames
                automatic.noteExternalBrightness(level, BrightnessPreferenceOrigin.PANEL_CONTROLS)
                brightness.setBrightness(level)
                if (i < frames) pass(FRAME_MS)
            }
            return
        }
        val levels = if (step.landsOn == null) listOf(step.level) else listOf(step.landsOn) + stairs(step.landsOn, step.level)
        for (level in levels) {
            automatic.noteExternalBrightness(level, BrightnessPreferenceOrigin.PANEL_CONTROLS)
            brightness.setBrightness(level)
        }
    }

    private fun turnOn(level: Int?) {
        val command = ScreenCommandPolicy.parse(CommandValue.Light(on = true, brightness = level), brightness.minVisibleLevel)
        command.brightness?.let { automatic.noteExternalBrightness(it, BrightnessPreferenceOrigin.HOME_ASSISTANT) }
        ScreenCommandPolicy.executeOn(
            command,
            ensureOn = { screen.ensureOn(command.brightness) },
            setBrightness = { screen.applyExplicitBrightness(it, brightness::trySetBrightness) },
            commandedLevel = brightness::getCommanded,
            noteLevel = if (command.brightness != null) screen::noteLevel else screen::noteObservedLevel,
            publish = {},
        )
    }

    private fun outside(level: Int) {
        val before = panel.setting
        set(level)
        // Android announces only a value that changed.
        if (level != before) observer.onChange(false)
    }

    /** From just after [from] to [to] in steps too small to notice one at a time. */
    private fun stairs(from: Int, to: Int): List<Int> =
        (if (to >= from) from..to step SMALL_STEP else from downTo to step SMALL_STEP).drop(1).let { if (it.lastOrNull() == to) it else it + to }

    // --- time ---

    private fun pass(ms: Long) {
        val until = panel.nowMs + ms
        while (true) {
            val next = minOf(work.next(), historyWork.next(), nextPass)
            if (next > until) break
            if (next > panel.nowMs) panel.advance(next - panel.nowMs)
            when (next) {
                historyWork.next() -> historyWork.runOne()
                work.next() -> work.runOne()
                else -> { nextPass = panel.nowMs + PASS_MS; regularPass() }
            }
            look()
        }
        if (until > panel.nowMs) panel.advance(until - panel.nowMs)
    }

    /** The screen part of the service's regular pass over the panel's state, and the check for an unexplained dark. */
    private fun regularPass() {
        lookedMs = panel.nowMs
        screen.maintainBrightnessZeroOff()
        val off = screen.currentOffGeneration()
        when (screen.observedDark()) {
            true -> screen.noteObservedDark(off)
            false -> if (screen.isIntendedOff()) screen.reconcileObservedLit(off)
            null -> Unit
        }
        screen.recoverUnexpectedDark()
    }

    /** Queued work on the simulated clock, run in the order it falls due. */
    private class LaterWork(private val now: () -> Long) : ScheduledThreadPoolExecutor(1) {
        private inner class Task(val at: Long, work: Runnable) : FutureTask<Unit>(work, Unit), ScheduledFuture<Unit> {
            override fun getDelay(unit: TimeUnit): Long = unit.convert(at - now(), TimeUnit.MILLISECONDS)
            override fun compareTo(other: Delayed): Int = getDelay(TimeUnit.MILLISECONDS).compareTo(other.getDelay(TimeUnit.MILLISECONDS))
        }
        private val tasks = ArrayList<Task>()
        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            Task(now() + unit.toMillis(delay), command).also { tasks += it }
        override fun execute(command: Runnable) { schedule(command, 0, TimeUnit.MILLISECONDS) }
        fun next(): Long { tasks.removeAll { it.isDone }; return tasks.minOfOrNull { it.at } ?: Long.MAX_VALUE }
        /** Runs the task due first and surfaces what it throws. */
        fun runOne() { tasks.minByOrNull { it.at }!!.let { tasks.remove(it); it.run(); it.get() } }
    }

    private companion object {
        const val BOOTED_MS = 3_600_000L
        /** A Wednesday, 10:00 in London. */
        const val STARTED_WALL_MS = 1_699_437_600_000L
        const val PASS_MS = 60_000L
        const val OWN_WRITE_MS = 3_000L
        const val DRIFT_PARTS_PER_MINUTE = 4
        const val SMALL_STEP = 2
        const val FRAME_MS = 16L
        private const val STORED_MINUTES = 10L

        val CONTEXT: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }

        /** A week of the same day: dark at night, a few hundred lux at noon. */
        fun storedWeek(context: String, source: String, from: Long, to: Long): List<AmbientHistoryMinute> {
            val last = minOf(to, STARTED_WALL_MS / 60_000L)
            return (from..last).filter { it % STORED_MINUTES == 0L }.map { minute ->
                val hour = (minute % 1440) / 60.0
                val lux = 1.0 + 400.0 * maxOf(0.0, Math.sin((hour - 6) / 12 * Math.PI))
                val coverage = STORED_MINUTES * 60_000L
                AmbientHistoryMinute(
                    AmbientHistoryKey(context, source, minute), lux * coverage, coverage, lux, lux, lux, 1L, ln1p(lux) * coverage, coverage,
                )
            }
        }
    }
}
