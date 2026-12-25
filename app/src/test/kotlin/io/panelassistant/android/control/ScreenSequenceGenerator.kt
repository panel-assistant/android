package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import java.util.Random

/** Draws [SequenceCase]s for one route. The same seed always gives the same case. */
internal class ScreenSequenceGenerator(private val route: ScreenOff, seed: Long) {
    // java.util.Random's sequence is fixed by its specification, so a seed keeps its meaning on every JVM.
    private val random = Random(seed)

    private val powersBacklight = route == ScreenOff.DAEMON_BLPOWER || route == ScreenOff.SU_BLPOWER
    private val vendor = route == ScreenOff.VENDOR_RPC
    private val byLevel = route == ScreenOff.BRIGHTNESS_ZERO
    /** The route, or one it falls back to, lets Android's own screen timeout put the panel to sleep. */
    private val usesTimeout = route == ScreenOff.SCREEN_TIMEOUT || vendor

    fun next(): SequenceCase =
        SequenceCase(traits(), if (chance(30)) story() else List(2 + random.nextInt(MAX_STEPS - 1)) { step() })

    /** A shape that chance alone seldom draws, with a few ordinary steps mixed in. */
    private fun story(): List<Step> {
        val (breaks, mends) = fault()
        val wake = any(Step.On, Step.Happens(Happening.Touch), Step.OnAt(level()))
        val off = any(Step.Off, Step.Off, Step.AutoOff)
        val shape = when (random.nextInt(5)) {
            // Refused while something is broken, then done once it works again.
            0 -> listOf(breaks, off, any(off, outside()), mends, Step.Wait(70), Step.Off, Step.Wait(5), wake, Step.Wait(15))
            // Dark, and what the wake needs is broken for a while.
            1 -> listOf(off, breaks, wake, mends, Step.Wait(70), Step.Happens(Happening.Touch), Step.Wait(15))
            // The app is replaced while the panel is dark.
            2 -> listOf(off, breaks, Step.Happens(Happening.AppKilled), Step.Wait(any(5, 70)), mends, Step.Wait(70), wake)
            // The level changes while the panel is dark.
            3 -> listOf(off, outside(), any(Step.StatePass, Step.Wait(70)), wake, Step.Wait(15))
            // Working in the stand-in's way throughout.
            else -> listOf(breaks, off, Step.Wait(5), wake, Step.Wait(70), off, Step.Happens(Happening.Touch))
        }
        return shape.flatMap { if (chance(15)) listOf(step(), it) else listOf(it) }
    }

    private fun outside() = Step.Happens(Happening.OtherAppBrightness(level()))

    /** Something that breaks, and what mends it. */
    private fun fault(): Pair<Step, Step> {
        val works: (Happening, Happening) -> Pair<Step, Step> = { broken, mended -> Step.Happens(broken) to Step.Happens(mended) }
        val helper = works(
            Happening.HelperIs(any(Helper.GONE, Helper.GONE, Helper.REFUSES_ALL, Helper.REFUSES_WRITES, Helper.LOSES_REPLY)),
            Happening.HelperIs(Helper.WORKS),
        )
        val own = when {
            vendor -> works(Happening.VendorIs(any(Vendor.REFUSES, Vendor.GONE, Vendor.LOSES_REPLY)), Happening.VendorIs(Vendor.WORKS))
            route == ScreenOff.DEVICE_ADMIN -> works(Happening.DeviceAdmin(false), Happening.DeviceAdmin(true))
            route == ScreenOff.ACCESSIBILITY_LOCK -> works(Happening.AccessibilityService(false), Happening.AccessibilityService(true))
            route == ScreenOff.SCREEN_TIMEOUT -> works(Happening.SettingsWritable(false), Happening.SettingsWritable(true))
            else -> helper
        }
        return when (random.nextInt(10)) {
            in 0..4 -> own
            5, 6 -> works(Happening.WakeWindowAllowed(false), Happening.WakeWindowAllowed(true))
            7, 8 -> works(Happening.SavesWork(false), Happening.SavesWork(true))
            else -> helper
        }
    }

    private fun chance(percent: Int) = random.nextInt(100) < percent
    private fun <T> any(vararg of: T): T = of[random.nextInt(of.size)]
    private fun level() = any(3, 10, 25, 60, 90, 130, 180, 204, 255)

    private fun traits() = PanelTraits(
        route = route,
        touchWakesAndroid = chance(75),
        // The profiles that power the backlight through the helper, and the vendor's panels, give the app no `su`.
        hasRoot = !vendor && chance(if (route == ScreenOff.DAEMON_BLPOWER) 15 else 80),
        lowestLevel = if (byLevel && chance(20)) 12 else 0,
        // On some panels Android's lowest level is already dark; only the route that relies on it cares.
        androidLowest = if (byLevel) any(0, 1) else 1,
        minimumLevel = any(1, 10, 10),
        // The vendor's software moves the backlight itself, without Android's ramp.
        rampMs = if (vendor) 0L else any(0L, 0L, 400L, 2_000L),
        poweredOffReadsZero = powersBacklight && chance(25),
        dashboardKeepsScreenOn = chance(80),
        helperKeyDelayMs = if (route == ScreenOff.KEYEVENT) any(0L, 900L, 3_800L) else 0,
        vendorLevel = if (vendor) any(25, 128) else 128,
        vendorLateWriteMs = if (vendor && chance(50)) 1_800L else null,
        vendorFadeMs = if (vendor) any(0L, 300L, 4_500L) else 0,
        backlightFollowsSetting = !vendor || chance(80),
        autoSleepOn = chance(70),
    )

