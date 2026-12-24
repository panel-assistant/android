package io.panelassistant.android.control

import kotlin.math.abs

/*
 * What the owner of a panel should see of automatic brightness, in words that borrow nothing from the code under
 * test. The level automatic control picks is its own business: the rules bound it, they never predict it.
 *
 * Levels are 0 to 255, as Home Assistant shows them. Limits are percentages, as the owner enters them.
 */

/** Something that happens to the panel. Everything but the passing of time takes no time. */
internal sealed interface BrightnessStep {
    /** The room changes to [lux] at once and stays there. */
    data class Light(val lux: Int) : BrightnessStep
    /** The room changes to [lux] little by little over [minutes]. */
    data class LightDrifts(val lux: Int, val minutes: Int) : BrightnessStep
    /** The room shows [lux] for [seconds], then what it was before. */
    data class Flash(val lux: Int, val seconds: Int) : BrightnessStep
    /** The panel's own light sensor stops or starts reporting. */
    data class PanelSensor(val reports: Boolean) : BrightnessStep
    /** The owner chooses a light sensor in Home Assistant, or the panel's own again. */
    data class ChooseSensor(val homeAssistant: Boolean) : BrightnessStep
    /** The Home Assistant sensor is lost or comes back. */
    data class HomeAssistantSensor(val live: Boolean) : BrightnessStep
    /** Home Assistant tells the panel where the home is. A panel does not know it after a restart. */
    data class HomeIs(val place: Int) : BrightnessStep
    /**
     * The owner moves the app's slider on the panel. The finger comes down at [landsOn] and drags slowly to [level];
     * null for a single tap. Nothing happens on a dark screen.
     */
    data class Slider(val level: Int, val landsOn: Int? = null) : BrightnessStep
    /** Home Assistant sets a level, which also turns a dark screen on. */
    data class HomeAssistantSets(val level: Int) : BrightnessStep
    /** Another app, or Android's own slider, writes the brightness setting. */
    data class OtherApp(val level: Int) : BrightnessStep
    /** Another app takes the setting to [level] in many small writes, as a fade does. */
    data class OtherAppFades(val level: Int) : BrightnessStep
    /** The vendor's software or the firmware moves the backlight only. Nothing happens on a dark screen. */
    data class Firmware(val level: Int) : BrightnessStep
    /** Whether the app's brightness writes are accepted, by Android and by the root helper. */
    data class WritesAccepted(val yes: Boolean) : BrightnessStep
    /** Whether the app holds Android's permission to change settings. */
    data class Permission(val held: Boolean) : BrightnessStep
    data object ScreenOff : BrightnessStep
    data object ScreenOn : BrightnessStep
    /** The next automatic level finds that the screen was turned off just before it could be written. */
    data object OffDuringNextLevel : BrightnessStep
    data class Automatic(val on: Boolean) : BrightnessStep
    data class Minimum(val percent: Int) : BrightnessStep
    data class Maximum(val percent: Int) : BrightnessStep
    /** Both limits, saved one after the other. */
    data class Limits(val minimum: Int, val maximum: Int, val minimumFirst: Boolean) : BrightnessStep
    data object ResumeFullAutomatic : BrightnessStep
    data class Wait(val seconds: Int) : BrightnessStep
    /** The app's process ends without warning and starts again. */
    data object Restart : BrightnessStep
    /** The clock on the wall is corrected by [minutes]; no time passes. */
    data class ClockMoves(val minutes: Int) : BrightnessStep
}

/** What kind of panel a sequence runs on. */
internal data class BrightnessTraits(
    /** The screen is turned off by level 0 rather than by cutting the backlight's power. */
    val offIsLevelZero: Boolean = false,
    /** The panel already knows a week of this room. */
    val knowsRoom: Boolean = false,
    /** The share of a difference from the usual light that is applied, 0 to 100. */
    val sensitivity: Int = 50,
    val startLevel: Int = 128,
)

/** What can be told about the panel from outside at one moment. */
internal data class BrightnessSeen(
    val lit: Boolean,
    /** Android's brightness setting. */
    val level: Int,
    val automaticOn: Boolean,
    val minimum: Int,
    val maximum: Int,
    /** The app shows that a level chosen by hand is still being honoured. */
    val handChosen: Boolean,
)

