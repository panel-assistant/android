package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore
import io.panelassistant.android.panelassistant.PanelAssistantPanel
import io.panelassistant.android.util.Json

/** One panel of the header switcher's roster (or this panel itself, [self]=true). [ip] is null when Panel Assistant
 *  stated no IPv4 address for it: the switcher links only IPv4 addresses. */
data class Peer(
    val panelId: String,
    val name: String,
    val ip: String?,
    val port: Int,
    val self: Boolean,
)

/**
 * The switcher's roster from the panels Panel Assistant last stated, kept while it is unreachable. This panel's own
 * row takes [selfId], [selfName] and [selfPort], the identity and server its page header shows; another panel keeps the id and name Panel
 * Assistant gave it and is left out when it has no IPv4 address or port. Sorted by name, so the menu is the same on
 * every panel. No roster stated (an older Panel Assistant, or none yet) is an empty roster.
 */
internal fun panelRosterPeers(
    panels: List<PanelAssistantPanel>?,
    selfId: String,
    selfName: String,
    selfPort: Int,
): List<Peer> =
    panels.orEmpty().mapNotNull { panel ->
        val ip = panel.addresses.firstOrNull(::isIpv4Literal)
        when {
            panel.self -> Peer(selfId, selfName.ifBlank { selfId }, ip, selfPort, self = true)
            ip == null || panel.port == null || panel.name == null -> null
            else -> Peer(panel.id, panel.name, ip, panel.port, self = false)
        }
    }.sortedBy { it.name.lowercase() }

/** The switcher's roster as this panel serves it: what Panel Assistant last stated, under this panel's identity. */
internal fun switcherPeers(config: Config): List<Peer> = panelRosterPeers(
    PanelAssistantHaFactsStore.read(config)?.panels, config.panelId, config.friendlyName, config.httpPort,
)

/** Pure: serialize the switcher roster to the `/api/v1/peers` JSON array. `ip`/`url` emit a literal `null` for a
 *  peer with no IPv4 address (un-navigable). */
internal fun peersJson(list: List<Peer>): String =
    list.joinToString(",", "[", "]") { p ->
        val ip = p.ip?.let { Json.str(it) } ?: "null"
        val url = p.ip?.let { Json.str("http://$it:${p.port}/") } ?: "null"
        """{"panel_id":${Json.str(p.panelId)},"name":${Json.str(p.name)},"ip":$ip,"port":${p.port},"url":$url,"self":${p.self}}"""
    }
