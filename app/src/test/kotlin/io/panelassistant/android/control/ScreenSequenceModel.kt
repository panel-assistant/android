package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import kotlin.math.abs

/**
 * What the owner should see, whatever the panel does inside. It keeps a set of fair outcomes instead of
 * predicting one, and it judges in two tiers:
 *
 *  - [alwaysTrue]: safety and honesty. These hold with faults too, each within the bound it states.
 *  - [whenAllWorks]: exact outcomes. Asked only when everything worked before and after the step, nothing else
 *    happened during it, and at least [CHECK_S] seconds passed calmly since the last fault.
 *
 * `// Open:` marks what nobody has decided; every sensible outcome is allowed there.
 *
 * A [KnownFault] is one that is known and not yet repaired. A run that meets one of the [excused] is not judged after it, or not
 * by the rules that the fault spoils.
 */
internal class OwnerView(private val excused: Set<KnownFault> = KnownFault.entries.toSet()) : ScreenSequenceRules {
    /** Faults found by these sequences and not yet repaired; [ScreenSequenceKnownFaultsTest] fails once one is gone. */
    internal enum class KnownFault {
        /** While the vendor does not answer, a lit panel counts as off: its dashboard is frozen and swallows touches. */
        REFUSED_VENDOR_OFF_COUNTS_AS_DONE,
        /** An off that finds the backlight's power already off falls back to its level, so no wake restores the power. */
        OFF_FORGETS_POWERED_OFF_BACKLIGHT,
        /** A wake that nothing confirms counts as done and takes the touch away from a panel that is still dark. */
        UNPROVEN_WAKE_DISARMS_TOUCH,
        /** A refused off leaves the panel visible, but the app goes on as if it were off: it no longer reports or holds
         *  the level, and does not light the panel if something else darkens it. */
        REFUSED_OFF_STILL_COUNTS_AS_OFF,
        /** Android's settings that could not be given back at the wake are not given back later either. */
        FAILED_RESTORE_IS_NOT_RETRIED,
        /** A refused off's lowest level is what the panel comes back to after the next off. */
        LOWEST_LEVEL_OUTLIVES_NEXT_OFF,
        /** The app remembers the level of an earlier wake, so a panel that went dark or to sleep by itself, or whose wake failed once,
         *  comes back at that level and not at its latest one. */
        WAKE_USES_AN_OLDER_LEVEL,
        /** A vendor's panel that wakes from Android's own sleep keeps the waking touch while lit: it swallows the next
         *  touch and brings an older level back. Spoils only what that touch does, so the run goes on. */
        WAKE_FROM_ANDROID_SLEEP_KEEPS_TOUCH,
        /** A new app process that cannot take over a dark panel leaves the dashboard frozen, also once the panel is lit. */
        FAILED_TAKEOVER_FREEZES_DASHBOARD,
    }

    private enum class By { OWNER, AUTO_SLEEP, UNCLEAR }

    /** One step with what surrounds it. [clear]: nothing else happened during it. [calm]: and everything worked. */
    private inner class Moment(val step: Step, val before: Seen, val after: Seen, val result: StepResult) {
        val others: List<Happening> = when (step) {
            is Step.Happens -> result.during - step.what
            is Step.Slider -> result.during - Happening.Touch // The finger on the slider.
            else -> result.during
        }
        val clear = others.isEmpty()
        val calm = clear && works(before.conditions) && works(after.conditions)
        val readable = before.conditions.backlightReadable && after.conditions.backlightReadable
        val refused = result.accepted == false
        val turnsOff = step == Step.Off || step == Step.AutoOff
        val turnsOn = step == Step.On || step is Step.OnAt
        val touch = step == Step.Happens(Happening.Touch)
        val waited = (step as? Step.Wait)?.seconds ?: 0
        val statePassRan = step == Step.StatePass || waited >= CHECK_S
    }

    private lateinit var traits: PanelTraits

    // Whether the screen may fairly be on, and may fairly be off because of somebody. At least one is true.
    private var mayBeOn = true
    private var mayBeOff = false
    private var offBy = By.UNCLEAR

    // The levels asked for last, and older or outside levels that are still fair at the next wake.
    private var wanted = emptySet<Int>()
    private var alsoFair = emptySet<Int>()
    private var levelKnown = true
    /** A refused off left the panel visible at its lowest level. */
    private var atFloor = false

    // The owner's own Android settings; null when a lost save means nobody can know them.
    private var timeouts: Set<Int>? = emptySet()
    private var stayOns: Set<Int>? = emptySet()
    private var restoreOwed = false
    private var restoreFailed = false
    private var savesFailed = false

    var met: KnownFault? = null
        private set
    /** An off was refused and nothing has woken the panel since. */
    private var refusedOff = false

    // Seconds of waiting: since the last fault, since the app started, and dark with no way to wake by touch.
    private var calmFor = CHECK_S
    private var upFor = CHECK_S
    private var deadFor = 0
    private var sinceOutside = READING_KEPT_S
    /** Since the glass last changed. */
    private var steadyFor = 0
    private var passesSinceWrite = 0
    /** An outside level arrived during an off by brightness alone. */
    private var levelWhileDark = false
    /** The vendor's panel woke with Android or with something broken, at one of several fair levels. */
    private var wokeAtOpenLevel = false
    private var asleepSinceStart = false
    private var darkAtStart = false
    /** The vendor's panel woke from Android's own sleep and has kept its touch window since. */
    private var touchKept = false
    /** An off by Auto-sleep was refused and left the panel at its lowest level, and nobody has come since. */
    private var dimmedByAutoSleep = false
    /** State passes in a row that found the panel lit at one unchanged level. */
    private var steadyPasses = 0

    override fun begin(traits: PanelTraits, seen: Seen) {
        this.traits = traits
        wanted = setOf(seen.level)
        timeouts = setOf(seen.screenTimeoutMs)
        stayOns = setOf(seen.stayOnMask)
    }