/** A level the app wrote of its own accord, [atSecond] seconds into the step. */
internal data class OwnLevel(val atSecond: Long, val level: Int, val accepted: Boolean)

internal data class BrightnessResult(
    val seen: BrightnessSeen,
    val ownLevels: List<OwnLevel> = emptyList(),
    /** Seconds that passed during the step. */
    val seconds: Long = 0,
    /** The off of [BrightnessStep.OffDuringNextLevel] landed in this step. */
    val offLanded: Boolean = false,
    /** When, in seconds into the step, the screen first went dark; null if it never did. */
    val darkAtSecond: Long? = null,
    /** How long before the step the app last looked at the backlight, in seconds. */
    val lookedSecondsAgo: Long = 0,
)

/** A broken rule: its short name, which shrinking keeps, and what was seen. */
internal data class BrokenBrightness(val rule: String, val detail: String)

/** A fault of the app that the rules make room for, each with a test of its own that stops passing once it is gone. */
internal enum class KnownBrightnessFault {
    /** A level reached in steps too small to notice one at a time is not taken as chosen by hand, or only its start is. */
    SMALL_STEPS_NOT_COUNTED,
    /** A level Android refused is recorded as if it had been stored, so it is not tried again. */
    REFUSED_LEVEL_FORGOTTEN,
    /** On a panel turned off by level, another app's write seconds after the app last looked stays lit until the next regular pass. */
    OFF_SCREEN_STAYS_LIT,
    /** A level another app set below the lowest the app would use is taken to be that lowest level. */
    TOO_LOW_LEVEL_MISREAD,
    /**
     * After a start, while the app has set no level yet, a level asked for on a screen at 0 or below the lowest the app
     * would use is not taken as chosen by hand.
     */
    FIRST_LEVEL_FROM_DARK_NOT_COUNTED,
}

