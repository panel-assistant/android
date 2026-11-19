package io.panelassistant.android.panelassistant

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.dashboard.EntityLearningManager

/** Internal build selection; ordinary artifacts leave optional observation and reporting absent. */
internal object PanelAssistantEntityFilterPrototype {
    fun runtimeFactory(
        enabled: Boolean = BuildConfig.ENTITY_FILTER_PROTOTYPE,
    ): ((Config, EntityLearningManager, () -> Long, PanelAssistantBlobs) -> PanelAssistantEntityFilterRuntime)? =
        if (enabled) { config, manager, monotonicMillis, blobs ->
            PanelAssistantEntityFilterRuntime(config, manager, monotonicMillis, blobs)
        } else null

    /** Resolve the service's paired publication only when a prospective document asks for it. */
    fun captureDependencies(
        enabled: Boolean = BuildConfig.ENTITY_FILTER_PROTOTYPE,
    ): (() -> PanelAssistantFilterObserverRuntime.CapturedDependencies?)? =
        if (enabled) PanelAssistantFilterObserverRuntime::captureDependencies else null

    /** Ordinary builds must still recover ownership retained by an earlier prototype. */
    fun recoveryFactory(
        enabled: Boolean = BuildConfig.ENTITY_FILTER_PROTOTYPE,
    ): ((Config, EntityLearningManager, () -> Long) -> PanelAssistantEntityFilterRecovery)? =
        if (enabled) null else { config, manager, monotonicMillis ->
            PanelAssistantEntityFilterRecovery(config, { instance, origin, admit ->
                manager.releaseServedFilter(instance, expectedOrigin = origin, admit = admit)
            }, monotonicMillis)
        }
}