    override fun check(phase: Phase, step: Step, before: Seen, after: Seen, result: StepResult): Broken? {
        val m = Moment(step, before, after, result)
        if (Happening.AppKilled in result.during && (!before.lit || !after.lit)) darkAtStart = true
        if (met == null) met = knownFault(m)?.takeIf { it in excused }
        if (met != null) return null
        val sure = m.calm && calmFor >= CHECK_S
        // Android may sleep in the middle of a step, by itself or after its own timeout.
        val mayIdle = !traits.dashboardKeepsScreenOn && before.screenTimeoutMs < CHECK_S * 1000
        val androidSlept = !before.androidAwake || !after.androidAwake || Happening.AndroidSleeps in m.others || mayIdle
        if (vendorRoute() && androidSlept) touchKept = true
        alwaysTrue(m)?.let { return it }
        if (sure) undoneByTouch(m)?.let { return it }
        noteDimming(m)
        learn(m, sure)
        val broken = if (sure) whenAllWorks(m) else null
        if (after.dashboardRuns) darkAtStart = false
        if (after.lit && after.touch == TouchDoes.REACHES_DASHBOARD) touchKept = false
        return broken
    }

    /** The later phases need no question here: by then every step is judged by [whenAllWorks]. */
    override fun phaseEnded(phase: Phase, seen: Seen): Broken? = when {
        phase != Phase.SETTLED || met != null -> null
        dead(seen) && !countsAsOff() -> Broken("dark-and-dead", "expected light or a touch that wakes, saw ${brief(seen)}")
        !seen.lit && !seen.androidAwake && traits.touchWakesAndroid && seen.touch == TouchDoes.NOTHING ->
            Broken("asleep-touch-wakes", "expected a touch to wake Android, saw ${brief(seen)}")
        else -> null
    }

    private fun knownFault(m: Moment): KnownFault? {
        val before = m.before
        val after = m.after
        val helperFails = after.conditions.helper != Helper.WORKS
        // A first off gets there only by a lost answer or by something that lands in the middle of it.
        val lostAnswer = after.conditions.helper == Helper.LOSES_REPLY || after.conditions.root == Root.LOSES_REPLY
        val mayFall = !before.lit || lostAnswer || !m.clear
        // A second off at the lowest level changes nothing when all goes well.
        val troubled = lostAnswer || !before.lit && (helperFails || !m.clear || !after.conditions.wakeWindowAllowed || !after.conditions.settingsWritable)
        val lowered = after.setting <= lowest() && (troubled || after.setting < before.setting)
        val offFellToLevel = m.turnsOff && !after.lit && mayFall &&
            (lowered || (helperFails && (Happening.Touch in m.others || !after.conditions.settingsWritable)))
        val unproven = helperFails && after.conditions.helper != Helper.REFUSES_WRITES
        // A vendor that answers well may still be fading the panel out, which is no fault.
        val vendorFails = (listOf(before.conditions.vendor, after.conditions.vendor) + m.others.filterIsInstance<Happening.VendorIs>().map { it.mode })
            .any { it == Vendor.REFUSES || it == Vendor.LOSES_REPLY }
        return when {
            vendorRoute() && after.lit && !after.dashboardRuns && vendorFails -> KnownFault.REFUSED_VENDOR_OFF_COUNTS_AS_DONE
            powersBacklight() && (offFellToLevel || m.turnsOff && m.refused && !after.lit) -> KnownFault.OFF_FORGETS_POWERED_OFF_BACKLIGHT
            powersBacklight() && unproven && !m.turnsOff && !m.kills() && dead(after) &&
                before.touch == TouchDoes.WAKES_THROUGH_APP -> KnownFault.UNPROVEN_WAKE_DISARMS_TOUCH
            powersBacklight() && unproven && m.turnsOn && !m.refused && !after.lit -> KnownFault.UNPROVEN_WAKE_DISARMS_TOUCH
            powersBacklight() && darkAtStart && m.turnsOn && !m.refused && after.lit && !after.dashboardRuns ->
                KnownFault.FAILED_TAKEOVER_FREEZES_DASHBOARD
            restoreOwed && !m.before.lit && after.lit && m.calm &&
                (timeouts?.contains(after.screenTimeoutMs) == false || stayOns?.contains(after.stayOnMask) == false) ->
                KnownFault.FAILED_RESTORE_IS_NOT_RETRIED
            !offLightsUntilPass() && !vendorRoute() && refusedOff && !before.lit && after.lit && after.level <= lowest() ->
                KnownFault.LOWEST_LEVEL_OUTLIVES_NEXT_OFF
            !before.lit && after.lit && levelKnown && !fair(after.level) && !names(m, after.level) &&
                (passive(m.step) && !mayBeOff || m.turnsOn && !before.androidAwake && offLightsUntilPass()) ->
                KnownFault.WAKE_USES_AN_OLDER_LEVEL
            powersBacklight() && !m.turnsOff && !after.lit && before.setting > 0 && after.setting > 0 &&
                after.setting != before.setting && !fair(after.setting) &&
                !names(m, after.setting) && m.result.during.none { it is Happening.OtherAppBrightness } -> KnownFault.WAKE_USES_AN_OLDER_LEVEL
            else -> null
        }
    }

    /** [KnownFault.REFUSED_OFF_STILL_COUNTS_AS_OFF] spoils a few rules and nothing else, so the run goes on without them. */
    private fun countsAsOff() = refusedOff && KnownFault.REFUSED_OFF_STILL_COUNTS_AS_OFF in excused

    // ---- Rules that hold with faults too ----

