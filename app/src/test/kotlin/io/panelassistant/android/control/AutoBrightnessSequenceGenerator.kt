package io.panelassistant.android.control

import java.util.Random

/** Draws [BrightnessCase]s. The same seed always gives the same case. */
internal class AutoBrightnessSequenceGenerator(seed: Long) {
    // java.util.Random's sequence is fixed by its specification, so a seed keeps its meaning on every JVM.
    private val random = Random(seed)
    private var level = 128

    fun next(): BrightnessCase {
        val traits = BrightnessTraits(
            offIsLevelZero = chance(35), knowsRoom = chance(35), sensitivity = any(0, 50, 50, 100), startLevel = any(40, 128, 230),
        )
        level = traits.startLevel
        val steps = mutableListOf<BrightnessStep>()
        val wanted = 3 + random.nextInt(MAX_STEPS - 2)
        while (steps.size < wanted) if (chance(STORY_PERCENT)) steps += story() else steps += step()
        return BrightnessCase(traits, steps.take(MAX_STEPS))
    }

    private fun chance(percent: Int) = random.nextInt(100) < percent
    private fun <T> any(vararg of: T): T = of[random.nextInt(of.size)]
    private fun lux() = any(0, 3, 40, 100, 300, 1500, 8000)

    /** Often far from the last level, sometimes just beside it. */
    private fun level(): Int {
        level = if (chance(20)) (level + any(-3, -2, 2, 3)).coerceIn(5, 255) else any(5, 12, 30, 70, 110, 150, 200, 255)
        return level
    }

    /** Steps that seldom meet in the right order by chance, though every panel sees them. */
    private fun story(): List<BrightnessStep> = when (random.nextInt(4)) {
        0 -> any(0 to 1500, 3 to 8000, 1500 to 0, 8000 to 3).let { (first, then) ->
            listOf(BrightnessStep.Light(first), BrightnessStep.Wait(700), BrightnessStep.Light(then), BrightnessStep.Wait(180))
        }
        1 -> listOf(BrightnessStep.ScreenOff, BrightnessStep.Wait(any(1, 20)), BrightnessStep.OtherApp(level()), BrightnessStep.Wait(20), BrightnessStep.ScreenOn)
        2 -> any(0, 1).let { listOf(BrightnessStep.HomeIs(it), BrightnessStep.Slider(level()), BrightnessStep.Wait(20), BrightnessStep.Restart, BrightnessStep.HomeIs(it)) }
        else -> listOf(BrightnessStep.Slider(level()), BrightnessStep.Wait(700), BrightnessStep.Wait(15_000))
    }

    private fun step(): BrightnessStep = when (random.nextInt(100)) {
        in 0..25 -> BrightnessStep.Wait(any(1, 5, 20, 70, 180, 180, 700, 700, 3_600, 3_600, 15_000))
        in 26..35 -> BrightnessStep.Light(lux())
        in 36..37 -> BrightnessStep.LightDrifts(lux(), any(5, 40))
        in 38..40 -> BrightnessStep.Flash(any(0, 3000, 8000), any(1, 2, 5))
        in 41..42 -> BrightnessStep.PanelSensor(chance(60))
        in 43..45 -> BrightnessStep.ChooseSensor(chance(60))
        in 46..49 -> BrightnessStep.HomeAssistantSensor(chance(60))
        in 50..52 -> BrightnessStep.HomeIs(any(0, 0, 1))
        in 53..57 -> BrightnessStep.Slider(level(), if (chance(40)) any(20, 90, 160, 240) else null)
        in 58..61 -> BrightnessStep.HomeAssistantSets(if (chance(10)) 1 else level())
        in 62..65 -> BrightnessStep.OtherApp(level())
        66 -> BrightnessStep.OtherAppFades(level())
        in 67..68 -> BrightnessStep.Firmware(any(3, 40, 200))
        in 69..71 -> BrightnessStep.WritesAccepted(chance(60))
        72 -> BrightnessStep.Permission(chance(60))
        in 73..77 -> BrightnessStep.ScreenOff
        in 78..82 -> BrightnessStep.ScreenOn
        83 -> BrightnessStep.OffDuringNextLevel
        in 84..86 -> BrightnessStep.Automatic(chance(65))
        in 87..88 -> BrightnessStep.Minimum(any(4, 20, 50, 90))
        in 89..90 -> BrightnessStep.Maximum(any(10, 40, 60, 100))
        in 91..92 -> any(4 to 30, 40 to 80, 60 to 100, 50 to 50).let { (low, high) -> BrightnessStep.Limits(low, high, chance(50)) }
        in 93..94 -> BrightnessStep.ResumeFullAutomatic
        in 95..97 -> BrightnessStep.Restart
        else -> BrightnessStep.ClockMoves(any(-600, -5, 30, 300))
    }

    private companion object {
        const val MAX_STEPS = 24
        const val STORY_PERCENT = 8
    }
}

/** The shortest and plainest case for which [stillFails] holds. */
internal fun shrink(case: BrightnessCase, stillFails: (BrightnessCase) -> Boolean): BrightnessCase {
    var best = case
    fun attempt(other: BrightnessCase) { if (other != best && stillFails(other)) best = other }
    attempt(best.copy(traits = BrightnessTraits()))
    attempt(best.copy(traits = best.traits.copy(offIsLevelZero = false)))
    attempt(best.copy(traits = best.traits.copy(knowsRoom = false)))
    attempt(best.copy(traits = best.traits.copy(sensitivity = 50)))
    attempt(best.copy(traits = best.traits.copy(startLevel = 128)))
    return best.copy(steps = shortest(best.steps, ::plainer) { stillFails(best.copy(steps = it)) })
}

private fun plainer(step: BrightnessStep): List<BrightnessStep> = when (step) {
    is BrightnessStep.Wait -> listOf(1, 180, 700).filter { it < step.seconds }.map { BrightnessStep.Wait(it) }
    is BrightnessStep.LightDrifts -> listOf(BrightnessStep.Light(step.lux))
    is BrightnessStep.OtherAppFades -> listOf(BrightnessStep.OtherApp(step.level))
    is BrightnessStep.Slider -> if (step.landsOn == null) emptyList() else listOf(BrightnessStep.Slider(step.level))
    is BrightnessStep.Limits -> listOf(BrightnessStep.Minimum(step.minimum), BrightnessStep.Maximum(step.maximum))
    is BrightnessStep.Permission -> listOf(BrightnessStep.WritesAccepted(step.held))
    else -> emptyList()
}
