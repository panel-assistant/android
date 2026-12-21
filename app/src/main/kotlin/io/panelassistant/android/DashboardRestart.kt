package io.panelassistant.android

import android.content.Context
import android.content.SharedPreferences
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleState

/** A dashboard sample ends at the page, never at Core STARTED. Only complete local observations count. */
internal class DashboardRestart(
    val episode: Long,
    history: String,
    private val save: (String) -> Unit = {},
) {
    private val samples = history.split(';').mapNotNull { row ->
        val times = row.split(',').map { it.toLongOrNull() }
        times.filterNotNull().takeIf { times.size == 3 && it.size == 3 && it.all { t -> t in 0..3_600_000 } && it.sum() in 1..3_600_000 }
    }.takeLast(8)

    val durations = if (samples.isEmpty()) null else List(3) { phase ->
        val sorted = samples.map { it[phase] }.sorted()
        (sorted[sorted.size / 2] + sorted[(sorted.size - 1) / 2]) / 2
    }
    private var disconnected = false
    var reconnected = false
        private set
    var reconnectedMs: Long? = null
        private set
    var usableAtMs: Long? = null
        private set
    private var sawShutdown = false
    private var recorded = false
    private var generation = 0L

    /** A connected level left over from before shutdown cannot advance the restart. */
    fun observe(snap: HaLifecycle.Snapshot, connected: Boolean, onDisconnect: (String) -> Unit = {}) {
        if (snap.state == HaLifecycleState.SHUTTING_DOWN) sawShutdown = true
        if (!connected) {
            if (disconnected) return
            disconnected = true
            generation++
            usableAtMs = null
            // The old socket may have delivered more updates after the shutdown announcement.
            onDisconnect(probe(arm = true))
            return
        }
        if ((disconnected || !sawShutdown) && !reconnected) {
            reconnected = true
            reconnectedMs = snap.elapsedMs
        }
        disconnected = false
    }

    fun probe(arm: Boolean = false) = dashboardRestartJs(arm, episode, generation)

    fun check(
        snap: HaLifecycle.Snapshot,
        probe: ((Boolean) -> Unit) -> Unit,
        clock: () -> Long,
    ) {
        if (disconnected || !reconnected || usableAtMs != null) return
        val requested = clock()
        val connection = generation
        probe { usable ->
            if (!usable || generation != connection || usableAtMs != null) return@probe
            val drawn = clock()
            usableAtMs = drawn
            val connectedAt = reconnectedMs ?: return@probe
            val now = snap.elapsedMs?.plus(drawn - requested) ?: return@probe
            if (recorded || !sawShutdown || now !in 1..3_600_000) return@probe
            val stopping = minOf(snap.stoppingMs ?: connectedAt, connectedAt)
            val sample = listOf(stopping, connectedAt - stopping, now - connectedAt)
            if (sample.any { it < 0 }) return@probe
            recorded = true
            save((samples + listOf(sample)).takeLast(8).joinToString(";") { it.joinToString(",") })
        }
    }
}

/** Keep only the current installation and dashboard's short per-reason history, outside settings exports. */
internal class RestartHistory(config: Config, private val prefs: SharedPreferences) {
    constructor(context: Context) : this(Config(context), context.getSharedPreferences("dashboard_restart", Context.MODE_PRIVATE))

    private val scope = config.run {
        EntityLearningProtocol.hash("${dashboardEntityInstanceKey.ifBlank { haEffectiveUrl }}|$homeDashboard")
    }
    fun load(reason: String) = if (prefs.getString("scope", null) == scope) prefs.getString(reason, "").orEmpty() else ""
    fun save(reason: String, samples: String) {
        val change = prefs.edit()
        if (prefs.getString("scope", null) != scope) change.clear()
        change.putString("scope", scope).putString(reason, samples).apply()
    }
}

/**
 * Read only the mounted Lovelace view. A page can retain all its old states across a socket drop.
 * Remember the previous update stamps on that page and wait for replacement states. Neither names
 * nor values leave the page. On a new view or page, the first sighting only establishes a baseline.
 * Without a later update the card waits for Core, as it does on unsupported dashboards.
 */
private fun dashboardRestartJs(arm: Boolean, episode: Long, generation: Long) = """
    (() => {
      const root = document.querySelector('home-assistant')?.shadowRoot?.querySelector('home-assistant-main')
        ?.shadowRoot?.querySelector('ha-panel-lovelace')?.shadowRoot?.querySelector('hui-root');
      const hass = root?.hass;
      const view = root?.lovelace?.config?.views?.[root._curView];
      if (!view || !hass?.states) return false;
      const ids = new Set();
      function collect(value, key) {
        if (typeof value === 'string') {
          if (['entity','entity_id','entities','camera_image'].includes(key) && /^[a-z_]+\.[a-z0-9_]+$/.test(value)) ids.add(value);
        } else if (Array.isArray(value)) value.forEach(item => collect(item, key));
        else if (value && typeof value === 'object') Object.keys(value).forEach(k => collect(value[k], k));
      }
      collect(view);
      const cycle = '$episode:$generation';
      if ($arm || hass.connected !== true || root.__panelRestart?.cycle !== cycle) {
        root.__panelRestart = {cycle, stamps: new Map()};
      }
      // Native page loss can precede the last update on a still-connected document.
      if ($arm && hass.connected !== false) return false;
      const before = root.__panelRestart.stamps;
      let ready = !$arm && hass.connected === true && ids.size > 0;
      for (const id of ids) {
        const state = hass.states[id];
        const stamp = state?.last_updated;
        if (stamp && !before.has(id)) before.set(id, stamp);
        if (!stamp || stamp === before.get(id) || state.state === 'unavailable') ready = false;
      }
      return ready;
    })()
""".trimIndent()
