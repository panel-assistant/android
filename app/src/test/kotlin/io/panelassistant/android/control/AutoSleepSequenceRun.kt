package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.sensors.HaPresenceActivityMarker
import io.panelassistant.android.sensors.HaPresenceAggregate
import io.panelassistant.android.sensors.HaPresencePhase
import io.panelassistant.android.sensors.HaPresenceRequest
import io.panelassistant.android.sensors.HaPresenceValue
import io.panelassistant.android.sensors.HaRoomLightSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.json.JSONObject

/** Why the panel cannot be switched dark while [SleepStep.OffWorks] says so. */
internal enum class OffFault {
    /** The app may not put its touch-to-wake window in front, so it will not go dark. */
    TOUCH_WINDOW,
    /** Nothing switches the backlight's power, and its lowest level is still visible. */
    BACKLIGHT_POWER,
}

/** One complete, replayable run: the same case always gives the same result. */
internal data class SleepCase(
    val settings: SleepSettings,
    val steps: List<SleepStep>,
    /** The delay Home Assistant's history suggests, in minutes. */
    val suggestedDelayMinutes: Int = 10,
    /** How many days, up to today, Auto-sleep has already learned from. */
    val learnedDays: Int = 0,
    /** A touch on a dark panel reaches two parts of the app at once; whether the wake gets there first. */
    val wakeBeforeTouch: Boolean = false,
    /** The app reads the time for a wake a moment before it gets to it, so the time is older than its turn. */
    val wakeNoticedLate: Boolean = false,
    val offFailsFor: OffFault = OffFault.TOUCH_WINDOW,
) {
    override fun toString(): String =
        "$settings suggestedDelayMinutes=$suggestedDelayMinutes learnedDays=$learnedDays " +
            "wakeBeforeTouch=$wakeBeforeTouch wakeNoticedLate=$wakeNoticedLate offFailsFor=$offFailsFor\n" + steps.joinToString("\n") { "  $it" }
}

/** A broken rule and the step after which it showed. */
internal data class SleepFailure(val stepIndex: Int, val broken: Broken)

