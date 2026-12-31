package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.NoVendorScreen
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.platform.VendorScreen
import io.panelassistant.android.platform.VendorSetOutcome
import io.panelassistant.android.platform.WakeTap

/** Thrown out of every call a dead process makes, so nothing it was doing can reach the panel any more. */
internal class ProcessDied : Error("the app's process died") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * A simulated panel: the glass, the backlight, Android's own sleep, the root helper, `su`, the vendor's screen
 * software and the app's saved values, on a clock that moves only when told to. It outlives the app's process, so a
 * restart finds the panel as the old process left it.
 *
 * Everything here is what the hardware does, never what the app wants. Between two of the app's calls a scheduled
 * [Happening] can change it, which is how a sequence reaches the middle of a command.
 */
internal class SimulatedPanel(val traits: PanelTraits) {
    var nowMs = 0L
        private set
    var conditions = traits.allWorking()

    var androidAwake = true
        private set
    /** Backlight power as the kernel states it: 0 on, 4 off. */
    private var blPower = 0
    var setting = START_LEVEL
        private set
    /** The backlight's level. It is dark while Android's display is off; a level written then shows at the next wake. */
    private var backlight = START_LEVEL
    private var node
        get() = if (androidAwake) backlight else 0
        set(value) { backlight = value }
    /** Counts Android's own moves of the backlight, so a newer one ends the ramp of an older one. */
    private var ramp = 0
    var timeoutMs = START_TIMEOUT_MS
        private set
    private var lastActivityMs = 0L
    private var heldOn = false

    // The app's durable store.
    var savedTimeoutMs = -1
    var savedStayOnMask = -1
    var savedOnLevel = -1
    var savedOnLevelFromFloor = false
    var savedBlPowerOff = false

    /** The off in force as the app sees it, which it reads the moment an outside brightness arrives. */
    var offGeneration: () -> Long? = { null }

    // The vendor's software.
    private var vendorOverlay = false
    private var vendorOwnLevel = traits.vendorLevel
    private var vendorAuto = false
    private var vendorTickAtMs = VENDOR_TICK_MS

    /** The living app process, or null between its death and its restart. */
    var app: AppProcess? = null
    var touchesThroughDark = 0
        private set
    private var calls = 0
    private val atCall = mutableListOf<Pair<Int, Happening>>()
    private val atTime = mutableListOf<Pair<Long, () -> Unit>>()
    /** What happened since the last [takeHappened], in order. */
    private val happened = mutableListOf<Happening>()
    /** Set when Android comes awake: the system then announces it to the app. */
    var screenOnAnnounced = false
    /** Set when a touch reaches a window of the app's, which its other parts then hear about. */
    var touchNoticed = false

    /** A brightness setting another app wrote, and the off that was in force when it did. */
    class OutsideSetting(val level: Int, val offGeneration: Long?)
    /** Outside brightness settings not yet announced to the app. */
    val outsideSettings = ArrayDeque<OutsideSetting>()

    val lit: Boolean get() = androidAwake && blPower == 0 && node > 0
    val level: Int get() = if (lit) node else 0

    fun takeHappened(): List<Happening> = happened.toList().also { happened.clear() }

    fun scheduleAtCall(afterCalls: Int, what: Happening) { atCall += (calls + afterCalls) to what }

    /** Whatever has not happened by now never will. */
    fun forgetScheduled() { atCall.clear() }

    private fun after(ms: Long, act: () -> Unit) { if (ms <= 0) act() else atTime += (nowMs + ms) to act }

    /** The app calls the panel. */
    private fun called() {
        calls++
        while (true) {
            val due = atCall.firstOrNull { it.first <= calls } ?: return
            atCall.remove(due)
            happen(due.second)
        }
    }

    fun advance(ms: Long) {
        val until = nowMs + ms
        while (true) {
            noteHold()
            val due = atTime.filter { it.first <= until }.minByOrNull { it.first }
            val next = minOf(due?.first ?: until, until, vendorTickAtMs.coerceAtLeast(nowMs), sleepAtMs() ?: until)
            nowMs = maxOf(nowMs, next)
            var moved = false
            if (due != null && due.first <= nowMs) { atTime.remove(due); due.second(); moved = true }
            if (vendorTickAtMs <= nowMs) { vendorTickAtMs += VENDOR_TICK_MS; vendorMinuteTick(); moved = true }
            sleepAtMs()?.let { if (it <= nowMs) { sleepAndroid(); moved = true } }
            if (!moved && nowMs >= until) return
        }
    }

