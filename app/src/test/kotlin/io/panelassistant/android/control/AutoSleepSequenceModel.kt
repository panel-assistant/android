package io.panelassistant.android.control

/*
 * What a panel's owner should see from Auto-sleep, in the owner's words only: what happened around the panel, whether
 * the screen gives light, and when that changed. Nothing here knows how the app decides.
 */

/** What Auto-sleep watches for somebody being near. */
internal enum class Watching { TOUCH_ONLY, PANEL_SENSOR, HOME_ASSISTANT }

internal enum class Presence { SOMEONE, NOBODY, UNKNOWN }

internal enum class Lamp { ON, OFF, UNAVAILABLE }

/** One thing that happens. */
internal sealed interface SleepStep {
    data class Wait(val seconds: Int) : SleepStep
    data object Touch : SleepStep
    data class PanelSees(val what: Presence) : SleepStep
    data class HomeAssistantSees(val what: Presence) : SleepStep
    data class RoomLight(val which: Int, val now: Lamp) : SleepStep
    /** The room light changes, then [then] happens, and only after that does the app get to the light's change. */
    data class LightOvertaken(val light: RoomLight, val then: SleepStep) : SleepStep
    /** The connection that carries Home Assistant's presence and room lights drops. */
    data object FeedLost : SleepStep
    data object FeedBack : SleepStep
    /** Home Assistant answers that it has no presence device for this panel; [FeedBack] ends that too. */
    data object NoDevice : SleepStep
    /** The presence devices are looked up again and are the same as before. */
    data object DevicesCheckedAgain : SleepStep
    data object OwnerOff : SleepStep
    data object OwnerOn : SleepStep
    /** Whether the panel can be switched dark. When it cannot, it stays lit, possibly dimmed. */
    data class OffWorks(val yes: Boolean) : SleepStep
    data class WakeWorks(val yes: Boolean) : SleepStep
    data class AutoSleep(val on: Boolean) : SleepStep
    data class TouchDelay(val seconds: Int) : SleepStep
    data class Watch(val what: Watching) : SleepStep
    data class LightsCount(val yes: Boolean) : SleepStep
    /** The app's process dies without warning and Android starts it again. */
    data object AppKilled : SleepStep
    /** The panel's wall clock is moved; the time that passes is not affected. */
    data class ClockMoved(val days: Int) : SleepStep
}

/** The screen started or stopped giving light. */
internal data class ScreenChange(val atMs: Long, val lit: Boolean)

/** What can be told from outside at one moment. */
internal data class SleepSeen(
    val atMs: Long,
    val lit: Boolean,
    val level: Int,
    val reportedOn: Boolean?,
    /** The learned delay as the Auto-sleep page states it, or null when it states none. */
    val statedDelayMs: Long?,
    /** The days Auto-sleep has learned from and still keeps, as day numbers. */
    val learnedDays: Set<Long>,
    /** The day the panel's wall clock shows. */
    val today: Long,
)

/** How one step went. [accepted] is the answer to [SleepStep.OwnerOff], otherwise null. */
internal data class SleepStepResult(val changes: List<ScreenChange>, val accepted: Boolean? = null)

internal data class SleepSettings(
    val on: Boolean = true,
    val watching: Watching = Watching.TOUCH_ONLY,
    val touchDelaySeconds: Int = 30,
    val lightsCount: Boolean = true,
)

/**
 * Rules the app is known to break. The random sequences pass over each, as narrowly as it can be told apart, and
 * [AutoSleepSequenceDefectTest] replays each. That test fails once the app keeps the rule; its entry here goes then.
 */
