package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.Config.Companion.CONFIG_LOCK
import io.panelassistant.android.ServedEntityFilterResult
import io.panelassistant.android.canonicalHaOrigin
import io.panelassistant.android.dashboardEntityInstanceKey
import io.panelassistant.android.dashboardEntityInstanceOrigin
import io.panelassistant.android.dashboardEntityServerManaged

/** Optional recovery for the existing server-owned set; the production service leaves it absent. */
internal class PanelAssistantEntityFilterRecovery(
    private val config: Config,
    private val release: (String, String, () -> Boolean) -> ServedEntityFilterResult,
    private val monotonicMillis: () -> Long,
    private val releaseOnMissingGrant: Boolean = true,
) {
    internal data class Binding(val instance: String, val origin: String)
    internal class Attempt internal constructor(internal val binding: Binding, internal val admit: () -> Boolean)

    private val lock = Any()
    private var binding: Binding? = null
    private var unknownMs = 0L
    private var lastUnknownAt: Long? = null

    /** Captured before authentication or socket work, independently of any later hello callback. */
    fun capture(baseUrl: String, admit: () -> Boolean): Attempt? {
        if (!admit()) return null
        val captured = synchronized(CONFIG_LOCK) {
            if (config.dashboardEntityServerManaged && canonicalHaOrigin(baseUrl) == config.dashboardEntityInstanceOrigin) {
                Binding(config.dashboardEntityInstanceKey, config.dashboardEntityInstanceOrigin)
            } else null
        }
        if (!admit()) return null
        if (captured == null) {
            reset()
            return null
        }
        return Attempt(captured, admit)
    }

    /** Only a validated, current accepted hello establishes the supported endpoint. */
    fun accepted(attempt: Attempt?, capabilities: Collection<String>): ServedEntityFilterResult? {
        if (attempt == null || !attempt.admit()) return null
        reset()
        // Managed upgrades keep the last accepted set across a temporarily withdrawn grant.
        // An explicitly compatibility-only build can still hand it back to its local learner.
        if (!releaseOnMissingGrant || PanelAssistantEntityFilterManagement.CAPABILITY in capabilities) return null
        return release(attempt.binding, attempt.admit)
    }

    /**
     * Credit spans successive positive unknown-command answers only. A failed/unanswered attempt or
     * stop clears the sampling anchor, so its elapsed time can never be added by a later answer.
     * Accrued running credit survives that pause; a supported hello or a new instance resets it.
     */
    fun refused(attempt: Attempt?, code: String): ServedEntityFilterResult? {
        if (attempt == null || !attempt.admit()) return null
        if (code != PanelAssistantTransportProtocol.CODE_UNKNOWN_COMMAND) {
            pause()
            return null
        }
        val ready = synchronized(lock) {
            if (!attempt.admit()) return null
            if (binding != attempt.binding) {
                binding = attempt.binding
                unknownMs = 0
                lastUnknownAt = null
            }
            val now = monotonicMillis()
            lastUnknownAt?.let { previous ->
                val elapsed = if (now >= previous) (now - previous).coerceAtMost(RELEASE_AFTER_MS) else 0L
                unknownMs = (unknownMs + elapsed).coerceAtMost(RELEASE_AFTER_MS)
            }
            lastUnknownAt = now
            unknownMs >= RELEASE_AFTER_MS
        }
        return if (ready) release(attempt.binding, attempt.admit) else null
    }

    /** No Config access or release occurs here; transport retirement can pause while holding its lock. */
    fun pause() = synchronized(lock) { lastUnknownAt = null }

    private fun reset() = synchronized(lock) {
        binding = null
        unknownMs = 0
        lastUnknownAt = null
    }

    private fun release(binding: Binding, admit: () -> Boolean): ServedEntityFilterResult? =
        if (admit()) release(binding.instance, binding.origin, admit) else null

    companion object {
        const val RELEASE_AFTER_MS = 24L * 60L * 60L * 1_000L
    }
}
