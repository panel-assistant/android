package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.Config.Companion.CONFIG_LOCK
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.servedEntityFilterState
import java.io.File

/** One optional service owner for reporting, accepted intent and recovery. */
internal class PanelAssistantEntityFilterRuntime(
    private val config: Config,
    manager: EntityLearningManager,
    monotonicMillis: () -> Long,
    blobs: PanelAssistantBlobs? = null,
    blobDirectory: File? = null,
) {
    val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter(), monotonicMillis)
    val management = PanelAssistantEntityFilterManagement(config, manager, blobs, blobDirectory) { id, commit ->
        loads.withConsumed(id, commit)
    }
    val recovery = PanelAssistantEntityFilterRecovery(config, { instance, origin, admit ->
        manager.releaseServedFilter(instance, expectedOrigin = origin, admit = admit)
    }, monotonicMillis, releaseOnMissingGrant = false)

    /** Registration-backed evidence compares this accepted hash with its own captured document. */
    fun appliedAuthority(lease: EntityFilterTelemetry.Lease): EntityFilterAppliedAuthority? {
        if (!EntityFilterTelemetry.isCurrent(lease)) return null
        val facts = synchronized(CONFIG_LOCK) {
            val served = config.servedEntityFilterState()
            val selected = if (config.dashboardEntityFilterEnabled) EntityFilterProtocol.hash(config.dashboardEntityFilterIds) else null
            when {
                config.dashboardEntityServerManaged -> served?.let { EntityFilterAppliedAuthority("server", it.wantedHash) }
                !config.dashboardEntityLearningEnabled -> EntityFilterAppliedAuthority("manual", selected)
                else -> EntityFilterAppliedAuthority("panel", selected)
            }
        }
        return facts?.takeIf { EntityFilterTelemetry.isCurrent(lease) }
    }
}