    private fun alwaysTrue(m: Moment): Broken? {
        val before = m.before
        val after = m.after
        countDead(m)

        // The touch that the app catches to wake a dark panel presses nothing on the dashboard behind it, also when
        // it lands while the panel is left alone.
        val onlyTouches = (m.touch || m.waited > 0) && m.others.all { it == Happening.Touch }
        val caught = !before.lit && before.touch == TouchDoes.WAKES_THROUGH_APP
        if (onlyTouches && caught && m.result.touchesThroughDark > 0) {
            return Broken("tap-stays-off-dashboard", "expected the waking touch to press nothing, saw it pass through")
        }

        if (!m.clear) return null // Something landed in the middle; the settled checks judge the outcome.

        // Turning a lit panel dark with Android awake arms the touch first, and a dark panel keeps its touch until
        // it is lit, through failed wakes and repeated offs. A new app process and a withdrawn window are exempt.
        val darkened = m.turnsOff && (before.lit || (m.result.accepted == true && before.conditions.wakeWindowAllowed))
        val kept = !before.lit && before.androidAwake && before.touch == TouchDoes.WAKES_THROUGH_APP &&
            before.conditions.wakeWindowAllowed && after.conditions.wakeWindowAllowed && !m.kills()
        // Off by brightness alone, and Android still moves the backlight to a level that shows.
        val stillMoving = offLightsUntilPass() && traits.rampMs > 0 && after.setting > 0
        if ((darkened || kept) && dead(after) && !stillMoving) {
            return Broken("dark-keeps-touch", "expected a touch that wakes after ${m.step}, saw ${brief(after)}")
        }

        // Dark with Android awake and no waking touch lasts at most until the next dark check, while the app can
        // read the backlight and light it.
        val checked = m.step == Step.DarkCheck && deadFor >= 0 && dead(before) &&
            relightable(before) && relightable(after)
        if (dead(after) && !countsAsOff() && (deadFor >= CHECK_S || checked)) {
            return Broken("dark-and-dead", "expected the dark check to light the panel, saw ${brief(after)}")
        }

        // A lit panel is still lit right after its brightness was moved.
        val moves = m.step is Step.Slider || m.step is Step.AutoLevel || m.step is Step.OnAt
        if (moves && before.lit && !after.lit) {
            return Broken("brightness-never-blanks", "expected light after ${m.step}, saw ${brief(after)}")
        }

        return standIn(m) ?: honest(m)
    }

    /** One thing is broken and another can do its work, or the panel must not go dark without it. */
    private fun standIn(m: Moment): Broken? {
        val before = m.before
        val after = m.after
        val c = before.conditions
        if (c != after.conditions.copy(stayOnMask = c.stayOnMask)) return null
        val saveNeeded = offLightsUntilPass() || vendorRoute()
        if (m.turnsOff && saveNeeded && !c.savesWork && before.lit && !after.lit && after.androidAwake) {
            return Broken("no-dark-without-saved-level", "expected light after ${m.step} that could not be saved, saw ${brief(after)}")
        }
        // The vendor is there and refuses to light its screen: lit through Android alone it would go dark again.
        if (vendorRoute() && c.vendor == Vendor.REFUSES && (m.turnsOn || m.touch) && !before.lit && before.androidAwake &&
            before.touch == TouchDoes.WAKES_THROUGH_APP && before.reportedOn == false && after.lit
        ) {
            return Broken("refused-wake-stays-off", "expected the panel to stay off and tappable, saw ${brief(after)}")
        }
        val rootStandsIn = powersBacklight() && c == traits.allWorking().copy(helper = c.helper) && c.root == Root.WORKS
        if (rootStandsIn && c.helper == Helper.GONE && m.step == Step.Off && before.lit && m.refused) {
            return Broken("su-stands-in", "expected `su` to power the backlight off, saw ${brief(after)}")
        }
        if (rootStandsIn && c.helper in listOf(Helper.GONE, Helper.REFUSES_ALL, Helper.REFUSES_WRITES) &&
            (m.turnsOn || m.touch) && !before.lit && before.androidAwake &&
            before.touch != TouchDoes.REACHES_DASHBOARD && !after.lit
        ) {
            return Broken("su-stands-in", "expected `su` to power the backlight on, saw ${brief(after)}")
        }
        val lockStandsIn = traits.route == ScreenOff.SCREEN_TIMEOUT && c == traits.allWorking().copy(settingsWritable = false)
        if (lockStandsIn && m.step == Step.Off && before.androidAwake && m.refused) {
            return Broken("lock-stands-in", "expected the device admin's lock to put Android to sleep, saw ${brief(after)}")
        }
        return null
    }

    /** The next touch brings a panel back that Auto-sleep could not turn off and left at its lowest level. */
    private fun undoneByTouch(m: Moment): Broken? {
        val dim = m.before.lit && m.after.lit && m.after.level <= lowest() && wanted.all { it > lowest() }
        return if (dimmedByAutoSleep && m.touch && dim) {
            Broken("touch-undoes-refused-auto-off", "expected the owner's level after a touch, saw ${brief(m.after)}")
        } else null
    }

    private fun noteDimming(m: Moment) {
        val step = m.step
        val leavesIt = step is Step.Wait || step == Step.StatePass || (step is Step.Happens && when (step.what) {
            is Happening.OtherAppBrightness, is Happening.BacklightWritten, Happening.AppKilled, Happening.Touch -> false
            else -> true
        })
        dimmedByAutoSleep = m.clear && if (step == Step.AutoOff) {
            m.result.accepted != true && m.before.lit && !mayBeOff && !atFloor && m.before.touch == TouchDoes.REACHES_DASHBOARD &&
                m.before.setting > lowest() && m.after.lit && m.after.level <= lowest()
        } else dimmedByAutoSleep && leavesIt
    }

