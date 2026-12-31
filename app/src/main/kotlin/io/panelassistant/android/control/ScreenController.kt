package io.panelassistant.android.control

import android.util.Log
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.input.PanelAccessibilityService
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.CheckedDaemon
import io.panelassistant.android.platform.CheckedRootShell
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.NoWakeTap
import io.panelassistant.android.platform.RootRunOutcome
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.platform.NoVendorScreen
import io.panelassistant.android.platform.ScreenPower
import io.panelassistant.android.platform.VendorScreen
import io.panelassistant.android.platform.VendorSetOutcome
import io.panelassistant.android.platform.WakeTap
import io.panelassistant.android.platform.endDream
import io.panelassistant.android.util.HelperClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.Collections
import java.util.IdentityHashMap

enum class WakeOutcome { WOKEN, ALREADY_ON, STALE_GENERATION, ACTUATION_FAILED }

enum class SleepOutcome { APPLIED, REFUSED }

/** Recovery ownership for one automatic off or visible safety dim; not proof that sleep applied. */
@JvmInline
value class AutomaticOffEpoch internal constructor(internal val generation: Long)

/**
 * Declared vs. actually-applied screen-off route, for reporting only. [declared] is the profile's
 * preference; [selected] is what the most recent [ScreenController.sleep]/[ScreenController.sleepAutomatically]
 * actually applied, or null if none has run since this controller was constructed — that is reported
 * as unexercised, never probed, because reading this must never itself touch su or the helper daemon.
 * [selected] and [reason] survive wake: they describe the last off, not the current live state.
 */
data class RouteSelection(val declared: ScreenOff, val selected: ScreenOff?, val reason: String)

/**
 * Durable memory of the `SCREEN_OFF_TIMEOUT` value the [ScreenOff.SCREEN_TIMEOUT] route displaced;
 * -1 means nothing is displaced. Durable so a process that dies while the panel sleeps still puts the
 * original timeout back at its next start instead of leaving a short timeout behind for good.
 */
interface DisplacedScreenTimeout {
    var displacedMs: Int

    /** The `STAY_ON_WHILE_PLUGGED_IN` mask the route cleared for the sleep; -1 when none. */
    var displacedStayOnMask: Int

    /** The on level an off displaced and no wake has restored yet; -1 when none. Durable, so a process
     *  that replaces one which left the panel dark relights at the level that process would have used. */
    val displacedOnLevel: Int

    /** True when [displacedOnLevel] came from a refused-off floor dim rather than raw-zero or vendor off. */
    val displacedOnLevelFromFloor: Boolean get() = false

    /** Durably record [level] (-1 clears it); false when the write did not commit. */
    fun recordDisplacedOnLevel(level: Int): Boolean

    /** Durably record [level] together with whether a refused-off floor dim displaced it. */
    fun recordDisplacedOnLevel(level: Int, fromFloor: Boolean): Boolean = recordDisplacedOnLevel(level)

    /** True while a process may have left `bl_power` powered off (4). Durable across process replacement
     *  so a restarted process without the helper still refuses unproven wakes, while an unrooted panel
     *  that has never powered `bl_power` off works through brightness-zero cleanly. */
    val displacedBlPowerOff: Boolean get() = false

    /** Durably record whether `bl_power` may be powered off; false when the write did not commit. */
    fun recordDisplacedBlPowerOff(off: Boolean): Boolean = true
}

/** Process-local [DisplacedScreenTimeout] for tests and callers with no durable store. */
class InMemoryDisplacedScreenTimeout(
    override var displacedMs: Int = -1,
    override var displacedStayOnMask: Int = -1,
    override var displacedOnLevel: Int = -1,
    override var displacedOnLevelFromFloor: Boolean = false,
    override var displacedBlPowerOff: Boolean = false,
) : DisplacedScreenTimeout {
    override fun recordDisplacedOnLevel(level: Int): Boolean = recordDisplacedOnLevel(level, fromFloor = false)
    override fun recordDisplacedOnLevel(level: Int, fromFloor: Boolean): Boolean {
        displacedOnLevel = level
        displacedOnLevelFromFloor = level in 1..255 && fromFloor
        return true
    }
    override fun recordDisplacedBlPowerOff(off: Boolean): Boolean {
        displacedBlPowerOff = off
        return true
    }
}

/** The durable store: shared by the screen-off route and prevent-idle-dim, which must agree on it. */
class ConfigDisplacedScreenTimeout(private val config: io.panelassistant.android.Config) : DisplacedScreenTimeout {
    override var displacedMs: Int
        get() = config.displacedScreenOffTimeout
        set(v) { config.displacedScreenOffTimeout = v }

    override var displacedStayOnMask: Int
        get() = config.displacedStayOnWhilePluggedIn
        set(v) { config.displacedStayOnWhilePluggedIn = v }

    override val displacedOnLevel: Int get() = config.displacedScreenOnLevel
    override val displacedOnLevelFromFloor: Boolean get() = config.displacedScreenOnFromFloor
    override val displacedBlPowerOff: Boolean get() = config.displacedBlPowerOff
    override fun recordDisplacedOnLevel(level: Int): Boolean = config.recordDisplacedScreenOnLevel(level)
    override fun recordDisplacedOnLevel(level: Int, fromFloor: Boolean): Boolean =
        config.recordDisplacedScreenOnLevel(level, fromFloor)
    override fun recordDisplacedBlPowerOff(off: Boolean): Boolean = config.recordDisplacedBlPowerOff(off)
}

/**
 * Screen on/off — vendor-free with one serialized transition owner.
 *
 * The active profile selects helper, direct `su`, keyevent, screen-timeout, device-admin,
 * accessibility-lock, vendor-rpc or brightness-zero as the preferred route. Both bl_power routes ask
 * the helper first and use `su` only when no helper answers at all (a helper refusal degrades to
 * brightness, never to `su`), and read `bl_power` from the helper only, so repeated observation never
 * starts a root shell; screen-timeout falls through to device-admin and then the visible dim;
 * accessibility-lock is opt-in per profile and falls through to device-admin and then the visible dim;
 * an explicit brightness-zero profile never probes a privileged actuator.
 *
 * Whether a screen-off that goes through the keyguard (`DevicePolicyManager.lockNow()`, or any route
 * that leaves Android noninteractive) is acceptable depends on the panel, not on a fixed rule. On a
 * vanilla or Google Play build that may carry a PIN, it means the PIN on every wake; on a vendor shell
 * that hides Android entirely (the Meta Portal) there is normally no credential and it is the only
 * rootless way to a dark screen. So the profile picks the route, the panel's live keyguard state
 * decides the consequence, and diagnostics report a PIN-on-wake rather than this class guessing. The
 * collaborators are seamed ([Backlight], [ScreenPower], [RootShell], [Daemon], [WakeTap],
 * [DisplacedScreenTimeout]) so the never-blank logic is unit-testable without a device.
 *
 * **Never-blank guarantee: ha-paneld must always be able to undo its own screen-off.** How that is
 * guaranteed is a property of the route, and the two families differ:
 *
 * - The bl_power and brightness routes leave the device Awake, so the dashboard stays foreground and
 *   ha-paneld cannot see a wake tap itself. Each real off therefore arms a [WakeTap] (a consuming
 *   touch overlay) and a tap re-lights the panel without reaching the dashboard. If that cannot be confirmed ([WakeTap.arm] returns
 *   false), the off degrades to a visible dim rather than a true dark, so the panel can never look
 *   bricked — the failure mode that stranded a freshly-provisioned panel dark and touch-dead.
 * - [ScreenOff.KEYEVENT] puts Android itself noninteractive, which is a first-class platform state
 *   rather than a backlight ha-paneld blanked behind the framework's back. Its way back is
 *   [ScreenPower.pulseWake] — a wakelock with `ACQUIRE_CAUSES_WAKEUP` that needs no privilege at all,
 *   so it survives root and the helper daemon both disappearing, which the bl_power routes' way back
 *   does not. The touch overlay is deliberately NOT armed on this route: a noninteractive device does
 *   not dispatch touches to windows, so arming it would claim a local wake the route cannot provide.
 *   **Local touch wake on this route is a platform property, declared by the profile rather than
 *   probed** (`hardware.local_wake`, read as [io.panelassistant.android.device.DeviceProfile.localWake]; the same rule as
 *   `hasNativeNavbar`). It informs what the owner is told and changes no behaviour here: where the touchscreen is a kernel wake source
 *   Android wakes itself and [reconcilePhysicalWake] adopts that wake; where it is not, Home Assistant
 *   is the way back. This is the only route on which a wake can reach the panel without passing
 *   through [wake], so it is the reason that adoption has to be reachable from a plain platform
 *   screen-on broadcast and not only from the state sync tick — see [reconcilePhysicalWake]. The route
 *   also refuses to sleep a device with a configured credential
 *   ([ScreenPower.isDeviceSecure]): it exists for rooted boards where nothing else reports the PIN.
 * - [ScreenOff.SCREEN_TIMEOUT], [ScreenOff.DEVICE_ADMIN] and [ScreenOff.ACCESSIBILITY_LOCK] reach the
 *   same noninteractive state with no privilege and share the keyevent route's way back (the wakelock
 *   pulse, and adoption of a platform wake through [reconcilePhysicalWake]); the overlay is not armed
 *   for the same reason. Screen-timeout stops the renderer holding the screen on, writes a short
 *   `SCREEN_OFF_TIMEOUT` and waits for Android to sleep; the displaced value is restored on every wake
 *   and at the next construction, so a crash cannot leave the short timeout in force. A set
 *   `stay_on_while_plugged_in` would keep Android awake regardless, so with `WRITE_SECURE_SETTINGS` it
 *   is cleared for the sleep and restored with the timeout; without that grant the route does not wait
 *   at all. When `WRITE_SETTINGS` is missing, stay-on cannot be cleared, or the timeout does not take,
 *   it falls back to `lockNow()` if the app is an active device admin, else to the visible dim (it does
 *   not automatically enter `GLOBAL_ACTION_LOCK_SCREEN` so existing Portal/Shelly profiles keep their
 *   visible-dim safety bound until live touch and proximity wake are proven). Explicit
 *   [ScreenOff.ACCESSIBILITY_LOCK] calls `GLOBAL_ACTION_LOCK_SCREEN` (API 28+) through the connected
 *   accessibility service, falling back to `lockNow()` then the visible dim. These routes sleep a
 *   secured device too and record the PIN-on-wake consequence in the selection reason.
 * - [ScreenOff.VENDOR_RPC] asks the vendor's system app ([VendorScreen], Shelly's Stargate) to blank
 *   the backlight. Android stays interactive, so it belongs to the backlight family: the touch overlay
 *   is armed first, and the off counts once the backlight node reads dark, or once the vendor answered
 *   where the node cannot be read. Otherwise it undoes whatever may have applied (vendor relight and a
 *   setting change) and takes the screen-timeout chain above only once the node reads lit; while
 *   darkness may remain it keeps the touch wake and owns the off itself. The vendor writes the node
 *   behind Android's back and relights to a level of its own, so every wake then changes
 *   `SCREEN_BRIGHTNESS` to the app's level, which makes Android drive the node again, and holds it
 *   there for a few seconds against a late vendor write; that also relights a panel whose vendor no
 *   longer answers.
 */
