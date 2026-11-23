package io.panelassistant.android.panelassistant

import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import java.util.Collections
import java.util.WeakHashMap

internal typealias PanelAssistantFilterObserverFactory =
    (() -> PanelAssistantFilterReporter.Applied?) -> PanelAssistantFilterObserverPort?

/** Captured factories retain their original service and, for managed loads, the accepted grant. */
internal object PanelAssistantFilterObserverRuntime {
    private val lock = Any()
    private var current: Publication? = null

    class CapturedDependencies internal constructor(
        val factory: PanelAssistantFilterObserverFactory,
        val appliedAuthority: (EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?,
        val grantLife: String?,
    ) {
        internal constructor(
            factory: PanelAssistantFilterObserverFactory,
            appliedAuthority: (EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?,
        ) : this(factory, appliedAuthority, null)
    }

    class Publication private constructor(
        private val owner: PanelAssistantTransportOwner,
        private val appliedAuthority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?,
        private val loads: PanelAssistantFilterLoadOwner?,
        /** A synchronous service-admission read; it must not perform work or acquire native authority. */
        private val available: () -> Boolean,
    ) {
        constructor(
            owner: PanelAssistantTransportOwner,
            appliedAuthority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)? = null,
            available: () -> Boolean,
        ) : this(owner, appliedAuthority, null, available)

        private class Capture(
            val grantLife: String?,
            val factory: PanelAssistantFilterObserverFactory,
            val dependencies: CapturedDependencies?,
        )

        private val lock = Any()
        private var retired = false
        private var retiringPorts: List<PanelAssistantFilterObserverPort>? = null
        // The renderer owns document lifetimes; publication must not retain abandoned documents.
        private val ports = Collections.newSetFromMap(WeakHashMap<PanelAssistantFilterObserverPort, Boolean>())
        private var capture: Capture? = null

        companion object {
            /** A new document keeps its local learner until the accepted session actually grants observation. */
            fun forManagedLoads(
                owner: PanelAssistantTransportOwner,
                loads: PanelAssistantFilterLoadOwner,
                appliedAuthority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?,
                available: () -> Boolean,
            ) = Publication(owner, appliedAuthority, loads, available)
        }

        private fun admitted(grantLife: String?): Boolean =
            !retired && available() && (loads == null || grantLife != null && loads.grantLife() == grantLife)

        internal fun canPublish(): Boolean = synchronized(lock) { !retired }

        internal fun capture(): PanelAssistantFilterObserverFactory? = synchronized(lock) {
            captureCurrent()?.factory
        }

        internal fun captureDependencies(): CapturedDependencies? = synchronized(lock) {
            captureCurrent()?.dependencies
        }

        internal fun currentGrantLife(): String? = synchronized(lock) {
            loads?.grantLife()?.takeIf { appliedAuthority != null && admitted(it) }
        }

        private fun captureCurrent(): Capture? {
            val grantLife = loads?.grantLife()
            if (!admitted(grantLife)) return null
            capture?.takeIf { it.grantLife == grantLife }?.let { return it }
            val factory: PanelAssistantFilterObserverFactory = { applied -> create(grantLife, applied) }
            val dependencies = appliedAuthority?.let { supplied ->
                val authority: (EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority? = { lease ->
                    if (synchronized(lock) { admitted(grantLife) }) {
                        supplied(lease)?.takeIf { synchronized(lock) { admitted(grantLife) } }
                    } else {
                        null
                    }
                }
                CapturedDependencies(factory, authority, grantLife)
            }
            return Capture(grantLife, factory, dependencies).also { capture = it }
        }

        private fun create(
            grantLife: String?,
            applied: () -> PanelAssistantFilterReporter.Applied?,
        ): PanelAssistantFilterObserverPort? =
            synchronized(lock) {
                if (!admitted(grantLife)) return@synchronized null
                owner.createFilterObserver(grantLife) {
                    if (synchronized(lock) { admitted(grantLife) }) applied() else null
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

    /** Read only to compare a mounted document with the grant it previously captured. */
    fun currentGrantLife(): String? {
        val source = synchronized(lock) { current } ?: return null
        val grantLife = source.currentGrantLife() ?: return null
        return synchronized(lock) { grantLife.takeIf { current === source } }
    }
}