    /** Android counts the end of a window's hold on the screen as activity, so its idle timeout starts there. */
    private fun noteHold() {
        val held = traits.dashboardKeepsScreenOn && app != null && !BuiltinDashboard.keepScreenOnReleased
        if (heldOn && !held) userActivity()
        heldOn = held
    }

    /** When Android's idle timeout ends, or null while something keeps it awake. */
    private fun sleepAtMs(): Long? {
        if (!androidAwake || conditions.stayOnMask > 0 || heldOn) return null
        return lastActivityMs + maxOf(timeoutMs, ANDROID_MIN_TIMEOUT_MS)
    }

    private fun userActivity() { lastActivityMs = nowMs }

    private fun sleepAndroid() {
        androidAwake = false
        ramp++
    }

    private fun wakeAndroid() {
        userActivity()
        if (androidAwake) return
        androidAwake = true
        screenOnAnnounced = true
        if (traits.backlightFollowsSetting) node = androidTarget()
    }

    private fun androidTarget() = maxOf(setting, traits.androidLowest, traits.lowestLevel)

    /** Android moves the backlight to its setting, in two steps when it ramps. Anything else that writes the
     *  backlight meanwhile is overwritten by the next step. */
    private fun androidMovesBacklight() {
        val mine = ++ramp
        val target = androidTarget()
        val halfway = (node + target) / 2
        if (traits.rampMs > 0) after(traits.rampMs / 2) { if (ramp == mine) node = halfway }
        after(traits.rampMs) { if (ramp == mine) node = target }
    }

    private fun driveBacklight(level: Int) { node = maxOf(level, traits.lowestLevel) }

    fun happen(what: Happening) {
        happened += what
        when (what) {
            Happening.Touch -> touch()
            Happening.PowerKey -> if (androidAwake) sleepAndroid() else wakeAndroid()
            Happening.AndroidSleeps -> sleepAndroid()
            is Happening.OtherAppBrightness -> {
                outsideSettings += OutsideSetting(what.level, offGeneration())
                writeSetting(what.level)
            }
            is Happening.BacklightWritten -> driveBacklight(what.level)
            is Happening.ScreenTimeoutSet -> timeoutMs = what.ms
            is Happening.HelperIs -> conditions = conditions.copy(helper = what.mode)
            is Happening.RootIs -> if (traits.hasRoot) conditions = conditions.copy(root = what.mode)
            is Happening.VendorIs -> {
                conditions = conditions.copy(vendor = what.mode)
                if (what.mode == Vendor.GONE) vendorOverlay = false // Once it is back it has forgotten.
            }
            is Happening.VendorRestarts -> {
                vendorOverlay = false
                if (what.lights) node = vendorOwnLevel
            }
            is Happening.VendorAutoBrightness -> { vendorAuto = true; if (!vendorOverlay) node = what.level }
            is Happening.WakeWindowAllowed -> conditions = conditions.copy(wakeWindowAllowed = what.yes)
            is Happening.BacklightReadable -> conditions = conditions.copy(backlightReadable = what.yes)
            is Happening.SavesWork -> conditions = conditions.copy(savesWork = what.yes)
            is Happening.SettingsWritable -> conditions = conditions.copy(settingsWritable = what.yes)
            is Happening.SecureSettingsWritable -> conditions = conditions.copy(secureSettingsWritable = what.yes)
            is Happening.DeviceAdmin -> conditions = conditions.copy(deviceAdmin = what.active)
            is Happening.AccessibilityService -> conditions = conditions.copy(accessibility = what.connected)
            is Happening.StayOnWhilePluggedIn -> conditions = conditions.copy(stayOnMask = what.mask)
            is Happening.Pin -> conditions = conditions.copy(pin = what.set)
            Happening.AppKilled -> kill()
        }
    }

    private fun kill() { app?.die(); app = null }

    fun touchDoes(): TouchDoes = when {
        !androidAwake -> if (traits.touchWakesAndroid) TouchDoes.WAKES_ANDROID else TouchDoes.NOTHING
        app?.wakeWindow != null -> TouchDoes.WAKES_THROUGH_APP
        else -> TouchDoes.REACHES_DASHBOARD
    }

