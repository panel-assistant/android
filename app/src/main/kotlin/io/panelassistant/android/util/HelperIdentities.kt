package io.panelassistant.android.util

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The root helper's `VERSION` replies as sessions of this process read them, in order, so a capability one helper
 * refused is asked again once another helper answers. Replies are kept as a short history rather than a latest
 * value: a socket opened to the old helper before a replacement can answer after the new one, and a latest value
 * would then hide the replacement. A session the helper did not answer records nothing.
 */
internal class HelperIdentities {
    private val replies = ArrayDeque<String>()
    private val count = MutableStateFlow(0L)
    /** How many changes of reply have been read; a mark for [since]. */
    val seen: StateFlow<Long> = count.asStateFlow()

    /** The same reply again is not recorded: only a change of helper makes history. */
    @Synchronized fun observed(version: String) {
        if (replies.lastOrNull() == version) return
        replies.addLast(version)
        if (replies.size > HISTORY) replies.removeFirst()
        count.value += 1
    }

    /** The changes of reply read after [mark], oldest first; null when some of them are no longer kept. */
    @Synchronized fun since(mark: Long): List<String>? {
        val newer = (count.value - mark).coerceAtLeast(0L)
        if (newer > replies.size) return null
        return replies.toList().takeLast(newer.toInt())
    }

    companion object {
        private const val HISTORY = 32
        val process = HelperIdentities()
    }
}
