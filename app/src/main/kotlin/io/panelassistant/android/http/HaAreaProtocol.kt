package io.panelassistant.android.http

/** Home Assistant's areas and this panel's device in them, as Panel Assistant states them. */
object HaAreaProtocol {
    data class HaArea(val areaId: String, val name: String, val icon: String = "")

    /** The panel device's registry state; [found] false means "could not identify our device row". */
    data class PanelDeviceArea(
        val found: Boolean = false,
        val areaId: String = "",
        val areaName: String = "",
    )

    /** Case-insensitive area-name resolution, because names are what people type and remember. */
    fun resolveAreaId(areas: List<HaArea>, name: String): String? =
        areas.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }?.areaId
}