    private fun touch() {
        when (touchDoes()) {
            TouchDoes.NOTHING -> Unit
            TouchDoes.WAKES_ANDROID -> wakeAndroid()
            TouchDoes.WAKES_THROUGH_APP -> { userActivity(); touchNoticed = true; app?.touchedWakeWindow() }
            TouchDoes.REACHES_DASHBOARD -> {
                userActivity()
                if (!lit) touchesThroughDark++
                if (app != null) { touchNoticed = true; BuiltinDashboard.noteTouch() }
            }
        }
    }

    private fun writeSetting(value: Int) {
        if (value == setting) return
        setting = value
        if (traits.backlightFollowsSetting && androidAwake) androidMovesBacklight()
    }

    // --- the vendor's software ---

    private fun vendorMinuteTick() {
        if (vendorOverlay && node > 0) { ramp++; node = 0; setting = 0 }
    }

    private fun vendorSwitch(on: Boolean) {
        if (!on) {
            vendorOverlay = true
            after(traits.vendorFadeMs) { if (vendorOverlay) node = 0 }
        } else if (vendorOverlay) {
            vendorOverlay = false
            node = vendorOwnLevel
            traits.vendorLateWriteMs?.let { late -> after(late) { if (!vendorOverlay) node = vendorOwnLevel } }
        }
    }

    class WakeWindow(val onTap: () -> Unit) { var busy = false }

