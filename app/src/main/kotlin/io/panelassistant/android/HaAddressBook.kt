package io.panelassistant.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * One address of the signed-in Home Assistant and how it has served this panel. [misses] counts failures since the
 * last success: a panel's clock can be wrong after a power cut, so nothing here is a time.
 */
internal data class HaAddress(
    val url: String,
    /** An address of Home Assistant's own network, or the configured one; preferred to a remote one. */
    val local: Boolean,
    val ok: Int = 0,
    val failed: Int = 0,
    val misses: Int = 0,
) {
    /** Good enough to try while the dashboard waits. */
    val proven: Boolean get() = ok > 0 && misses < LONG_DEAD

    /** Worth another background check while Home Assistant answers elsewhere. */
    val unsettled: Boolean get() = misses < LONG_DEAD && (ok == 0 || misses > 0)

    /** Few tries stay near a half, so one lucky answer does not outrank a long record. */
    val reliability: Double get() = (ok + 1.0) / (ok + failed + 2)

    fun answered() = copy(ok = maxOf(ok, 1), misses = 0)
    fun held() = copy(ok = ok + 1, misses = 0).recent()

    /** A failure while another address of the same Home Assistant answered. A long-dead address changes no more. */
    fun missed() = if (misses >= LONG_DEAD) this else copy(failed = failed + 1, misses = misses + 1).recent()

    private fun recent() =
        if (ok + failed <= RECENT) this else copy(ok = if (ok == 0) 0 else maxOf(ok / 2, 1), failed = failed / 2)

    private companion object {
        const val LONG_DEAD = 5
        const val RECENT = 100
    }
}

/**
 * The addresses Home Assistant stated for the signed-in account, with their records. It only orders what
 * [HaConnectionRoutes] tries: learned alternatives still prove their instance before each use. It has a key of its own
 * because an upgrade compares the route record's text and age. Callers hold the configuration lock.
 */
internal object HaAddressBook {
    const val KEY = "device_local_ha_addresses"

    fun read(config: Config, owner: String, instance: String): List<HaAddress> = runCatching {
        val book = JSONObject(config.haAddressBook())
        if (book.optString("owner") != owner || book.optString("instance") != instance) return emptyList()
        val rows = book.getJSONArray("addresses")
        (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            HaAddress(
                row.getString("url"), row.getBoolean("local"),
                row.getInt("ok"), row.getInt("failed"), row.getInt("misses"),
            )
        }
    }.getOrDefault(emptyList())

    /** Bookkeeping: a write that does not land costs a count, never the connection. */
    fun write(config: Config, owner: String, instance: String, addresses: List<HaAddress>) {
        val rows = JSONArray(addresses.map {
            JSONObject().put("url", it.url).put("local", it.local)
                .put("ok", it.ok).put("failed", it.failed).put("misses", it.misses)
        })
        val next = JSONObject().put("owner", owner).put("instance", instance).put("addresses", rows).toString()
        if (next != config.haAddressBook()) config.saveHaAddressBook(next)
    }
}
