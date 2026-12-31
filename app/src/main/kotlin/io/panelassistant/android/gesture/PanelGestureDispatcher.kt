package io.panelassistant.android.gesture

import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore

/**
 * Turns a recognised trigger's action into the panel's existing primitive. Actions Panel Assistant runs in
 * Home Assistant are reported as the trigger on the `gesture` event channel; an action this build does not
 * perform is accepted and logged.
 */
internal class PanelGestureDispatcher(
    private val host: Host,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    /** The primitives. The dashboard's own ([Page]) and the service's ([Service]) live in different owners. */
    interface Host : Page, Service

    interface Page {
        fun back()
        fun defaultDashboard()
        fun reload()
        fun dashboard(urlPath: String)
        fun settings()
        /** The open dashboard's next view ([step] 1) or previous view (-1), wrapping round. */
        fun view(step: Int)
        /** Home Assistant's own quick search; again closes it. */
        fun search()
        /** List this panel's gestures over the dashboard, the wave among them where the panel [detectsWave]. */
        fun guide(detectsWave: Boolean)
        /** Show [entityId] live on the notification card. */
        fun camera(entityId: String)
    }

    interface Service {
        fun wake()
        fun screenOff()
        fun brightness(up: Boolean)
        fun navbar(wakeFirst: Boolean)
        fun launcher(wakeFirst: Boolean)
        fun lock()
        fun assist()
        /** End the voice turn, announcement or timer under way. */
        fun assistStop()
        /** Pause this panel's media, or carry on with it. */
        fun playPause()
        fun detectsWave(): Boolean
        /** Report [trigger] on the `gesture` event channel. */
        fun report(trigger: String, action: String)
    }

    fun dispatch(trigger: String, action: String) {
        // Ignore was recognised and taken from the page; it runs nothing.
        if (action == PanelGestures.NONE || action == PanelGestures.IGNORE) return
        log("gesture $trigger -> $action")
        val camera = action.startsWith(PanelGestures.CAMERA_PREFIX)
        // A wave acts only on a dark screen, where something to look at would be shown to nobody.
        val wave = trigger == PanelGestures.WAVE
        val page = when (action) {
            "back", "default_dashboard", PanelGestures.RELOAD, "next_view", "previous_view",
            "settings", PanelGestures.SEARCH, PanelGestures.GUIDE -> true
            else -> camera || action.startsWith(PanelGestures.DASHBOARD_PREFIX)
        }
        if (wave && page) host.wake()
        when {
            action == "back" -> host.back()
            action == "default_dashboard" -> host.defaultDashboard()
            action == PanelGestures.RELOAD -> host.reload()
            action == "next_view" -> host.view(1)
            action == "previous_view" -> host.view(-1)
            action == PanelGestures.WAKE -> host.wake()
            action == "screen_off" -> host.screenOff()
            action == "brightness_up" -> host.brightness(up = true)
            action == "brightness_down" -> host.brightness(up = false)
            action == "navbar" -> host.navbar(wave)
            action == "settings" -> host.settings()
            action == "launcher" -> host.launcher(wave)
            action == "lock" -> host.lock()
            action == "assist" -> host.assist()
            action == PanelGestures.ASSIST_STOP -> host.assistStop()
            action == PanelGestures.PLAY_PAUSE -> host.playPause()
            action == PanelGestures.SEARCH -> host.search()
            action == PanelGestures.GUIDE -> host.guide(host.detectsWave())
            camera -> host.camera(action.removePrefix(PanelGestures.CAMERA_PREFIX))
            action.startsWith(PanelGestures.DASHBOARD_PREFIX) -> host.dashboard(action.removePrefix(PanelGestures.DASHBOARD_PREFIX))
            PanelGestures.homeAssistantSide(action) -> host.report(trigger, action)
            else -> log("gesture $trigger: $action is not performed by this build")
        }
    }

    companion object {
        private const val TAG = "ha-paneld/gesture"
    }
}

/**
 * The process's gesture entry: the applied fleet map, and one dispatcher whose primitives are registered by
 * the dashboard activity ([PanelGestureDispatcher.Page]) and the service ([PanelGestureDispatcher.Service]).
 * A primitive whose owner is not registered is logged and skipped.
 */
