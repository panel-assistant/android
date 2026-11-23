package io.panelassistant.android.panelassistant

import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import java.util.Collections
import java.util.WeakHashMap

internal typealias PanelAssistantFilterObserverFactory =
    (() -> PanelAssistantFilterReporter.Applied?) -> PanelAssistantFilterObserverPort?

/** Publishes availability only. Every captured factory retains its original service, never a route. */
internal object PanelAssistantFilterObserverRuntime {
    private val lock = Any()
    private var current: Publication? = null

    class CapturedDependencies internal constructor(
        val factory: PanelAssistantFilterObserverFactory,
        val appliedAuthority: (EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?,
    )

    class Publication(
        private val owner: PanelAssistantTransportOwner,
        appliedAuthority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)? = null,
        /** A synchronous service-admission read; it must not perform work or acquire native authority. */
        private val available: () -> Boolean,
    ) {
        private val lock = Any()
        private var retired = false
        private var retiringPorts: List<PanelAssistantFilterObserverPort>? = null
        // The renderer owns document lifetimes; publication must not retain abandoned documents.
        private val ports = Collections.newSetFromMap(WeakHashMap<PanelAssistantFilterObserverPort, Boolean>())
        private val factory: PanelAssistantFilterObserverFactory = { applied -> create(applied) }
        private val dependencies = appliedAuthority?.let { supplied ->
            CapturedDependencies(factory) { lease ->
                if (admitted()) supplied(lease)?.takeIf { admitted() } else null
            }
        }

        private fun admitted(): Boolean = synchronized(lock) { !retired && available() }

        internal fun canPublish(): Boolean = synchronized(lock) { !retired }

        internal fun capture(): PanelAssistantFilterObserverFactory? = synchronized(lock) {
            factory.takeIf { !retired && available() }
        }

        internal fun captureDependencies(): CapturedDependencies? = synchronized(lock) {
            dependencies?.takeIf { !retired && available() }
        }

        private fun create(applied: () -> PanelAssistantFilterReporter.Applied?): PanelAssistantFilterObserverPort? =
            synchronized(lock) {
                if (retired || !available()) return@synchronized null
                owner.createFilterObserver {
                    if (synchronized(lock) { !retired && available() }) applied() else null
                }?.also { ports.add(it) }
            }

        /** Refresh existing documents of this publication after its own management answer was sent. */
        internal fun refreshApplied() {
            val captured = synchronized(lock) {
                if (retired || !available()) return
                ports.toList()
            }
            captured.forEach { it.refreshApplied() }
        }

        /** Mark first, close outside locks: a port's cancellation may run its caller's cleanup. */
        internal fun retire(): List<PanelAssistantFilterObserverPort> = synchronized(lock) {
            if (!retired) {
                retired = true
                retiringPorts = ports.toList()
                ports.clear()
            }
            retiringPorts.orEmpty()
        }

        internal fun finishRetirement(ports: List<PanelAssistantFilterObserverPort>) {
            // Concurrent idempotent revocations must each settle every port before returning.
            ports.forEach { it.close() }
            synchronized(lock) { if (retiringPorts === ports) retiringPorts = null }
        }
    }

    /** Called only by the service's admitted start; null explicitly publishes the disabled default. */
    fun install(next: Publication?) {
        val (previous, ports) = synchronized(lock) {
            if (current === next || next?.canPublish() == false) return
            val previous = current
            current = next
            previous to previous?.retire().orEmpty()
        }
        previous?.finishRetirement(ports)
    }

    /** Late teardown revokes its own ports but cannot erase a successor publication. */
    fun uninstall(expected: Publication): Boolean {
        val (removed, ports) = synchronized(lock) {
            val removed = current === expected
            if (removed) current = null
            removed to expected.retire()
        }
        expected.finishRetirement(ports)
        return removed
    }

    /** Capture once per renderer/document admission, not again to deliver a delayed callback. */
    fun captureFactory(): PanelAssistantFilterObserverFactory? {
        val source = synchronized(lock) { current } ?: return null
        val factory = source.capture() ?: return null
        return synchronized(lock) { factory.takeIf { current === source } }
    }

    /** Capture both dependencies before a document starts; neither follows a later publication. */
    fun captureDependencies(): CapturedDependencies? {
        val source = synchronized(lock) { current } ?: return null
        val dependencies = source.captureDependencies() ?: return null
        return synchronized(lock) { dependencies.takeIf { current === source } }
    }
}