/** The rules, following one run, with room for the faults in [known]. */
internal class AutoBrightnessModel(
    private val traits: BrightnessTraits,
    start: BrightnessSeen,
    private val known: Set<KnownBrightnessFault> = KnownBrightnessFault.entries.toSet(),
) {
    /** A level chosen by hand: what it was, when, and where the panel then believed to be. */
    private data class Chosen(
        /** Null when it cannot be told which level the app took. */
        val level: Int?,
        val at: Long,
        val place: Int?,
        val ageUnknown: Boolean = false,
    )

    private var now = 0L
    private var before = start
    private var chosen: Chosen? = null
    private var place: Int? = null

    private var fromHomeAssistant = false
    private var homeAssistantLive = false
    private var panelReports = true
    private var lux = START_LUX
    private var storesLevels = true
    private var permission = true
    private val writesAccepted get() = storesLevels && permission
    /** The level the app last wrote by itself or was last asked for: what a change is measured against. */
    private var settledOn = start.level
    /** The last change from outside may have escaped the app, by [KnownBrightnessFault.SMALL_STEPS_NOT_COUNTED]. */
    private var unnoticed = false
    /** The app has set or taken a level since it started. */
    private var hasSetLevel = true

    private var on = true
    private var beforeOff = start.level
    private val writtenWhileOff = mutableListOf<Int>()
    /** When another app's write lit a screen that is off, and whether a new process even knows that it is off. */
    private var litByOthersAt: Long? = null
    /** That write fell to [KnownBrightnessFault.OFF_SCREEN_STAYS_LIT]. */
    private var mayStayLit = false
    private var offForgotten = false
    private var forgottenAt = 0L
    /** Open: what the app does by itself between an off that could not be carried out and the next on. */
    private var offRefused = false

    /** The app has had a reading from the panel's own sensor, or Home Assistant's, since its process started. */
    private var hadPanelReading = true
    private var hadHomeAssistantReading = false
    private val hadReading get() = if (fromHomeAssistant) hadHomeAssistantReading else hadPanelReading
    private var silentSince: Long? = null
    /** Since when nothing but time has passed. */
    private var calmSince = 0L
    /** The last level the app tried to write by itself, if Android refused it and no other followed. */
    private var refused: OwnLevel? = null
    /** Levels the app wrote lately, by itself or because it was told to, and when. */
    private var ownLately = listOf<Pair<Long, IntRange>>()

    /** A change of light worth following: the level before it, and whether the room became brighter. */
    private data class Followed(val level: Int, val brighter: Boolean, val at: Long, val movedAt: Long? = null)
    private var followed: Followed? = null
    private var beforeFlash: Pair<Int, Long>? = null
    private var steadySince = 0L
    /** Since when the app has watched the same sensor in the same place without a break. */
    private var watchingSince = 0L

    private val sensorLive get() = if (fromHomeAssistant) homeAssistantLive else panelReports

    /** The first rule that [step] broke, or null. */
    fun check(step: BrightnessStep, result: BrightnessResult): BrokenBrightness? {
        val was = before
        val seen = result.seen
        val wasChosen = chosen
        val wasOn = on
        val wasSilentSince = silentSince
        val wasCalmSince = calmSince
        val hadReadingBefore = hadReading
        val started = now
        now += result.seconds

        val broken = limits(step, was, seen)
            ?: screen(step, was, seen, result, wasOn)
            ?: byHand(step, was, seen, result)
        if (broken != null) return broken
        sensors(step)
        if (step !is BrightnessStep.Wait) calmSince = now

        return ownLevels(step, was, seen, result, wasChosen, wasSilentSince, hadReadingBefore, wasCalmSince, started)
            ?: following(step, was, seen, result)
            ?: atRest(seen).also { before = seen }
    }

    /** The owner's settings are kept as entered, and a maximum at or below the minimum is refused. */
    private fun limits(step: BrightnessStep, was: BrightnessSeen, seen: BrightnessSeen): BrokenBrightness? {
        var minimum = was.minimum
        var maximum = was.maximum
        fun min(percent: Int) { if (percent in 4..99 && percent < maximum) minimum = percent }
        fun max(percent: Int) { if (percent in 5..100 && percent > minimum) maximum = percent }
        when (step) {
            is BrightnessStep.Minimum -> min(step.percent)
            is BrightnessStep.Maximum -> max(step.percent)
            is BrightnessStep.Limits ->
                if (step.minimumFirst) { min(step.minimum); max(step.maximum) } else { max(step.maximum); min(step.minimum) }
            else -> Unit
        }
        if (seen.minimum != minimum || seen.maximum != maximum) {
            return BrokenBrightness("limits are saved only as a valid pair",
                "expected $minimum to $maximum, saved ${seen.minimum} to ${seen.maximum}")
        }
        val automatic = if (step is BrightnessStep.Automatic) step.on else was.automaticOn
        if (seen.automaticOn != automatic) {
            return BrokenBrightness("only the owner switches automatic brightness", "expected $automatic, seen ${seen.automaticOn}")
        }
        return null
    }

    /** Only a deliberate off darkens the screen, and only a deliberate on ends it, at a level the owner knows. */
    private fun screen(
        step: BrightnessStep, was: BrightnessSeen, seen: BrightnessSeen, result: BrightnessResult, wasOn: Boolean,
    ): BrokenBrightness? {
        val wasForgotten = offForgotten
        val turnsOff = step is BrightnessStep.ScreenOff || result.offLanded
        val turnsOn = step is BrightnessStep.ScreenOn || step is BrightnessStep.HomeAssistantSets
        if (turnsOff && wasOn) {
            beforeOff = result.ownLevels.lastOrNull { it.accepted }?.level ?: was.level
            writtenWhileOff.clear()
        }
        // Open: what an off or on does while Android refuses writes, on a panel that is turned off by level.
        if (turnsOff || turnsOn) {
            val settled = writesAccepted || !traits.offIsLevelZero
            if (settled && seen.lit != turnsOn) {
                return BrokenBrightness("off and on are obeyed", "$step left the screen ${if (seen.lit) "lit" else "dark"}")
            }
            on = seen.lit
            offRefused = turnsOff && seen.lit
        } else if (step is BrightnessStep.Restart && !wasOn && traits.offIsLevelZero) {
            // Level 0 is all there is to tell such an off by, so a new process does not know it and lights the screen again.
            offForgotten = true
            forgottenAt = now
            on = seen.lit
        } else if (step is BrightnessStep.Restart) {
            offRefused = false
            if (seen.lit != wasOn) return BrokenBrightness("a restart leaves the screen as it was", "left it ${if (seen.lit) "lit" else "dark"}")
        } else if (offForgotten) {
            on = seen.lit
            if (!writesAccepted) forgottenAt = now
            if (!on && now - forgottenAt > SLACK_SECONDS) {
                return BrokenBrightness("a dark screen nobody asked for comes back", "still dark after ${now - forgottenAt} s")
            }
        } else if (!wasOn && litElsewhere(step, seen, result)) {
            // Open: the level meanwhile.
        } else if (seen.lit != wasOn) {
            return BrokenBrightness(
                if (wasOn) "brightness never blanks the screen" else "an off screen stays off",
                "$step left the screen ${if (seen.lit) "lit" else "dark"}",
            )
        }
        if (turnsOff || turnsOn) litByOthersAt = null
        if (on || turnsOff) offForgotten = false
        if (!on) when (step) {
            is BrightnessStep.OtherApp -> {
                if (mayBeOwn(step.level)) writtenWhileOff += beforeOff
                writtenWhileOff += step.level
            }
            is BrightnessStep.OtherAppFades -> writtenWhileOff += step.level
            is BrightnessStep.Slider -> if (was.lit) writtenWhileOff += maxOf(step.level, LOWEST_VISIBLE)
            else -> Unit
        }
        if (step is BrightnessStep.ScreenOn && !wasOn && on && writesAccepted && !wasForgotten) {
            // A level set in the meantime is the newer wish on a panel turned off by level. Open: which one, when there
            // were several, and what holds on other panels.
            val expected = if (traits.offIsLevelZero && writtenWhileOff.isNotEmpty()) writtenWhileOff else writtenWhileOff + beforeOff
            // Open: whether a level below the lowest visible one is raised to it.
            if (expected.none { abs(it - seen.level) <= ROUNDING || it < LOWEST_VISIBLE && seen.level == LOWEST_VISIBLE }) {
                return BrokenBrightness("waking returns the level from before", "expected one of $expected, seen ${seen.level}")
            }
        }
        return null
    }

    /** On a panel turned off by level, another app's write may light the screen, but only for a moment. */
    private fun litElsewhere(step: BrightnessStep, seen: BrightnessSeen, result: BrightnessResult): Boolean {
        if (!traits.offIsLevelZero) return false
        if (step.fromOtherApp()) mayStayLit = result.lookedSecondsAgo <= LOOK_SECONDS && KnownBrightnessFault.OFF_SCREEN_STAYS_LIT in known
        val since = litByOthersAt ?: now.takeIf { step.fromOtherApp() } ?: return !seen.lit
        val until = result.darkAtSecond?.let { now - result.seconds + it } ?: now
        // Open: how short that moment is, and what happens while Android refuses the app's writes. The app tries again
        // at its next regular pass.
        if (!writesAccepted) mayStayLit = true
        litByOthersAt = (if (writesAccepted) since else now).takeIf { seen.lit }
        return until - since <= (if (mayStayLit) PASS_SECONDS else RELIT_SECONDS) || !writesAccepted
    }

    /** Another app writing a level the app itself wrote moments ago cannot be told from the app's write. */
    private fun mayBeOwn(level: Int) = ownLately.any { (at, levels) -> now - at <= OWN_WRITE_SECONDS && level in levels }

    private fun BrightnessStep.fromOtherApp() = this is BrightnessStep.OtherApp || this is BrightnessStep.OtherAppFades

    /** When a level counts as chosen by hand, that it wins at once, and when it stops counting. */
    private fun byHand(step: BrightnessStep, was: BrightnessSeen, seen: BrightnessSeen, result: BrightnessResult): BrokenBrightness? {
        val setting = when (step) {
            is BrightnessStep.Slider -> step.level.takeIf { was.lit }
            is BrightnessStep.HomeAssistantSets -> step.level
            is BrightnessStep.OtherApp -> step.level.takeIf { on }
            is BrightnessStep.OtherAppFades -> step.level.takeIf { on }
            else -> null
        }
        val stored = writesAccepted || step.fromOtherApp()
        if (setting != null && stored) {
            // The app raises its own levels to the lowest visible one; another app's level is left as it is.
            val wanted = if (step.fromOtherApp()) setting else maxOf(setting, LOWEST_VISIBLE)
            if (abs(seen.level - wanted) > ROUNDING) {
                return BrokenBrightness("a level chosen by hand wins at once", "asked for $wanted, seen ${seen.level}")
            }
        }

        val held = chosen
        val age = held?.let { now - it.at } ?: 0
        // Open: a change too small to notice may be left alone. Small changes add up to one that must not be.
        val ambiguous = setting != null && (abs(seen.level - settledOn) < NOTICEABLE || step.fromOtherApp() && mayBeOwn(seen.level))
        val inSmallSteps = setting != null && KnownBrightnessFault.SMALL_STEPS_NOT_COUNTED in known &&
            (step is BrightnessStep.OtherAppFades || step is BrightnessStep.Slider && step.landsOn != null || abs(seen.level - was.level) < NOTICEABLE)
        val firstFromDark = !step.fromOtherApp() && was.level < LOWEST_VISIBLE && !hasSetLevel &&
            KnownBrightnessFault.FIRST_LEVEL_FROM_DARK_NOT_COUNTED in known
        val tooLow = (step.fromOtherApp() && seen.level < LOWEST_VISIBLE || was.level in 1 until LOWEST_VISIBLE || settledOn in 1 until LOWEST_VISIBLE) &&
            KnownBrightnessFault.TOO_LOW_LEVEL_MISREAD in known
        /** true: must count; false: must not; null: either will do. */
        val expected: Boolean? = when {
            step is BrightnessStep.ResumeFullAutomatic -> false
            step is BrightnessStep.Automatic && !step.on -> false
            // Open: whether a level set while automatic brightness is off counts once it is switched on.
            !seen.automaticOn || !was.automaticOn -> null
            // A change too small to notice, or one that a known fault misses, still leaves the choice before it.
            setting != null && held != null && !held.ageUnknown && age < HAND_SECONDS - FADED_SECONDS -> true
            setting != null && (ambiguous || inSmallSteps || firstFromDark || tooLow || offRefused || !on) -> null
            // Open: whether another app's write behind a dark screen counts.
            step.fromOtherApp() && !was.lit -> null
            // Open: whether a level that Android refused counts.
            setting != null -> if (stored) true else null
            // The same for a screen that is off and that another app has lit for a moment.
            step.fromOtherApp() -> null
            held == null -> false
            step is BrightnessStep.ChooseSensor && step.homeAssistant != fromHomeAssistant -> false
            step is BrightnessStep.HomeIs && held.place != null && held.place != step.place -> false
            // A level chosen before the panel knew its home may be dropped when it learns it.
            step is BrightnessStep.HomeIs && held.place == null -> null
            // Open: a corrected clock may end it early or late.
            held.ageUnknown || step is BrightnessStep.ClockMoves -> null
            age >= HAND_SECONDS + SLACK_SECONDS -> false
            // It may end a little early, once automatic control has all but taken over.
            age >= HAND_SECONDS - FADED_SECONDS -> null
            // Open: a level chosen in the last seconds before the process ended may not have been saved yet.
            step is BrightnessStep.Restart && age < SAVED_SECONDS -> null
            else -> true
        }
        if (expected == true && !seen.handChosen) {
            return BrokenBrightness(
                if (setting != null) "a level set from outside counts as chosen by hand" else "a level chosen by hand is honoured for four hours",
                "dropped after $age s at $step",
            )
        }
        if (expected == false && seen.handChosen) {
            return BrokenBrightness(
                if (held == null) "the app never takes its own change for the owner's" else "a level chosen by hand ends when it should",
                "still counts after $age s at $step",
            )
        }
        if (step is BrightnessStep.HomeIs) place = step.place
        if (step is BrightnessStep.Restart) place = null
        chosen = when {
            !seen.handChosen -> null
            inSmallSteps || setting != null && (tooLow || firstFromDark) -> Chosen(null, now, place)
            setting != null && (!stored || offRefused) -> Chosen(null, now, place)
            setting != null && !ambiguous || held == null -> Chosen(seen.level, now, place)
            // Open: which of the two the app took, and so when it ends.
            setting != null && step.fromOtherApp() && mayBeOwn(setting) -> held.copy(level = null, ageUnknown = true)
            step is BrightnessStep.ClockMoves -> held.copy(ageUnknown = true)
            // Open: whether the one before it comes back instead.
            step is BrightnessStep.Restart && age < SAVED_SECONDS -> held.copy(level = null)
            step is BrightnessStep.HomeIs -> held.copy(place = step.place)
            else -> held
        }
        if (setting != null && !ambiguous) settledOn = seen.level
        when (step) {
            is BrightnessStep.ScreenOn, is BrightnessStep.HomeAssistantSets -> ownLately += now to seen.level..seen.level
            is BrightnessStep.Slider -> (step.landsOn ?: step.level).let { ownLately += now to minOf(it, step.level)..maxOf(it, step.level) }
            else -> Unit
        }
        ownLately = ownLately.filter { now - it.first <= OWN_WRITE_SECONDS }
        if (setting != null) { unnoticed = inSmallSteps; if (seen.handChosen) hasSetLevel = true }
        return null
    }

    private fun sensors(step: BrightnessStep) {
        val wasLive = sensorLive
        when (step) {
            is BrightnessStep.PanelSensor -> panelReports = step.reports
            is BrightnessStep.ChooseSensor -> fromHomeAssistant = step.homeAssistant
            is BrightnessStep.HomeAssistantSensor -> homeAssistantLive = step.live
            is BrightnessStep.Restart -> { hadPanelReading = false; hadHomeAssistantReading = false; hasSetLevel = false }
            is BrightnessStep.WritesAccepted -> storesLevels = step.yes
            is BrightnessStep.Permission -> permission = step.held
            else -> Unit
        }
        if (panelReports) hadPanelReading = true
        if (fromHomeAssistant && homeAssistantLive) hadHomeAssistantReading = true
        silentSince = if (sensorLive) null else silentSince.takeIf { !wasLive } ?: now
    }

    /** The levels the app writes by itself: when it may, and how far they may go. */
    private fun ownLevels(
        step: BrightnessStep, was: BrightnessSeen, seen: BrightnessSeen, result: BrightnessResult, wasChosen: Chosen?,
        wasSilentSince: Long?, hadReadingBefore: Boolean, wasCalmSince: Long, started: Long,
    ): BrokenBrightness? {
        val lowest = level(minOf(was.minimum, seen.minimum)) - ROUNDING
        val highest = level(maxOf(was.maximum, seen.maximum)) + ROUNDING
        var previous: OwnLevel? = null
        for (own in result.ownLevels) {
            val at = started + own.atSecond
            fun broken(rule: String) = BrokenBrightness(rule, "wrote ${own.level} at ${own.atSecond} s of $step")
            if (!was.automaticOn && !seen.automaticOn) return broken("nothing moves by itself while automatic brightness is off")
            if (!hadReading && !hadReadingBefore) return broken("no level is guessed without a reading")
            val silent = silentSince
            // Open: how long a sensor may be silent before it counts as lost, and whether a fade goes on meanwhile.
            if (fromHomeAssistant && silent != null && wasSilentSince != null && at - silent > SLACK_SECONDS &&
                chosen == null && wasChosen == null && step.leavesControlAlone()
            ) return broken("a silent Home Assistant sensor is not replaced")

            // The limits do not bind while a level chosen by hand counts.
            if (chosen == null && wasChosen == null && own.level !in lowest..highest) return broken("automatic levels stay within the limits")

            val held = chosen
            if (held?.level != null && held == wasChosen && at - held.at in 0..FRESH_SECONDS && step.leavesControlAlone()) {
                // Open: the exact share. Automatic control starts again with a fifth of its influence.
                if (abs(own.level - held.level) > FRESH_CHANGE) {
                    return broken("a level chosen by hand still weighs most for a while")
                }
            }
            if (step is BrightnessStep.Wait && started - wasCalmSince >= SETTLED_SECONDS) {
                previous?.let { if (own.atSecond - it.atSecond < CALM_SECONDS) return broken("a calm room is not adjusted all the time") }
                // The first may be far off where it cannot be told which level the app took as chosen by hand.
                val steadyFrom = previous?.level ?: was.level.takeIf { wasChosen == null || wasChosen.level != null }
                // Open: how far the level moves by itself in a room whose usual light is known.
                if (!traits.knowsRoom && writesAccepted && steadyFrom != null && abs(own.level - steadyFrom) > SMOOTH_CHANGE) return broken("in a calm room the level only drifts")
            }
            previous = own
            ownLately += at to own.level..own.level
            refused = own.takeIf { !it.accepted }
            if (own.accepted) { settledOn = own.level; unnoticed = false; hasSetLevel = true }
        }
        if (was.lit && on && step.leavesControlAlone() && seen.level != was.level && result.ownLevels.none { it.accepted }) {
            return BrokenBrightness("the level moves only for a reason", "it went from ${was.level} to ${seen.level} at $step")
        }
        // A level chosen by hand replaces the one that was refused.
        if (!step.leavesControlAlone() && chosen != null && result.ownLevels.isEmpty()) refused = null
        return null
    }

    /** A lasting change of light moves the screen the same way; a short flash leaves it where it was. */
    private fun following(step: BrightnessStep, was: BrightnessSeen, seen: BrightnessSeen, result: BrightnessResult): BrokenBrightness? {
        val controls = on && !offRefused && seen.automaticOn && chosen == null && writesAccepted && refused == null && !fromHomeAssistant && panelReports
        val roomToMove = level(seen.maximum) - level(seen.minimum) >= 80
        when (step) {
            is BrightnessStep.Light -> {
                val calm = now - steadySince >= SETTLED_SECONDS
                val brighter = step.lux >= 1000 && lux <= 10
                val darker = step.lux <= 10 && lux >= 1000
                followed = Followed(was.level, brighter, now).takeIf { calm && (brighter || darker) }
                if (step.lux != lux) steadySince = now
                beforeFlash = null
                lux = step.lux
            }
            is BrightnessStep.LightDrifts -> { lux = step.lux; steadySince = now; followed = null; beforeFlash = null }
            is BrightnessStep.Flash -> {
                beforeFlash = if (now - result.seconds - steadySince >= SETTLED_SECONDS) was.level to now else null
                followed = null
            }
            is BrightnessStep.Wait -> Unit
            else -> { followed = null; beforeFlash = null; steadySince = now; watchingSince = now }
        }
        if (!controls || !roomToMove) { followed = null; beforeFlash = null; steadySince = now; return null }

        followed?.let { change ->
            if (change.movedAt == null) result.ownLevels.firstOrNull()?.let { followed = change.copy(movedAt = now - result.seconds + it.atSecond) }
        }
        // Open: how far it moves, and how it settles. With no sensitivity only the usual light counts.
        followed?.takeIf { now - it.at >= SLACK_SECONDS }?.let {
            followed = null
            // The usual light of this time of day has moved on by itself.
            if (now - it.at > SAME_LIGHT_SECONDS) return null
            val moved = seen.level - it.level
            if (traits.sensitivity < 50) return null
            if ((it.movedAt ?: now) - it.at > if (it.at - watchingSince > LEARNING_SECONDS) PROMPT_SECONDS else LEARNING_PROMPT_SECONDS) {
                return BrokenBrightness("a lasting change of light is acted on promptly", "nothing for ${(it.movedAt ?: now) - it.at} s")
            }
            if (if (it.brighter) moved < CLEAR_CHANGE else moved > -CLEAR_CHANGE) {
                return BrokenBrightness("the screen follows a lasting change of light",
                    "the room became ${if (it.brighter) "brighter" else "darker"}; the level went from ${it.level} to ${seen.level}")
            }
        }
        // Open: the level while the flash lasts and in the first minutes after it.
        beforeFlash?.takeIf { now - it.second >= SETTLED_SECONDS }?.let { (level, at) ->
            beforeFlash = null
            if (now - at <= SAME_LIGHT_SECONDS && abs(seen.level - level) > FLASH_LEFTOVER) {
                return BrokenBrightness("a flash of light leaves no trace", "the level went from $level to ${seen.level}")
            }
        }
        return null
    }

    /** What holds once nothing but time has passed for a while. */
    private fun atRest(seen: BrightnessSeen): BrokenBrightness? {
        if (!on || offRefused || !seen.automaticOn || !writesAccepted || !sensorLive || now - calmSince < SLACK_SECONDS) return null
        refused?.let {
            if (KnownBrightnessFault.REFUSED_LEVEL_FORGOTTEN in known) return null
            if (abs(seen.level - it.level) > ROUNDING) {
                return BrokenBrightness("a refused level is tried again", "${it.level} was refused; the level is still ${seen.level}")
            }
        }
        val lowest = level(seen.minimum) - NOTICEABLE
        val highest = level(seen.maximum) + NOTICEABLE
        if (unnoticed) return null
        if (seen.level < LOWEST_VISIBLE && KnownBrightnessFault.TOO_LOW_LEVEL_MISREAD in known) return null
        if (chosen == null && seen.level !in lowest..highest) {
            return BrokenBrightness("automatic control brings the level within the limits", "${seen.level} is outside $lowest to $highest")
        }
        return null
    }

    /** Steps that give the app no reason of its own to settle on a new level. */
    private fun BrightnessStep.leavesControlAlone() = when (this) {
        is BrightnessStep.Wait, is BrightnessStep.Light, is BrightnessStep.LightDrifts, is BrightnessStep.Flash,
        is BrightnessStep.PanelSensor, is BrightnessStep.ClockMoves, is BrightnessStep.Firmware,
        is BrightnessStep.WritesAccepted, is BrightnessStep.Permission, is BrightnessStep.OffDuringNextLevel, is BrightnessStep.HomeIs -> true
        else -> false
    }

    private fun level(percent: Int) = percent * 255 / 100

    internal companion object {
        const val START_LUX = 100
        /** Below this a panel may look dark. */
        const val LOWEST_VISIBLE = 10
        const val ROUNDING = 2
        /** How long a level chosen by hand counts. */
        const val HAND_SECONDS = 4 * 3600L
        /** Automatic control looks at a calm room about once a minute; twice that is late. */
        const val SLACK_SECONDS = 120L
        /** By then a level chosen by hand is stored for the next process. */
        const val SAVED_SECONDS = 10L
        /** After this nothing should be settling any more. */
        const val SETTLED_SECONDS = 600L
        /** How long a level chosen by hand is clearly the stronger voice. */
        const val FRESH_SECONDS = 600L
        /** A fifth of the whole range, and a little for rounding. */
        const val FRESH_CHANGE = 60
        /** The end of the four hours in which automatic control already has nearly all its influence. */
        const val FADED_SECONDS = 1800L
        /** Changes below this are too small to notice. */
        const val NOTICEABLE = 4
        /** How long another app may light a screen that is off. */
        const val RELIT_SECONDS = 10L
        /** The service looks at the whole panel once a minute. */
        const val PASS_SECONDS = 61L
        const val LOOK_SECONDS = 5L
        /** A rise must last a moment first. */
        const val PROMPT_SECONDS = 5L
        /** For half an hour after a start the app only smooths the light. */
        const val LEARNING_SECONDS = 1800L
        /** Meanwhile a change just after a look may show only at the next one, a minute later. */
        const val LEARNING_PROMPT_SECONDS = 65L
        /** From a dark room to a bright one the level moves by more than this, whatever the room is used to. */
        const val CLEAR_CHANGE = 10
        const val SAME_LIGHT_SECONDS = 1800L
        /** The most the level moves at once as a level chosen by hand fades. */
        const val SMOOTH_CHANGE = 20
        const val CALM_SECONDS = 50L
        const val OWN_WRITE_SECONDS = 4L
        /** A tenth of the whole range. */
        const val FLASH_LEFTOVER = 25
    }
}