internal enum class SleepDefect {
    /** The first countdown after a screen the owner turned off comes on again runs out and the screen stays on. */
    NO_SLEEP_AFTER_OWNERS_OFF,
    /** A new process lights the screen it finds dark when Home Assistant's presence device gives no reading. */
    RESTART_LIGHTS_WITHOUT_A_READING,
    /**
     * Where touch alone counts, a restart or a new delay starts a countdown behind the dark screen. Until it has run
     * out, a room light that is on, or that goes off, lights the screen.
     */
    COUNTDOWN_BEHIND_A_DARK_SCREEN,
    /** When a lost feed returns, the screen goes off although a room light came on in the meantime. */
    RETURNING_FEED_IGNORES_A_LIGHT,
    /** An off that is refused on a screen that is dark already leaves it so that no touch and no "on" lights it. */
    REFUSED_OFF_STRANDS_A_DARK_SCREEN,
}

/** The rules. One instance follows one run, from a lit panel on which everything works and nobody is near. */
internal class AutoSleepOwnerView(
    private var settings: SleepSettings,
    first: SleepSeen,
    private val passedOver: Set<SleepDefect> = SleepDefect.entries.toSet(),
) {
    /** Why the screen is dark. */
    private enum class Dark {
        BY_OWNER, BY_AUTO_SLEEP,
        /** A new process found it dark while Auto-sleep is on. It counts as Auto-sleep's, whoever turned it off. */
        TAKEN_OVER,
        /** A new process found it dark and could not take it over, so it comes on, or is taken over at a later try. */
        LEFT_BEHIND,
        /** The rules do not say whose it is. */
        OPEN,
    }

    private enum class Feed { LIVE, LOST, NO_DEVICE }

    private var dark: Dark? = null
    /** The last restart, or change of what the panel can do. */
    private var steadySince = first.atMs
    private var offWorks = true
    private var wakeWorks = true
    private var feed = Feed.LIVE
    private var feedLostAt = 0L
    private var panel = Presence.NOBODY
    private var homeAssistant = Presence.NOBODY
    /** The last state the feed delivered; a lost feed leaves it as it was. */
    private var homeAssistantHeard = Presence.NOBODY
    private val lamps = arrayOf(Lamp.OFF, Lamp.OFF)
    private val lampsHeard = arrayOf(Lamp.OFF, Lamp.OFF)

    /** The last touch, or other wake that is somebody's doing: the screen stays on for a full delay after it. */
    private var lastActivity = first.atMs
    /** The last moment the source in use reported someone. */
    private var lastSomeone = NEVER
    /** The shortest learned delay stated since the last activity. */
    private var shortestDelay = first.statedDelayMs ?: SHORTEST_LEARNED_MS
    /** The latest moment from which the countdown may run. */
    private var latestStart = first.atMs
    /** The last moment at which something stood in the way of the screen going off. */
    private var lastBlocked = first.atMs
    /** The longest learned delay stated since [latestStart], or null when none was. */
    private var longestDelay = first.statedDelayMs
    /** The end of the longest countdown that was running when another started. */
    private var promisedUntil = NEVER
    /** An automatic off was, or may have been, refused, so the next try is open until there is activity again. */
    private var nextTryOpen = false
    /** The owner's off was refused on a lit screen, which then stays as it is until the owner or a wake changes it. */
    private var ownerRefused = false
    /** The screen should have come on and could not; it may come on by itself later. */
    private var wakeOwed = false
    /** See [SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF]: from that wake until something starts the countdown again. */
    private var firstAfterOwnersOff = false
    /** Something other than the panel's own sensor was watched while the screen was dark. */
    private var darkBesidesPanelSensor = false
    /** See [SleepDefect.COUNTDOWN_BEHIND_A_DARK_SCREEN]: when it has run out. */
    private var countdownInDarkUntil = NEVER
    /** See [SleepDefect.RETURNING_FEED_IGNORES_A_LIGHT]. */
    private var lightCameOnUnheard = false
    /** See [SleepDefect.REFUSED_OFF_STRANDS_A_DARK_SCREEN]. */
    private var stranded = false
    /** The level before a refused automatic off dimmed the lit screen. */
    private var dimmedFrom: Int? = null

    /** The days learned from the source in use; another source starts learning anew. */
    private var learnedDays = first.learnedDays

    private val lightsMatter get() = settings.on && settings.lightsCount
    private val usesTouchDelay
        get() = settings.watching == Watching.TOUCH_ONLY || settings.watching == Watching.HOME_ASSISTANT && feed == Feed.NO_DEVICE

    /** The state of the source in use, or null where touch alone counts. */
    private fun presence(): Presence? = when {
        usesTouchDelay -> null
        settings.watching == Watching.PANEL_SENSOR -> panel
        feed == Feed.LOST -> Presence.UNKNOWN
        else -> homeAssistantHeard
    }

    /** What a step may do to a dark screen. */
    private enum class Wake { MUST, MAY, NO }

    /** The first rule [step] broke, or null. */
    fun check(step: SleepStep, before: SleepSeen, after: SleepSeen, result: SleepStepResult): Broken? {
        if (step !is SleepStep.LightOvertaken) return follow(step, before, after, result) ?: atRest(before, after)
        // The light changed first, so its change is older than whatever [then] does to the screen.
        noteLight(step.light)
        // Both happen in one moment, in which the screen may go off and on again; only where it ends is judged.
        if (!after.lit && step.light.now != Lamp.ON && step.then != SleepStep.OwnerOff && offWorks) {
            // Open: a touch, or an on, in the very moment in which the last light lets the screen go off.
            dark = Dark.OPEN
            return atRest(before, after)
        }
        val change = if (before.lit == after.lit) emptyList() else listOf(ScreenChange(after.atMs, after.lit))
        return follow(step.then, before, after, result.copy(changes = change)) ?: atRest(before, after)
    }

    private fun follow(step: SleepStep, before: SleepSeen, after: SleepSeen, result: SleepStepResult): Broken? {
        val wasDark = dark != null
        val wake = apply(step, before, after).let {
            val unclaimed = dark == Dark.LEFT_BEHIND && step != SleepStep.OwnerOn && !settled(after.atMs)
            if ((stranded || unclaimed) && it == Wake.MUST || it == Wake.NO && lightMayWake(step, after.atMs)) Wake.MAY else it
        }
        for (change in result.changes) {
            (if (change.lit) cameOn(change.atMs, step, wake) else wentOff(change.atMs, step))?.let { return it }
        }
        if (step == SleepStep.OwnerOff) ownerOff(before, after, result)?.let { return it }
        if (wasDark && !after.lit && wake != Wake.NO) {
            if (wake == Wake.MUST && wakeWorks) return Broken(wakeRule(step), "the screen was dark and stayed dark")
            // Open: when a wake that could not be carried out is tried again.
            if (!wakeWorks) wakeOwed = true
        }
        if (step == SleepStep.AutoSleep(false) && (dark == Dark.BY_AUTO_SLEEP || dark == Dark.TAKEN_OVER)) dark = Dark.OPEN
        return level(step, before, after)
    }

    /** Takes [step] into the owner's picture and says what it may do to a dark screen. */
    private fun apply(step: SleepStep, before: SleepSeen, after: SleepSeen): Wake {
        val now = after.atMs
        val automatic = dark == Dark.BY_AUTO_SLEEP || dark == Dark.TAKEN_OVER
        val otherwise = if (dark == Dark.OPEN || dark == Dark.LEFT_BEHIND) Wake.MAY else Wake.NO
        when (step) {
            is SleepStep.Wait -> return when {
                dark == Dark.LEFT_BEHIND -> if (offWorks) Wake.MAY else Wake.MUST
                settings.watching != Watching.HOME_ASSISTANT || feed != Feed.LOST -> otherwise
                // Open: a screen taken over after a restart may wait for a tap when Home Assistant stays away.
                dark == Dark.TAKEN_OVER -> Wake.MAY
                dark != Dark.BY_AUTO_SLEEP -> otherwise
                now >= feedLostAt + FEED_GRACE_MS + SOON_MS && !wakeOwed -> Wake.MUST
                now >= feedLostAt + FEED_GRACE_MS -> Wake.MAY
                else -> Wake.NO
            }
            SleepStep.Touch -> {
                active(after)
                nextTryOpen = false
                return Wake.MUST
            }
            SleepStep.OwnerOn -> {
                // Open: whether turning on a screen that is already on starts the countdown again.
                mayRestart(after, sleepsAgain = false)
                firstAfterOwnersOff = firstAfterOwnersOff || ownerRefused && SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF in passedOver
                ownerRefused = false
                dimmedFrom = null
                return Wake.MUST
            }
            // Open: what a refused off does to a screen that is dark already.
            SleepStep.OwnerOff -> return if (offWorks) Wake.NO else Wake.MAY
            is SleepStep.PanelSees -> {
                val was = panel
                panel = step.what
                // Open: whether the panel's own sensor adds to what Home Assistant's devices say.
                if (settings.watching == Watching.HOME_ASSISTANT && feed != Feed.NO_DEVICE && step.what == Presence.SOMEONE) mayRestart(after)
                if (!settings.on || settings.watching != Watching.PANEL_SENSOR || was == step.what) return otherwise
                mayRestart(after)
                return when {
                    // Open: whether somebody walking up to the panel wakes a screen Auto-sleep turned off.
                    step.what == Presence.SOMEONE && automatic -> Wake.MAY
                    // Losing the sensor wakes only a screen Auto-sleep turned off, not one it took over.
                    step.what == Presence.UNKNOWN && dark == Dark.BY_AUTO_SLEEP -> Wake.MAY
                    else -> otherwise
                }
            }
            is SleepStep.HomeAssistantSees -> {
                homeAssistant = step.what
                return if (feed == Feed.LIVE) hear(after) else otherwise
            }
            is SleepStep.RoomLight -> return if (noteLight(step)) Wake.MUST else otherwise
            is SleepStep.LightOvertaken -> error("one light overtakes one step")
            SleepStep.FeedLost -> {
                if (feed == Feed.LIVE) { feed = Feed.LOST; feedLostAt = before.atMs }
                return otherwise
            }
            SleepStep.FeedBack -> {
                val was = feed
                if (was == Feed.LIVE) return otherwise
                feed = Feed.LIVE
                lightCameOnUnheard = lamps.indices.any { lamps[it] == Lamp.ON && lampsHeard[it] != Lamp.ON }
                // Lights that are on when the feed returns did not turn on now, so they hold but do not wake.
                lamps.copyInto(lampsHeard)
                if (was == Feed.LOST) {
                    if (settings.watching == Watching.HOME_ASSISTANT && now >= feedLostAt + FEED_GRACE_MS) {
                        mayRestart(after, sleepsAgain = false)
                    }
                    return hear(after)
                }
                homeAssistantHeard = homeAssistant
                if (!settings.on || settings.watching != Watching.HOME_ASSISTANT) return otherwise
                mayRestart(after)
                // Open: devices where there were none may be judged afresh.
                return if (automatic || homeAssistant == Presence.SOMEONE) Wake.MAY else otherwise
            }
            SleepStep.NoDevice -> {
                if (feed == Feed.LOST) lamps.copyInto(lampsHeard)
                val was = feed
                feed = Feed.NO_DEVICE
                if (was == feed || !settings.on || settings.watching != Watching.HOME_ASSISTANT) return otherwise
                startsOver(after)
                // Open: whether the screen comes on before the touch delay takes over.
                return if (automatic) Wake.MAY else otherwise
            }
            SleepStep.DevicesCheckedAgain, is SleepStep.ClockMoved -> return otherwise
            is SleepStep.OffWorks -> {
                // Open: how long after a refused off the next try comes.
                if (step.yes && !offWorks && now >= earliestOff()) nextTryOpen = true
                offWorks = step.yes
                steadySince = now
                return otherwise
            }
            is SleepStep.WakeWorks -> { wakeWorks = step.yes; steadySince = now; return otherwise }
            is SleepStep.AutoSleep -> {
                if (settings.on == step.on) return otherwise
                settings = settings.copy(on = step.on)
                startsOver(after)
                lastSomeone = NEVER
                if (step.on) lightsBeginToCount()
                return if (!step.on && automatic) Wake.MUST else otherwise
            }
            is SleepStep.TouchDelay -> {
                if (settings.touchDelaySeconds != step.seconds) mayRestart(after)
                settings = settings.copy(touchDelaySeconds = step.seconds)
                return otherwise
            }
            is SleepStep.Watch -> {
                if (settings.watching == step.what) return otherwise
                learnedDays = emptySet()
                settings = settings.copy(watching = step.what)
                startsOver(after)
                lastSomeone = NEVER
                return if (settings.on && automatic) Wake.MUST else otherwise
            }
            is SleepStep.LightsCount -> {
                // Lights that are on when they begin to count did not turn on now either.
                if (settings.lightsCount != step.yes) mayRestart(after, sleepsAgain = false)
                if (!settings.lightsCount && step.yes) lightsBeginToCount()
                settings = settings.copy(lightsCount = step.yes)
                return otherwise
            }
            SleepStep.AppKilled -> {
                // What the old process knew of a refused off went with it.
                dimmedFrom = null
                ownerRefused = false
                stranded = false
                firstAfterOwnersOff = false
                homeAssistantHeard = if (feed == Feed.LIVE) homeAssistant else Presence.UNKNOWN
                lamps.copyInto(lampsHeard)
                lightsBeginToCount()
                startsOver(after)
                steadySince = now
                if (dark == null) {
                    // With a presence source, a new process starts a full delay.
                    if (!usesTouchDelay) lastActivity = now
                    return Wake.NO
                }
                forgetActivity()
                dark = if (settings.on) Dark.TAKEN_OVER else Dark.BY_OWNER
                // Taking over a dark screen is a new off, and one that is refused lights the screen.
                if (!offWorks) {
                    dark = Dark.LEFT_BEHIND
                    stranded = settings.on && SleepDefect.REFUSED_OFF_STRANDS_A_DARK_SCREEN in passedOver
                    return Wake.MAY
                }
                if (settings.on && presence() == Presence.SOMEONE) return Wake.MAY
                return if (unreadable()) Wake.MAY else Wake.NO
            }
        }
    }

    /** Presence as the live feed states it now. */
    private fun hear(after: SleepSeen): Wake {
        val was = homeAssistantHeard
        homeAssistantHeard = homeAssistant
        val automatic = dark == Dark.BY_AUTO_SLEEP || dark == Dark.TAKEN_OVER
        val otherwise = if (dark == Dark.OPEN || dark == Dark.LEFT_BEHIND) Wake.MAY else Wake.NO
        if (unreadable()) return Wake.MAY
        if (!settings.on || settings.watching != Watching.HOME_ASSISTANT || was == homeAssistant) return otherwise
        mayRestart(after)
        return when (homeAssistant) {
            // Open: whether somebody arriving ends an off the owner made.
            Presence.SOMEONE -> if (automatic) Wake.MUST else Wake.MAY
            Presence.UNKNOWN -> if (dark == Dark.BY_AUTO_SLEEP) Wake.MAY else otherwise
            Presence.NOBODY -> otherwise
        }
    }

    /** See [SleepDefect.RESTART_LIGHTS_WITHOUT_A_READING]. */
    private fun unreadable() = dark == Dark.TAKEN_OVER && !usesTouchDelay && settings.watching == Watching.HOME_ASSISTANT &&
        feed == Feed.LIVE && homeAssistant == Presence.UNKNOWN && SleepDefect.RESTART_LIGHTS_WITHOUT_A_READING in passedOver

    /** See [SleepDefect.COUNTDOWN_BEHIND_A_DARK_SCREEN]. */
    private fun lightMayWake(step: SleepStep, now: Long): Boolean {
        if (usesTouchDelay && (step is SleepStep.AppKilled || step is SleepStep.TouchDelay)) {
            countdownInDarkUntil = now + settings.touchDelaySeconds * 1_000L
        }
        return dark != Dark.BY_OWNER && lightsMatter && takesInLight(step) && now <= countdownInDarkUntil &&
            SleepDefect.COUNTDOWN_BEHIND_A_DARK_SCREEN in passedOver
    }

    /** Whether a room light changes, or one that is on is read anew. */
    private fun takesInLight(step: SleepStep) = when (step) {
        is SleepStep.RoomLight -> true
        SleepStep.AppKilled, SleepStep.FeedBack, SleepStep.NoDevice, is SleepStep.AutoSleep, is SleepStep.LightsCount ->
            lamps.any { it == Lamp.ON }
        else -> false
    }

    /** Whether a new process has had the time to take over, or light, a screen it found dark. */
    private fun settled(now: Long) = now >= steadySince + SETTLED_MS

    private fun lightHolds() = lightsMatter && lampsHeard.any { it == Lamp.ON }

    /** Takes in a room light; true when it is seen going from off to on, which wakes the screen. */
    private fun noteLight(step: SleepStep.RoomLight): Boolean {
        lamps[step.which] = step.now
        if (feed == Feed.LOST) return false
        val was = lampsHeard[step.which]
        lampsHeard[step.which] = step.now
        return lightsMatter && was == Lamp.OFF && step.now == Lamp.ON
    }

    // Open: what lights that begin to count while the feed is lost are taken to be.
    private fun lightsBeginToCount() { if (feed == Feed.LOST) lampsHeard.fill(Lamp.UNAVAILABLE) }

    private fun active(seen: SleepSeen) {
        lastActivity = seen.atMs
        shortestDelay = seen.statedDelayMs ?: SHORTEST_LEARNED_MS
        mayRestart(seen)
    }

    /**
     * The countdown may, but need not, start again here. [sleepsAgain] is false where that does not end
     * [SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF].
     */
    private fun mayRestart(seen: SleepSeen, sleepsAgain: Boolean = true) {
        if (sleepsAgain && dark == null) firstAfterOwnersOff = false
        // A learned delay that got shorter need not apply to this countdown yet, nor to one that is already running.
        if (!usesTouchDelay) promisedUntil = maxOf(promisedUntil, seen.atMs + (longestDelay ?: 0))
        latestStart = seen.atMs
        longestDelay = seen.statedDelayMs
    }

    /** The same after a change that forgets the countdown that was running. */
    private fun startsOver(seen: SleepSeen) {
        mayRestart(seen)
        promisedUntil = NEVER
    }

    /** The first moment at which Auto-sleep may turn the screen off. */
    private fun earliestOff(): Long =
        if (usesTouchDelay) lastActivity + settings.touchDelaySeconds * 1_000L
        else maxOf(lastActivity, lastSomeone) + shortestDelay

    /** The last moment at which a lit screen may still be on with nothing in the way. */
    private fun latestOff(): Long {
        val delay = if (usesTouchDelay) settings.touchDelaySeconds * 1_000L else longestDelay ?: LONGEST_LEARNED_MS
        return maxOf(latestStart + delay, promisedUntil, lastBlocked) + SOON_MS
    }

    /** What forbids Auto-sleep to turn the screen off whatever the time, or null. */
    private fun mustStayOn(ignoringLights: Boolean = false): String? = when {
        !settings.on -> "Auto-sleep is off"
        lightHolds() && !ignoringLights -> "a room light is on"
        presence() == Presence.SOMEONE -> "someone is there"
        presence() == Presence.UNKNOWN -> "it cannot tell whether someone is there"
        else -> null
    }

    private fun mayStayOn() = nextTryOpen || ownerRefused || firstAfterOwnersOff

    private fun wentOff(at: Long, step: SleepStep): Broken? {
        if (step == SleepStep.OwnerOff) { dark = Dark.BY_OWNER; forgetActivity(); return null }
        val ignoredLight = step == SleepStep.FeedBack && lightCameOnUnheard && SleepDefect.RETURNING_FEED_IGNORES_A_LIGHT in passedOver
        mustStayOn(ignoringLights = ignoredLight)?.let { return Broken("stays on while it should", "the screen went off although $it") }
        if (at < earliestOff() - EARLY_MS) return Broken("stays on for the whole delay", "the screen went off ${earliestOff() - at} ms early")
        if (!mayStayOn() && at > latestOff()) return Broken("goes off when the delay has passed", "the screen went off ${at - latestOff() + SOON_MS} ms late")
        dark = Dark.BY_AUTO_SLEEP
        wakeOwed = false
        ownerRefused = false
        forgetActivity()
        return null
    }

    /** An off ends the delay a touch, or somebody's presence, started. */
    private fun forgetActivity() { lastActivity = NEVER; lastSomeone = NEVER }

    private fun cameOn(at: Long, step: SleepStep, wake: Wake): Broken? {
        // A long wait covers the end of the time a lost feed is given, so that wake is judged by its own moment.
        val early = step is SleepStep.Wait && dark == Dark.BY_AUTO_SLEEP && at < feedLostAt + FEED_GRACE_MS
        if ((wake == Wake.NO || early) && !wakeOwed) return when (dark) {
            Dark.BY_OWNER -> Broken("the owner's off stays off", "the screen came on")
            else -> Broken("stays off until there is a reason to come on", "the screen came on")
        }
        firstAfterOwnersOff = SleepDefect.NO_SLEEP_AFTER_OWNERS_OFF in passedOver && darkBesidesPanelSensor &&
            (dark == Dark.BY_OWNER || dark == Dark.OPEN || wakeOwed || ownerRefused)
        dark = null
        stranded = false
        wakeOwed = false
        nextTryOpen = false
        ownerRefused = false
        lastBlocked = maxOf(lastBlocked, at)
        // A room light holds the screen only while it is on, so its wake starts no countdown of its own.
        if (step !is SleepStep.RoomLight) latestStart = maxOf(latestStart, at)
        if (step is SleepStep.OwnerOn || step is SleepStep.HomeAssistantSees || step is SleepStep.Wait) lastActivity = at
        return null
    }

    private fun wakeRule(step: SleepStep) = when (step) {
        SleepStep.Touch -> "a touch wakes"
        SleepStep.OwnerOn -> "the owner's on wakes"
        is SleepStep.RoomLight -> "a room light turning on wakes"
        is SleepStep.AutoSleep, is SleepStep.Watch -> "Auto-sleep gives back the screen it turned off"
        is SleepStep.Wait -> "a feed that stays lost wakes"
        else -> "somebody arriving wakes"
    }

    private fun ownerOff(before: SleepSeen, after: SleepSeen, result: SleepStepResult): Broken? {
        if (offWorks && after.lit) return Broken("the owner's off is carried out", "the screen is still on")
        if (offWorks && result.accepted != true) return Broken("the owner's off is carried out", "the screen is dark but the off was reported as failed")
        if (after.lit && result.accepted != false) return Broken("a refused off is reported", "the screen is on but the off was reported as done")
        check(offWorks || !before.lit || after.lit) { "the simulated panel went dark although it cannot" }
        wakeOwed = false
        stranded = !offWorks && !before.lit && !after.lit && SleepDefect.REFUSED_OFF_STRANDS_A_DARK_SCREEN in passedOver
        // Open: whose screen it is when it was dark already and this off was refused.
        if (!after.lit) dark = if (offWorks) Dark.BY_OWNER else Dark.OPEN
        // Open: what Auto-sleep does next after the owner's off was refused.
        if (after.lit) ownerRefused = true
        // The owner's later off takes over whatever a refused automatic one left behind.
        dimmedFrom = null
        return null
    }

    /** A refused automatic off may leave the lit screen dimmed; a touch, or turning Auto-sleep off, undoes that. */
    private fun level(step: SleepStep, before: SleepSeen, after: SleepSeen): Broken? {
        val from = dimmedFrom
        if (from != null) {
            if (after.lit && after.level == from) dimmedFrom = null
            else if (after.lit && wakeWorks && (step == SleepStep.Touch || step == SleepStep.AutoSleep(false))) {
                return Broken("a refused off gives the level back", "the level is ${after.level} instead of $from")
            }
        } else if (before.lit && after.lit && after.level < before.level && step != SleepStep.OwnerOff && step != SleepStep.AppKilled) {
            if (offWorks) return Broken("Auto-sleep leaves the level alone", "the level went from ${before.level} to ${after.level}")
            dimmedFrom = before.level
        }
        return null
    }

    /** What must hold after every step. */
    private fun atRest(before: SleepSeen, after: SleepSeen): Broken? {
        val now = after.atMs
        darkBesidesPanelSensor = dark != null && (darkBesidesPanelSensor || settings.watching != Watching.PANEL_SENSOR)
        if (after.reportedOn != after.lit) {
            return Broken("Home Assistant is told the truth", "told ${after.reportedOn}, seen ${after.lit}")
        }
        after.statedDelayMs?.let {
            if (it !in SHORTEST_LEARNED_MS..LONGEST_LEARNED_MS) return Broken("a learned delay is 10 to 60 minutes", "$it ms")
            longestDelay = maxOf(longestDelay ?: 0, it)
            shortestDelay = minOf(shortestDelay, it)
        }
        val gone = learnedDays.filter { it > after.today - KEPT_DAYS } - after.learnedDays
        if (gone.isNotEmpty()) return Broken("a wrong date loses no learned day", "$gone gone on day ${after.today}")
        learnedDays = learnedDays.intersect(after.learnedDays) + (after.learnedDays - before.learnedDays)
        // Once Home Assistant has spoken to the new process, the screen it took over is like any Auto-sleep turned off.
        if (dark == Dark.TAKEN_OVER && settings.watching == Watching.HOME_ASSISTANT && presence() == Presence.NOBODY) dark = Dark.BY_AUTO_SLEEP
        if (settings.on && presence() == Presence.SOMEONE) {
            lastSomeone = now
            shortestDelay = after.statedDelayMs ?: SHORTEST_LEARNED_MS
            mayRestart(after)
        }
        if (mustStayOn() != null || !offWorks) { lastBlocked = now; return null }
        if (!after.lit || mayStayOn() || now <= latestOff()) return null
        return Broken("goes off when the delay has passed", "still on ${now - latestOff() + SOON_MS} ms after it was due")
    }

    companion object {
        /** What the app is given to act on something. */
        const val SOON_MS = 1_000L
        private const val EARLY_MS = 50L
        /**
         * By when a new process has taken a dark screen over or lit it. The design gives only the first check for a
         * dark screen, 15 s after the start.
         * Open: the time to the end of it. This one is what the app takes today when the first check comes to nothing.
         */
        const val SETTLED_MS = 80_000L
        /** How long a lost feed changes nothing. */
        const val FEED_GRACE_MS = 5 * 60_000L
        const val SHORTEST_LEARNED_MS = 10 * 60_000L
        const val LONGEST_LEARNED_MS = 60 * 60_000L
        /** Learned days are kept for a week: the seven days that end today. */
        private const val KEPT_DAYS = 7L
        private const val NEVER = Long.MIN_VALUE / 2
    }
}