    /** What one living app process can reach. Every member throws once the process is dead. */
    inner class AppProcess {
        private var alive = true
        /** The touch-to-wake window while it is in front. It drops further touches until one touch's work has finished. */
        var wakeWindow: WakeWindow? = null
            private set
        /** Work a touch handed to another thread, waiting for the command in progress to finish. */
        val waiting = ArrayDeque<() -> Unit>()

        fun die() { alive = false; wakeWindow = null; waiting.clear() }

        private fun call() {
            if (!alive) throw ProcessDied()
            called()
            if (!alive) throw ProcessDied()
        }

        fun touchedWakeWindow() {
            val window = wakeWindow?.takeUnless { it.busy } ?: return
            window.busy = true
            waiting += { try { window.onTap() } finally { window.busy = false } }
        }

        fun nap(ms: Long) { call(); advance(ms); if (!alive) throw ProcessDied() }

        // The app keeps a reading of the backlight for a few seconds, until it writes a level itself.
        private var reading: Int? = null
        private var readAtMs = 0L
        private var lastWriteMs = Long.MIN_VALUE

        /** The backlight as the app reads it, by itself or through the root helper; null when neither can. */
        private fun readBacklight(): Int? = when {
            !conditions.backlightReadable && conditions.helper !in HELPER_READS -> null
            blPower != 0 && traits.poweredOffReadsZero -> 0
            else -> node
        }

        val backlight = object : Backlight {
            override fun getBrightness(): Int {
                call()
                if (settleRemainingMs() > 0L) return readBacklight() ?: setting
                if (readAtMs + READING_KEPT_MS <= nowMs || reading == null) {
                    reading = readBacklight() ?: UNREADABLE
                    readAtMs = nowMs
                }
                return reading?.takeIf { it != UNREADABLE } ?: setting
            }
            override fun invalidateCache() { reading = null }
            override fun settleRemainingMs(): Long {
                if (lastWriteMs == Long.MIN_VALUE) return 0L
                val elapsed = nowMs - lastWriteMs
                return if (elapsed in 0L until BrightnessController.RAMP_SETTLE_MS) BrightnessController.RAMP_SETTLE_MS - elapsed else 0L
            }
            override fun readHardwareBrightness(): Int? { call(); return readBacklight() }
            override fun getCommanded(): Int { call(); return setting }
            override fun setBrightness(level: Int) { trySetBrightness(level) }
            override fun setBrightnessRaw(level: Int) { write(level.coerceIn(0, 255)) }
        }

        fun trySetBrightness(level: Int): Boolean = write(level.coerceIn(traits.minimumLevel, 255))

        /** Android's setting first, then the backlight itself through the root helper, which a vendor's panel lacks. */
        private fun write(level: Int): Boolean {
            call()
            val settingBefore = setting
            val settingWritten = conditions.settingsWritable
            if (settingWritten) writeSetting(level)
            var backlightWritten = false
            if (traits.route != ScreenOff.VENDOR_RPC) {
                call()
                backlightWritten = conditions.helper == Helper.WORKS
                if (backlightWritten) driveBacklight(level)
            }
            val accepted = settingWritten || backlightWritten
            if (settingWritten && setting != settingBefore) lastWriteMs = nowMs
            reading = null
            return accepted
        }

        val power = object : ScreenPower {
            override fun isInteractive(): Boolean { call(); return androidAwake }
            override fun pulseWake() { call(); wakeAndroid() }
            override fun brightenWhileOn(): Boolean { call(); return androidAwake }
            override fun isDeviceSecure(): Boolean { call(); return conditions.pin }
            override fun canWriteSystemSettings(): Boolean { call(); return conditions.settingsWritable }
            override fun screenOffTimeoutMs(): Int { call(); return timeoutMs }
            override fun setScreenOffTimeoutMs(ms: Int): Boolean {
                call()
                if (!conditions.settingsWritable) return false
                timeoutMs = ms
                return true
            }
            override fun canWriteSecureSettings(): Boolean { call(); return conditions.secureSettingsWritable }
            override fun stayOnWhilePluggedInMask(): Int { call(); return conditions.stayOnMask }
            override fun setStayOnWhilePluggedInMask(mask: Int): Boolean {
                call()
                if (!conditions.secureSettingsWritable) return false
                conditions = conditions.copy(stayOnMask = mask)
                return true
            }
            override fun isDeviceAdminActive(): Boolean { call(); return conditions.deviceAdmin }
            override fun lockNow(): Boolean {
                call()
                if (!conditions.deviceAdmin) return false
                sleepAndroid()
                return true
            }
        }

        val accessibility = object : AccessibilityActions {
            override fun connected() = conditions.accessibility
            override fun back() = false
            override fun recents() = false
            override fun tap(x: Int, y: Int) = false
            override fun canLockScreen(): Boolean { call(); return conditions.accessibility }
            override fun lockScreen(): Boolean {
                call()
                if (!conditions.accessibility) return false
                sleepAndroid()
                return true
            }
        }

        private fun key(code: Int) = when (code) {
            KEYCODE_SLEEP -> sleepAndroid()
            KEYCODE_WAKEUP -> wakeAndroid()
            else -> error("unexpected key $code")
        }

        val root = object : RootShell {
            override fun available(): Boolean = conditions.root != Root.DENIED
            override fun run(cmd: String): Boolean {
                call()
                if (conditions.root == Root.DENIED) return false
                when {
                    "bl_power" in cmd && "echo 4" in cmd -> blPower = 4
                    "bl_power" in cmd && "echo 0" in cmd -> blPower = 0
                    cmd.startsWith("input keyevent ") -> key(cmd.substringAfterLast(' ').toInt())
                    else -> error("unexpected root command: $cmd")
                }
                return conditions.root == Root.WORKS
            }
            override fun runOutput(cmd: String): String? {
                call()
                check("bl_power" in cmd) { "unexpected root read: $cmd" }
                return if (conditions.root == Root.WORKS) "$blPower\n" else null
            }
            override fun runBytes(cmd: String): ByteArray? = null
        }

        val helper = object : Daemon {
            override fun available(): Boolean = conditions.helper != Helper.GONE
            override fun send(cmd: String): String? {
                call()
                val mode = conditions.helper
                if (mode == Helper.GONE) return null
                if (mode == Helper.REFUSES_ALL) return "ERR"
                val reply = if (cmd == "BLPOWER") "$blPower" else {
                    if (mode == Helper.REFUSES_WRITES) return "ERR"
                    when (cmd) {
                        "SCREEN OFF" -> blPower = 4
                        "SCREEN ON" -> blPower = 0
                        "KEYEVENT SLEEP" -> after(traits.helperKeyDelayMs) { key(KEYCODE_SLEEP) }
                        "KEYEVENT WAKEUP" -> after(traits.helperKeyDelayMs) { key(KEYCODE_WAKEUP) }
                        else -> error("unexpected helper command: $cmd")
                    }
                    "OK"
                }
                return reply.takeIf { mode != Helper.LOSES_REPLY }
            }
            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = error("unexpected helper command: $cmd")
            override fun sendBytes(cmd: String): ByteArray? = null
        }

        val wakeTap = object : WakeTap {
            override fun canArm(): Boolean { call(); return conditions.wakeWindowAllowed }
            override fun arm(onTap: () -> Unit): Boolean {
                call()
                if (!conditions.wakeWindowAllowed) return false
                wakeWindow = WakeWindow(onTap)
                return true
            }
            override fun disarm() { call(); wakeWindow = null }
        }

        /** A value that could not be stored is still what this process reads; only a new process misses it. */
        val saved = object : DisplacedScreenTimeout {
            private var timeout = savedTimeoutMs
            private var stayOnMask = savedStayOnMask

            /** Every store writes all the values together. */
            private fun store(): Boolean {
                if (!conditions.savesWork) return false
                savedTimeoutMs = timeout
                savedStayOnMask = stayOnMask
                return true
            }
            override var displacedMs: Int
                get() { call(); return timeout }
                set(value) { call(); timeout = value; store() }
            override var displacedStayOnMask: Int
                get() { call(); return stayOnMask }
                set(value) { call(); stayOnMask = value; store() }
            override val displacedOnLevel: Int get() { call(); return savedOnLevel }
            override val displacedOnLevelFromFloor: Boolean get() { call(); return savedOnLevelFromFloor }
            override val displacedBlPowerOff: Boolean get() { call(); return savedBlPowerOff }
            override fun recordDisplacedOnLevel(level: Int): Boolean = recordDisplacedOnLevel(level, fromFloor = false)
            override fun recordDisplacedOnLevel(level: Int, fromFloor: Boolean): Boolean {
                call()
                return store().also {
                    if (it) {
                        savedOnLevel = level
                        savedOnLevelFromFloor = level in 1..255 && fromFloor
                    }
                }
            }
            override fun recordDisplacedBlPowerOff(off: Boolean): Boolean {
                call()
                return store().also {
                    if (it) savedBlPowerOff = off
                }
            }
        }

        val vendor: VendorScreen = if (traits.route != ScreenOff.VENDOR_RPC) NoVendorScreen else object : VendorScreen {
            /** Runs [act] as the vendor would and says whether an answer came back. */
            private fun ask(act: () -> Unit): Boolean {
                call()
                return when (conditions.vendor) {
                    Vendor.WORKS -> { act(); true }
                    Vendor.LOSES_REPLY -> { act(); false }
                    Vendor.REFUSES, Vendor.GONE -> false
                }
            }
            override fun set(on: Boolean): Boolean = ask { vendorSwitch(on) }
            override fun setOutcome(on: Boolean): VendorSetOutcome {
                call()
                return when (conditions.vendor) {
                    Vendor.WORKS -> { vendorSwitch(on); VendorSetOutcome.ACCEPTED }
                    Vendor.LOSES_REPLY -> { vendorSwitch(on); VendorSetOutcome.NO_ANSWER }
                    Vendor.REFUSES -> VendorSetOutcome.REFUSED
                    Vendor.GONE -> VendorSetOutcome.NO_ANSWER
                }
            }
            override fun level(): Int? { call(); return node.takeIf { conditions.backlightReadable } }
            override fun relight(level: Int): Boolean = ask {
                // The vendor keeps levels as whole percentages.
                vendorOwnLevel = (((level * 100 + 127) / 255).coerceIn(1, 100) * 255 + 50) / 100
                node = vendorOwnLevel
            }
            override fun reachable(): Boolean { call(); return conditions.vendor != Vendor.GONE }
            override fun holdBrightness(): Boolean = ask { vendorAuto = false }
            override fun vendorDimmerActive(): Boolean? { call(); return vendorAuto.takeIf { conditions.vendor == Vendor.WORKS } }
        }
    }