class ScreenController(
    private val backlight: Backlight,
    private val power: ScreenPower,
    private val root: RootShell = Su,
    private val daemon: Daemon = HelperClient,
    private val wakeTap: WakeTap = NoWakeTap,
    route: ScreenOff,
    /** Bounded wait between interactivity read-backs. Seamed so tests confirm without real time. */
    private val nap: (Long) -> Unit = { Thread.sleep(it) },
    private val displacedTimeout: DisplacedScreenTimeout = InMemoryDisplacedScreenTimeout(),
    /** Count of touches the renderer has seen. A change during the screen-timeout wait means a person
     *  is using the panel, which cancels the off rather than failing it. */
    private val touchCount: () -> Long = { BuiltinDashboard.touchCount },
    private val vendor: VendorScreen = NoVendorScreen,
    /** A screensaver keeps the panel interactive and lit, so an ON would otherwise leave it in front. */
    private val accessibility: AccessibilityActions = PanelAccessibilityService,
    /** Re-evaluates the declared route on package replacement and before each sleep. */
    private val resolveRoute: () -> ScreenOff = { route },
    /** Null refuses displacement. Otherwise undo a fresh capture only if the short write is refused. */
    private val beforeTimeoutDisplaced: (DisplacedScreenTimeout) -> (() -> Unit)? = { {} },
    /** Called after a displaced `SCREEN_OFF_TIMEOUT` is restored, so Portal standby custody can re-settle. */
    private val onDisplacedTimeoutRestored: () -> Unit = {},
    /** Monotonic clock in ms so slow backlight reads count against settle deadlines; seamed for virtual-clock tests. */
    private val elapsedRealtimeMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    @Volatile private var currentRoute: ScreenOff = route
    private val route: ScreenOff get() = currentRoute

    /** Re-evaluate the declared screen-off route (e.g. after a live vendor app replacement). */
    fun refreshRoute() = synchronized(this) {
        currentRoute = resolveRoute()
    }
    init {
        // A process that died while the screen-timeout route had the panel asleep left its short
        // timeout in force. Put the original back before anything else reads the setting.
        restoreDisplacedTimeout()
    }

    // Last known "on" level, used by the brightness and vendor wakes. Survives an off/on cycle and, through
    // the durable store, a process replacement: an off records it before it blanks and a wake clears it, so
    // a process that inherits the dark relights where the replaced one would have. Without a record (a lit
    // start, or a dark left by an older build), the commanded setting is the owner's level when positive.
    // Read lazily: the constructor touches no hardware, and a wake reads the setting it is about to restore.
    @Volatile private var rememberedLevel: Int? = displacedTimeout.displacedOnLevel.takeIf { it in 1..255 }
    private var savedLevel: Int
        get() = rememberedLevel ?: backlight.getCommanded().takeIf { it in 1..255 } ?: DEFAULT_ON
        set(value) { rememberedLevel = value }

    // Set while a refused off holds the panel at the never-blank floor (including inherited across a
    // restart when a follow-up off went dark from that floor), so a following off or adoption keeps
    // the owner's level rather than taking that floor as one. Cleared once the off ends.
    private var heldAtFloor = displacedTimeout.displacedOnLevelFromFloor

    // This process started over a replaced process's recorded off and has not yet seen the panel lit. Only then
    // do vendor-up and the vendor hold take a dark node for that off; a record left by a failed clear never does.
    // Vendor-rpc only: a profile may name a vendor service beside another off route, whose dark is its own.
    @Volatile private var inheritedOff = route == ScreenOff.VENDOR_RPC && rememberedLevel != null

    // True when this process or a replaced process may have left bl_power powered off (4). Cleared only when
    // bl_power is positively confirmed on (SCREEN ON == OK, su bl_power 0, or BLPOWER == 0). Keeps lost-reply
    // and post-restart bl_power=4 states safe while letting unrooted panels that never touched bl_power work
    // cleanly through lit brightness changes and degraded brightness-zero off/wake cycles.
    @Volatile private var blPowerMayBeOff = route.isBlPower() && displacedTimeout.displacedBlPowerOff
    // True once a privileged bl_power transport answered or ran in this process, distinguishing a panel whose
    // helper vanished mid-session from an unrooted panel that never had one.
    @Volatile private var privilegedTransportObserved = false

    /** The level an off starting at [reading] should restore: the reading, unless it is this app's own floor
     *  still standing. A newer positive setting, made while the panel was held there, is the owner's level.
     *  The hold itself lasts until the off ends, so a second refused off cannot take its own floor. */
    /**
     * What an off starting now reads as the owner's level: [effective] (the node) or the commanded setting, as the
     * route measures it. While a refused off holds the floor, a fresh positive setting wins, else the node, so an
     * owner change to either survives the retry.
     */
    private fun offStartReading(effective: Boolean, fallbackToCommanded: Boolean = false): Int {
        if (heldAtFloor) {
            val commanded = backlight.getCommanded()
            return if (commanded > 0 && commanded != NO_WAKE_DIM) commanded else backlight.getFreshBrightness()
        }
        return if (effective) {
            backlight.getFreshBrightness().takeIf { it > 0 || !fallbackToCommanded } ?: backlight.getCommanded()
        } else {
            backlight.getCommanded()
        }
    }

    private fun noteOffStartLevel(reading: Int) {
        if (reading <= 0 || (heldAtFloor && reading == NO_WAKE_DIM)) return
        savedLevel = reading
    }

    /** Drop the floor hold when the owner has already moved both setting and backlight off it. */
    private fun refreshHeldAtFloor() {
        if (!heldAtFloor) return
        val commanded = backlight.getCommanded()
        val fresh = backlight.getFreshBrightness()
        if (commanded > 0 && commanded != NO_WAKE_DIM && fresh > 0 && fresh != NO_WAKE_DIM) {
            savedLevel = commanded
            heldAtFloor = false
        }
    }

    /** Level to restore when ending a floor dim: a newer positive non-floor setting wins over [savedLevel]. */
    private fun floorRestoreLevel(commanded: Int = backlight.getCommanded()): Int =
        if (commanded > 0 && commanded != NO_WAKE_DIM) commanded.coerceAtLeast(MIN_ON)
        else savedLevel.coerceAtLeast(MIN_ON)

    /** Level to restore on wake: with an off in force (in-process or an inherited dark vendor off),
     *  restore the off's saved level (or [floorRestoreLevel] if held at the floor); with no off in
     *  force, prefer Android's current positive setting over any stale [rememberedLevel]. */
    private fun wakeRestoreLevel(): Int = when {
        heldAtFloor -> floorRestoreLevel()
        intendedOff -> savedLevel.coerceAtLeast(MIN_ON)
        inheritedOff && (route != ScreenOff.VENDOR_RPC || vendor.lit() != true) -> savedLevel.coerceAtLeast(MIN_ON)
        else -> (backlight.getCommanded().takeIf { it in 1..255 } ?: savedLevel).coerceAtLeast(MIN_ON)
    }

    /** Undo a brightness lowering left by an earlier off (floor dim, or raw-zero on a bl_power route),
     *  keeping any newer level written since unless [forceSaved] (ending an active brightness-zero off). */
    private fun restoreLoweredBrightness(forceSaved: Boolean = false): Boolean {
        val commanded = backlight.getCommanded()
        val fresh = backlight.getFreshBrightness()
        val stillAtFloor = heldAtFloor && (commanded == NO_WAKE_DIM || fresh == NO_WAKE_DIM)
        val zeroOnBlPower = route.isBlPower() && (commanded <= 0 || fresh <= 0)
        if (!forceSaved && !stillAtFloor && !zeroOnBlPower) return false
        val level = when {
            forceSaved -> savedLevel.coerceAtLeast(MIN_ON)
            stillAtFloor -> floorRestoreLevel(commanded)
            commanded > 0 -> commanded.coerceAtLeast(MIN_ON)
            else -> savedLevel.coerceAtLeast(MIN_ON)
        }
        backlight.setBrightness(level)
        return true
    }

    /** The off this record belonged to ended: a later process starting lit takes the commanded level. */
    private fun clearOnLevelRecord() {
        heldAtFloor = false
        inheritedOff = false  // any wake, app or physical, ends what this process inherited
        if (displacedTimeout.displacedOnLevel != -1 || displacedTimeout.displacedOnLevelFromFloor) {
            runCatching { displacedTimeout.recordDisplacedOnLevel(-1, fromFloor = false) }
        }
    }

    /** Record [savedLevel] for a replacing process; false when it did not commit. Under this monitor. */
    private fun recordOnLevel(fromFloor: Boolean = false): Boolean =
        runCatching { displacedTimeout.recordDisplacedOnLevel(savedLevel, fromFloor) }
            .onFailure { Log.w(TAG, "could not record the on level", it) }
            .getOrDefault(false)

    /** Durably record whether `bl_power` may be powered off; false when it did not commit. Under this monitor. */
    private fun recordBlPowerOff(off: Boolean): Boolean =
        runCatching { displacedTimeout.recordDisplacedBlPowerOff(off) }
            .onFailure { Log.w(TAG, "could not record bl_power off state", it) }
            .getOrDefault(false)

    private fun noteBlPowerMayBeOff() {
        privilegedTransportObserved = true
        blPowerMayBeOff = true
        if (!displacedTimeout.displacedBlPowerOff) recordBlPowerOff(true)
    }

    private fun clearBlPowerOffRecord() {
        blPowerMayBeOff = false
        if (displacedTimeout.displacedBlPowerOff) {
            recordBlPowerOff(false)
        }
    }

    /** Invoked after a LOCAL touch-wake. A non-null epoch proves that this exact physical tap woke the
     * automatic OFF generation; null means it woke a manual OFF and must never train auto-sleep. */
    @Volatile var onWakeByTap: ((AutomaticOffEpoch?) -> Unit)? = null
    /** Invoked after every completed physical wake. Keep callbacks non-blocking; the service schedules
     * auto-brightness reconciliation away from this serialized screen transition. */
    @Volatile var onWakeCompleted: (() -> Unit)? = null

    /** Let the sleep policy reconsider a deadline that passed while the panel had to stay visible. */
    @Volatile var onVisibleHoldsReleased: (() -> Unit)? = null

    // True only between a genuine screen-off and the next wake. The never-blank watchdog uses this to
    // tell a USER-intended dark screen (leave it) from an unintended one (re-light it) — so a stray/
    // stale screen-off can never strand the panel dark, but a deliberate "screen off" still stays off.
    @Volatile private var intendedOff = false
    @Volatile private var appliedOffRoute: ScreenOff? = null
    @Volatile private var brightnessZeroOff = false // guarded by this transition monitor; excludes a visible safety dim
    private var vendorOverlayPossible = false // guarded by this transition monitor; true while an undismissed vendor off overlay may remain
    private var startupSuBlPowerReadUsed = false  // guarded by this monitor (adoptInheritedDark)
    // Durable report of the last off, kept across wake unlike [appliedOffRoute] above (which exists
    // only while intentionally off). [routeSelection] reads these two directly rather than probing.
    @Volatile private var lastSelectedRoute: ScreenOff? = null
    @Volatile private var lastSelectionReason: String = REASON_UNEXERCISED
    private val stateGeneration = AtomicLong()
    @Volatile private var intendedOffGeneration = 0L
    /** [PanelEventOrder] when the current screen-off was applied; 0 for an off this process did not apply. */
    private var intendedOffOrder = 0L
    @Volatile private var observedDarkGeneration = 0L
    /** Off generation whose wake went unconfirmed on a bl_power route; keeps restored levels unknown and lets [recoverUnexpectedDark] relight once the helper returns. */
    @Volatile private var pendingWakeGeneration = 0L
    private var rendererAsleep = false // guarded by this transition monitor
    private var pendingExplicitVendorLevel: Int? = null // guarded by this transition monitor; carried from ensureOn(target) to applyExplicitBrightness
    @Volatile private var automaticOffGeneration = 0L
    private val admissionClosed = AtomicBoolean(false)
    private val visibleHolds = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

    /** A service-owned interactive journey temporarily refuses every app-controlled off route. */
    @Synchronized
    fun acquireVisibleHold(owner: Any): Boolean {
        if (admissionClosed.get()) return false
        if (ensureOn() == WakeOutcome.ACTUATION_FAILED) return false
        return synchronized(visibleHolds) {
            if (admissionClosed.get()) false else {
                visibleHolds.add(owner)
                true
            }
        }
    }

    /** Release does not restore an earlier dark state; ordinary policy may sleep again afterwards. */
    @Synchronized
    fun releaseVisibleHold(owner: Any) {
        val last = synchronized(visibleHolds) { visibleHolds.remove(owner) && visibleHolds.isEmpty() }
        if (last) onVisibleHoldsReleased?.invoke()
    }

    fun isOn(): Boolean = power.isInteractive()

    /** Whether the last screen state ha-paneld set was a deliberate off (vs. never-asked / woken). */
    fun isIntendedOff(): Boolean = intendedOff

    /** Whether the current intentional off is confirmed dark rather than a visible floor dim after a refused off. */
    @Synchronized
    fun isConfirmedDark(): Boolean = intendedOff && intendedOffGeneration != 0L && observedDarkGeneration == intendedOffGeneration

    /** Ensure a lit panel without a confirmed dark off never keeps a frozen dashboard. */
    @Synchronized
    fun ensureDashboardAwake() {
        if (!isConfirmedDark() && (rendererAsleep || !BuiltinDashboard.screenAwakeNow)) {
            rendererAsleep = false
            BuiltinDashboard.onScreenAwake(true)
        }
    }

    /** What the screen-timeout sleep this controller currently holds displaced, or null while it holds
     *  none: from before the first temporary settings write through the last restore attempt, whatever
     *  the screen intent and route say meanwhile. A record left by a failed restore is not configured state,
     *  whether the panel is awake or a later off fell back to another route: the live values are then what
     *  the panel runs. */
    fun heldSleepRecord(): DisplacedScreenTimeout? = displacedTimeout.takeIf { timeoutDisplaced }

    /** [read] the held record and the live settings as one observation: retried when a displacement began or
     *  ended during it, so a read starting before sleep cannot report either temporary setting. */
    fun <T> readWithHeldSleepRecord(read: (DisplacedScreenTimeout?) -> T): T {
        while (true) {
            val changes = displacementChanges
            val value = read(heldSleepRecord())
            if (displacementChanges == changes) return value
        }
    }

    /** The configured timeout and stay-on mask as Power Safety judges them: one coherent read with the held record. */
    fun configuredSleepSettings(): ConfiguredSleepSettings = readWithHeldSleepRecord { held ->
        ConfiguredSleepSettings(
            screenOffTimeoutMs = configuredDuringSleep(held?.displacedMs ?: -1, power.screenOffTimeoutMs().takeIf { it >= 0 }),
            stayOnWhilePluggedIn = configuredDuringSleep(
                held?.displacedStayOnMask ?: -1, power.stayOnWhilePluggedInMask().takeIf { it >= 0 },
            ),
        )
    }

    @Volatile private var timeoutDisplaced = false
    @Volatile private var displacementChanges = 0L

    /** Under this monitor. */
    private fun setTimeoutDisplaced(displaced: Boolean) {
        if (timeoutDisplaced == displaced) return
        timeoutDisplaced = displaced
        displacementChanges++
    }

    /** Keep the held/live timeout choice and its write atomic with sleep and wake restoration. */
    @Synchronized
    fun updateScreenOffTimeout(apply: (DisplacedScreenTimeout?) -> Boolean): Boolean =
        apply(heldSleepRecord())

    /**
     * Declared route (the profile's preference) versus what the last actual off applied, and why they
     * differ. A pure read of durable state recorded at the last [sleepInternal] — it never probes su or
     * the helper daemon, so calling this is always safe from a diagnostics render.
     */
    fun routeSelection(): RouteSelection = RouteSelection(route, lastSelectedRoute, lastSelectionReason)

    private fun recordSelection(selected: ScreenOff, reason: String) {
        lastSelectedRoute = selected
        lastSelectionReason = reason
    }

    /** Serialize a brightness write with screen transitions. Either the write completes before a later
     * sleep (which then wins), or an already-intended off rejects it; ALS can never relight an OFF panel. */
    @Synchronized
    fun actuateBrightnessIfOn(action: () -> Unit): Boolean {
        if (intendedOff || admissionClosed.get()) return false
        action()
        if (!inheritedOff && !heldAtFloor) backlight.getCommanded().takeIf { it in 1..255 }?.let { savedLevel = it }
        return true
    }

    /** A live approach restores idle brightness only on a proven lit screen; it never owns a wake. */
    @Synchronized
    fun brightenForPresence(admit: () -> Boolean): Boolean {
        if (intendedOff || admissionClosed.get() || !power.isInteractive() || observedLit() != true) return false
        if (!admit()) return false
        return power.brightenWhileOn()
    }

    /** While intentionally asleep via an Android-sleep fallback (e.g. vendor-rpc falling back to
     *  screen-timeout, device-admin or accessibility-lock), Android interactivity is the live state. */
    private fun observationRoute(): ScreenOff =
        if (intendedOff && appliedOffRoute?.sleepsAndroid == true) appliedOffRoute ?: route else route

    /** Best-effort: is the backlight actually dark? bl_power 4=off/0=on (root/daemon panels); else the
     *  brightness-fallback path where 0 == off. Unknown → false (never re-light on a guess). */
    fun observedDark(): Boolean? {
        val effective = { backlight.getBrightness().takeIf { it >= 0 }?.let { it <= 0 } }
        fun fromPower(power: Int): Boolean? {
            // A powered backlight with an effective level of zero is still physically dark.
            return if (power == 0) effective() else true
        }
        return when (observationRoute()) {
            // Without a bl_power reading, a zero level is still dark; a positive one proves nothing while
            // this controller or a replaced process may hold the backlight powered down or awaits wake
            // confirmation, so it is unknown rather than lit. Treating it as lit would let the state tick
            // adopt a false wake and disarm the touch wake on a dark panel.
            ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER -> observedBlPower()?.let(::fromPower)
                ?: effective().takeUnless { it == false && (holdsBlPowerOff() || hasPendingWake() || blPowerMayBeOff) }
            // Android's own interactivity IS this route's screen state; there is no backlight node to
            // read and no third "unknown" answer to give.
            ScreenOff.KEYEVENT, ScreenOff.SCREEN_TIMEOUT, ScreenOff.DEVICE_ADMIN, ScreenOff.ACCESSIBILITY_LOCK ->
                !power.isInteractive()
            ScreenOff.BRIGHTNESS_ZERO -> effective()
            // The node, never the setting: the vendor blanks the node and leaves SCREEN_BRIGHTNESS lit.
            ScreenOff.VENDOR_RPC -> vendor.lit()?.not()
        }
    }

    /**
     * Affirmative proof that the screen is physically lit for a process handoff. Unlike [observedDark],
     * privileged bl_power profiles never degrade to brightness-only evidence: a positive level cannot
     * prove visibility while the panel's backlight power remains off.
     */
    fun observedLit(): Boolean? {
        val effectiveLit = { backlight.getBrightness().takeIf { it >= 0 }?.let { it > 0 } }
        return when (observationRoute()) {
            ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER -> observedBlPower()?.let { powerState ->
                if (powerState == 0) effectiveLit() else false
            }
            ScreenOff.KEYEVENT, ScreenOff.SCREEN_TIMEOUT, ScreenOff.DEVICE_ADMIN, ScreenOff.ACCESSIBILITY_LOCK ->
                power.isInteractive()
            ScreenOff.BRIGHTNESS_ZERO -> effectiveLit()
            ScreenOff.VENDOR_RPC -> vendor.lit()?.let { it && power.isInteractive() }
        }
    }

    // Helper only on both bl_power routes: this read repeats every state tick, never-blank check and
    // reconcile, and repeated root reads never use su (maintainer rule, 2026-11-05). No answer is unknown.
    private fun observedBlPower(): Int? = when (route) {
        ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER ->
            daemon.send("BLPOWER")?.trim()?.toIntOrNull()?.takeIf { it in 0..4 }?.also {
                privilegedTransportObserved = true
                if (it != 0) blPowerMayBeOff = true
            }
        ScreenOff.KEYEVENT, ScreenOff.SCREEN_TIMEOUT, ScreenOff.DEVICE_ADMIN, ScreenOff.ACCESSIBILITY_LOCK,
        ScreenOff.BRIGHTNESS_ZERO, ScreenOff.VENDOR_RPC -> null
    }

    /** Startup adoption's darkness check. Without a helper `BLPOWER` answer, a positive level cannot rule
     *  out a backlight a replaced process powered down through su, so one su read of `bl_power` is made,
     *  once per process: rare by construction, and never on a tick. */
    private fun inheritedDark(): Boolean {
        if (observedBlPower() == null && !startupSuBlPowerReadUsed) {
            startupSuBlPowerReadUsed = true
            val power = root.runOutput(blPowerRead())?.trim()?.toIntOrNull()?.takeIf { it in 0..4 }
            if (power != null) {
                if (power != 0) {
                    noteBlPowerMayBeOff()
                    return true
                }
                privilegedTransportObserved = true
                clearBlPowerOffRecord()
            }
        }
        return observedDark() == true
    }

    private fun ScreenOff.isBlPower(): Boolean =
        this == ScreenOff.DAEMON_BLPOWER || this == ScreenOff.SU_BLPOWER

    private fun holdsBlPowerOff(): Boolean =
        intendedOff && appliedOffRoute?.isBlPower() == true

    private fun hasPendingWake(): Boolean =
        intendedOff && pendingWakeGeneration != 0L && pendingWakeGeneration == intendedOffGeneration

    /** Whether an unreadable bl_power reading must block already-lit short-circuiting and wake
     *  completion: true whenever this process or a replaced process may hold bl_power=4, or when a
     *  previously observed privileged transport vanished outside an owned brightness-zero off. */
    private fun requiresBlPowerProof(): Boolean =
        route.isBlPower() && (
            holdsBlPowerOff() ||
            blPowerMayBeOff ||
            hasPendingWake() ||
            (privilegedTransportObserved && !(intendedOff && appliedOffRoute == ScreenOff.BRIGHTNESS_ZERO && brightnessZeroOff))
        )

    /** Whether the current off degraded to the visible never-blank floor rather than a dark-capable off. */
    private fun isVisibleFloorDim(): Boolean =
        intendedOff && appliedOffRoute == ScreenOff.BRIGHTNESS_ZERO && !brightnessZeroOff

    /** Whether a vendor screen-off overlay may still be active until explicitly dismissed. */
    private fun hasPossibleVendorOverlay(): Boolean =
        route == ScreenOff.VENDOR_RPC && (vendorOverlayPossible || inheritedOff)

    /** Cautious boolean used by the never-blank watchdog: unknown is not grounds to alter hardware. */
    fun looksDark(): Boolean = observedDark() == true

    /** Recover only a dark backlight on an otherwise interactive panel. A non-interactive device has
     * entered Android's normal screen sleep and must not be woken by the periodic never-blank guard.
     * That rule is what makes the watchdog inert on [ScreenOff.KEYEVENT], where "dark" IS
     * noninteractive: the guard exists to undo a backlight ha-paneld blanked behind the framework's
     * back, and it must not start fighting Android's own sleep to reach a route that has none.
     * The potentially slow hardware observation stays outside the transition monitor; its generation
     * is then admitted atomically with the wake so a concurrent explicit screen-off always wins. */
    fun recoverUnexpectedDark(): Boolean {
        if ((intendedOff && !hasPendingWake() && !isVisibleFloorDim()) || admissionClosed.get() || !power.isInteractive()) return false
        val observedGeneration = stateGeneration.get()
        if (!looksDark()) return false
        return recoverUnexpectedDark(observedGeneration)
    }

    @Synchronized
    private fun recoverUnexpectedDark(observedGeneration: Long): Boolean {
        if (
            (intendedOff && !hasPendingWake() && !isVisibleFloorDim()) || admissionClosed.get() ||
            stateGeneration.get() != observedGeneration || !power.isInteractive()
        ) return false
        // Brightness writes do not represent a screen-state generation, so fresh readback is the final
        // authority: a newer positive write must win over the stale dark observation made above.
        if (!looksDark() || !power.isInteractive()) return false
        return wake()
    }

    /**
     * Startup only: take ownership of a backlight that a replaced process left powered off. An update
     * install kills the old process without [close], so its deliberate off survives in the hardware but
     * not in [intendedOff], and the never-blank guard would relight a panel nobody asked to wake. Only
     * the bl_power routes can be inherited this way, and only with a touch wake to arm; anything less
     * is left to the guard. Returns the automatic epoch when [automatic], else null.
     */
    fun adoptInheritedDark(automatic: Boolean, onWoken: () -> Unit = {}): AutomaticOffEpoch? {
        var woke = false
        val adopted = synchronized(this) {
            if (route != ScreenOff.DAEMON_BLPOWER && route != ScreenOff.SU_BLPOWER) return null
            if (intendedOff || admissionClosed.get() || !wakeTap.canArm() || !power.isInteractive()) return null
            if (!inheritedDark()) return null
            val outcome = sleepInternal(automatic)
            // A refused or degraded off would leave a dark backlight marked intended with no way back.
            if (outcome != SleepOutcome.APPLIED || appliedOffRoute?.isBlPower() != true) {
                woke = if (intendedOff) wake() else false
                // No inherited OFF was adopted. Leave the startup retry and never-blank guard free
                // to recover a backlight whose consuming overlay could not yet attach.
                stateGeneration.incrementAndGet()
                intendedOffGeneration = 0L
                observedDarkGeneration = 0L
                pendingWakeGeneration = 0L
                automaticOffGeneration = 0L
                intendedOff = false
                brightnessZeroOff = false
                vendorOverlayPossible = false
                appliedOffRoute = null
                wakeTap.disarm()
                rendererAsleep = false
                BuiltinDashboard.onScreenAwake(true)
                return@synchronized null
            }
            Log.i(TAG, "adopted a dark screen left by a replaced process (automatic=$automatic)")
            automaticEpochOrNull()
        }
        if (woke) onWoken()
        return adopted
    }

    /** Record an explicit brightness so the fallback off/on restores to it. */
    fun noteLevel(level: Int) {
        if (level > 0) savedLevel = level.coerceIn(1, 255)
    }

    /**
     * Record the level a bare ON found after its wake, unless an off has overtaken that ON: the off already
     * recorded the level it darkened from, and a setting read afterwards (the vendor route leaves it at the
     * pre-off value) is not a newer owner level. Ordered against the off by this controller's lock.
     */
    @Synchronized
    fun noteObservedLevel(level: Int) {
        if (!intendedOff) noteLevel(level)
    }

    @Synchronized
    fun sleep(): SleepOutcome = sleepInternal(automatic = false)

    /**
     * Turn the screen off on behalf of an automatic policy and return ownership of that exact epoch.
     * If the screen is already intentionally off, the existing (possibly manual) owner wins and no
     * epoch is returned. This prevents an automatic controller from adopting and later waking a manual
     * screen-off.
     */
    @Synchronized
    fun sleepAutomatically(): AutomaticOffEpoch? =
        if (sleepInternal(automatic = true) == SleepOutcome.APPLIED) automaticEpochOrNull() else null

    /** A refused off may still have dimmed the screen. Keep its recovery separate from sleep proof. */
    @Synchronized
    fun automaticRecoveryEpoch(): AutomaticOffEpoch? = automaticEpochOrNull()

    private fun sleepInternal(automatic: Boolean): SleepOutcome {
        var androidSleepRefusal: String? = null
        var helperRefusedOff = false
        if (admissionClosed.get() || synchronized(visibleHolds) { visibleHolds.isNotEmpty() } || (automatic && intendedOff)) return SleepOutcome.REFUSED
        pendingWakeGeneration = 0L
        // A repeat of an established vendor off: until the node reads lit, the panel is still under that off.
        // Live vendor-app updates (e.g. Shelly Stargate 2.8.5 -> 2.8.6 without reboot) can change the
        // safe screen-off route while the service stays alive; re-evaluate before acting.
        currentRoute = resolveRoute()
        val repeatsVendorOff = intendedOff && (appliedOffRoute == ScreenOff.VENDOR_RPC || vendorOverlayPossible)
        val priorBlPowerRoute = appliedOffRoute?.takeIf { intendedOff && it.isBlPower() }
        val priorBrightnessZeroOff = intendedOff && brightnessZeroOff
        val unresolvedLitVendorOff =
            repeatsVendorOff && observedDarkGeneration == 0L && lastSelectionReason == REASON_VENDOR_UNRESOLVED
        // Never go dark without a guaranteed way back. Which guarantee applies is a property of the
        // route (see the class KDoc): the backlight families need a touch overlay, because they leave
        // Android interactive and cannot see the wake tap themselves, and a real off without one would
        // strand the panel dark and touch-dead — the "looks bricked" failure this rule exists for. The
        // keyevent route brings its own unprivileged wake instead, and refuses only where a device
        // credential would stand between that wake and the dashboard.
        val wakeTapGeneration = stateGeneration.get() + 1L
        val wakeTapAutomaticEpoch = if (automatic) AutomaticOffEpoch(wakeTapGeneration) else null
        val refusal = when (route) {
            // Android's own sleep is undone by the unprivileged wakelock pulse in wake(), so this
            // route brings its own guarantee and never arms the overlay (see the class KDoc). The one
            // thing that can put a barrier in front of the dashboard on the way back is a configured
            // credential, so a secured device is refused rather than slept.
            ScreenOff.KEYEVENT ->
                if (power.isDeviceSecure()) "a device credential would gate the wake" else null
            // Same unprivileged way back as keyevent. A credential is reported, not refused: whether a
            // PIN on wake is acceptable is the panel owner's call (see the class KDoc).
            ScreenOff.SCREEN_TIMEOUT, ScreenOff.DEVICE_ADMIN, ScreenOff.ACCESSIBILITY_LOCK -> null
            else -> if (
                wakeTap.canArm() && wakeTap.arm {
                    // A touch observer may hand work to another thread. By the time that worker runs,
                    // a manual command or a later automatic transition may own a different OFF epoch.
                    // Never let the old tap wake that newer state: retain and prove the exact epoch
                    // armed here.
                    if (wakeIfStillDark(wakeTapGeneration) == WakeOutcome.WOKEN) {
                        onWakeByTap?.invoke(wakeTapAutomaticEpoch)
                    }
                }
            ) null else "no touch-to-wake"
        }
        var alreadyDimmedToFloor = false
        var keepWakeTapGeneration = false
        if (refusal != null) {
            when {
                route.isBlPower() -> {
                    if (
                        priorBlPowerRoute != null || observedBlPower() != 0 ||
                        backlight.getFreshBrightness() <= 0 || (intendedOff && backlight.getCommanded() <= 0)
                    ) {
                        // Keep any earlier off or unowned dark/uncertain bl_power panel intact: only a
                        // panel proven lit (bl_power == 0, positive brightness, and no active raw-zero
                        // target) may dim to floor, so an unowned bl_power=4 panel or mid-down-ramp
                        // brightness-zero fallback keeps its current state and valid wake tap.
                        Log.w(TAG, "bl_power screen-off with $refusal while dark, down-ramping, or power uncertain — keeping current state")
                        return SleepOutcome.REFUSED
                    }
                    // Panel is proven lit (bl_power == 0, brightness > 0, positive target): disarm any
                    // stale wake overlay left by an earlier fallback before advancing stateGeneration.
                    wakeTap.disarm()
                }
                route == ScreenOff.BRIGHTNESS_ZERO -> {
                    if (
                        intendedOff &&
                        (!power.isInteractive() || backlight.getFreshBrightness() <= 0 || backlight.getCommanded() <= 0)
                    ) {
                        if (!power.isInteractive()) {
                            Log.w(TAG, "brightness-zero screen-off with $refusal while asleep — keeping earlier off")
                            return SleepOutcome.REFUSED
                        }
                        noteOffStartLevel(offStartReading(effective = false))
                        backlight.setBrightness(NO_WAKE_DIM)
                        val fresh = backlight.getFreshBrightness()
                        val commanded = backlight.getCommanded()
                        if (fresh <= 0 && commanded <= 0) {
                            Log.w(TAG, "brightness-zero screen-off with $refusal could not light floor — keeping earlier off")
                            return SleepOutcome.REFUSED
                        }
                        if (fresh > 0 && commanded > 0) {
                            wakeTap.disarm()
                        } else {
                            // Either ramping up from 0 or still holding a 0 setting target (mid
                            // down-ramp / denied setting write): keep the earlier generation so
                            // its armed wake tap stays valid until the floor is proven to hold.
                            keepWakeTapGeneration = true
                        }
                        alreadyDimmedToFloor = true
                    } else {
                        wakeTap.disarm()
                    }
                }
                route == ScreenOff.VENDOR_RPC -> {
                    if (repeatsVendorOff || inheritedOff) {
                        // Dismiss any active or inherited vendor off before falling back to Android
                        // sleep or floor dim; if the vendor refuses or the panel stays dark, keep
                        // the earlier off and its valid wake tap intact.
                        if (!undoVendorOffToLit()) {
                            Log.w(TAG, "vendor screen-off with $refusal could not dismiss earlier off — keeping earlier off")
                            return SleepOutcome.REFUSED
                        }
                        if (intendedOff && hasPossibleVendorOverlay()) keepWakeTapGeneration = true
                    } else if (vendor.lit() == false) {
                        // Never invalidate an armed retryVendorWake tap on a known-dark panel.
                        Log.w(TAG, "vendor screen-off with $refusal while dark — keeping current state")
                        return SleepOutcome.REFUSED
                    } else {
                        wakeTap.disarm()
                    }
                }
            }
        }
        if (!keepWakeTapGeneration) {
            intendedOffGeneration = stateGeneration.incrementAndGet()
        }
        pendingExplicitVendorLevel = null
        intendedOffOrder = PanelEventOrder.next()
        automaticOffGeneration = if (automatic) intendedOffGeneration else 0L
        observedDarkGeneration = 0L
        brightnessZeroOff = false
        intendedOff = true
        refreshHeldAtFloor()
        if (refusal != null && route != ScreenOff.VENDOR_RPC) {
            return dimToFloor(refusal, dimmed = alreadyDimmedToFloor)
        }
        // Guaranteed locally wakeable: arm the tap, then power the backlight off for real. Every route below
        // that powers the display off freezes the WebView. Brightness zero needs readback first:
        // a panel that clamps a visible minimum must keep its renderer awake.
        val poweredOff = when (route) {
            // Both bl_power routes ask the helper first and use su only when no helper answers at all.
            // A helper that answered and refused is not overridden by su: it degrades to the floor below.
            ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER -> {
                val priorBlPowerMayBeOff = blPowerMayBeOff
                var offStateSaveFailed = false
                fun persistBeforeBlPowerOff(): Boolean {
                    if (priorBlPowerRoute != null || blPowerMayBeOff) return true
                    return recordBlPowerOff(true).also { if (!it) offStateSaveFailed = true }
                }
                fun refuseUnsavedBlPowerOff(): SleepOutcome {
                    val blPower = observedBlPower()
                    if (blPower != null && blPower != 0) {
                        blPowerMayBeOff = true
                        return keepEarlierBlPowerOff(route, "the off state could not be saved")
                    }
                    val outcome = dimToFloor("the off state could not be saved")
                    if (blPower == 0 && backlight.getCommanded() > 0 && backlight.getFreshBrightness() > 0) {
                        wakeTap.disarm()
                    }
                    return outcome
                }
                val daemonOutcome = sendDaemonChecked("SCREEN OFF", ::persistBeforeBlPowerOff)
                if (offStateSaveFailed) return refuseUnsavedBlPowerOff()
                when (daemonOutcome) {
                    is DaemonLongResult.Reply -> if (daemonOutcome.value == "OK") {
                        noteBlPowerMayBeOff()
                        ScreenOff.DAEMON_BLPOWER to
                            if (route == ScreenOff.DAEMON_BLPOWER) REASON_DECLARED else REASON_HELPER_BEFORE_SU
                    } else {
                        privilegedTransportObserved = true
                        helperRefusedOff = true
                        if (!priorBlPowerMayBeOff) clearBlPowerOffRecord()
                        null
                    }
                    DaemonLongResult.Indeterminate, DaemonLongResult.NotSubmitted -> {
                        if (daemonOutcome == DaemonLongResult.Indeterminate) noteBlPowerMayBeOff()
                        val rootOutcome = runRootChecked(blPower(false), ::persistBeforeBlPowerOff)
                        if (offStateSaveFailed) return refuseUnsavedBlPowerOff()
                        when (rootOutcome) {
                            RootRunOutcome.RAN_OK -> {
                                noteBlPowerMayBeOff()
                                ScreenOff.SU_BLPOWER to
                                    if (route == ScreenOff.SU_BLPOWER) REASON_DECLARED else
                                        "the declared helper daemon route was unavailable; fell back to su bl_power"
                            }
                            RootRunOutcome.RAN_FAILED -> {
                                noteBlPowerMayBeOff()
                                null
                            }
                            RootRunOutcome.NO_LAUNCH -> {
                                if (!priorBlPowerMayBeOff && !blPowerMayBeOff) clearBlPowerOffRecord()
                                null
                            }
                        }
                    }
                }.also { backlight.invalidateCache() }
            }
            ScreenOff.KEYEVENT -> if (sleepByKeyevent()) ScreenOff.KEYEVENT to REASON_DECLARED else null
            ScreenOff.SCREEN_TIMEOUT -> when (val slept = sleepAndroid(REASON_DECLARED)) {
                AndroidSleep.Touched -> return cancelOffByTouch()
                is AndroidSleep.Slept -> slept.route to slept.reason
                is AndroidSleep.Refused -> { androidSleepRefusal = slept.reason; null }
            }
            ScreenOff.VENDOR_RPC -> when (val off = if (refusal != null) VendorOff.Refused(refusal) else sleepByVendor(repeatsVendorOff, unresolvedLitVendorOff)) {
                is VendorOff.Dark -> {
                    vendorOverlayPossible = true
                    ScreenOff.VENDOR_RPC to off.reason
                }
                // No other route may blank it either while its level is not durable: stay at the floor.
                is VendorOff.Unsaved -> return if (off.stillDark) keepEarlierVendorOff(off.reason) else dimToFloor(off.reason)
                is VendorOff.Refused -> when (val slept = sleepAndroid("the vendor screen RPC was refused (${off.reason}); fell back to the screen timeout")) {
                    AndroidSleep.Touched -> return cancelOffByTouch()
                    is AndroidSleep.Slept -> slept.route to slept.reason
                    is AndroidSleep.Refused -> { androidSleepRefusal = "${off.reason}; ${slept.reason}"; null }
                }
            }
            ScreenOff.DEVICE_ADMIN ->
                if (sleepByLockNow()) ScreenOff.DEVICE_ADMIN to withPinNote(REASON_DECLARED)
                else {
                    androidSleepRefusal = "no active device admin could lock the screen"
                    null
                }
            ScreenOff.ACCESSIBILITY_LOCK -> when {
                sleepByAccessibilityLock() -> ScreenOff.ACCESSIBILITY_LOCK to withPinNote(REASON_DECLARED)
                sleepByLockNow() -> ScreenOff.DEVICE_ADMIN to withPinNote("accessibility lock was unavailable; fell back to the device-admin lock")
                else -> {
                    androidSleepRefusal = "neither accessibility lock nor an active device admin could lock the screen"
                    null
                }
            }
            ScreenOff.BRIGHTNESS_ZERO -> null
        }
        if (poweredOff != null) {
            val (poweredOffRoute, reason) = poweredOff
            if (poweredOffRoute.sleepsAndroid) wakeTap.disarm()
            appliedOffRoute = poweredOffRoute
            recordSelection(poweredOffRoute, reason)
            if (poweredOffRoute == ScreenOff.VENDOR_RPC && reason == REASON_VENDOR_UNRESOLVED && vendor.lit() == true) {
                // Outcome unresolved while the backlight still reads lit: keep the vendor off owner
                // and armed touch wake without freezing the visible dashboard or claiming the off
                // applied. If the vendor later blanks the screen, the state pass freezes it.
                rendererAsleep = false
                BuiltinDashboard.onScreenAwake(true)
                Log.w(TAG, "screen -> off unresolved while lit (vendor_rpc); keeping wake tap")
                return SleepOutcome.REFUSED
            }
            // A successful bl_power actuator is authoritative for this exact off epoch. This permits
            // a quick external wake to reconcile before the next heartbeat. Brightness-zero remains
            // unconfirmed until read back dark because some panels visibly clamp its raw zero.
            if (heldAtFloor) {
                if (displacedTimeout.displacedOnLevel != savedLevel || !displacedTimeout.displacedOnLevelFromFloor) {
                    recordOnLevel(fromFloor = true)
                }
            } else if (
                poweredOffRoute != ScreenOff.VENDOR_RPC &&
                !(repeatsVendorOff && refusal != null && hasPossibleVendorOverlay())
            ) {
                val commanded = backlight.getCommanded()
                if (commanded > 0) {
                    savedLevel = commanded
                    clearOnLevelRecord()
                }
            }
            noteObservedDark(intendedOffGeneration)
            Log.d(TAG, "screen -> off (${poweredOffRoute.name.lowercase()})")
            return SleepOutcome.APPLIED
        }
        // Last resort. A raw zero is admissible only because the overlay above was armed, so a tap
        // still re-lights the panel. The keyevent route has no overlay by design, and its way back is
        // the wakelock pulse, which nobody standing at the panel can trigger — so it must not reach a
        // dark it cannot let a person out of, and degrades to the visible floor instead.
        if (route == ScreenOff.KEYEVENT) return dimToFloor("an unconfirmed keyevent sleep")
        if (route.sleepsAndroid || route == ScreenOff.VENDOR_RPC) {
            return dimToFloor(androidSleepRefusal ?: "an unconfirmed Android sleep")
        }
        val blPower = if (route.isBlPower()) observedBlPower() else null
        if (priorBlPowerRoute != null || (blPower != null && blPower != 0)) {
            val reason = if (helperRefusedOff) "the helper daemon refused the repeat off" else "the bl_power route was unavailable"
            return keepEarlierBlPowerOff(priorBlPowerRoute ?: route, reason)
        }
        // No daemon, no su — dim to 0 (only a dim on panels that clamp a minimum). Uses the raw setter
        // so it can reach 0: the public setBrightness floors at MIN_VISIBLE to stay never-blank.
        noteOffStartLevel(offStartReading(effective = false))
        // Durable before dark: a process replacing this one would otherwise relight at a default level.
        // The next off retries the write.
        if (!recordOnLevel()) {
            if (priorBrightnessZeroOff && backlight.getFreshBrightness() <= 0) {
                appliedOffRoute = ScreenOff.BRIGHTNESS_ZERO
                brightnessZeroOff = true
                recordSelection(ScreenOff.BRIGHTNESS_ZERO, "the on level could not be saved; kept the earlier off, already dark")
                noteObservedDark(intendedOffGeneration)
                Log.w(TAG, "repeat brightness-zero screen-off could not save on level — kept the earlier off")
                return SleepOutcome.REFUSED
            }
            // Keep the touch wake armed until the panel is actually proven lit with a positive
            // setting target: on a bl_power route where bl_power is uncertain, or when a failed
            // dim leaves setting 0 (mid down-ramp or denied writes), disarming strands touch.
            val outcome = dimToFloor("the on level could not be saved")
            if ((!route.isBlPower() || blPower == 0) && backlight.getCommanded() > 0 && backlight.getFreshBrightness() > 0) {
                wakeTap.disarm()
            }
            return outcome
        }
        val durableLevel = savedLevel
        val preCommanded = backlight.getCommanded()
        val preFresh = backlight.getFreshBrightness()
        val outsideRamp = preCommanded >= 0 && preFresh >= 0 && preFresh != preCommanded
        backlight.setBrightnessRaw(0)
        heldAtFloor = false
        appliedOffRoute = ScreenOff.BRIGHTNESS_ZERO
        brightnessZeroOff = true
        recordSelection(
            ScreenOff.BRIGHTNESS_ZERO,
            if (route == ScreenOff.BRIGHTNESS_ZERO) {
                REASON_BRIGHTNESS_ZERO_NEVER_PROBES
            } else {
                if (helperRefusedOff) {
                    "the helper daemon refused the bl_power off; degraded to a brightness-only off"
                } else {
                    "neither su bl_power nor the helper daemon was available; degraded to a brightness-only off"
                }
            },
        )
        Log.d(TAG, "screen -> off (brightness fallback; saved=$rememberedLevel)")
        return if (settleBrightnessZeroOff(outsideRamp, durableLevel)) {
            noteObservedDark(intendedOffGeneration)
            SleepOutcome.APPLIED
        } else {
            rendererAsleep = false
            BuiltinDashboard.onScreenAwake(true)
            SleepOutcome.REFUSED
        }
    }

    /**
     * Writing setting 0 over a positive brightness starts Android's smooth ramp down to its own
     * minimum (often 10), overwriting the immediate hardware 0 write both mid-ramp and at the end.
     * Wait through the active ramp window without mid-ramp strobing, counting slow read/write time
     * against the deadline, re-blank once the node settles (or the window closes), and record any
     * newer outside setting durably before re-blanking it.
     */
    private fun settleBrightnessZeroOff(outsideRamp: Boolean, initialDurableLevel: Int): Boolean {
        val startMs = elapsedRealtimeMs()
        var waited = 0L
        fun elapsed(): Long = maxOf(waited, (elapsedRealtimeMs() - startMs).coerceAtLeast(0L))
        var deadline = maxOf(backlight.settleRemainingMs(), if (outsideRamp) BRIGHTNESS_ZERO_SETTLE_MS else 0L)
        if (deadline <= 0L) return observedDark() == true
        var durableLevel = initialDurableLevel
        fun ensureSaved(commanded: Int): Boolean {
            if (commanded <= 0 || commanded == durableLevel) return true
            noteLevel(commanded)
            if (!recordOnLevel()) return false
            durableLevel = savedLevel
            return true
        }
        var lastCommanded = backlight.getCommanded()
        if (lastCommanded > 0 && lastCommanded != durableLevel) {
            if (!ensureSaved(lastCommanded)) return false
            backlight.setBrightnessRaw(0)
            lastCommanded = backlight.getCommanded()
            deadline = maxOf(deadline, elapsed() + BRIGHTNESS_ZERO_SETTLE_MS)
        }
        var prevFresh = -1
        var reblankedAt = -1
        while (!admissionClosed.get()) {
            val limit = minOf(deadline, MAX_BRIGHTNESS_ZERO_SETTLE_MS)
            val beforeNap = elapsed()
            if (beforeNap >= limit) break
            val step = minOf(BRIGHTNESS_ZERO_SETTLE_POLL_MS, limit - beforeNap)
            nap(step)
            waited += step
            if (admissionClosed.get()) return false
            if (!power.isInteractive()) break
            val commanded = backlight.getCommanded()
            if (commanded > 0 && (commanded != durableLevel || commanded != lastCommanded)) {
                if (!ensureSaved(commanded)) return false
                backlight.setBrightnessRaw(0)
                lastCommanded = backlight.getCommanded()
                prevFresh = -1
                reblankedAt = -1
                deadline = maxOf(deadline, elapsed() + BRIGHTNESS_ZERO_SETTLE_MS)
            } else {
                val fresh = backlight.getFreshBrightness()
                val now = elapsed()
                val settleLeft = backlight.settleRemainingMs()
                if (settleLeft > 0L) deadline = maxOf(deadline, now + settleLeft)
                val atEnd = now >= minOf(deadline, MAX_BRIGHTNESS_ZERO_SETTLE_MS)
                if (fresh > 0 && (atEnd || (fresh == prevFresh && fresh != reblankedAt))) {
                    val currentCommanded = backlight.getCommanded()
                    if (currentCommanded > 0 && currentCommanded != durableLevel) {
                        if (!ensureSaved(currentCommanded)) return false
                        deadline = maxOf(deadline, elapsed() + BRIGHTNESS_ZERO_SETTLE_MS)
                    }
                    backlight.setBrightnessRaw(0)
                    lastCommanded = backlight.getCommanded()
                    if (atEnd && elapsed() >= minOf(deadline, MAX_BRIGHTNESS_ZERO_SETTLE_MS)) break
                    val after = backlight.getFreshBrightness()
                    reblankedAt = if (after == fresh) fresh else -1
                    prevFresh = after
                } else {
                    prevFresh = fresh
                    if (fresh <= 0) {
                        reblankedAt = -1
                        if (atEnd && fresh == 0) return true
                    }
                }
            }
            val settleLeft = backlight.settleRemainingMs()
            if (settleLeft > 0L) deadline = maxOf(deadline, elapsed() + settleLeft)
        }
        return observedDark() == true
    }

    /**
     * Degrade an off to a visible dim, the never-blank floor. [appliedOffRoute] records what was
     * actually applied rather than what was asked for, so [wake] restores the level this dimmed
     * instead of retrying a privileged actuator that was never used. The screen stays VISIBLE, so the
     * built-in renderer must not be frozen here: a frozen WebView on a still-lit dashboard would show
     * stale, un-tappable cards.
     */
    private fun dimToFloor(reason: String, dimmed: Boolean = false): SleepOutcome {
        if (!dimmed) {
            noteOffStartLevel(offStartReading(effective = false))
            backlight.setBrightness(NO_WAKE_DIM)
        }
        heldAtFloor = true
        rendererAsleep = false
        BuiltinDashboard.onScreenAwake(true)
        appliedOffRoute = ScreenOff.BRIGHTNESS_ZERO
        recordSelection(
            ScreenOff.BRIGHTNESS_ZERO,
            "the declared route was refused ($reason); dimmed to the never-blank floor instead",
        )
        Log.w(TAG, "screen-off with $reason — dimming to floor (never-blank; saved=$rememberedLevel)")
        return SleepOutcome.REFUSED
    }

    private fun keepEarlierBlPowerOff(keptRoute: ScreenOff, reason: String): SleepOutcome {
        appliedOffRoute = keptRoute
        recordSelection(keptRoute, "$reason; kept the earlier off, already dark")
        noteObservedDark(intendedOffGeneration)
        Log.w(TAG, "repeat bl_power screen-off with $reason — kept the earlier off")
        return SleepOutcome.REFUSED
    }

    /**
     * A repeat vendor off that could not save its level, while the earlier vendor off still stands:
     * refused, yet the panel stays under that off with its renewed touch wake until the overlay is
     * dismissed. Freezes the renderer only when the panel is not currently lit.
     */
    private fun keepEarlierVendorOff(reason: String): SleepOutcome {
        vendorOverlayPossible = true
        appliedOffRoute = ScreenOff.VENDOR_RPC
        val lit = vendor.lit() == true
        recordSelection(
            ScreenOff.VENDOR_RPC,
            if (lit) "$reason; kept the earlier vendor off while overlay may remain"
            else "$reason; kept the earlier off, already dark",
        )
        if (lit) {
            rendererAsleep = false
            BuiltinDashboard.onScreenAwake(true)
        } else {
            noteObservedDark(intendedOffGeneration)
        }
        Log.w(TAG, "repeat screen-off with $reason — kept the earlier vendor off")
        return SleepOutcome.REFUSED
    }

    private fun cancelOffByTouch(): SleepOutcome {
        // Someone is using the panel: the off is cancelled, not failed. No lock, no dim.
        wake()
        recordSelection(ScreenOff.SCREEN_TIMEOUT, REASON_CANCELLED_BY_TOUCH)
        Log.i(TAG, "screen-timeout off cancelled by a touch")
        return SleepOutcome.REFUSED
    }

    private sealed interface AndroidSleep {
        data class Slept(val route: ScreenOff, val reason: String) : AndroidSleep
        data class Refused(val reason: String) : AndroidSleep
        data object Touched : AndroidSleep
    }

    /** The unprivileged Android-sleep chain: the short screen timeout, then the device-admin lock.
     *  Accessibility lock stays strictly opt-in via [ScreenOff.ACCESSIBILITY_LOCK] until live touch
     *  and proximity wake are proven on Portal/Shelly panels, preserving their visible-dim bound. */
    private fun sleepAndroid(timeoutReason: String): AndroidSleep {
        val timeoutRefusal = sleepByTimeout() ?: return AndroidSleep.Slept(ScreenOff.SCREEN_TIMEOUT, withPinNote(timeoutReason))
        if (timeoutRefusal == REFUSAL_TOUCHED) return AndroidSleep.Touched
        if (sleepByLockNow()) {
            return AndroidSleep.Slept(
                ScreenOff.DEVICE_ADMIN,
                withPinNote("the screen timeout was unavailable ($timeoutRefusal); fell back to the device-admin lock"),
            )
        }
        return AndroidSleep.Refused("$timeoutRefusal, and no active device admin could lock the screen")
    }

    /**
     * Ask the vendor to blank the backlight with the touch overlay already armed, and prove it on the
     * node. Null on a confirmed dark; else why not, with the overlay disarmed and the vendor asked to
     * relight, so the Android-sleep fallback never starts behind a node the vendor left at zero.
     */
    private fun sleepByVendor(repeatsVendorOff: Boolean, unresolvedLitVendorOff: Boolean): VendorOff {
        val earlierLevel = rememberedLevel
        noteOffStartLevel(
            offStartReading(
                effective = !unresolvedLitVendorOff,
                fallbackToCommanded = !repeatsVendorOff && !inheritedOff,
            ),
        )
        // Durable before the vendor blanks, as for the raw zero; refused before any vendor call.
        if (!recordOnLevel()) {
            // A repeat or inherited off can leave Stargate's overlay standing even after an
            // external relight (its minute tick will re-blank the panel), and an already-dark node
            // needs its wake tap kept. Blanking nothing, keep the earlier vendor off and its
            // renewed touch wake rather than disarming behind a retained overlay.
            val lit = vendor.lit()
            if (lit == false || repeatsVendorOff || inheritedOff) {
                // Kept whole: the earlier off's restore level too, not the reading this refused repeat took.
                rememberedLevel = earlierLevel
                return VendorOff.Unsaved("the on level could not be saved", stillDark = true)
            }
            wakeTap.disarm()
            return VendorOff.Unsaved("the on level could not be saved")
        }
        val outcome = vendor.setOutcome(false)
        val answered = outcome == VendorSetOutcome.ACCEPTED
        if (answered && awaitVendorLit(false)) return VendorOff.Dark(REASON_DECLARED)
        if (answered && vendor.lit() == null) return VendorOff.Dark(REASON_VENDOR_UNREAD)
        // If a fresh off is explicitly refused (HTTP 401 with Shelly auth enabled, or an RPC error
        // body), or the vendor did not answer while unreachable, and the node still reads lit, it
        // never raised its screen-off overlay, so Android sleep may safely take over. A repeat or
        // inherited off keeps the undo path because the earlier off's overlay may still be up.
        if (!repeatsVendorOff && !inheritedOff && (outcome == VendorSetOutcome.REFUSED || (!answered && !vendor.reachable())) && vendor.lit() == true) {
            wakeTap.disarm()
            return VendorOff.Refused(if (outcome == VendorSetOutcome.REFUSED) "it refused" else "it did not answer")
        }
        // Unconfirmed, and perhaps applied with its reply lost: dismiss the vendor overlay first.
        // Never fall back to an Android-only relight or sleep while the vendor is still reachable
        // and did not confirm its overlay dismissed, or its minute tick will re-blank the backlight.
        return if (undoVendorOffToLit()) {
            VendorOff.Refused(if (answered) "the backlight did not read dark" else "it did not answer")
        } else {
            // Darkness may remain: only the armed touch wake is sure to let a person out, so keep it.
            VendorOff.Dark(REASON_VENDOR_UNRESOLVED)
        }
    }

    /**
     * Dismiss an active or unconfirmed vendor screen-off overlay and confirm the panel is lit
     * before handing over to Android sleep or a floor dim. Disarms the wake tap only when the
     * vendor confirmed its overlay cleared; returns false when the vendor refused dismissal while
     * reachable or the node did not relight.
     */
    private fun undoVendorOffToLit(): Boolean {
        val targetLevel = wakeRestoreLevel()
        val undoAnswered = vendor.set(true)
        if (!undoAnswered && vendor.reachable()) return false
        if (undoAnswered && !awaitVendorLit(true)) {
            vendor.relight(targetLevel)
        }
        stepSettingTo(targetLevel)
        if (vendor.lit() != true) return false
        if (undoAnswered) {
            vendorOverlayPossible = false
            inheritedOff = false
            wakeTap.disarm()
        }
        return true
    }

    private sealed interface VendorOff {
        data class Dark(val reason: String) : VendorOff
        data class Refused(val reason: String) : VendorOff
        /** The level could not be made durable: refused before any vendor call. Unless [stillDark] (the node
         *  already dark under an earlier off, which is kept), the overlay is disarmed. */
        data class Unsaved(val reason: String, val stillDark: Boolean = false) : VendorOff
    }

    /**
     * Put the app's commanded level back on a lit panel whose vendor set the node to a level of its own
     * (Stargate starts at its own saved level after a boot). Nothing while intentionally off.
     */
    @Synchronized
    fun restoreLevelOverVendor() {
        if ((intendedOff && !isVisibleFloorDim()) || admissionClosed.get() || relightedInheritedOff()) return
        val level = backlight.getCommanded()
        if (level > 0 && vendor.level() != level) settleAtAppLevel(level)
    }

    /**
     * A node not reading lit, in a process that started with a replaced process's on level on record and has seen
     * no wake or lit node since, is that process's off, inherited:
     * relight it as the never-blank guard does, at the recorded level, and end the record, rather than reassert the
     * commanded setting that off left behind. True when handled, including leaving Android's own sleep alone.
     */
    private fun relightedInheritedOff(): Boolean {
        if (!inheritedOff) return false
        if (vendor.lit() == true) { inheritedOff = false; return false }
        if (power.isInteractive()) wake()
        return true
    }

    /**
     * Keep the app's level the only one (maintainer, 2026-12-11) against a vendor that changes it while the
     * panel runs, as Home Assistant's Shelly brightness entities (Core 2026.12) do by writing Stargate
     * directly: its auto-brightness is switched off again, and a lit panel's level put back. The vendor RPCs
     * run outside this controller's lock, so a screen transition never waits on them, and the level gets a
     * single step: the next period corrects a vendor write that lands after it. The step runs inside the
     * vendor's hold, so the removal route's hand-back cannot complete between the hold and the step.
     */
    fun holdAgainstVendor() {
        if (admissionClosed.get()) return
        resolveUnresolvedLitVendorOff()
        if (vendor.vendorDimmerActive() != true && !vendorLevelDrifted()) return
        vendor.holdBrightness(::stepToAppLevelOverVendor)
    }

    /** Complete the failed undo of an unresolved lit vendor off once the vendor answers again. */
    @Synchronized
    private fun resolveUnresolvedLitVendorOff() {
        if (
            admissionClosed.get() || !intendedOff || appliedOffRoute != ScreenOff.VENDOR_RPC ||
            observedDarkGeneration != 0L || lastSelectionReason != REASON_VENDOR_UNRESOLVED
        ) return
        if (vendor.lit() != true) return
        if (!dismissAndRestoreVendorLit()) return
        finishObservedLitReconciliation()
    }

    /** A lit panel's node at a level the app did not command; never while intentionally off or unreadable. */
    @Synchronized
    private fun vendorLevelDrifted(): Boolean {
        if ((intendedOff && !isVisibleFloorDim()) || admissionClosed.get()) return false
        val level = backlight.getCommanded()
        if (!inheritedOff && !heldAtFloor && level > 0) savedLevel = level
        val node = vendor.level() ?: return false
        return level > 0 && node != level
    }

    /**
     * Re-checked under the lock: a screen-off that landed during the RPCs keeps the panel dark. The node is
     * read first and the commanded level only inside the backlight's write lock, so a brightness the navbar
     * set while the node read ran is the level kept, not overwritten with an older one.
     */
    @Synchronized
    private fun stepToAppLevelOverVendor() {
        if ((intendedOff && !isVisibleFloorDim()) || admissionClosed.get() || relightedInheritedOff()) return
        val node = vendor.level()
        backlight.reassertCommandedIf { level -> level > 0 && node != level }
    }

    /**
     * Step the setting to [level], then hold it there for [VENDOR_SETTLE_MS] against a vendor write that
     * lands after the step: on Shelly 2.8.2 `Ui.Screen.Set` relit the node, the step put the app's level
     * on, and Stargate's own level (25) replaced it within 2 s. Assumes the node and the setting share a
     * scale, as on the Shelly profiles (identity transfer: setting 151 drives node 151).
     */
    private fun settleAtAppLevel(level: Int, onNodeRead: (Int) -> Unit = {}) {
        stepSettingTo(level)
        var waited = 0L
        // The first step always runs (fail-open); corrections stop once the controller is closing.
        while (waited < VENDOR_SETTLE_MS && !admissionClosed.get()) {
            nap(VENDOR_SETTLE_POLL_MS)
            waited += VENDOR_SETTLE_POLL_MS
            if (admissionClosed.get()) return
            val node = vendor.level() ?: return
            onNodeRead(node)
            // The newest commanded level: a slider moved during the hold is followed, never overwritten.
            val target = backlight.getCommanded().takeIf { it > 0 } ?: level
            if (node != target) stepSettingTo(target)
        }
    }

    /** A retry touch belongs to the wake that armed it: any later transition or closure makes it inert. */
    @Synchronized
    private fun retryVendorWake(generation: Long) {
        if (admissionClosed.get() || stateGeneration.get() != generation) return
        wake()
    }

    /** The vendor writes the node behind Android's back, and Android drives it again only when the
     *  setting changes: an equal write leaves it as it is (measured on the X2i). So change it twice. */
    private fun stepSettingTo(level: Int) {
        backlight.setBrightness(if (level < 255) level + 1 else level - 1)
        backlight.setBrightness(level)
    }

    private fun awaitVendorLit(expected: Boolean, onNodeRead: (Int) -> Unit = {}): Boolean {
        var waited = 0L
        while (true) {
            val node = vendor.level() ?: return false
            onNodeRead(node)
            if ((node > 0) == expected) return true
            if (waited >= VENDOR_CONFIRM_MS) return false
            nap(KEYEVENT_POLL_MS)
            waited += KEYEVENT_POLL_MS
        }
    }

    private fun vendorLevelMatches(node: Int, target: Int): Boolean =
        node > 0 && kotlin.math.abs(node - target) <= VENDOR_LEVEL_TOLERANCE

    private fun awaitVendorLevelNear(target: Int, fallback: Int): Int {
        var waited = 0L
        var last = fallback
        while (true) {
            val node = vendor.level()
            if (node != null) {
                last = node
                if (vendorLevelMatches(node, target)) return node
            }
            if (waited >= VENDOR_CONFIRM_MS || admissionClosed.get()) return last
            nap(KEYEVENT_POLL_MS)
            waited += KEYEVENT_POLL_MS
        }
    }

    /**
     * Single confirmation decision for explicit ON brightness on [ScreenOff.VENDOR_RPC] (shared by
     * [applyExplicitBrightness] and [wake]). Keeps [lastReadable] whenever sysfs disappears after an
     * earlier read so an unconfirmed write after a mismatch can never succeed; when the observed
     * node does not positively match [target] within [VENDOR_LEVEL_TOLERANCE], drives
     * [VendorScreen.relight] when [canRelight] and requires positive readback confirmation. On
     * failure, rolls back through [Backlight.setBrightnessRaw] so sub-floor physical levels are
     * preserved verbatim.
     */
    private fun confirmVendorExplicitLevel(
        target: Int,
        lastReadable: Int?,
        canRelight: Boolean,
        priorCommanded: Int?,
        initialObserved: Int? = vendor.level(),
    ): Boolean {
        var observed = initialObserved ?: lastReadable ?: return true
        if (canRelight && !vendorLevelMatches(observed, target)) {
            observed = if (vendor.relight(target)) {
                awaitVendorLevelNear(target, observed)
            } else {
                vendor.level() ?: observed
            }
        }
        if (!vendorLevelMatches(observed, target)) {
            val rollback = observed.takeIf { it > 0 } ?: priorCommanded
            if (rollback != null && rollback != backlight.getCommanded()) {
                backlight.setBrightnessRaw(rollback.coerceIn(1, 255))
            }
            Log.w(TAG, "vendor explicit brightness left backlight at $observed instead of requested $target")
            return false
        }
        return true
    }

    /**
     * Apply an explicit ON brightness [level] through [writeSetting]. On [ScreenOff.VENDOR_RPC],
     * retains the last readable physical node across [ensureOn] and [writeSetting] and delegates to
     * [confirmVendorExplicitLevel], so an unconfirmed or refused change fails and rolls back raw.
     */
    @Synchronized
    fun applyExplicitBrightness(level: Int, writeSetting: (Int) -> Boolean): Boolean {
        val carriedReadable = pendingExplicitVendorLevel.also { pendingExplicitVendorLevel = null }
        if (admissionClosed.get()) return false
        val target = level.coerceIn(1, 255)
        if (route != ScreenOff.VENDOR_RPC) return writeSetting(target)
        if (intendedOff) return false
        val priorCommanded = backlight.getCommanded().takeIf { it > 0 } ?: savedLevel.takeIf { it > 0 }
        val lastReadableBefore = vendor.level() ?: carriedReadable
        if (!writeSetting(target)) return false
        return confirmVendorExplicitLevel(
            target = target,
            lastReadable = lastReadableBefore,
            canRelight = true,
            priorCommanded = priorCommanded,
        )
    }

    private fun automaticEpochOrNull(): AutomaticOffEpoch? =
        automaticOffGeneration.takeIf { it != 0L }?.let(::AutomaticOffEpoch)

    /**
     * Light the screen only if it is not already lit. An ON command that carries no brightness is a
     * request for a state, not for a relight: on a panel that is already on it must change nothing.
     * [wake] cannot promise that, because its brightness fallback restores [savedLevel], and on the
     * brightness-zero route that is whatever the last off remembered, floored to [MIN_ON] and then
     * persisted by the write, so a redundant ON dimmed a lit panel to a few percent.
     *
     * Both halves of the guard are load-bearing. [intendedOff] comes first because a brightness-zero
     * panel that clamps a minimum reads lit after a deliberate off, and lit alone would make ON after
     * OFF a permanent no-op there. The hardware read-back comes second because an unexpectedly dark
     * panel must still relight on an explicit ON; an unknown reading counts as dark, so never-blank
     * fails toward light. A device Android itself has put noninteractive is not on either, whatever
     * its backlight node reads, so it keeps the wakelock pulse a bare ON always delivered. Check and
     * act share the transition monitor, so a concurrent sleep is ordered wholly before this call or
     * wholly after it, never between the read and the wake.
     */
    @Synchronized
    fun ensureOn(targetLevel: Int? = null): WakeOutcome {
        pendingExplicitVendorLevel = null
        accessibility.endDream { Log.i(TAG, it) }
        val initialVendorLevel = if (!intendedOff && observationRoute() == ScreenOff.VENDOR_RPC) vendor.level() else null
        val alreadyLit = when {
            observationRoute() == ScreenOff.VENDOR_RPC ->
                !inheritedOff && initialVendorLevel != null && initialVendorLevel > 0 && power.isInteractive()
            route.isBlPower() && !requiresBlPowerProof() ->
                power.isInteractive() && observedDark() == false
            else ->
                power.isInteractive() && observedLit() == true
        }
        if (!intendedOff && alreadyLit) {
            if (route.isBlPower() && blPowerMayBeOff) clearBlPowerOffRecord()
            if (targetLevel != null && route == ScreenOff.VENDOR_RPC) pendingExplicitVendorLevel = initialVendorLevel
            return WakeOutcome.ALREADY_ON
        }
        return runCatching {
            if (wakeInternal(targetLevel, initialVendorLevel)) WakeOutcome.WOKEN else WakeOutcome.ACTUATION_FAILED
        }.getOrElse {
            Log.e(TAG, "explicit wake failed", it)
            WakeOutcome.ACTUATION_FAILED
        }
    }

    @Synchronized
    fun wake(explicitLevel: Int? = null): Boolean = wakeInternal(explicitLevel, initialVendorLevel = null)

    private fun wakeInternal(explicitLevel: Int?, initialVendorLevel: Int?): Boolean {
        pendingExplicitVendorLevel = null
        // Before the pulse: a wake under the short timeout would fall asleep again moments later.
        restoreDisplacedTimeout()
        val wakingRoute = when {
            route.isBlPower() -> route
            route == ScreenOff.VENDOR_RPC && (hasPossibleVendorOverlay() || (isVisibleFloorDim() && vendor.lit() != true)) -> route
            else -> appliedOffRoute ?: route
        }
        when (wakingRoute) {
            ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER -> {
                val poweredOn = when {
                    daemon.send("SCREEN ON") == "OK" -> "daemon bl_power"
                    // Wake is event-driven, so su may follow any reply short of OK, whoever applied the off: a
                    // helper refusal must not leave a backlight dark that this app powered down (never-blank).
                    // Without su this simply fails through to the brightness restore below.
                    root.run(blPower(true)) -> "su bl_power"
                    else -> null
                }
                backlight.invalidateCache()
                if (poweredOn != null) {
                    privilegedTransportObserved = true
                    return completeWake(
                        "screen -> on ($poweredOn)",
                        blPowerConfirmed = true,
                        restoreLowered = true,
                        forceSaved = brightnessZeroOff,
                    )
                }
                if (holdsBlPowerOff()) {
                    if (observedLit() == true) {
                        return completeWake("screen -> on (observed lit)", blPowerConfirmed = true, restoreFloor = explicitLevel == null)
                    }
                    pendingWakeGeneration = intendedOffGeneration
                    Log.w(TAG, "bl_power wake unconfirmed while holding bl_power off; keeping OFF and touch wake")
                    return false
                }
                // Mark pending before the fallback brightness write only when bl_power may actually
                // be off, so an unconfirmed wake over lost-reply or inherited bl_power=4 keeps touch
                // armed while a pure brightness-zero off on an unrooted panel wakes cleanly.
                if (intendedOff && requiresBlPowerProof()) pendingWakeGeneration = intendedOffGeneration
            }
            ScreenOff.KEYEVENT -> {
                // The wakelock pulse inside completeWake is what actually guarantees this wake, and
                // it needs no privilege, so a failed injection is not worth reporting as a failure —
                // and the brightness fallback below must not run, because this route never changed
                // the brightness and restoring a remembered level would move it for no reason.
                val injected = injectKeyevent("WAKEUP")
                return completeWake(
                    if (injected) "screen -> on (keyevent wakeup)"
                    else "screen -> on (wakelock pulse; keyevent wakeup unavailable)",
                    restoreFloor = explicitLevel == null,
                )
            }
            // Never changed the brightness either; the unprivileged pulse alone is the wake.
            ScreenOff.SCREEN_TIMEOUT, ScreenOff.DEVICE_ADMIN, ScreenOff.ACCESSIBILITY_LOCK -> {
                return completeWake("screen -> on (wakelock pulse; ${wakingRoute.yamlName})", restoreFloor = explicitLevel == null)
            }
            ScreenOff.VENDOR_RPC -> {
                val targetLevel = explicitLevel?.coerceIn(1, 255) ?: wakeRestoreLevel()
                val knownFloorRefusal = isVisibleFloorDim() && !hasPossibleVendorOverlay()
                var lastReadable: Int? = initialVendorLevel
                fun readNode(): Int? = vendor.level()?.also { lastReadable = it }
                readNode()
                val answered = vendor.set(true)
                if (!answered && vendor.reachable() && !knownFloorRefusal) {
                    // The vendor is still reachable and did not confirm its screen-off overlay
                    // dismissed (including after a process replacement where appliedOffRoute is null):
                    // never run an Android-only wake path while its overlay may be up, or its minute
                    // tick will force the backlight and setting back to 0.
                    Log.w(TAG, "vendor screen RPC refused wake while reachable; keeping OFF owner for retry")
                    return false
                }
                var relit = answered && awaitVendorLit(true) { lastReadable = it }
                // Ui.Screen.Set(on=true) is a no-op when Stargate's overlay flag is false;
                // Ui.SetConfig writes the backlight unconditionally regardless of that flag.
                if (answered && !relit) {
                    if (vendor.relight(targetLevel)) {
                        relit = awaitVendorLit(true) { lastReadable = it }
                    } else if (readNode() == null) {
                        // Unreadable sysfs cannot prove Ui.Screen.Set(on=true) was not a no-op,
                        // and Ui.SetConfig was refused: never publish ON without confirmation.
                        Log.w(TAG, "vendor screen RPC relight refused on unreadable sysfs; refusing to report ON")
                        return false
                    }
                }
                // The vendor relights to a level of its own, or, unanswered on a dead vendor,
                // leaves the node at the 0 it wrote; either way the app's level goes back on,
                // and stays on through a late vendor write.
                val priorCommanded = backlight.getCommanded().takeIf { it > 0 } ?: savedLevel.takeIf { it > 0 }
                settleAtAppLevel(targetLevel) { lastReadable = it }
                if (knownFloorRefusal && !answered && vendor.reachable() && readNode()?.let { it > 0 } != true) {
                    if (explicitLevel != null && priorCommanded != null && priorCommanded != backlight.getCommanded()) {
                        backlight.setBrightnessRaw(priorCommanded.coerceIn(1, 255))
                    }
                    Log.w(TAG, "vendor floor-refusal fallback did not verify a lit backlight; keeping OFF owner")
                    return false
                }
                val settledLevel = backlight.getCommanded().takeIf { it > 0 } ?: targetLevel
                if (explicitLevel == null && !admissionClosed.get()) {
                    val node = readNode()
                    if (answered && node != null && !vendorLevelMatches(node, settledLevel)) {
                        vendor.relight(settledLevel)
                    }
                }
                // Known dark, or unanswered and unknown: a vendor still enforcing its off may hold the
                // node at zero. Keep a consuming touch that retries this wake, so a person is
                // never left with a dark panel and no way back.
                var finalLit = if (explicitLevel == null) readNode()?.let { it > 0 } else null
                var confirmationRan = false
                val woke = completeWake(
                    message = if (relit) "screen -> on (vendor rpc)" else "screen -> on (brightness; the vendor screen RPC did not relight it)",
                    confirmVendorLevel = if (explicitLevel != null) { completionNode ->
                        confirmationRan = true
                        if (completionNode != null) lastReadable = completionNode
                        val confirmed = confirmVendorExplicitLevel(
                            target = settledLevel,
                            lastReadable = lastReadable,
                            canRelight = answered && !admissionClosed.get(),
                            priorCommanded = priorCommanded,
                            initialObserved = completionNode,
                        )
                        if (confirmed && lastReadable != null) finalLit = true
                        confirmed
                    } else null,
                )
                if (!woke && explicitLevel != null && !confirmationRan) {
                    val rollback = (readNode() ?: lastReadable)?.takeIf { it > 0 } ?: priorCommanded
                    if (rollback != null && rollback != backlight.getCommanded()) {
                        backlight.setBrightnessRaw(rollback.coerceIn(1, 255))
                    }
                }
                if (!intendedOff && (finalLit == false || (!answered && finalLit == null)) && !admissionClosed.get() && wakeTap.canArm()) {
                    val generation = stateGeneration.get()
                    wakeTap.arm { retryVendorWake(generation) }
                }
                return woke
            }
            ScreenOff.BRIGHTNESS_ZERO -> Unit
        }
        val level = wakeRestoreLevel()
        backlight.setBrightness(level)
        awaitBrightnessWakeLit()
        return completeWake("screen -> on (brightness fallback; $level)")
    }

    /**
     * After raising the setting from 0 on a brightness-zero wake without a working hardware writer,
     * Android's ramp may still leave the node at 0 for a moment. Wait until hardware reads lit (or,
     * when hardware is unreadable, until the ramp window finishes) before disarming touch wake.
     */
    private fun awaitBrightnessWakeLit() {
        val startMs = elapsedRealtimeMs()
        var waited = 0L
        fun elapsed(): Long = maxOf(waited, (elapsedRealtimeMs() - startMs).coerceAtLeast(0L))
        var remaining = backlight.settleRemainingMs()
        if (remaining <= 0L) return
        while (remaining > 0L && elapsed() < BRIGHTNESS_ZERO_SETTLE_MS && !admissionClosed.get()) {
            val hw = backlight.readHardwareBrightness()
            if (hw != null && hw > 0) return
            val now = elapsed()
            if (now >= BRIGHTNESS_ZERO_SETTLE_MS) return
            val step = minOf(KEYEVENT_POLL_MS, remaining, BRIGHTNESS_ZERO_SETTLE_MS - now)
            nap(step)
            waited += step
            if (admissionClosed.get()) return
            remaining = backlight.settleRemainingMs()
        }
    }

    /**
     * Put Android noninteractive and prove it happened. `input` is an `app_process` wrapper, and one
     * has been reported exiting zero under the helper daemon's sanitized environment without doing
     * anything, so a submitted request is never accepted as a state change: each transport is judged
     * by the interactivity it produced, and the next one is tried when the first only claimed to work.
     * Root goes first because a full environment is the form the behaviour was reported working in.
     *
     * The transport's own answer is read for nothing here, deliberately. A lost reply is indis-
     * tinguishable from a refusal, and on a daemon-only panel the reply is lost as a matter of course:
     * the helper client abandons an ordinary command read after half a second, while `input` is still
     * starting, so "actuated but the caller never heard" is this route's ordinary case, not its edge
     * case. Reading interactivity after every submitted attempt is what makes that case land right.
     *
     * Re-submitting SLEEP to an already-sleeping panel is harmless, which is part of why this route
     * takes named keys: `KEYCODE_SLEEP` asks for one direction, where `KEYCODE_POWER` would toggle and
     * a duplicate would undo the first.
     */
    private fun sleepByKeyevent(): Boolean =
        keyeventTransports().any { transport ->
            transport.submit("SLEEP")
            awaitInteractive(false, transport.confirmMs)
        }

    /**
     * Let Android's own screen timeout put the panel to sleep, and prove it did. Null on a confirmed
     * sleep, else why not. The displaced timeout is recorded durably BEFORE the short one is written,
     * so a process that dies at any point after the write still finds the value to restore.
     *
     * Android floors the timeout at its own minimum (10 s on AOSP) counted from the last user
     * activity, and releasing the renderer's keep-screen-on flag counts as activity, so this waits
     * [TIMEOUT_CONFIRM_MS] — much longer than the keyevent route, and inside the transition monitor.
     * A touch during that wait restarts Android's clock because a person is using the panel; that
     * ends the wait at once as [REFUSAL_TOUCHED], so the caller keeps the panel awake instead of
     * treating it as a timeout that did not take.
     */
    private fun sleepByTimeout(): String? {
        if (!power.canWriteSystemSettings()) return "WRITE_SETTINGS is not granted"
        // Stay-on-while-plugged-in keeps Android awake whatever the timeout says, so waiting out the
        // timeout under it only delays the fallback by the whole confirmation window. Clear it for
        // the sleep when Panel Assistant granted WRITE_SECURE_SETTINGS; otherwise refuse at once.
        val stayOn = power.stayOnWhilePluggedInMask()
        if (stayOn > 0 && !power.canWriteSecureSettings()) return REFUSAL_STAY_ON
        val current = displacedTimeout.displacedMs.takeIf { it > 0 } ?: power.screenOffTimeoutMs()
        if (current <= 0) return "the current screen timeout could not be read"
        val onRejected = beforeTimeoutDisplaced(displacedTimeout) ?: return "the standby timeout could not be saved"
        if (displacedTimeout.displacedMs <= 0) displacedTimeout.displacedMs = current
        if (stayOn > 0 && displacedTimeout.displacedStayOnMask <= 0) {
            displacedTimeout.displacedStayOnMask = stayOn
        }
        // Publish both originals before either temporary write can notify a settings observer.
        setTimeoutDisplaced(true)
        if (stayOn > 0 && !power.setStayOnWhilePluggedInMask(0)) {
            onRejected()
            restoreDisplacedTimeout()
            return "$STAY_ON_SETTING could not be cleared"
        }
        val touchesBefore = touchCount()
        BuiltinDashboard.releaseKeepScreenOn(true)
        val outcome = if (!power.setScreenOffTimeoutMs(SLEEP_TIMEOUT_MS)) {
            onRejected()
            "the short screen timeout could not be written"
        } else {
            var waited = 0L
            while (true) {
                if (!power.isInteractive()) return null
                if (touchCount() != touchesBefore) break
                if (waited >= TIMEOUT_CONFIRM_MS) break
                // The renderer's WebView can take a view-level keep-screen-on of its own mid-wait
                // (media playback); ask the renderer to drop it again on every tick.
                if (waited % KEYEVENT_POLL_MS == 0L) BuiltinDashboard.reassertKeepScreenOnRelease()
                nap(TIMEOUT_POLL_MS)
                waited += TIMEOUT_POLL_MS
            }
            if (touchCount() != touchesBefore) REFUSAL_TOUCHED
            else "the short screen timeout did not make Android noninteractive"
        }
        restoreDisplacedTimeout()
        return outcome
    }

    /** `lockNow()` as an active device admin, proven by Android leaving the interactive state. */
    private fun sleepByLockNow(): Boolean =
        power.isDeviceAdminActive() && power.lockNow() && awaitInteractive(false, LOCK_CONFIRM_MS)

    /** `GLOBAL_ACTION_LOCK_SCREEN` (API 28+) through accessibility, proven by Android leaving the interactive state. */
    private fun sleepByAccessibilityLock(): Boolean =
        accessibility.canLockScreen() && accessibility.lockScreen() && awaitInteractive(false, LOCK_CONFIRM_MS)

    private fun withPinNote(reason: String): String =
        if (power.isDeviceSecure()) "$reason; a screen lock credential is set, so waking needs the PIN" else reason

    /** Put back the timeout the screen-timeout route displaced and let the renderer hold the screen
     *  on again. A failed write keeps the record, so the next wake or start tries again. */
    private fun restoreDisplacedTimeout() {
        BuiltinDashboard.releaseKeepScreenOn(false)
        val stayOn = displacedTimeout.displacedStayOnMask
        if (stayOn > 0) {
            if (power.setStayOnWhilePluggedInMask(stayOn)) displacedTimeout.displacedStayOnMask = -1
            else Log.w(TAG, "could not restore $STAY_ON_SETTING ($stayOn); will retry on the next wake")
        }
        val displaced = displacedTimeout.displacedMs
        var restored = false
        if (displaced > 0) {
            // A displacement from an older build may predate standby custody.
            if (beforeTimeoutDisplaced(displacedTimeout) != null && power.setScreenOffTimeoutMs(displaced)) {
                displacedTimeout.displacedMs = -1
                restored = true
            } else {
                Log.w(TAG, "could not restore the screen timeout ($displaced ms); will retry on the next wake")
            }
        }
        // Only now: until the restore attempt has ended, the live setting can still be the short one.
        setTimeoutDisplaced(false)
        if (restored) runCatching(onDisplacedTimeoutRestored)
    }

    /** Best-effort wake injection; the caller's wakelock pulse is the actual guarantee. */
    private fun injectKeyevent(name: String): Boolean =
        keyeventTransports().any { transport -> transport.submit(name) }

    /**
     * A way to inject, paired with the window inside which its injection can still take effect. The
     * confirmation window must never be shorter than the transport's actuation bound, or a sleep that
     * is merely slow gets recorded as a sleep that failed.
     */
    private class KeyeventTransport(val confirmMs: Long, val submit: (String) -> Boolean)

    private fun keyeventTransports(): List<KeyeventTransport> = listOf(
        // Root is synchronous: `input` has already run by the time the call returns, so the window
        // only has to cover Android acting on the key.
        KeyeventTransport(ROOT_CONFIRM_MS) { name -> root.run("input keyevent ${keycodeOf(name)}") },
        // The daemon's is not. Its reply is abandoned long before the helper's own injection deadline,
        // so this window matches that deadline rather than the socket timeout.
        KeyeventTransport(DAEMON_CONFIRM_MS) { name -> daemon.send("KEYEVENT $name") == "OK" },
    )

    /** Named keys only, resolved here so no caller or profile document can select another keycode. */
    private fun keycodeOf(name: String): Int = when (name) {
        "SLEEP" -> KEYCODE_SLEEP
        "WAKEUP" -> KEYCODE_WAKEUP
        else -> throw IllegalArgumentException("unsupported screen keyevent: $name")
    }

    /** Poll interactivity for a bounded interval. False means the actuator did not do what it said. */
    private fun awaitInteractive(expected: Boolean, windowMs: Long): Boolean {
        var waited = 0L
        while (true) {
            if (power.isInteractive() == expected) return true
            if (waited >= windowMs) return false
            nap(KEYEVENT_POLL_MS)
            waited += KEYEVENT_POLL_MS
        }
    }

    /** Token for generation-safe local wake work. Null means there is no deliberate screen-off to wake. */
    fun currentOffGeneration(): Long? = intendedOffGeneration.takeIf { intendedOff && it != 0L }

    /** The current screen-off's generation and [PanelEventOrder], read together; null while there is none. */
    @Synchronized
    fun currentDark(): Pair<Long, Long>? = currentOffGeneration()?.let { it to intendedOffOrder }

    /** Freeze only a confirmed dark epoch; a later recovery from a visible write can freeze it again. */
    @Synchronized
    fun noteObservedDark(expectedGeneration: Long?): Boolean {
        if (
            expectedGeneration == null || !intendedOff || isVisibleFloorDim() ||
            expectedGeneration != intendedOffGeneration || stateGeneration.get() != expectedGeneration
        ) return false
        observedDarkGeneration = expectedGeneration
        if (!rendererAsleep) {
            rendererAsleep = true
            BuiltinDashboard.onScreenAwake(false)
        }
        return true
    }

    /** An outside setting write belongs to the OFF epoch seen at delivery, never a newer one. */
    fun noteBrightnessWhileOff(expectedGeneration: Long, level: Int) {
        val watchRamp = synchronized(this) {
            if (!intendedOff || expectedGeneration != intendedOffGeneration || !brightnessZeroOff) return
            val commanded = backlight.getCommanded()
            noteLevel(commanded.takeIf { it > 0 } ?: level)
            // Durable before re-blanking; re-blank positive settings even before a backlight ramp moves.
            if (!recordOnLevel() || observedDarkGeneration != intendedOffGeneration) return
            if (commanded <= 0 && level <= 0 && backlight.getFreshBrightness() <= 0) return
            backlight.setBrightnessRaw(0)
            commanded > 0 || level > 0
        }
        if (!watchRamp) return
        // Writing setting 0 over a positive setting can start a framework ramp to Android's own floor
        // (1 or 10) after our immediate node write; re-blank once the ramp settles.
        var waited = 0L
        var deadline = BRIGHTNESS_ZERO_SETTLE_MS
        while (waited < deadline && !admissionClosed.get()) {
            nap(BRIGHTNESS_ZERO_SETTLE_POLL_MS)
            waited += BRIGHTNESS_ZERO_SETTLE_POLL_MS
            synchronized(this) {
                if (admissionClosed.get() || !intendedOff || expectedGeneration != intendedOffGeneration ||
                    !brightnessZeroOff || observedDarkGeneration != intendedOffGeneration
                ) return
                val commanded = backlight.getCommanded()
                if (commanded > 0 || backlight.getFreshBrightness() > 0) {
                    commanded.takeIf { it > 0 }?.let(::noteLevel)
                    if (!recordOnLevel()) return
                    backlight.setBrightnessRaw(0)
                    if (commanded > 0 && backlight.getCommanded() <= 0) {
                        deadline = minOf(waited + BRIGHTNESS_ZERO_SETTLE_MS, MAX_BRIGHTNESS_ZERO_SETTLE_MS)
                    }
                }
            }
        }
    }

    /** Firmware brightness changes cannot wake an owned raw-zero off. Keep their useful level for ON. */
    @Synchronized
    fun maintainBrightnessZeroOff() {
        if (!intendedOff || !brightnessZeroOff || hasPendingWake() || observedDarkGeneration != intendedOffGeneration) return
        val level = backlight.getFreshBrightness()
        if (level > 0) {
            // The hardware node and Android's setting may use different scales.
            backlight.getCommanded().takeIf { it > 0 }?.let(::noteLevel)
            // Durable before dark again, as at the off: a failed record leaves it visibly lit, still owned
            // by this off, and the next tick retries both.
            if (!recordOnLevel()) return
            backlight.setBrightnessRaw(0)
        }
    }

    @Synchronized
    fun reconcileObservedLit(expectedGeneration: Long?): Boolean {
        // The read belongs to one exact off epoch, and that epoch must previously have been observed
        // genuinely dark. This distinguishes a physical wake from brightness-zero that clamps visible.
        if (
            expectedGeneration == null || !intendedOff ||
            expectedGeneration != intendedOffGeneration || stateGeneration.get() != expectedGeneration ||
            (observedDarkGeneration != expectedGeneration && !hasPendingWake())
        ) return false
        if (route.isBlPower() && hasPendingWake() && observedLit() != true) return false
        if (brightnessZeroOff && !hasPendingWake()) {
            // A failed reassertion is visibly ON, but the OFF owner still retries and owns its tap.
            rendererAsleep = false
            BuiltinDashboard.onScreenAwake(true)
            return true
        }
        if ((appliedOffRoute == ScreenOff.VENDOR_RPC || hasPossibleVendorOverlay()) && !dismissAndRestoreVendorLit()) return false
        if (route.isBlPower() && blPowerMayBeOff) clearBlPowerOffRecord()
        finishObservedLitReconciliation()
        return true
    }

    /** Dismiss Stargate's overlay before adopting a lit panel, and put the app's level back if it drifted. */
    private fun dismissAndRestoreVendorLit(): Boolean {
        // Never adopt an external lit observation (e.g. Android-only brightness write or
        // ACTION_SCREEN_ON) while Stargate's screen-off overlay may still be up, or its
        // minute tick will force backlight and setting back to 0.
        if (!vendor.set(true) && vendor.reachable()) return false
        vendorOverlayPossible = false
        val node = vendor.level()
        if (node != null && node <= 0) return false
        val level = backlight.getCommanded()
        if (level > 0 && node != null && node != level) stepSettingTo(level)
        return true
    }

    private fun finishObservedLitReconciliation() {
        restoreLoweredBrightness()
        stateGeneration.incrementAndGet()
        pendingExplicitVendorLevel = null
        intendedOffGeneration = 0L
        observedDarkGeneration = 0L
        pendingWakeGeneration = 0L
        automaticOffGeneration = 0L
        intendedOff = false
        brightnessZeroOff = false
        vendorOverlayPossible = false
        appliedOffRoute = null
        clearOnLevelRecord()
        wakeTap.disarm()
        restoreDisplacedTimeout()
        rendererAsleep = false
        BuiltinDashboard.onScreenAwake(true)
        onWakeCompleted?.invoke()
    }

    /**
     * Adopt a wake this controller did not perform, from whatever noticed it.
     *
     * [reconcileObservedLit] needs an epoch and a proof of lit, and until now the only place that
     * assembled both was the state sync tick. That was sufficient while every route left
     * Android interactive, because then nothing outside ha-paneld could light the panel on its own —
     * a physical touch reached the armed overlay and came back through [wake]. [ScreenOff.KEYEVENT]
     * breaks that assumption: Android can wake itself from a power key or a wake-capable touchscreen
     * with ha-paneld uninvolved. Leaving the adoption inside the sync tick would mean a panel that a person
     * woke by hand stays [intendedOff] with its renderer frozen until Home Assistant is reachable — a lit
     * screen showing a stale, un-tappable dashboard, which is a worse failure than a dark one because
     * it looks alive.
     *
     * Whoever calls this must be off the main thread: on the bl_power routes [observedLit] reads a
     * backlight through root or the daemon, and neither is main-safe.
     */
    @Synchronized
    fun reconcilePhysicalWake(): Boolean {
        val generation = currentOffGeneration()
        if (generation == null && !heldAtFloor && !(route.isBlPower() && displacedTimeout.displacedOnLevel in 1..255)) {
            return false
        }
        // Route-agnostic on purpose: a spurious screen-on for a route whose backlight is still off
        // must not clear the off intent, so the panel has to be observed genuinely lit first.
        if (observedLit() != true) return false
        if (generation != null) {
            if (isVisibleFloorDim()) {
                if (hasPossibleVendorOverlay() && !dismissAndRestoreVendorLit()) return false
                finishObservedLitReconciliation()
                return true
            }
            return reconcileObservedLit(generation)
        }
        val restored = restoreLoweredBrightness()
        clearOnLevelRecord()
        return restored
    }

    /** Reject a gesture queued for an older screen state. This is called only from the existing wake
     * worker, so privileged reads and writes remain off the sensor/main threads. */
    @Synchronized
    fun wakeIfStillDark(expectedGeneration: Long, admissionStillValid: () -> Boolean = { true }): WakeOutcome {
        if (!intendedOff) return WakeOutcome.ALREADY_ON
        if (expectedGeneration != intendedOffGeneration || stateGeneration.get() != expectedGeneration) {
            return WakeOutcome.STALE_GENERATION
        }
        if (!admissionStillValid()) return WakeOutcome.STALE_GENERATION
        return runCatching {
            if (wake()) WakeOutcome.WOKEN else WakeOutcome.ACTUATION_FAILED
        }.getOrElse {
            Log.e(TAG, "generation-safe wake failed", it)
            WakeOutcome.ACTUATION_FAILED
        }
    }

    /**
     * Wake only if [epoch] still owns the current automatic screen-off. Manual sleep/wake commands,
     * physical wake reconciliation, and any later automatic epoch make an older caller harmless.
     */
    @Synchronized
    fun wakeAutomaticallyIfOwned(
        epoch: AutomaticOffEpoch,
        admissionStillValid: () -> Boolean = { true },
    ): WakeOutcome {
        if (!intendedOff) return WakeOutcome.ALREADY_ON
        if (
            epoch.generation != automaticOffGeneration ||
            epoch.generation != intendedOffGeneration ||
            stateGeneration.get() != epoch.generation
        ) return WakeOutcome.STALE_GENERATION
        if (!admissionStillValid()) return WakeOutcome.STALE_GENERATION
        return runCatching {
            if (wake()) WakeOutcome.WOKEN else WakeOutcome.ACTUATION_FAILED
        }.getOrElse {
            Log.e(TAG, "automatic generation-safe wake failed", it)
            WakeOutcome.ACTUATION_FAILED
        }
    }

    /** Publish renderer wake only after the physical wake path and wakelock pulse have completed. */
    private fun completeWake(
        message: String,
        confirmVendorLevel: ((Int?) -> Boolean)? = null,
        blPowerConfirmed: Boolean = false,
        restoreFloor: Boolean = false,
        restoreLowered: Boolean = false,
        forceSaved: Boolean = false,
    ): Boolean {
        power.pulseWake()
        if (!awaitInteractive(true, LOCK_CONFIRM_MS)) {
            Log.w(TAG, "screen wake was not confirmed")
            return false
        }
        // A write refused while asleep can succeed once Android is interactive. Retry before
        // reporting the wake so the short sleep timeout cannot immediately undo it.
        if (displacedTimeout.displacedMs > 0) restoreDisplacedTimeout()
        // Drop any backlight reading cached while Android was asleep before judging or restoring.
        backlight.invalidateCache()
        if (restoreLowered && restoreLoweredBrightness(forceSaved = forceSaved)) {
            awaitBrightnessWakeLit()
        }
        if (confirmVendorLevel != null) {
            if (!confirmVendorLevel(vendor.level())) {
                Log.w(TAG, "screen wake was not confirmed")
                return false
            }
        } else {
            val lit = observedLit()
            val dark = observedDark()
            val unprovenBlPower = route.isBlPower() && !blPowerConfirmed && lit != true &&
                (requiresBlPowerProof() || dark != false)
            if (lit == false || unprovenBlPower || dark == true) {
                Log.w(TAG, "screen wake was not confirmed")
                return false
            }
            if (route.isBlPower() && (blPowerConfirmed || lit == true)) clearBlPowerOffRecord()
        }
        if (restoreFloor) restoreLoweredBrightness()
        stateGeneration.incrementAndGet()
        automaticOffGeneration = 0L
        intendedOffGeneration = 0L
        observedDarkGeneration = 0L
        pendingWakeGeneration = 0L
        intendedOff = false
        brightnessZeroOff = false
        vendorOverlayPossible = false
        appliedOffRoute = null
        clearOnLevelRecord()
        wakeTap.disarm()
        rendererAsleep = false
        BuiltinDashboard.onScreenAwake(true)
        onWakeCompleted?.invoke()
        Log.d(TAG, message)
        return true
    }

    /** Release the wake-overlay owner without ever leaving an intentionally dark panel behind. */
    @Synchronized
    fun close() {
        closeAdmission()
        if (intendedOff) wake() else wakeTap.disarm()
    }

    /** Close future screen-off and brightness admission without performing any hardware I/O. */
    fun closeAdmission() {
        synchronized(visibleHolds) {
            admissionClosed.set(true)
            visibleHolds.clear()
        }
        onWakeByTap = null
        onWakeCompleted = null
        onVisibleHoldsReleased = null
    }

    /**
     * Restore the screen and establish the safest available process-exit boundary. A failed privileged
     * proof actively retries the wake actuators on every call, even after an earlier fallback cleared
     * off intent. If both helper and root have permanently disappeared, physical backlight-power proof
     * is impossible: after an active wake attempt, Android interactivity plus positive brightness is an
     * explicit fail-open boundary so recovery can replace the wedged process. That degraded result is
     * not claimed to prove that a privileged `bl_power=4` epoch was physically relit.
     */
    @Synchronized
    fun restoreAndEstablishExitSafety(): Boolean {
        closeAdmission()
        if (intendedOff || observedLit() != true) wake() else wakeTap.disarm()
        val privilegedProof = observedLit()
        if (privilegedProof != null) return privilegedProof
        // Deliberately prefer a fresh control plane over a permanent recovery fence when privileged
        // readback has vanished. This can remain physically dark after an earlier bl_power=4 write.
        return power.isInteractive() && backlight.getBrightness() > 0
    }

    private fun sendDaemonChecked(cmd: String, beforeSubmit: () -> Boolean): DaemonLongResult =
        when (daemon) {
            is CheckedDaemon -> daemon.sendChecked(cmd, beforeSubmit)
            else -> {
                if (!daemon.available() || !beforeSubmit()) DaemonLongResult.NotSubmitted
                else daemon.send(cmd)?.let(DaemonLongResult::Reply) ?: DaemonLongResult.Indeterminate
            }
        }

    private fun runRootChecked(cmd: String, beforeSubmit: () -> Boolean): RootRunOutcome =
        when (root) {
            is CheckedRootShell -> root.runChecked(cmd, beforeSubmit)
            else -> {
                if (!root.observedUsable() || !beforeSubmit()) RootRunOutcome.NO_LAUNCH
                else if (root.run(cmd)) RootRunOutcome.RAN_OK else RootRunOutcome.RAN_FAILED
            }
        }

    // Write FB_BLANK to the first backlight device's bl_power (0=on, 4=off). Fails (exit!=0, so the
    // caller falls through) if there's no backlight node — never silently "succeeds" doing nothing.
    private fun blPower(on: Boolean): String {
        val v = if (on) 0 else 4
        return "d=\$(ls -d /sys/class/backlight/*/ 2>/dev/null|head -1);" +
            "[ -n \"\$d\" ]&&echo $v >\${d}bl_power"
    }

    // Fork-free: shell builtins only. Used once per process by [inheritedDark].
    private fun blPowerRead(): String =
        "for d in /sys/class/backlight/*/;do read v <\${d}bl_power&&echo \$v;break;done"

    companion object {
        private const val TAG = "ha-paneld/screen"
        internal const val REASON_DECLARED = "matches the declared route"
        internal const val REASON_HELPER_BEFORE_SU =
            "the helper daemon answered; su bl_power is used only when no helper is reachable"
        internal const val REASON_BRIGHTNESS_ZERO_NEVER_PROBES =
            "matches the declared route; brightness-zero never probes su or the helper daemon"
        internal const val REASON_CANCELLED_BY_TOUCH =
            "the off was cancelled by a touch during the screen-timeout wait; the panel stays awake"
        private const val REFUSAL_TOUCHED = "touched"
        internal const val REASON_VENDOR_UNREAD =
            "$REASON_DECLARED; the backlight node cannot be read, so the vendor's answer is taken as the off"
        internal const val REASON_VENDOR_UNRESOLVED =
            "the vendor's off could not be confirmed or undone, so the touch wake is kept"
        internal const val STAY_ON_SETTING = "stay_on_while_plugged_in"
        /** The screen-timeout refusal when stay-on is set and cannot be cleared; carried into the
         *  selection reason so diagnostics name the setting that defeated the timeout. */
        internal const val REFUSAL_STAY_ON =
            "$STAY_ON_SETTING keeps Android awake and WRITE_SECURE_SETTINGS is not granted to clear it"
        internal const val REASON_UNEXERCISED =
            "not yet exercised; no screen-off has occurred since this controller was constructed"
        private const val DEFAULT_ON = 160
        private const val MIN_ON = 10
        // Dim level for a screen-off that can't be made touch-wakeable: low but clearly on, never blank.
        private const val NO_WAKE_DIM = 10
        private const val KEYCODE_SLEEP = 223
        private const val KEYCODE_WAKEUP = 224
        // Android takes a moment to leave the interactive state, so the read-back is a short bounded
        // poll rather than one immediate sample. It runs inside the transition monitor, which the
        // privileged su/daemon calls around it already hold for a comparable time.
        /** Root injection is synchronous, so this only has to cover Android acting on the key. */
        private const val ROOT_CONFIRM_MS = 1_000L
        /**
         * Matches the helper's own `KEYEVENT` deadline. The helper kills a wedged `input` at 4 s, and
         * until then the injection may still land — long after this client abandoned its 500 ms read.
         * Confirming for less than that would call a slow sleep a failed one and dim a panel that is
         * about to go noninteractive anyway.
         */
        private const val DAEMON_CONFIRM_MS = 4_000L
        private const val KEYEVENT_POLL_MS = 100L
        // Confirm sleep twice as often without doubling renderer view-tree scans.
        private const val TIMEOUT_POLL_MS = KEYEVENT_POLL_MS / 2
        /** Written as the short timeout; Android raises it to its own minimum. */
        private const val SLEEP_TIMEOUT_MS = 1_000
        /** Android's minimum timeout (10 s on AOSP) plus its dim phase and slack. */
        private const val TIMEOUT_CONFIRM_MS = 20_000L
        /** `lockNow()` turns the display off at once; this only covers Android acting on it. */
        private const val LOCK_CONFIRM_MS = 2_000L
        /** Stargate blanks or relights the node within a few hundred ms of answering. */
        private const val VENDOR_CONFIRM_MS = 2_000L
        /** The 2.8.2 overwrite landed within 2 s of the wake; hold a margin beyond it. */
        private const val VENDOR_SETTLE_MS = 3_000L
        private const val VENDOR_SETTLE_POLL_MS = 250L
        /** Bounded hold after re-blanking a positive outside setting so a ramp to Android's floor is cleared. */
        private const val BRIGHTNESS_ZERO_SETTLE_MS = 2_000L
        private const val MAX_BRIGHTNESS_ZERO_SETTLE_MS = 10_000L
        private const val BRIGHTNESS_ZERO_SETTLE_POLL_MS = 250L
        /** Max 0..255 <-> 1..100% Stargate Ui.SetConfig rounding delta (floor, round or ceil). */
        private const val VENDOR_LEVEL_TOLERANCE = 2
    }
}
