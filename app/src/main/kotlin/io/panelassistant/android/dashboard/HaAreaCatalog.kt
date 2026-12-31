package io.panelassistant.android.dashboard

import io.panelassistant.android.Config
import io.panelassistant.android.haUrl
import io.panelassistant.android.http.HaAreaProtocol
import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore

/** Home Assistant's areas and this panel's device row. */
internal data class HaAreaCatalog(
    val queried: Boolean = false,
    val areas: List<HaAreaProtocol.HaArea> = emptyList(),
    val device: HaAreaProtocol.PanelDeviceArea = HaAreaProtocol.PanelDeviceArea(),
)

/**
 * The areas and this panel's device row as Panel Assistant last stated them; the panel reads neither itself.
 * `queried=false` means Panel Assistant has not stated them for this account, which callers must keep distinct from
 * "device has no area".
 */
internal fun haAreaCatalog(config: Config): HaAreaCatalog {
    if (config.haUrl.isBlank()) return HaAreaCatalog()
    val facts = PanelAssistantHaFactsStore.read(config) ?: return HaAreaCatalog()
    val area = facts.area ?: return HaAreaCatalog()
    return HaAreaCatalog(queried = true, areas = area.areas, device = area.deviceArea(facts.deviceId))
}
