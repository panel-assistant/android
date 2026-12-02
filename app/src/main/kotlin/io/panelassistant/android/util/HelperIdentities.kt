package io.panelassistant.android.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Changes of the root helper's `VERSION` reply as sessions of this process read them, so a capability one helper
 * refused is asked again once another helper answers. Changes are counted rather than a latest value kept: a socket
 * opened to the old helper before a replacement can answer after the new one, and a latest value would then hide
 * the replacement. The same reply again is not a change; a session the helper did not answer records nothing.
 */
internal class HelperIdentities(
    /** Runs after each [since] has read; tests use it to land a reply exactly between two reads. */
    private val afterRead: () -> Unit = {},
) {
    /** One consistent read: the changes after a mark, and the mark that read ends at. */
    class Changes(val replies: List<String>?, val mark: Long)

    private var last: String? = null
    private val count = MutableStateFlow(0L)
    /** How many changes of reply have been read; a mark for [since]. */
    val seen: StateFlow<Long> = count.asStateFlow()

    @Synchronized fun observed(version: String) {
        if (last == version) return
        last = version
        count.value += 1
    }

    /**
     * The reply after [mark] when exactly one change was read since, an empty list for none, and null for more
     * than one, when another helper answered in between whatever the latest reply is.
     */
    fun since(mark: Long): Changes = synchronized(this) {
        Changes(
            when (count.value - mark) {
                0L -> emptyList()
                1L -> listOfNotNull(last)
                else -> null
            },
            count.value,
        )
    }.also { afterRead() }

    companion object {
        val process = HelperIdentities()
    }
}