    private fun step(): Step = when (random.nextInt(100)) {
        in 0..15 -> Step.Off
        in 16..23 -> Step.On
        in 24..32 -> Step.OnAt(level())
        in 33..36 -> Step.Slider(level())
        in 37..40 -> Step.AutoLevel(level())
        in 41..48 -> Step.AutoOff
        in 49..51 -> Step.AutoOn
        in 52..53 -> Step.Approach
        in 54..58 -> if (vendor) any(Step.StatePass, Step.VendorCheck) else Step.StatePass
        in 59..60 -> Step.DarkCheck
        in 61..68 -> Step.Wait(any(1, 5, 15, 70))
        in 69..76 -> Step.Happens(Happening.Touch)
        in 77..88 -> Step.Happens(happening())
        else -> Step.Later(if (chance(25)) Happening.Touch else happening(), random.nextInt(if (chance(70)) 12 else if (usesTimeout) 450 else 90))
    }

    private fun happening(): Happening = when (random.nextInt(if (vendor) 25 else 19)) {
        0, 1 -> Happening.AppKilled
        2 -> any(Happening.PowerKey, Happening.AndroidSleeps)
        3, 4 -> Happening.OtherAppBrightness(any(0, 40, 130, 220))
        // Firmware that dims an idle panel; only the vendors that own the backlight are known to take it to 0.
        5 -> Happening.BacklightWritten(if (vendor || byLevel) any(0, 30, 140) else any(30, 140))
        6, 7 -> Happening.HelperIs(any(*Helper.entries.toTypedArray()))
        8 -> Happening.RootIs(any(*Root.entries.toTypedArray()))
        9, 10 -> Happening.WakeWindowAllowed(chance(40))
        11 -> Happening.BacklightReadable(chance(40))
        12, 13 -> Happening.SavesWork(chance(40))
        14 -> Happening.SettingsWritable(chance(40))
        15 -> if (usesTimeout) Happening.ScreenTimeoutSet(any(30_000, 300_000)) else Happening.HelperIs(Helper.WORKS)
        16 -> any(Happening.DeviceAdmin(chance(40)), Happening.AccessibilityService(chance(40)))
        17 -> any(Happening.StayOnWhilePluggedIn(any(0, 3)), Happening.Pin(chance(40)))
        18 -> Happening.SecureSettingsWritable(chance(40))
        19, 20, 21 -> Happening.VendorIs(any(*Vendor.entries.toTypedArray()))
        22 -> Happening.VendorRestarts(lights = chance(50))
        23 -> Happening.VendorAutoBrightness(any(3, 47, 200))
        else -> Happening.VendorIs(Vendor.WORKS)
    }

    private companion object { const val MAX_STEPS = 12 }
}

/** The shortest and plainest case for which [stillFails] holds. */
internal fun shrink(case: SequenceCase, stillFails: (SequenceCase) -> Boolean): SequenceCase {
    var best = case
    do {
        val before = best
        best = best.copy(steps = shortest(best.steps, Step::simpler) { stillFails(best.copy(steps = it)) })
        for (reset in resets(PanelTraits(best.traits.route))) {
            val plainer = best.copy(traits = best.traits.reset())
            if (plainer != best && stillFails(plainer)) best = plainer
        }
    } while (best != before)
    return best
}

/** Plainer steps that may show the same fault, plainest first. */
private fun Step.simpler(): List<Step> = when (this) {
    is Step.Later -> listOf(Step.Happens(what)) +
        ((0..30) + generateSequence(afterCalls - 1) { it * 9 / 10 }.takeWhile { it > 30 }.toList().reversed())
            .filter { it < afterCalls }.map { copy(afterCalls = it) }
    is Step.OnAt -> if (level == PLAIN_LEVEL) emptyList() else listOf(Step.On, copy(level = PLAIN_LEVEL))
    is Step.Slider -> if (level == PLAIN_LEVEL) emptyList() else listOf(copy(level = PLAIN_LEVEL))
    is Step.AutoLevel -> if (level == PLAIN_LEVEL) emptyList() else listOf(copy(level = PLAIN_LEVEL))
    is Step.Wait -> listOf(1, 5, 15).filter { it < seconds }.map { copy(seconds = it) }
    Step.AutoOff -> listOf(Step.Off)
    Step.Approach -> listOf(Step.On)
    else -> emptyList()
}

private const val PLAIN_LEVEL = 60

/** Each puts one trait back to its value in [plain]. */
private fun resets(plain: PanelTraits): List<PanelTraits.() -> PanelTraits> = listOf(
    { copy(touchWakesAndroid = plain.touchWakesAndroid) },
    { copy(hasRoot = plain.hasRoot) },
    { copy(lowestLevel = plain.lowestLevel) },
    { copy(androidLowest = plain.androidLowest) },
    { copy(minimumLevel = plain.minimumLevel) },
    { copy(rampMs = plain.rampMs) },
    { copy(poweredOffReadsZero = plain.poweredOffReadsZero) },
    { copy(dashboardKeepsScreenOn = plain.dashboardKeepsScreenOn) },
    { copy(helperKeyDelayMs = plain.helperKeyDelayMs) },
    { copy(vendorLevel = plain.vendorLevel) },
    { copy(vendorLateWriteMs = plain.vendorLateWriteMs) },
    { copy(vendorFadeMs = plain.vendorFadeMs) },
    { copy(backlightFollowsSetting = plain.backlightFollowsSetting) },
    { copy(autoSleepOn = plain.autoSleepOn) },
)