internal object PanelGestureRuntime {
    private const val TAG = "ha-paneld/gesture"

    @Volatile private var page: Pair<Long, PanelGestureDispatcher.Page>? = null
    @Volatile private var service: PanelGestureDispatcher.Service? = null
    @Volatile private var parsed: Pair<String?, Map<String, String>> = null to emptyMap()

    @Synchronized fun setPage(owner: Long, actions: PanelGestureDispatcher.Page) { page = owner to actions }

    @Synchronized fun clearPage(owner: Long) { if (page?.first == owner) page = null }

    @Synchronized fun setService(actions: PanelGestureDispatcher.Service) { service = actions }

    @Synchronized fun clearService(actions: PanelGestureDispatcher.Service) { if (service === actions) service = null }

    /** The applied fleet map, empty when none was applied. Parsed once per stored value. */
    fun fleet(config: Config): Map<String, String> {
        val raw = config.prefs.getString(PanelAssistantSharedSettingsStore.GESTURES_PREF, null)
        val last = parsed
        if (last.first == raw) return last.second
        return PanelGestures.fromJson(raw).also { parsed = raw to it }
    }

    @Volatile private var ownParsed: Pair<String?, Map<String, String>> = null to emptyMap()

    /** This panel's own choices, empty when it has none. Parsed once per stored value. */
    fun overrides(config: Config): Map<String, String> {
        val raw = config.gestureOverrides
        val last = ownParsed
        if (last.first == raw) return last.second
        return PanelGestures.fromJson(raw).also { ownParsed = raw to it }
    }

    fun action(config: Config, trigger: String): String =
        PanelGestures.effective(trigger, fleet(config), overrides(config))

    /**
     * What a proximity wave does: this panel's `wave` action (its own choice, else the shared binding, Wake by
     * default). Wake on wave is that action seen as a switch. The service acts on it only while the screen is off.
     */
    fun waveAction(config: Config, proximityReady: Boolean): String =
        if (!proximityReady) PanelGestures.NONE
        // A wave takes no touch from the dashboard, so catching it to ignore it is the same as not catching it.
        else action(config, PanelGestures.WAVE).takeUnless { it == PanelGestures.IGNORE } ?: PanelGestures.NONE

    /** Whether the wave acts at all, or would if [own] were this panel's own choices. */
    fun waveEnabled(config: Config, own: Map<String, String> = overrides(config)): Boolean =
        PanelGestures.effective(PanelGestures.WAVE, fleet(config), own) !in setOf(PanelGestures.NONE, PanelGestures.IGNORE)

    private fun page(): PanelGestureDispatcher.Page? = page?.second ?: null.also { Log.i(TAG, "no dashboard for the gesture") }
    private fun service(): PanelGestureDispatcher.Service? = service ?: null.also { Log.i(TAG, "no service for the gesture") }

    private val dispatcher = PanelGestureDispatcher(object : PanelGestureDispatcher.Host {
        override fun back() { page()?.back() }
        override fun defaultDashboard() { page()?.defaultDashboard() }
        override fun reload() { page()?.reload() }
        override fun dashboard(urlPath: String) { page()?.dashboard(urlPath) }
        override fun settings() { page()?.settings() }
        override fun view(step: Int) { page()?.view(step) }
        override fun search() { page()?.search() }
        override fun guide(detectsWave: Boolean) { page()?.guide(detectsWave) }
        override fun camera(entityId: String) { page()?.camera(entityId) }
        override fun wake() { service()?.wake() }
        override fun screenOff() { service()?.screenOff() }
        override fun brightness(up: Boolean) { service()?.brightness(up) }
        override fun navbar(wakeFirst: Boolean) { service()?.navbar(wakeFirst) }
        override fun launcher(wakeFirst: Boolean) { service()?.launcher(wakeFirst) }
        override fun lock() { service()?.lock() }
        override fun assist() { service()?.assist() }
        override fun assistStop() { service()?.assistStop() }
        override fun playPause() { service()?.playPause() }
        override fun detectsWave() = service()?.detectsWave() == true
        override fun report(trigger: String, action: String) { service()?.report(trigger, action) }
    })

    fun dispatch(trigger: String, action: String) = dispatcher.dispatch(trigger, action)
}