    /** What a command answers and what Home Assistant is told agree with the glass, when the glass can be read. */
    private fun honest(m: Moment): Broken? {
        val before = m.before
        val after = m.after
        val step = m.step
        if (step is Step.OnAt && m.refused && after.reportedLevel == step.level) {
            // Not news when it was already reported or set, and not wrong when the glass really shows it.
            val old = before.reportedLevel == step.level || before.setting == step.level
            if (!old && !(after.lit && fits(after.level, step.level))) {
                return Broken("failed-level-not-reported", "expected ${step.level} unreported, saw ${brief(after)}")
            }
        }
        if (m.turnsOff && m.refused && after.lit && !mayOnlyDim(after) &&
            before.reportedOn != false && after.reportedOn == false
        ) {
            return Broken("failed-off-not-reported", "expected a refused off to stay reported on, saw ${brief(after)}")
        }
        if (!m.readable || m.result.accepted != true) return null
        // The app's reading of the backlight may be a few seconds old.
        if (m.turnsOn && !after.lit && sinceOutside >= READING_KEPT_S && !(ignoresSetting() && !before.androidAwake)) {
            return Broken("on-told-truly", "expected light after an accepted $step, saw ${brief(after)}")
        }
        // A vendor that fades out may take a few seconds more; off-stays-dark looks again after the wait.
        // On the routes that keep Android awake an off may end by brightness alone, which only dims some panels.
        val mayGlow = !sleepsAndroid() &&
            (traits.lowestLevel > 0 || mayOnlyDim(after) || (vendorRoute() && traits.vendorFadeMs > 0L))
        if (m.turnsOff && after.lit && !mayGlow) {
            return Broken("off-told-truly", "expected dark after an accepted $step, saw ${brief(after)}")
        }
        // The vendor route promises a named level only when the glass shows it.
        if (step is Step.OnAt && vendorRoute() && !fits(after.level, step.level)) {
            return Broken("on-at-level", "expected level ${step.level} after it was accepted, saw ${brief(after)}")
        }
        return null
    }

    // ---- Exact outcomes when everything works ----

    private fun whenAllWorks(m: Moment): Broken? =
        commandOutcome(m) ?: screenOutcome(m) ?: levelOutcome(m) ?: reportOutcome(m) ?: ownerSettings(m)

    private fun commandOutcome(m: Moment): Broken? {
        val before = m.before
        val after = m.after
        val step = m.step
        if (m.turnsOn && !before.lit && countsAsOff()) return null
        return when {
            // Android may have slept by itself; a reading from then can make a good wake look failed until the next pass.
            m.turnsOn && m.refused && (before.androidAwake || sleepsAndroid()) ->
                Broken("on-not-refused", "expected $step to be accepted, saw ${brief(after)}")
            m.turnsOn && !after.lit && sinceOutside >= READING_KEPT_S -> Broken("on-lights", "expected light after $step, saw ${brief(after)}")
            step is Step.OnAt && !fits(after.level, step.level) ->
                Broken("on-at-level", "expected level ${step.level}, saw ${brief(after)}")
            // Whatever refused or half-done off came before, an ON ends it.
            m.turnsOn && !m.refused && !(touchKept && KnownFault.WAKE_FROM_ANDROID_SLEEP_KEEPS_TOUCH in excused) &&
                after.touch == TouchDoes.WAKES_THROUGH_APP ->
                Broken("on-gives-touch-back", "expected touches to reach the dashboard after $step, saw ${brief(after)}")
            m.turnsOn && clamps() && !mayBeOn && after.level <= lowest() ->
                Broken("on-lights", "expected more than the lowest level after $step, saw ${brief(after)}")
            step == Step.Off && m.refused && !offMayBeRefused(m) ->
                Broken("off-not-refused", "expected the off to be accepted, saw ${brief(after)}")
            // The injected sleep key is not used on a panel that would wake to a PIN.
            m.turnsOff && traits.route == ScreenOff.KEYEVENT && before.conditions.pin && after.conditions.pin &&
                before.androidAwake && !after.androidAwake ->
                Broken("pin-stays-awake", "expected Android to stay awake with a PIN set, saw ${brief(after)}")
            m.touch && !before.lit && !after.lit && !touchMayLeaveDark(m) && !countsAsOff() &&
                !(ignoresSetting() && !before.androidAwake) &&
                (before.touch == TouchDoes.WAKES_THROUGH_APP || before.touch == TouchDoes.WAKES_ANDROID) ->
                Broken("tap-lights", "expected light after one touch, saw ${brief(after)}")
            step == Step.AutoOn && !mayBeOn && offBy == By.AUTO_SLEEP && !after.lit ->
                Broken("auto-sleep-wakes-its-own", "expected light after its own off, saw ${brief(after)}")
            else -> null
        }
    }

    /** The screen stays as it was left until somebody changes it. */
    private fun screenOutcome(m: Moment): Broken? {
        val after = m.after
        val freshPass = m.statePassRan && (sinceOutside >= READING_KEPT_S || m.waited >= CHECK_S + READING_KEPT_S)
        val asRequested = if (offLightsUntilPass()) freshPass else m.waited >= SETTLE_S
        // Android may still be moving the backlight to the 0 it was given, and stop short of it. One pass takes a level
        // written meanwhile and the next one darkens the panel for good.
        val rampsOn = offLightsUntilPass() && traits.rampMs > 0 && passesSinceWrite < 2
        return when {
            // An off holds through regular passes, automatic brightness and outside writes. On the route that
            // darkens by brightness alone, an outside write may show until the next state pass.
            !mayBeOn && after.lit && !clamps() && !rampsOn && passive(m.step) && (!m.before.lit || asRequested) ->
                Broken("off-stays-dark", "expected dark after ${m.step}, saw ${brief(after)}")
            !mayBeOff && m.before.lit && !after.lit && passive(m.step) ->
                Broken("on-stays-lit", "expected light after ${m.step}, saw ${brief(after)}")
            else -> null
        }
    }

    private fun levelOutcome(m: Moment): Broken? {
        val after = m.after
        if (!levelKnown || mayBeOff || !after.lit || fair(after.level) || wokeAndroidOnly(m) || ignoresSetting()) return null
        val detail = "expected one of ${(wanted + alsoFair).sorted()}, saw ${brief(after)}"
        return when {
            // A wake returns to the level that held when the screen went off, or to a newer one.
            // The vendor's own level may show first after Android slept; the next vendor check puts it right.
            !m.before.lit && wakes(m) && traits.rampMs == 0L ->
                if (vendorRoute() && !m.before.androidAwake) null else Broken("wake-level", detail)
            // A lit panel keeps its level; one that the vendor moves is put right by the next vendor check.
            settledWait(m) && !(offLightsUntilPass() && !mayBeOn) -> if (vendorRoute() && countsAsOff()) null else Broken("level-stays", detail)
            else -> null
        }
    }

