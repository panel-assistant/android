package io.panelassistant.android.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Counts root helper replacements this process saw, so a capability a helper refused can be asked again:
 * one this process installed, or a helper that answers any session with another identity than the last.
 */
internal class HelperReplacements {
    private val count = MutableStateFlow(0L)
    val generation: StateFlow<Long> = count.asStateFlow()
    private var identity: String? = null

    fun replaced() = count.update { it + 1 }

    @Synchronized fun observed(identity: String) {
        val previous = this.identity
        this.identity = identity
        if (previous != null && previous != identity) replaced()
    }

    companion object {
        val process = HelperReplacements()
    }
}
