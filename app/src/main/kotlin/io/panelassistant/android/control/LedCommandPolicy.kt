package io.panelassistant.android.control

import io.panelassistant.android.hardware.LedEffects
import io.panelassistant.android.panelassistant.CommandValue

/** Pure parsing, persistence, and observation policy for the command-authoritative RGB LED. */
internal object LedCommandPolicy {
    /** While off, the colour is the one the next ON without a colour lights: white until one was chosen. */
    data class Desired(
        val on: Boolean,
        val brightness: Int = 0,
        val red: Int = 255,
        val green: Int = 255,
        val blue: Int = 255,
        val effect: LedEffects.Effect? = null,
    ) {
        /** Off stores a full level, which nothing reads, so that black is not taken for the colourless off below. */
        fun storedColor(): String = "${if (on) "1,$brightness" else "0,255"},$red,$green,$blue"
        fun storedEffect(): String = if (on) effect?.effectName.orEmpty() else ""
    }

    fun stored(
        color: String,
        effect: String,
        colorCapable: Boolean = true,
        brightnessCapable: Boolean = true,
    ): Desired {
        val values = color.split(",").mapNotNull { it.toIntOrNull() }
        if (values.size != 5 || values[0] !in 0..1) return Desired(on = false)
        val on = values[0] == 1
        // Versions before 1.1.0-rc2 stored every off as "0,0,0,0,0", without the colour.
        if (!on && values.all { it == 0 }) return Desired(on = false)
        return Desired(
            on = on,
            brightness = if (!on) 0 else if (brightnessCapable) clamp(values[1]) else 255,
            red = if (colorCapable) clamp(values[2]) else 255,
            green = if (colorCapable) clamp(values[3]) else 255,
            blue = if (colorCapable) clamp(values[4]) else 255,
            effect = if (on) LedEffects.Effect.from(effect) else null,
        )
    }

    /** A colour the command leaves out keeps the previous one, also from off; a level only while lit. A missing
     *  effect clears it. */
    fun command(
        light: CommandValue.Light,
        previous: Desired,
        colorCapable: Boolean = true,
        brightnessCapable: Boolean = true,
    ): Desired {
        if (!light.on) return previous.copy(on = false, brightness = 0, effect = null)
        return Desired(
            on = true,
            brightness = if (brightnessCapable) clamp(light.brightness ?: previous.brightness.takeIf { previous.on } ?: 255) else 255,
            red = if (colorCapable) clamp(light.rgb?.first ?: previous.red) else 255,
            green = if (colorCapable) clamp(light.rgb?.second ?: previous.green) else 255,
            blue = if (colorCapable) clamp(light.rgb?.third ?: previous.blue) else 255,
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
        val color = """"color":{"r":${desired.red},"g":${desired.green},"b":${desired.blue}}"""
        // Panel Assistant offers a colour once one is reported, so an LED that never lit reports one as well.
        if (!desired.on) return if (colorCapable) """{"state":"OFF",$color}""" else """{"state":"OFF"}"""
        if (desired.effect != null && effectStatus != LedEffectController.Status.RUNNING) return null
        val effect = desired.effect?.effectName ?: "none"
        return when {
            colorCapable && brightnessCapable ->
                """{"state":"ON","color_mode":"rgb","brightness":${desired.brightness},$color,"effect":"$effect"}"""
            colorCapable ->
                """{"state":"ON","color_mode":"rgb",$color,"effect":"$effect"}"""
            brightnessCapable ->
                """{"state":"ON","color_mode":"brightness","brightness":${desired.brightness},"effect":"$effect"}"""
            else ->
                """{"state":"ON","effect":"$effect"}"""
        }
    }

    private fun clamp(value: Int) = value.coerceIn(0, 255)
}