    private fun reportOutcome(m: Moment): Broken? {
        val after = m.after
        val steady = m.before.lit == after.lit && m.before.level == after.level
        // The app's reading may be from before the last change, so the first pass after one can still miss it.
        val seenByPass = m.statePassRan && steady && (steadyFor >= READING_KEPT_S || m.waited >= CHECK_S + READING_KEPT_S)
        if (!steady) steadyPasses = 0 else if (seenByPass) steadyPasses++
        if (seenByPass) {
            // Open: what is reported after a restart that found Android asleep, before the first wake.
            if (!after.lit && after.reportedOn == true && !asleepSinceStart) {
                return Broken("dark-reported-off", "expected the dark panel reported off, saw ${brief(after)}")
            }
            if (after.lit && !mayBeOff && after.reportedOn == false) {
                return Broken("lit-reported-on", "expected the lit panel reported on, saw ${brief(after)}")
            }
            // A pass waits for the next one before it reports a level, in case the level is still moving, and a
            // reading taken while it moved can put one pass wrong.
            // Open: which level to report when something wrote the backlight but not Android's setting.
            val reported = after.reportedLevel
            if (after.lit && !mayBeOff && steadyPasses >= REPORT_PASSES && reported != null &&
                maxOf(reported, after.level) > lowest() && !ignoresSetting() && !countsAsOff() &&
                abs(reported - after.level) > REPORT_TOLERANCE &&
                (reported != maxOf(after.setting, 1) || (vendorRoute() && after.setting > 0))
            ) {
                return Broken("level-reported", "expected the visible level reported, saw ${brief(after)}")
            }
        }
        // A lit panel's dashboard runs again by the next state pass.
        // Open: whether it runs behind Android's lock screen, and how soon after a wake it runs.
        if (seenByPass && m.before.lit && after.lit && !mayBeOff && !after.conditions.pin && !after.dashboardRuns) {
            return Broken("lit-dashboard-runs", "expected a running dashboard on a lit panel, saw ${brief(after)}")
        }
        return null
    }

    /** Whatever a sleep borrowed from Android's settings is back once the panel has been awake for a few seconds. */
    private fun ownerSettings(m: Moment): Broken? {
        val after = m.after
        val awake = m.before.androidAwake && after.androidAwake && after.lit
        if (m.waited < SETTLE_S || !awake || restoreOwed) return null
        val timeout = timeouts
        if (timeout != null && after.screenTimeoutMs !in timeout) {
            return Broken("screen-timeout-kept", "expected one of $timeout ms, saw ${after.screenTimeoutMs} ms")
        }
        val stayOn = stayOns
        if (stayOn != null && after.stayOnMask !in stayOn) {
            return Broken("stay-on-kept", "expected one of $stayOn, saw ${after.stayOnMask}")
        }
        // Open: which of the two stays when the owner changed one after a failed restore.
        if (!restoreFailed) {
            timeouts = setOf(after.screenTimeoutMs)
            stayOns = setOf(after.stayOnMask)
        }
        return null
    }

    // ---- What each step changes in the expectation ----

    private fun learn(m: Moment, sure: Boolean) {
        val step = m.step
        val ends = listOf(m.before.conditions, m.after.conditions)
        if (ends.any { !it.savesWork } || m.others.any { it is Happening.SavesWork }) savesFailed = true
        val restorable = ends.all { it.settingsWritable && it.secureSettingsWritable }
        if (!restorable || m.others.any { it is Happening.SettingsWritable || it is Happening.SecureSettingsWritable }) {
            restoreOwed = true
            if (!m.before.lit && m.after.lit) restoreFailed = true
        }

        for (other in m.others) happened(other, m, alone = false)
        when (step) {
            is Step.Happens -> happened(step.what, m, alone = m.clear)
            Step.Off -> turnedOff(m, By.OWNER)
            Step.AutoOff -> turnedOff(m, By.AUTO_SLEEP)
            Step.On -> turnedOn(m)
            is Step.OnAt -> {
                if (m.calm && !m.refused) {
                    wanted = setOf(step.level)
                    alsoFair = emptySet()
                    levelKnown = true
                    atFloor = false
                } else if (m.refused) {
                    alsoFair = alsoFair + step.level
                } else {
                    newLevel(step.level, replaces = false)
                }
                turnedOn(m)
            }
            is Step.Slider ->
                if (m.before.lit && m.before.touch == TouchDoes.REACHES_DASHBOARD) newLevel(step.level, levelReaches(m))
            // Open: whether an automatic level that arrives in the dark counts at the next wake, and whether automatic
            // brightness goes on after a refused off.
            is Step.AutoLevel ->
                if (m.after.lit && (!m.before.lit || mayBeOn && !refusedOff)) {
                    newLevel(step.level, m.before.lit && !mayBeOff && levelReaches(m))
                } else {
                    alsoFair = alsoFair + step.level
                }
            // Auto-sleep's wake ends its own off and leaves the owner's in force.
            Step.AutoOn -> if ((woke(m) || m.after.lit && offBy == By.AUTO_SLEEP) && (mayBeOn || offBy != By.OWNER)) lit(m)
            // Open: whether an approach ends an off that the owner made.
            Step.Approach -> if (woke(m)) lit(m)
            else -> Unit
        }
        // A dashboard that does not keep the screen on lets Android sleep after its own timeout.
        val idled = m.waited > 0 && m.before.lit && !m.after.androidAwake && !traits.dashboardKeepsScreenOn
        val tappedDashboard = m.others.all { it == Happening.Touch } && m.before.lit && m.after.lit &&
            m.before.touch == TouchDoes.REACHES_DASHBOARD && !m.turnsOff && !m.turnsOn
        if ((!m.clear && !tappedDashboard) || idled) {
            mayBeOn = true
            mayBeOff = true
        }
        // A fault may have ended an off, or its repair may still be under way.
        if (!sure && m.after.lit && !clamps()) mayBeOn = true
        passesRan(m)
        // A wake with everything working restores what was borrowed and clears what was saved for it.
        if (m.calm && !m.before.lit && m.after.lit && wakes(m)) {
            restoreOwed = false
            savesFailed = false
        }
        if (m.after.androidAwake) asleepSinceStart = false
        upFor += m.waited
        sinceOutside += m.waited
        steadyFor = if (m.before.lit == m.after.lit && m.before.level == m.after.level) steadyFor + m.waited else 0
        if (m.turnsOff) passesSinceWrite = 0 else if (m.statePassRan) passesSinceWrite++
        calmFor = if (m.calm) calmFor + m.waited else 0
    }

