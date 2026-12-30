package io.panelassistant.android

import android.content.Context
import android.content.SharedPreferences
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.sensors.restartPhases
import io.panelassistant.android.sensors.startingIntegrationNames
import org.json.JSONArray
import org.json.JSONObject

/** Integrations set up so far, out of those Home Assistant is setting up. */
internal data class IntegrationsSetUp(val done: Int, val total: Int)

/** What the dashboard page last heard about this start. A part Home Assistant left out or garbled is null. */
internal data class StartProgress(val setUp: IntegrationsSetUp?, val names: List<String>?)

/** A dashboard sample ends at the page, never at Core STARTED. Only complete local observations count. */
internal class DashboardRestart(
    val episode: Long,
    history: String,
    private val save: (String) -> Unit = {},
    /** This panel's times for another kind of restart, to show when nobody has timed this kind. Never saved. */
    val otherKind: List<Long>? = null,
) {
    private val samples = history.split(';').mapNotNull { row ->
        restartPhases(row.split(',').map { it.toLongOrNull() })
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
    /** Null while the page hears nothing about this start, as on Home Assistant before 2026.12. */
    var starting: StartProgress? = null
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
            starting = null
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

    /** Read only from a connection made since the shutdown, and drop an answer that outlives it. */
    fun readStarting(evaluate: (String, (String?) -> Unit) -> Unit) {
        if (disconnected || !reconnected) return
        val connection = generation
        evaluate(START_PROGRESS_JS) { if (generation == connection) starting = startProgress(it) }
    }

    fun probe(arm: Boolean = false) = dashboardRestartJs(arm, beforeRestart = arm && sawShutdown && !reconnected, episode, generation)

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
    /** This panel's usual time for each step in the first kind of restart it has timed. */
    fun any(): List<Long>? = HaLifecycleReason.entries.firstNotNullOfOrNull { DashboardRestart(0, load(it.wireValue)).durations }
    /** This panel's usual time for each step, by restart reason, for Panel Assistant to average; null before it has any. */
    fun usual(): JSONObject? = JSONObject().apply {
        HaLifecycleReason.entries.forEach { reason ->
            DashboardRestart(0, load(reason.wireValue)).durations?.let { put(reason.wireValue, JSONArray(it)) }
        }
    }.takeIf { it.length() > 0 }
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
 *
 * A disabled or removed entity never gets a state. The server that stops shows which those are, so they
 * are not waited for; what a starting server has not loaded yet still is.
 */
private fun dashboardRestartJs(arm: Boolean, beforeRestart: Boolean, episode: Long, generation: Long) = """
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
      const kept = root.__panelRestart;
      if ($arm || hass.connected !== true || kept?.cycle !== cycle) {
        root.__panelRestart = {cycle, episode: $episode, stamps: new Map(), had: kept?.episode === $episode ? kept.had : null};
      }
      if ($beforeRestart) root.__panelRestart.had = new Set(Object.keys(hass.states));
      // Native page loss can precede the last update on a still-connected document.
      if ($arm && hass.connected !== false) return false;
      const {stamps: before, had} = root.__panelRestart;
      if (had) ids.forEach(id => { if (!had.has(id)) ids.delete(id); });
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

private fun startProgress(json: String?): StartProgress? {
    val body = runCatching { JSONObject(json.orEmpty()) }.getOrNull() ?: return null
    val total = body.opt("total") as? Int
    val done = body.opt("done") as? Int
    return StartProgress(
        if (body.opt("phase") == "setup" && total != null && done != null && total > 0 && done in 0..total) IntegrationsSetUp(done, total)
        else null,
        startingIntegrationNames(body.optJSONArray("names")),
    )
}

/**
 * Home Assistant's own account of its start (2026.12 and later, undocumented), over the page's connection.
 *
 * Each socket gets one subscription, made here: the page's library would otherwise repeat an old one by
 * itself after a reconnect, beside the new. A refused command is therefore tried once a socket too.
 * "running" ends it. From a server still stopping that is the previous start's summary, and the next
 * socket subscribes again; from this start it means nothing is left to report.
 */
private val START_PROGRESS_JS = """
    (() => {
      const hass = document.querySelector('home-assistant')?.hass;
      const connection = hass?.connection;
      const socket = connection?.socket;
      if (!socket || !hass.connected || typeof connection.subscribeMessage !== 'function') return null;
      if (connection.__panelStart?.socket !== socket) {
        const feed = connection.__panelStart = {socket, message: null, titles: new Set()};
        const subscribed = connection.subscribeMessage(message => {
          const running = message?.phase === 'running';
          // Heard first, it is the previous start's summary. Heard after this start's own messages, nothing is left waiting.
          feed.message = running ? feed.message && {phase: 'running', active: {}} : message;
          if (running) subscribed.then(stop => stop()).catch(() => {});
        }, {type: 'subscribe_bootstrap_progress'}, {resubscribe: false});
        subscribed.catch(() => {});
      }
      const {message, titles} = connection.__panelStart;
      if (typeof message?.phase !== 'string') return null;
      let names = null;
      if (message.active && typeof message.active === 'object') {
        const waiting = Object.entries(message.active).filter(([, seconds]) => typeof seconds === 'number')
          .sort((a, b) => b[1] - a[1]).map(([domain]) => domain);
        const shown = waiting.slice(0, 3);
        // Each answer redraws the whole page. The next to be shown is already waiting, so ask for it now too.
        if (shown.some(domain => !titles.has(domain))) {
          const untitled = waiting.filter(domain => !titles.has(domain));
          untitled.forEach(domain => titles.add(domain));
          Promise.resolve(hass.loadBackendTranslation?.('title', untitled)).catch(() => {});
        }
        names = shown.map(domain => hass.localize?.('component.' + domain + '.title')
          || (domain.charAt(0).toUpperCase() + domain.slice(1)).replace(/_/g, ' '));
      }
      return {phase: message.phase, done: message.integrations?.done, total: message.integrations?.total, names};
    })()
""".trimIndent()
