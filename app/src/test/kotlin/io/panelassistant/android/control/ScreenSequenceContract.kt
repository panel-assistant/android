package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff

/*
 * The words the screen sequence tests are written in: a simulated panel, the steps that can happen to it, and what
 * can be seen of it afterwards. [ScreenSequenceRules] states what the owner should see in these words only, so the
 * expectation cannot borrow its answer from the controller under test.
 */

/** How the root helper answers. [LOSES_REPLY]: the command took effect, but no answer came back. */
internal enum class Helper { WORKS, REFUSES_WRITES, REFUSES_ALL, LOSES_REPLY, GONE }

/** How `su` answers. */
internal enum class Root { WORKS, DENIED, LOSES_REPLY }

/** How the vendor's own screen service answers. */
internal enum class Vendor { WORKS, REFUSES, LOSES_REPLY, GONE }

/** What kind of panel a sequence runs on; fixed for the whole sequence. */
internal data class PanelTraits(
    val route: ScreenOff,
    /** The touchscreen can wake Android from its own sleep. */
    val touchWakesAndroid: Boolean = true,
    /** The app may use `su` on this panel. */
    val hasRoot: Boolean = true,
    /** The root helper daemon is installed and reachable on this panel. */
    val hasHelper: Boolean = true,
    /** The lowest level the backlight really goes to when asked for 0; above 0 the panel cannot go dark by level. */
    val lowestLevel: Int = 0,
    /** The level Android itself leaves the backlight at when its brightness setting is 0; the root helper can go lower. */
    val androidLowest: Int = 1,
    /** The lowest level this app sets as a brightness. */
    val minimumLevel: Int = 10,
    /** How long Android takes to move the backlight to a changed setting. */
    val rampMs: Long = 0,
    /** The backlight node reads 0 while its power is off, instead of the level it will return to. */
    val poweredOffReadsZero: Boolean = false,
    /** The dashboard asks Android to keep the screen on. */
    val dashboardKeepsScreenOn: Boolean = true,
    /** Milliseconds between a key injected through the helper and Android acting on it. */
    val helperKeyDelayMs: Long = 0,
    /** The level the vendor's own software relights to. */
    val vendorLevel: Int = 128,
    /** After a vendor relight, the vendor writes its own level again this much later. */
    val vendorLateWriteMs: Long? = null,
    /** How long the vendor takes to fade the backlight out. */
    val vendorFadeMs: Long = 0,
    /** Android moves the backlight when its brightness setting changes. */
    val backlightFollowsSetting: Boolean = true,
    /** Auto-sleep is switched on, and so takes over a dark screen that an earlier process left. */
    val autoSleepOn: Boolean = true,
)

/** Something that happens in one instant, possibly in the middle of a command. */
internal sealed interface Happening {
    /** A finger on the glass. */
    data object Touch : Happening
    /** The panel's power key, which toggles Android's own sleep. */
    data object PowerKey : Happening
    /** Android goes to sleep by itself, as after its idle timeout. */
    data object AndroidSleeps : Happening
    /** Another app or Android's own settings writes the brightness setting. */
    data class OtherAppBrightness(val level: Int) : Happening
    /** Firmware or the vendor writes the backlight without Android's setting changing. */
    data class BacklightWritten(val level: Int) : Happening
    /** The owner or another app changes Android's screen timeout. */
    data class ScreenTimeoutSet(val ms: Int) : Happening
    data class HelperIs(val mode: Helper) : Happening
    data class RootIs(val mode: Root) : Happening
    data class VendorIs(val mode: Vendor) : Happening
    /** The vendor's software restarts and forgets that it had the screen off; [lights] when it also relights it. */
    data class VendorRestarts(val lights: Boolean) : Happening
    /** Someone turns on the vendor's own automatic brightness, which moves the backlight to [level]. */
    data class VendorAutoBrightness(val level: Int) : Happening
    /** Whether the app may put its touch-to-wake window in front. */
    data class WakeWindowAllowed(val yes: Boolean) : Happening
    /** Whether the backlight level can be read without the root helper. */
    data class BacklightReadable(val yes: Boolean) : Happening
    /** Whether the app's saves reach storage. */
    data class SavesWork(val yes: Boolean) : Happening
    /** Whether Android accepts the app's writes to its ordinary settings: brightness and screen timeout. */
    data class SettingsWritable(val yes: Boolean) : Happening
    /** Whether Android accepts the app's writes to its secure settings: staying on while plugged in. */
    data class SecureSettingsWritable(val yes: Boolean) : Happening
    data class DeviceAdmin(val active: Boolean) : Happening
    data class AccessibilityService(val connected: Boolean) : Happening
    data class StayOnWhilePluggedIn(val mask: Int) : Happening
    data class Pin(val set: Boolean) : Happening
    /** The app's process dies without warning and Android starts it again. */
    data object AppKilled : Happening
}