    private fun turnedOff(m: Moment, by: By) {
        if (sleepsAndroid() && m.after.setting <= lowest() && m.after.setting < m.before.setting) refusedOff = true
        if (m.before.lit && !atFloor) alsoFair = alsoFair + m.before.level
        if (m.after.lit && m.result.accepted != true) {
            refusedOff = true
            // Refused and visible. The panel may wait at its lowest level until the owner or auto-sleep moves on.
            mayBeOn = true
            // Auto-sleep leaves an off that is already in force alone, also when something lit the panel meanwhile.
            if (m.clear && !(by == By.AUTO_SLEEP && mayBeOff)) mayBeOff = false
            if (minOf(m.after.level, m.after.setting) <= lowest() && !atFloor) holdAtFloor()
            return
        }
        val alreadyOff = !mayBeOn
        if (m.refused) {
            // Dark although refused: an earlier off that still holds, a lost answer, or Android already asleep,
            // where the next wake may show the lowest level.
            if (!alreadyOff) offBy = By.UNCLEAR
            mayBeOff = true
            alsoFair = alsoFair + lowest()
            return
        }
        mayBeOn = false
        mayBeOff = true
        offBy = when {
            // Auto-sleep takes a panel that is already dark over without calling the off its own.
            !m.calm || (by == By.AUTO_SLEEP && !alreadyOff && !m.before.lit) -> By.UNCLEAR
            by == By.AUTO_SLEEP && alreadyOff -> offBy
            else -> by
        }
        when {
            m.after.lit && m.after.level <= lowest() -> if (!atFloor) holdAtFloor()
            // This off recorded the newest level the owner chose while the panel waited at its lowest.
            // Open: an owner's level equal to the lowest one, which the app cannot tell from its own.
            atFloor && m.calm -> {
                if (wanted.any { it > lowest() }) alsoFair = emptySet()
                atFloor = false
            }
            !m.after.lit -> atFloor = false
        }
    }

    private fun holdAtFloor() {
        wanted = wanted + alsoFair
        alsoFair = emptySet()
        atFloor = true
    }

    private fun turnedOn(m: Moment) {
        if (wokeAndroidOnly(m)) {
            mayBeOn = true
            mayBeOff = true
        } else if (m.after.lit && !m.refused) {
            // Open: a bare on after a refused off may keep the lowest level or return to the earlier one.
            lit(m)
        } else {
            mayBeOn = true
            if (!m.after.lit) mayBeOff = true
        }
    }

    /** The panel came on, or left the level at which a refused off had put it. */
    private fun woke(m: Moment) =
        m.after.lit && (!m.before.lit || ((refusedOff || !mayBeOn) && m.after.level > m.before.level))

    /** Somebody lit the panel. After a wake with everything working, the level it shows is the level now. */
    private fun lit(m: Moment) {
        refusedOff = false
        mayBeOn = true
        mayBeOff = false
        offBy = By.UNCLEAR
        val level = m.after.level
        val vendorsOwn = vendorRoute() && !m.before.androidAwake
        if (!m.before.lit || !m.calm) wokeAtOpenLevel = vendorsOwn || (vendorRoute() && !m.calm)
        if (!m.calm) {
            alsoFair = alsoFair + level
            if (level > lowest()) atFloor = false
            // Open: the level that stays after a wake that Android's setting did not take.
            if (!m.before.conditions.settingsWritable || !m.after.conditions.settingsWritable) levelKnown = false
        } else if (!vendorsOwn && (!m.before.lit || (atFloor && level > lowest()))) {
            val shown = (wanted + alsoFair).filter { fits(level, it) }.toSet()
            if (shown.isNotEmpty()) {
                wanted = shown
                // Open: which of the two wins when Android's setting and the backlight disagree at a wake.
                alsoFair = if (m.after.setting > 0) setOf(m.after.setting) else emptySet()
                atFloor = false
            }
        }
    }