/**
 * Runs one [SleepCase] against the real [AutoSleepController], the real [ScreenController] and a [SimulatedPanel], and
 * asks [AutoSleepOwnerView] after every step. One thread and one simulated clock, so a run repeats exactly.
 *
 * The panel switches its backlight's power, the one kind on which a new process takes over a dark screen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class AutoSleepSequenceRun(
    private val case: SleepCase,
    private val passedOver: Set<SleepDefect> = SleepDefect.entries.toSet(),
    /** Receives one line for each step; for reading a failure. */
    private val trace: ((String) -> Unit)? = null,
) {
    private val clock = TestCoroutineScheduler()
    private val panel = SimulatedPanel(PanelTraits(
        ScreenOff.DAEMON_BLPOWER, lowestLevel = if (case.offFailsFor == OffFault.BACKLIGHT_POWER) DIMMEST else 0,
    )).apply { conditions = conditions.copy(stayOnMask = 3) }
    private val storage = fakePreferences()
    private var settings = case.settings
    private var today = FIRST_DAY
    private var sensor = Presence.NOBODY
    private val home = Home()
    private var powerOffWorks = true
    private var wakeWorks = true
    private var reportedOn: Boolean? = null
    private val changes = mutableListOf<ScreenChange>()
    private var wasLit = true
    private lateinit var process: Process

    fun run(): SleepFailure? = try {
        play()
    } finally {
        try {
            if (::process.isInitialized) process.die()
        } finally {
            // The dashboard's flags outlive a run; the next test in this JVM starts from a lit screen.
            BuiltinDashboard.releaseKeepScreenOn(false)
            BuiltinDashboard.onScreenAwake(true)
        }
    }

    private fun play(): SleepFailure? {
        if (case.settings.watching == Watching.HOME_ASSISTANT) learnedAlready()
        process = Process().also(Process::start)
        noteLight()
        changes.clear()
        var before = seen()
        trace?.invoke("start ${brief(before)}")
        val view = AutoSleepOwnerView(case.settings, before, passedOver)
        case.steps.forEachIndexed { index, step ->
            val accepted = perform(step)
            noteLight()
            val after = seen()
            val result = SleepStepResult(changes.toList(), accepted)
            changes.clear()
            trace?.invoke("$step -> ${brief(after)}" + (if (result.changes.isEmpty()) "" else " ${result.changes}") + (accepted?.let { " accepted=$it" } ?: ""))
            view.check(step, before, after, result)?.let { return SleepFailure(index, it) }
            before = after
        }
        return null
    }

    private fun brief(s: SleepSeen) = "[t=${s.atMs / 1_000.0}s ${if (s.lit) "lit ${s.level}" else "dark"} told=${s.reportedOn} " +
        "delay=${s.statedDelayMs?.let { "${it / 60_000}min" }} days=${s.learnedDays.sorted()} today=${s.today}]"

    private fun seen(): SleepSeen {
        val status = JSONObject(process.sleep.statusJson())
        val presence = status.getString("source") != "touch" && status.getString("reason") != "no_presence_device"
        val state = storage.values["state"] as? String
        val days = if (state.isNullOrBlank()) emptySet() else JSONObject(state).getJSONArray("days").let { rows ->
            (0 until rows.length()).mapTo(mutableSetOf()) { rows.getJSONObject(it).getLong("day") }
        }
        return SleepSeen(
            atMs = clock.currentTime, lit = panel.lit, level = panel.level, reportedOn = reportedOn,
            statedDelayMs = if (presence && !status.isNull("learned_lease_ms")) status.getLong("learned_lease_ms") else null,
            learnedDays = days, today = today,
        )
    }

    /** Notes a change of the light at the moment it happens. */
    private fun noteLight() {
        if (panel.lit == wasLit) return
        wasLit = panel.lit
        changes += ScreenChange(clock.currentTime, wasLit)
    }

    private fun wallTime() = today * DAY_MS + clock.currentTime

    private fun learnedAlready() {
        val last = today
        for (day in last - case.learnedDays + 1..last) {
            today = day
            val store = AutoSleepLearningStore(storage.instance, ::wallTime, Unit)
            store.recordGap(HOME_PARTITION, AutoSleepLocalEvidence.TOUCH, LEARNED_GAP_MS)
            store.flush()
        }
        today = last
    }

    /** Null, or for the owner's off whether it was reported as done. */
    private fun perform(step: SleepStep): Boolean? {
        when (step) {
            is SleepStep.Wait -> {
                clock.advanceTimeBy(step.seconds * 1_000L)
                panel.advance(step.seconds * 1_000L)
            }
            is SleepStep.LightOvertaken -> {
                home.light(step.light.which, step.light.now)
                return perform(step.then)
            }
            is SleepStep.RoomLight -> home.light(step.which, step.now)
            SleepStep.Touch -> process.touch()
            is SleepStep.PanelSees -> { sensor = step.what; process.tellSensor() }
            is SleepStep.HomeAssistantSees -> home.presence(step.what)
            SleepStep.FeedLost -> home.lose()
            SleepStep.FeedBack -> home.back()
            SleepStep.NoDevice -> home.noDevice()
            SleepStep.DevicesCheckedAgain -> process.configurationChanged()
            SleepStep.OwnerOff -> {
                val done = process.screen.sleep() == SleepOutcome.APPLIED
                process.report()
                process.settle()
                return done
            }
            SleepStep.OwnerOn -> { process.screen.ensureOn(); process.report() }
            is SleepStep.OffWorks ->
                if (case.offFailsFor == OffFault.TOUCH_WINDOW) panel.conditions = panel.conditions.copy(wakeWindowAllowed = step.yes)
                else powerOffWorks = step.yes
            is SleepStep.WakeWorks -> wakeWorks = step.yes
            is SleepStep.AutoSleep -> change { copy(on = step.on) }
            is SleepStep.TouchDelay -> change { copy(touchDelaySeconds = step.seconds) }
            is SleepStep.Watch -> change { copy(watching = step.what) }
            is SleepStep.LightsCount -> change { copy(lightsCount = step.yes) }
            SleepStep.AppKilled -> {
                process.die()
                clock.advanceTimeBy(RESTART_MS)
                panel.advance(RESTART_MS)
                home.newProcess()
                process = Process()
                process.start()
            }
            is SleepStep.ClockMoved -> today += step.days
        }
        process.settle()
        return null
    }

    private fun change(edit: SleepSettings.() -> SleepSettings) {
        val next = settings.edit()
        if (next == settings) return
        settings = next
        process.configurationChanged()
    }

    /** One life of the app's process. */
    private inner class Process {
        private val app = panel.startApp()
        private val scope = CoroutineScope(SupervisorJob())
        private var alive = true
        private var touched: (() -> Unit)? = null
        /** Read by the controller for its events; see [SleepCase.wakeNoticedLate]. */
        private var readsLateBy = 0L

        private fun answers(command: String): Boolean = when (command) {
            "SCREEN OFF" -> powerOffWorks
            "SCREEN ON" -> wakeWorks
            else -> true
        }

        val screen = ScreenController(
            app.backlight, app.power,
            object : RootShell by app.root {
                override fun run(cmd: String): Boolean {
                    if ("echo 4" in cmd && !powerOffWorks || "echo 0" in cmd && !wakeWorks) return false
                    return app.root.run(cmd).also { noteLight() }
                }
            },
            object : Daemon by app.helper {
                override fun send(cmd: String): String? =
                    if (!answers(cmd)) "ERR" else app.helper.send(cmd).also { noteLight() }
            },
            app.wakeTap, ScreenOff.DAEMON_BLPOWER, app::nap, app.saved, vendor = app.vendor, accessibility = app.accessibility,
        )

        private val store = AutoSleepLearningStore(storage.instance, ::wallTime, Unit)

        val sleep = AutoSleepController(
            scope = scope,
            screen = screen,
            configuration = {
                AutoSleepRuntimeConfig(
                    settings.on, HOME_URL, "",
                    source = when (settings.watching) {
                        Watching.TOUCH_ONLY -> "touch"
                        Watching.PANEL_SENSOR -> "panel"
                        Watching.HOME_ASSISTANT -> "home_assistant"
                    },
                    touchDelaySeconds = settings.touchDelaySeconds, roomLights = settings.lightsCount,
                )
            },
            learning = object : AutoSleepLearning {
                override fun learnedLease(partition: String, baseLeaseMs: Long) = store.learnedLease(partition, baseLeaseMs)
                override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) =
                    store.recordGap(partition, evidence, gapMs)
                override fun recordCorrection(partition: String, floorMs: Long) = store.recordCorrection(partition, floorMs)
                // A process that dies without warning saves nothing on its way out.
                override fun flush() { if (alive) store.flush() }
            },
            subscribeToTouches = { onTouch ->
                touched = onTouch
                object : PanelTouchObserver.Subscription { override fun close() { touched = null } }
            },
            onScreenChanged = { report() },
            elapsedRealtime = { clock.currentTime - readsLateBy },
            epochMillis = ::wallTime,
            workerDispatcher = StandardTestDispatcher(clock),
            sourceManagerFactory = { offer ->
                home.offerPresence = offer
                AutoSleepManagerHandle(configure = home::configure, close = {})
            },
            roomLightsFactory = { offer ->
                home.offerLights = offer
                home.tellLights()
                AutoSleepRoomLightsHandle(refresh = { home.wantLights(settings.on && settings.lightsCount) })
            },
        )

        init {
            screen.onWakeCompleted = {
                if (case.wakeNoticedLate) readsLateBy = minOf(LATE_MS, clock.currentTime)
                sleep.noteScreenWoken()
                readsLateBy = 0
            }
            screen.onWakeByTap = { epoch ->
                epoch?.let(sleep::noteTapWake)
                report()
            }
        }

        fun start() {
            report()
            sleep.start()
            settle()
            tellSensor()
            // The regular check that a screen nobody turned off is not dark.
            scope.launch(StandardTestDispatcher(clock)) {
                delay(FIRST_CHECK_MS)
                while (isActive) {
                    if (screen.recoverUnexpectedDark()) report()
                    delay(CHECK_MS)
                }
            }
            settle()
        }

        fun die() {
            alive = false
            scope.cancel()
            clock.runCurrent()
            panel.happen(Happening.AppKilled)
        }

        /** The service refreshes the controller and tells it the sensor's present reading again. */
        fun configurationChanged() {
            sleep.refresh()
            tellSensor()
        }

        fun tellSensor() {
            sleep.noteProximityState(when (sensor) {
                Presence.SOMEONE -> true
                Presence.NOBODY -> false
                Presence.UNKNOWN -> null
            })
        }

        fun touch() {
            // The app hears of every touch, and separately of one its touch-to-wake window took.
            touched?.invoke()
            panel.happen(Happening.Touch)
        }

        fun report() { reportedOn = screen.observedDark()?.not() }

        /** Lets everything the app has been told take its course. */
        fun settle() {
            repeat(MAX_ROUNDS) {
                if (!case.wakeBeforeTouch) clock.runCurrent()
                val tap = app.waiting.removeFirstOrNull()
                tap?.invoke()
                clock.runCurrent()
                val news = home.news.removeFirstOrNull()
                news?.invoke()
                if (tap == null && news == null) return
            }
            error("the app never came to rest")
        }
    }

    /**
     * Home Assistant and the app's connection to it: one stream that carries presence and room lights, taken up again
     * whenever what is asked of it changes, and one answer to which devices count.
     */
    private inner class Home {
        lateinit var offerPresence: (HaPresenceAggregate) -> Boolean
        lateinit var offerLights: (HaRoomLightSnapshot) -> Boolean
        /** What reaches the app next, one piece at a time. */
        val news = ArrayDeque<() -> Unit>()

        private var connected = true
        private var devices = true
        private var person = Presence.NOBODY
        private val lamps = arrayOf(Lamp.OFF, Lamp.OFF)

        private var request = HaPresenceRequest(enabled = false)
        private var answer = 0L
        private var asksPresence = false
        private var asksLights = false
        private var stream = 0L
        private var revision = 0L
        private var phase = HaPresencePhase.DISABLED
        private var hydrated = false
        private var heard = HaPresenceValue.UNAVAILABLE
        private var arrivals = 0L
        private var arrival: HaPresenceActivityMarker? = null
        private var lightsLive = false
        private val lampsHeard = arrayOf(HaPresenceValue.UNAVAILABLE, HaPresenceValue.UNAVAILABLE)
        private var lightEdges = 0L
        private var lastEdge = 0L

        /** The connection belongs to the process; the rooms do not. */
        fun newProcess() {
            news.clear()
            request = HaPresenceRequest(enabled = false)
            answer = 0; stream = 0; revision = 0; arrivals = 0; lightEdges = 0; lastEdge = 0
            asksPresence = false; asksLights = false
            forget()
        }

        private fun forget() {
            phase = HaPresencePhase.DISABLED
            hydrated = false
            heard = HaPresenceValue.UNAVAILABLE
            arrival = null
            lightsLive = false
            lampsHeard.fill(HaPresenceValue.UNAVAILABLE)
        }

        fun configure(next: HaPresenceRequest) { request = next; answerDevices() }

        /** Says which devices count, and so what the stream carries. */
        private fun answerDevices() {
            answer++
            when {
                !request.enabled -> { ask(presence = false); state(HaPresencePhase.DISABLED) }
                !devices -> { ask(presence = false); state(HaPresencePhase.NO_CREDIBLE_SOURCES) }
                else -> {
                    state(HaPresencePhase.CONNECTING)
                    if (asksPresence) tellPresence() else ask(presence = true)
                }
            }
        }

        fun wantLights(yes: Boolean) { if (yes != asksLights) ask(lights = yes) }

        private fun ask(presence: Boolean = asksPresence, lights: Boolean = asksLights) {
            if (presence == asksPresence && lights == asksLights) return
            asksPresence = presence
            asksLights = lights
            stream++
            revision = 0
            forget()
            tellLights()
            news.clear()
            if (presence || lights) connect()
        }

        private fun connect() {
            news += { step(HaPresencePhase.AUTHENTICATING) }
            if (!connected) { news += { step(HaPresencePhase.RECONNECTING) }; return }
            news += { hydrated = false; step(HaPresencePhase.CONNECTING) }
            news += {
                heard = value(person)
                lamps.forEachIndexed { index, lamp -> lampsHeard[index] = value(lamp) }
                hydrated = true
                step(HaPresencePhase.SYNCHRONIZING)
            }
            news += {
                lightsLive = asksLights
                step(HaPresencePhase.LIVE)
                tellLights()
            }
        }

        private fun step(to: HaPresencePhase) { phase = to; revision++; if (asksPresence) tellPresence() }

        private fun state(of: HaPresencePhase) {
            offerPresence(HaPresenceAggregate(
                phase = of, controllerEpoch = request.controllerEpoch, managerGeneration = answer,
                feedGeneration = stream, feedRevision = revision,
                selectedEntityIds = if (of == HaPresencePhase.CONNECTING) setOf(DEVICE) else emptySet(),
                learnedLeaseMs = case.suggestedDelayMinutes * 60_000L,
            ))
        }

        private fun tellPresence() {
            offerPresence(HaPresenceAggregate(
                phase = phase, controllerEpoch = request.controllerEpoch, managerGeneration = answer,
                feedGeneration = stream, feedRevision = revision, finalStates = mapOf(DEVICE to heard), hydrated = hydrated,
                selectedEntityIds = setOf(DEVICE), learnedLeaseMs = case.suggestedDelayMinutes * 60_000L, activityMarker = arrival,
            ))
        }

        fun tellLights() {
            offerLights(HaRoomLightSnapshot(
                stream, if (asksLights) LAMPS.toSet() else emptySet(),
                if (asksLights) LAMPS.zip(lampsHeard).toMap() else emptyMap(), lightsLive, lightEdges, lastEdge,
            ))
        }

        fun presence(now: Presence) {
            person = now
            if (!asksPresence || phase != HaPresencePhase.LIVE) return
            val next = value(now)
            if (next == HaPresenceValue.ON && heard != next) arrival = HaPresenceActivityMarker(++arrivals, DEVICE, clock.currentTime)
            heard = next
            revision++
            tellPresence()
        }

        fun light(which: Int, now: Lamp) {
            lamps[which] = now
            if (!lightsLive) return
            val next = value(now)
            // The stream counts a light's turning on as it sees it, whenever the app gets to it.
            if (lampsHeard[which] == HaPresenceValue.OFF && next == HaPresenceValue.ON) { lightEdges++; lastEdge = PanelEventOrder.next() }
            lampsHeard[which] = next
            tellLights()
        }

        fun lose() {
            if (!connected || !devices) return
            connected = false
            lightsLive = false
            step(HaPresencePhase.RECONNECTING)
            tellLights()
        }

        fun back() {
            val hadDevices = devices
            val wasConnected = connected
            connected = true
            devices = true
            if (!hadDevices) { if (request.enabled) answerDevices() } else if (!wasConnected && (asksPresence || asksLights)) connect()
        }

        fun noDevice() {
            val wasConnected = connected
            connected = true
            if (!devices) return
            devices = false
            if (request.enabled) answerDevices() else if (!wasConnected && asksLights) connect()
        }

        private fun value(of: Presence) = when (of) {
            Presence.SOMEONE -> HaPresenceValue.ON
            Presence.NOBODY -> HaPresenceValue.OFF
            Presence.UNKNOWN -> HaPresenceValue.UNAVAILABLE
        }

        private fun value(of: Lamp) = when (of) {
            Lamp.ON -> HaPresenceValue.ON
            Lamp.OFF -> HaPresenceValue.OFF
            Lamp.UNAVAILABLE -> HaPresenceValue.UNAVAILABLE
        }
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        const val FIRST_DAY = 20_000L
        const val RESTART_MS = 2_000L
        const val FIRST_CHECK_MS = 15_000L
        const val CHECK_MS = 60_000L
        const val LATE_MS = 5L
        const val DIMMEST = 12
        const val LEARNED_GAP_MS = 16 * 60_000L
        const val MAX_ROUNDS = 50
        const val HOME_URL = "https://home.example"
        const val DEVICE = "binary_sensor.room"
        const val HOME_PARTITION = "$HOME_URL|$DEVICE|v1"
        val LAMPS = listOf("light.one", "light.two")
    }
}
