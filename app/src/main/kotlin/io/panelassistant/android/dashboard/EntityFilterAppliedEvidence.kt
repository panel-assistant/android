package io.panelassistant.android.dashboard

import io.panelassistant.android.DashboardSurface
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter

/** Facts supplied by the authoritative settings owner, independently of renderer mode or telemetry. */
internal data class EntityFilterAppliedAuthority(val authority: String, val wantedHash: String?) {
    init {
        require(authority in setOf("panel", "server", "manual"))
        require(wantedHash == null || Regex("[0-9a-f]{16}").matches(wantedHash))
    }
}

/** Installed filter facts and one prospective document. Suppliers never follow a replacement document. */
internal class EntityFilterAppliedEvidence {
    class Capture internal constructor(
        private val read: () -> PanelAssistantFilterReporter.Applied?,
        private val retire: () -> Unit,
    ) : () -> PanelAssistantFilterReporter.Applied?, AutoCloseable {
        override fun invoke(): PanelAssistantFilterReporter.Applied? = read()
        override fun close() = retire()
    }

    internal class Installation(val lease: EntityFilterTelemetry.Lease, val hash: String, val count: Int) {
        var attempted = false
        var embodied: Embodied? = null
        var view: DashboardSurface? = null
        var document: Any? = Any()
    }

    internal data class Embodied(val hash: String, val count: Int, val stream: String)

    private var current: Installation? = null

    @Synchronized fun configure(lease: EntityFilterTelemetry.Lease, hash: String = "", count: Int = 0) {
        current = Installation(lease, hash, count)
    }
    @Synchronized fun clear() { current = null }

    @Synchronized fun beginInstall(lease: EntityFilterTelemetry.Lease?, view: DashboardSurface): Installation? {
        val installation = current?.takeIf { it.lease === lease } ?: return null
        if (installation.attempted) {
            // Reusing a lease for another WebView cannot retarget a previously captured supplier.
            current = null
            return null
        }
        installation.attempted = true
        installation.view = view
        return installation
    }

    /** A prospective reload reuses only the facts registered on this exact, still-owned WebView. */
    @Synchronized fun prepareDocument(view: DashboardSurface, lease: EntityFilterTelemetry.Lease?): Boolean {
        val installation = current?.takeIf {
            it.lease === lease && it.view === view && it.embodied != null && EntityFilterTelemetry.isCurrent(it.lease)
        } ?: return false
        installation.document = Any()
        return true
    }

    @Synchronized fun installed(installation: Installation?, stream: String) {
        if (installation != null && current === installation) {
            installation.embodied = if (stream == "filtered") Embodied(installation.hash, installation.count, stream)
            else Embodied("", 0, stream)
        }
    }

    fun capture(
        lease: EntityFilterTelemetry.Lease?,
        authority: ((EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority?)?,
    ): Capture? {
        if (authority == null) return null
        val (installation, document) = synchronized(this) {
            val installation = current?.takeIf { it.lease === lease } ?: return null
            installation to (installation.document ?: return null)
        }
        val read = supplier@{
            val embodied = synchronized(this) {
                installation.embodied?.takeIf {
                    current === installation && installation.document === document && EntityFilterTelemetry.isCurrent(installation.lease)
                }
            } ?: return@supplier null
            // The independent owner may block or re-enter the renderer. Never call it under our lock.
            val facts = runCatching { authority(installation.lease) }.getOrNull() ?: return@supplier null
            synchronized(this) {
                if (current !== installation || installation.document !== document || installation.embodied !== embodied ||
                    !EntityFilterTelemetry.isCurrent(installation.lease)) null
                else {
                    val pending = facts.wantedHash?.takeIf { embodied.stream != "filtered" || embodied.hash != it }
                    PanelAssistantFilterReporter.Applied(embodied.hash, embodied.count, facts.authority, embodied.stream, pending)
                }
            }
        }
        return Capture(read) {
            synchronized(this) {
                if (current === installation && installation.document === document) installation.document = null
            }
        }
    }
}