/** One step of a sequence. */
internal sealed interface Step {
    /** The owner turns the screen off from Home Assistant. */
    data object Off : Step
    /** The owner turns the screen on, naming no brightness. */
    data object On : Step
    data class OnAt(val level: Int) : Step
    /** A person moves the brightness slider on the panel itself. Nothing happens when they cannot see or reach it. */
    data class Slider(val level: Int) : Step
    /** Automatic brightness writes a level. */
    data class AutoLevel(val level: Int) : Step
    /** Auto-sleep turns the screen off. */
    data object AutoOff : Step
    /** Auto-sleep turns the screen on again, for the off it made itself. */
    data object AutoOn : Step
    /** Someone walks up to a dark panel that wakes on approach. */
    data object Approach : Step
    /** The regular pass that reports the panel's state to Home Assistant. */
    data object StatePass : Step
    /** The regular check that a screen nobody turned off is not dark. */
    data object DarkCheck : Step
    /** The regular check that the vendor has not changed the brightness. */
    data object VendorCheck : Step
    data class Wait(val seconds: Int) : Step
    data class Happens(val what: Happening) : Step
    /** [what] happens just before the app's call number [afterCalls] to the panel, counted from here. */
    data class Later(val what: Happening, val afterCalls: Int) : Step
}

/** What a touch on the glass would do at this moment. */
internal enum class TouchDoes { WAKES_THROUGH_APP, WAKES_ANDROID, REACHES_DASHBOARD, NOTHING }

/** What can be told about the panel from outside at one moment. */
internal data class Seen(
    /** Light comes from the glass. */
    val lit: Boolean,
    /** The level of that light; 0 when dark. */
    val level: Int,
    val androidAwake: Boolean,
    val touch: TouchDoes,
    /** Android's brightness setting. */
    val setting: Int,
    val screenTimeoutMs: Int,
    val stayOnMask: Int,
    /** The dashboard is running rather than frozen. */
    val dashboardRuns: Boolean,
    /** What Home Assistant was last told: true for on; null before the first report. */
    val reportedOn: Boolean?,
    val reportedLevel: Int?,
    /** The conditions in force. */
    val conditions: Conditions,
)

/** The working or broken state of everything the app needs, all working by default. */
internal data class Conditions(
    val helper: Helper = Helper.WORKS,
    val root: Root = Root.WORKS,
    val vendor: Vendor = Vendor.WORKS,
    val wakeWindowAllowed: Boolean = true,
    val backlightReadable: Boolean = true,
    val savesWork: Boolean = true,
    val settingsWritable: Boolean = true,
    val secureSettingsWritable: Boolean = true,
    val deviceAdmin: Boolean = true,
    val accessibility: Boolean = true,
    val stayOnMask: Int = 0,
    val pin: Boolean = false,
)

/** Everything a panel of this kind can offer, working. */
internal fun PanelTraits.allWorking() = Conditions(
    helper = if (hasHelper) Helper.WORKS else Helper.GONE,
    root = if (hasRoot) Root.WORKS else Root.DENIED,
)

/** How one step ended. */
internal data class StepResult(
    /** For a command: whether it was reported as done. Null for a step that reports nothing. */
    val accepted: Boolean?,
    /** Things that happened while the step ran, in order, with what they found. */
    val during: List<Happening> = emptyList(),
    /** Touches during the step that reached the dashboard behind a dark screen. */
    val touchesThroughDark: Int = 0,
)

/** Where in a run a check is made. After the generated steps every run is put to the same questions. */
internal enum class Phase {
    /** The generated steps. */
    STEPS,
    /** Everything works again and the regular passes have run a few times; nobody touched the panel. */
    SETTLED,
    /** One touch on the settled panel. */
    TOUCHED,
    /** The owner turns the screen on at a named level. */
    ORDERED_ON,
    /** The owner turns the screen off. */
    ORDERED_OFF,
    /** One touch after that. */
    TOUCHED_AGAIN,
}

/** A broken rule: its short name, which shrinking keeps, and what was seen. */
internal data class Broken(val rule: String, val detail: String)

/** What the owner should see. One instance follows one run. */
internal interface ScreenSequenceRules {
    fun begin(traits: PanelTraits, seen: Seen)
    /** Called after every step of every [Phase]; the first broken rule, or null. */
    fun check(phase: Phase, step: Step, before: Seen, after: Seen, result: StepResult): Broken?
    /** Called once when [phase] has ended. */
    fun phaseEnded(phase: Phase, seen: Seen): Broken?
}

/** One complete, replayable run: the same case always gives the same result. */
internal data class SequenceCase(val traits: PanelTraits, val steps: List<Step>) {
    override fun toString(): String = "$traits\n" + steps.joinToString("\n") { "  $it" }
}

internal data class Failure(val phase: Phase, val stepIndex: Int, val broken: Broken)
