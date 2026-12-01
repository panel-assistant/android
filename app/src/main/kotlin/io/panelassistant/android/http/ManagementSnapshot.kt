package io.panelassistant.android.http

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.control.PrivilegedRouteObservation

/** Everything the dashboard shows that costs a root/probe round-trip, gathered once. */
internal class ManagementSnapshot(
    val facts: Map<String, String>,
    val live: Map<String, String>,
    val caps: Capabilities,
    val capabilityRows: List<DiagReader.Cap>,
    val privilege: PrivilegedRouteObservation,
    val densityCur: Int?,
    val densityBase: Int?,
    val fontScale: Float,
    val wifiChronic: Boolean,
    /** Android may install this app's own update with a tap on the panel ([io.panelassistant.android.util.ConfirmedSelfInstaller]). */
    val confirmedSelfUpdate: Boolean = false,
    /** See [ManagementProjection.networkAdb]. */
    val networkAdb: NetworkAdbObservation = NetworkAdbObservation.NONE,
)
