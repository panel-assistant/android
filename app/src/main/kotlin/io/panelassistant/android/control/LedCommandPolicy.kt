package io.panelassistant.android.control

import io.panelassistant.android.hardware.LedEffects
import io.panelassistant.android.panelassistant.CommandValue

/** Pure parsing, persistence, and observation policy for the command-authoritative RGB LED. */
internal object LedCommandPolicy {
    data class Desired(
        val on: Boolean,
        val brightness: Int = 0,
        val red: Int = 0,
        val green: Int = 0,
        val blue: Int = 0,
        val effect: LedEffects.Effect? = null,
    ) {
        fun storedColor(): String = if (on) "1,$brightness,$red,$green,$blue" else "0,0,0,0,0"
        fun storedEffect(): String = if (on) effect?.effectName.orEmpty() else ""
    }

    fun stored(
        color: String,
        effect: String,
        colorCapable: Boolean = true,
        brightnessCapable: Boolean = true,
    ): Desired {
        val values = color.split(",").mapNotNull { it.toIntOrNull() }
        if (values.size != 5 || values[0] != 1) return Desired(on = false)
        return Desired(
            on = true,
            brightness = if (brightnessCapable) clamp(values[1]) else 255,
            red = if (colorCapable) clamp(values[2]) else 255,
            green = if (colorCapable) clamp(values[3]) else 255,
            blue = if (colorCapable) clamp(values[4]) else 255,
            effect = LedEffects.Effect.from(effect),
        )
    }

    /** The frame [desired] rests on: its effect's first frame, its solid colour at its level, or off. */
    fun restingFrame(desired: Desired, brightnessCapable: Boolean = true): LedEffects.Frame {
        if (!desired.on) return LedEffects.Frame.Off
        val level = if (brightnessCapable) desired.brightness else 255
        return when {
            desired.effect != null -> LedEffects.frame(desired.effect, 0, desired.red, desired.green, desired.blue, level)
            else -> LedEffects.Frame.Rgb(
                desired.red * level / 255,
                desired.green * level / 255,
                desired.blue * level / 255,
            )
        }
    }

    /** A level or colour the command leaves out keeps the previous one; a missing effect clears it. */
    fun command(
        light: CommandValue.Light,
        previous: Desired,
        colorCapable: Boolean = true,
        brightnessCapable: Boolean = true,
    ): Desired {
        if (!light.on) return Desired(on = false)
        val lit = previous.takeIf { it.on }
        return Desired(
            on = true,
            brightness = if (brightnessCapable) clamp(light.brightness ?: lit?.brightness ?: 255) else 255,
            red = if (colorCapable) clamp(light.rgb?.first ?: lit?.red ?: 255) else 255,
            green = if (colorCapable) clamp(light.rgb?.second ?: lit?.green ?: 255) else 255,
            blue = if (colorCapable) clamp(light.rgb?.third ?: lit?.blue ?: 255) else 255,
            effect = LedEffects.Effect.from(light.effect),
        )
    }

    /** Null means the desired state is not backed by a confirmed current actuation. */
    fun statePayload(
        desired: Desired,
        actuationKnown: Boolean,
        effectStatus: LedEffectController.Status,
        colorCapable: Boolean = true,
        brightnessCapable: Boolean = true,
    ): String? {
        if (!actuationKnown) return null
        if (!desired.on) return """{"state":"OFF"}"""
        if (desired.effect != null && effectStatus != LedEffectController.Status.RUNNING) return null
        val effect = desired.effect?.effectName ?: "none"
        return when {
            colorCapable && brightnessCapable ->
                """{"state":"ON","color_mode":"rgb","brightness":${desired.brightness},"color":{"r":${desired.red},"g":${desired.green},"b":${desired.blue}},"effect":"$effect"}"""
            colorCapable ->
                """{"state":"ON","color_mode":"rgb","color":{"r":${desired.red},"g":${desired.green},"b":${desired.blue}},"effect":"$effect"}"""
            brightnessCapable ->
                """{"state":"ON","color_mode":"brightness","brightness":${desired.brightness},"effect":"$effect"}"""
            else ->
                """{"state":"ON","effect":"$effect"}"""
        }
    }

    private fun clamp(value: Int) = value.coerceIn(0, 255)
}
