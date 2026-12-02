package io.panelassistant.android.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The root helper's latest `VERSION` reply seen by any session of this process, so a capability one helper
 * refused is asked again only once another helper answers. A session the helper did not answer changes nothing.
 */
internal class HelperIdentities {
    private val reply = MutableStateFlow<String?>(null)
    val latest: StateFlow<String?> = reply.asStateFlow()

    fun observed(version: String) { reply.value = version }

    companion object {
        val process = HelperIdentities()
    }
}
