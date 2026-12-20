package io.panelassistant.android.sensors

import java.util.Locale

internal enum class HaPresenceValue { ON, OFF, UNAVAILABLE }

internal fun presenceSubscriptionBatches(entityIds: Set<String>): List<Set<String>> {
    if (entityIds.isEmpty()) return emptyList()
    val batches = mutableListOf<Set<String>>()
    var current = linkedSetOf<String>()
    var bytes = 0
    entityIds.sorted().forEach { id ->
        val addition = id.toByteArray(Charsets.UTF_8).size + 3
        if (current.isNotEmpty() && bytes + addition > SUBSCRIPTION_FRAME_BYTE_BUDGET) {
            batches += current
            current = linkedSetOf()
            bytes = 0
        }
        current += id
        bytes += addition
    }
    if (current.isNotEmpty()) batches += current
    return batches
}

private const val SUBSCRIPTION_FRAME_BYTE_BUDGET = 1024 * 1024

internal data class HaPresenceTransition(
    val entityId: String,
    val atEpochMs: Long,
    val value: HaPresenceValue,
)

/** The panel's reading of a presence state; Panel Assistant works out the evidence (protocol section 28). */
internal object HaPresenceProtocol {
    fun value(raw: String): HaPresenceValue = when (raw.trim().lowercase(Locale.ROOT)) {
        "on" -> HaPresenceValue.ON
        "off" -> HaPresenceValue.OFF
        else -> HaPresenceValue.UNAVAILABLE
    }
}

internal class HaPresenceHistoryLimitException(message: String) : RuntimeException(message)

internal const val MIN_AUTO_SLEEP_LEASE_MS = 10L * 60_000L
internal const val MAX_AUTO_SLEEP_LEASE_MS = 60L * 60_000L
