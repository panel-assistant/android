package io.panelassistant.android.http

import io.panelassistant.android.config.Capabilities

/** Service-owned values projected from one coherent set of controller observations. */
internal data class ManagementProjection(
    val facts: Map<String, String>,
    val live: Map<String, String>,
    val capabilities: Capabilities,
    val capabilityRows: List<DiagReader.Cap>,
    /** Whether the Wi-Fi instability behind the `Wi-Fi stability` fact is chronic, decided from the
     *  SAME outage read that produced the fact — so the `/diag` gate can never disagree with the
     *  text it is gating. Undefaulted on purpose: a new caller must state it. */
    val wifiChronic: Boolean,
    /** Whether ADB listens on port 5555 although this app keeps nothing open, and the ownership it was seen under. */
    val networkAdb: NetworkAdbObservation = NetworkAdbObservation.NONE,
)

/**
 * The panel reporting ADB on for the network (a requested port or a listener) although this app keeps nothing open
 * ([external]); what turned it on is unknown. It holds only for the ownership period it was observed in: the
 * [io.panelassistant.android.Config.networkAdbOwnershipEpoch] read before the observation ([epoch]), with this app's
 * Network ADB intent ([persisted]) and the Keep ADB off lease ([managed]) as seen then. After any ownership change,
 * even one that returns to the same flags, the next observation decides.
 */
internal data class NetworkAdbObservation(
    val persisted: Boolean, val managed: Boolean, val external: Boolean, val epoch: Long,
) {
    /** [external] as of now, or null when the ownership has changed since it was observed. */
    fun externalUnder(persisted: Boolean, managed: Boolean, epoch: Long): Boolean? =
        external.takeIf { this === NONE || (epoch == this.epoch && persisted == this.persisted && managed == this.managed) }

    companion object {
        /** No ADB observation (a snapshot built without one): nothing reported on, and nothing to refresh for. */
        val NONE = NetworkAdbObservation(persisted = false, managed = false, external = false, epoch = -1L)
    }
}