    /** The dashboard's flags outlive an app process of the simulation, and a run. */
    fun letGo() {
        BuiltinDashboard.releaseKeepScreenOn(false)
        BuiltinDashboard.onScreenAwake(true)
    }

    fun startApp(): AppProcess {
        screenOnAnnounced = false
        touchNoticed = false
        outsideSettings.clear()
        offGeneration = { null }
        letGo()
        return AppProcess().also { app = it }
    }

    fun seen(reportedOn: Boolean?, reportedLevel: Int?): Seen = Seen(
        lit = lit, level = level, androidAwake = androidAwake, touch = touchDoes(), setting = setting,
        screenTimeoutMs = timeoutMs, stayOnMask = conditions.stayOnMask, dashboardRuns = BuiltinDashboard.screenAwakeNow,
        reportedOn = reportedOn, reportedLevel = reportedLevel, conditions = conditions,
    )

    companion object {
        const val START_LEVEL = 150
        const val START_TIMEOUT_MS = 600_000
        private const val ANDROID_MIN_TIMEOUT_MS = 10_000
        private const val VENDOR_TICK_MS = 60_000L
        private const val KEYCODE_SLEEP = 223
        private const val KEYCODE_WAKEUP = 224
        private const val READING_KEPT_MS = 5_000L
        private const val UNREADABLE = -1
        private val HELPER_READS = setOf(Helper.WORKS, Helper.REFUSES_WRITES)
    }
}