    private fun happened(what: Happening, m: Moment, alone: Boolean) {
        val settingsAtRest = alone && m.before.lit && m.before.androidAwake && !restoreOwed
        when (what) {
            Happening.Touch ->
                if (alone && (m.before.lit || m.after.lit || m.before.touch != TouchDoes.NOTHING) && (!m.before.lit || m.before.touch == TouchDoes.WAKES_THROUGH_APP || woke(m))) {
                    val swallowed = vendorRoute() && m.before.lit && m.before.touch == TouchDoes.WAKES_THROUGH_APP
                    if (swallowed && KnownFault.WAKE_FROM_ANDROID_SLEEP_KEEPS_TOUCH in excused) levelKnown = false
                    turnedOn(m)
                }
            Happening.PowerKey, Happening.AndroidSleeps ->
                if (alone && !m.before.lit && m.after.lit) {
                    lit(m)
                } else if (!m.after.lit) {
                    // Open: on a route that keeps Android awake, whether Android's own sleep and wake end an off.
                    mayBeOn = true
                    mayBeOff = true
                    offBy = By.UNCLEAR
                }
            is Happening.OtherAppBrightness -> {
                outsideLevel(maxOf(what.level, traits.androidLowest), m, alone, throughSetting = true)
                // Open: the level of the next wake after another app set 0, which names no visible level.
                if (what.level == 0) levelKnown = false
            }
            is Happening.BacklightWritten ->
                outsideLevel(maxOf(what.level, traits.lowestLevel), m, alone, throughSetting = false)
            is Happening.VendorAutoBrightness -> outsideLevel(what.level, m, alone, throughSetting = false)
            is Happening.VendorRestarts ->
                if (what.lights) outsideLevel(traits.vendorLevel, m, alone, throughSetting = false)
            // Open: which value wins when the owner changes one while a sleep has borrowed it.
            is Happening.ScreenTimeoutSet ->
                timeouts = if (settingsAtRest) setOf(what.ms) else timeouts?.plus(what.ms)
            is Happening.StayOnWhilePluggedIn ->
                stayOns = if (settingsAtRest) setOf(what.mask) else stayOns?.plus(what.mask)
            Happening.AppKilled -> restarted(m, alone)
            else -> Unit
        }
    }

    private fun outsideLevel(level: Int, m: Moment, alone: Boolean, throughSetting: Boolean) {
        sinceOutside = 0
        passesSinceWrite = 0
        // A wake with no other off may miss a level that arrives while a refused off holds the lowest one; the next
        // off saves it, which [ScreenSequenceTest] checks by itself.
        if (refusedOff) levelKnown = false
        // Also when an off comes before the relight.
        if (level == 0 && KnownFault.WAKE_USES_AN_OLDER_LEVEL in excused) levelKnown = false
        val wasLit = m.before.lit
        when {
            // The vendor's own level does not become the owner's: the next vendor check puts it right.
            // Open: which of the two levels an off records when it comes before that check.
            // After a refused off it can be the owner's newer level.
            vendorRoute() && wasLit && !throughSetting ->
                if (level > 0) { if (atFloor) newLevel(level, replaces = false) else alsoFair = alsoFair + level }
            // A newer level written during an off by brightness alone is the level of the next wake.
            alone && throughSetting && offLightsUntilPass() && (!wasLit || !mayBeOn) && level > 0 -> {
                alsoFair = alsoFair + wanted
                wanted = setOf(level)
                levelWhileDark = true
            }
            // Open: whether a level written outside the app replaces the owner's on the other routes in the dark,
            // or on a lit panel when it moves only the backlight or only the setting.
            else -> newLevel(
                level,
                replaces = alone && wasLit && throughSetting && traits.backlightFollowsSetting && !vendorRoute(),
            )
        }
        // The vendor's screen may be lit from outside; the app may take that as on or keep it off.
        if (vendorRoute() && !wasLit && m.after.lit) mayBeOn = true
    }

    private fun restarted(m: Moment, alone: Boolean) {
        upFor = 0
        deadFor = -START_S
        asleepSinceStart = !m.before.androidAwake
        // Open: the level after a restart in the middle of a command, on every route, or over an off by brightness
        // that Android's own lowest level keeps visible.
        if (offLightsUntilPass() && mayBeOff && m.after.lit) levelKnown = false
        // After a failed save or a refused off, a restart may bring back another visible level.
        if (savesFailed || atFloor || !alone) levelKnown = false
        // Open: what becomes of borrowed settings when the save that recorded them failed before the restart.
        if (savesFailed) {
            timeouts = null
            stayOns = null
        }
        if (m.before.lit && m.before.setting > 0) wanted = wanted + m.before.setting
        val plain = m.calm && !mayBeOn && offBy != By.UNCLEAR
        offBy = By.UNCLEAR
        if (!mayBeOff || !m.before.androidAwake) return // A sleeping Android stays asleep.
        when {
            // A backlight switched off on purpose stays off and gets its touch back.
            plain && powersBacklight() -> Unit
            // The other two routes forget the off, and the panel is lit again by the next dark check.
            plain && !powersBacklight() && !sleepsAndroid() -> {
                mayBeOn = true
                mayBeOff = false
            }
            else -> mayBeOn = true
        }
    }

    private fun newLevel(level: Int, replaces: Boolean) {
        if (level <= 0) return
        if (replaces) {
            // The owner moved the level while a refused off held it low; without another off, the next wake may
            // still return to the level before that off.
            alsoFair = if (atFloor) alsoFair + wanted else emptySet()
            if (!atFloor) levelKnown = true
            wanted = setOf(level)
        } else {
            wanted = wanted + level
        }
    }

    /** What the regular passes settle: the vendor's level on a lit panel, and a level written during an off. */
    private fun passesRan(m: Moment) {
        if (!m.calm) return
        val vendorPutRight = vendorRoute() && settledWait(m) && m.before.lit && m.after.lit && !mayBeOff && !atFloor
        val outsideLevelTaken = offLightsUntilPass() && m.statePassRan && !mayBeOn && !m.after.lit && levelWhileDark
        if (outsideLevelTaken) levelWhileDark = false
        if (vendorPutRight && wokeAtOpenLevel) {
            // Whichever fair level the panel woke to is its level from here on.
            wanted = (wanted + alsoFair).filter { fits(m.after.level, it) }.toSet().ifEmpty { wanted }
            wokeAtOpenLevel = false
        }
        if (vendorPutRight || outsideLevelTaken) alsoFair = emptySet()
    }

    private fun countDead(m: Moment) {
        if (m.waited == 0 && m.clear) return
        val stuck = m.clear && dead(m.before) && dead(m.after) && relightable(m.before) && relightable(m.after)
        deadFor = if (stuck) deadFor + m.waited else minOf(0, deadFor + m.waited)
    }

    // ---- Small questions ----

    private fun dead(seen: Seen) = !seen.lit && seen.androidAwake && seen.touch != TouchDoes.WAKES_THROUGH_APP

