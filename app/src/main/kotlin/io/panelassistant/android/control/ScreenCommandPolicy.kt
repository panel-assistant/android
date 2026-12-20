package io.panelassistant.android.control

import io.panelassistant.android.panelassistant.CommandValue

/**
 * Pure parsing and sequencing policy for the Home Assistant screen light command.
 *
 * A missing brightness is carried as absent, never as zero and never as the current level, because
 * the two commands ask for different things: an ON without a level asks for the screen to be on and says
 * nothing about brightness, while an ON with a level asks for both. The bridge publishes
 * the level actually in force either way.
 */
internal object ScreenCommandPolicy {
    /** [brightness] is null when the command did not carry one. A present value is already floored. */
    data class Command(val on: Boolean, val brightness: Int?)

    fun parse(light: CommandValue.Light, minVisible: Int = BrightnessController.MIN_VISIBLE): Command =
        Command(light.on, light.brightness?.coerceIn(minVisible.coerceIn(1, 255), 255))

    /**
     * Run an ON command against the screen. The screen is lit first if it is not already; a bare ON on
     * a lit panel therefore touches no actuator. An explicit brightness is applied whether or not a
     * wake was needed, and the level in force is remembered as the off/on restore point and reported.
     *
     * Returns false when wake or explicit brightness is refused. No requested level is published, so the state
     * Home Assistant holds stays whatever was last true rather than an ON the panel could not deliver.
     */
    fun executeOn(
        command: Command,
        ensureOn: () -> WakeOutcome,
        setBrightness: (Int) -> Boolean,
        commandedLevel: () -> Int,
        noteLevel: (Int) -> Unit,
        publish: (Int) -> Unit,
    ): Boolean {
        require(command.on) { "executeOn takes an ON command" }
        if (ensureOn() == WakeOutcome.ACTUATION_FAILED) return false
        val explicit = command.brightness
        if (explicit != null && !setBrightness(explicit)) return false
        val commanded = explicit ?: commandedLevel()
        val level = commanded.coerceAtLeast(1)
        // A zero reading means an off raced in after ensureOn; it is not a level for the next wake.
        noteLevel(commanded)
        publish(level)
        return true
    }
}