    /** The app can see that the panel is dark and has a working way to light it. */
    private fun relightable(seen: Seen): Boolean {
        val c = seen.conditions
        val way = when {
            vendorRoute() -> c.vendor == Vendor.WORKS
            powersBacklight() -> c.helper == Helper.WORKS
            // Open: without the helper, the level already set must be written again, and not every panel acts on that.
            offLightsUntilPass() -> c.helper == Helper.WORKS || traits.backlightFollowsSetting && seen.setting == 0
            else -> traits.backlightFollowsSetting || c.helper == Helper.WORKS
        }
        // Open: what happens to an off when the app loses the right to show its touch window.
        return way && c.backlightReadable && c.settingsWritable && (c.wakeWindowAllowed || !mayBeOff)
    }

    // A touchscreen that cannot wake Android leaves a sleeping panel dark.
    // Open: when Android slept on top of a dark backlight, the first touch may wake Android only.
    private fun touchMayLeaveDark(m: Moment) =
        (!m.after.androidAwake && !traits.touchWakesAndroid) ||
            wokeAndroidOnly(m)

    /** Android slept on top of a dark backlight, and only Android woke. The dark check still bounds what follows. */
    private fun wokeAndroidOnly(m: Moment) =
        !m.before.androidAwake && !sleepsAndroid() && m.after.androidAwake &&
            (m.after.level <= lowest() || (offLightsUntilPass() && m.after.touch == TouchDoes.WAKES_THROUGH_APP))

    // Open: whether a PIN stops the accessibility lock; the timeout and admin locks may sleep with one.
    // Open: whether an off that finds Android already asleep is accepted.
    private fun offMayBeRefused(m: Moment) = clamps() || !m.before.androidAwake ||
        (m.before.conditions.pin && sleepsAndroid()) ||
        (traits.route == ScreenOff.KEYEVENT && traits.helperKeyDelayMs >= KEY_WINDOW_MS)

    // Open: which level such a panel keeps, apart from one named with an ON.
    private fun ignoresSetting() = vendorRoute() && !traits.backlightFollowsSetting

    private fun levelReaches(m: Moment) = m.clear && !m.refused &&
        works(m.before.conditions.copy(savesWork = true)) && works(m.after.conditions.copy(savesWork = true))

    private fun settledWait(m: Moment): Boolean {
        // Long after any change a vendor's panel shows the level at once; right after a wake a late write may still show.
        if (vendorRoute() && m.waited > 0 && sinceOutside >= 2 * READING_KEPT_S && upFor >= START_S && !wokeAtOpenLevel) return true
        val late = traits.vendorLateWriteMs?.let { (it / 1000L).toInt() + 1 } ?: 0
        return m.waited >= SETTLE_S + late && upFor >= START_S
    }

    private fun wakes(m: Moment) = when (val step = m.step) {
        is Step.Happens -> step.what == Happening.Touch || step.what == Happening.PowerKey
        else -> true
    }

    private fun passive(step: Step) = when (step) {
        is Step.Wait, Step.StatePass, Step.DarkCheck, Step.VendorCheck, Step.AutoOn, is Step.AutoLevel -> true
        else -> false
    }

    private fun Moment.kills() = step == Step.Happens(Happening.AppKilled)

    private fun works(c: Conditions) = c.copy(stayOnMask = 0, pin = false) == traits.allWorking()

    private fun fair(level: Int) = (atFloor && level <= lowest()) || (wanted + alsoFair).any { fits(level, it) }

    /** The step itself asks for [level]. */
    private fun names(m: Moment, level: Int) = when (val step = m.step) {
        is Step.OnAt -> fits(level, step.level)
        is Step.AutoLevel -> fits(level, step.level)
        else -> false
    }

    /** A level below the floor may be raised to it. */
    private fun fits(level: Int, asked: Int) =
        abs(level - asked) <= tolerance() || (asked < lowest() && level in asked..lowest())

    private fun tolerance() = if (vendorRoute()) 2 else 0
    private fun lowest() = maxOf(FLOOR, traits.lowestLevel)
    private fun vendorRoute() = traits.route == ScreenOff.VENDOR_RPC
    private fun offLightsUntilPass() = traits.route == ScreenOff.BRIGHTNESS_ZERO
    private fun powersBacklight() = traits.route == ScreenOff.SU_BLPOWER || traits.route == ScreenOff.DAEMON_BLPOWER
    private fun sleepsAndroid() = !vendorRoute() && !offLightsUntilPass() && !powersBacklight()

    /** The backlight never reaches 0 here, so an off by brightness alone only dims and may read as lit. */
    private fun clamps() = offLightsUntilPass() && traits.lowestLevel > 0

    /** Also so without the root helper, where Android does not take its backlight down to 0. */
    private fun mayOnlyDim(seen: Seen) = clamps() ||
        (offLightsUntilPass() && traits.androidLowest > 0 && seen.conditions.helper != Helper.WORKS)

    private fun brief(seen: Seen) =
        "lit=${seen.lit} level=${seen.level} awake=${seen.androidAwake} touch=${seen.touch} setting=${seen.setting} " +
            "dashboard=${seen.dashboardRuns} reported=${seen.reportedOn}/${seen.reportedLevel}"

    private companion object {
        const val FLOOR = 10
        /** Home Assistant is not told of a level change this small. */
        const val REPORT_TOLERANCE = 3
        /** And of a larger one by this many state passes. */
        const val REPORT_PASSES = 3
        /** How long the app keeps a reading of the backlight, in seconds. */
        const val READING_KEPT_S = 5
        /** The state pass and the dark check run this often, in seconds. */
        const val CHECK_S = 60
        /** Enough for a vendor check, and for a vendor's fade. */
        const val SETTLE_S = 6
        /** The regular checks of a new process begin within this many seconds. */
        const val START_S = 15
        /** A sleep key that acts later than this may be answered as a refusal. */
        const val KEY_WINDOW_MS = 4_000L
    }
}
