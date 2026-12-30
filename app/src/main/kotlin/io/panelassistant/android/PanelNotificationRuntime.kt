package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelNotification
import io.panelassistant.android.panelassistant.PanelNotificationCallback
import io.panelassistant.android.panelassistant.PanelNotificationSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** A live document publishes its endpoint; no notification is retained while there is no renderer. */
internal object PanelNotificationRuntime : PanelNotificationSink {
    class Attachment internal constructor(
        internal val credential: HaAuthOwner,
        internal val deliver: suspend (PanelNotification, () -> Boolean) -> String?,
    )
    private val attachment = MutableStateFlow<Attachment?>(null)
    private class Route(val credential: HaAuthOwner, val send: (PanelNotificationCallback) -> Boolean)
    @Volatile private var route: Route? = null

    /** Lights a dark screen the way a touch does; the service sets it while it runs. */
    @Volatile var wake: () -> Unit = {}

    /** Starts Auto sleep's delay again, said repeatedly while a card plays a camera; the service sets it while it runs. */
    @Volatile var watched: () -> Unit = {}

    /** Sounds the panel's chime once, said repeatedly while a call rings on a card; the service sets it while it runs. */
    @Volatile var ring: () -> Unit = {}

    override fun bindCallbacks(credential: HaAuthOwner, send: (PanelNotificationCallback) -> Boolean): () -> Unit {
        val owned = Route(credential, send)
        synchronized(this) { route = owned }
        return { synchronized(this) { if (route === owned) route = null } }
    }

    /** A tap from the document that still owns [owned], signed in as the session's account, reaches the session. */
    fun callback(owned: Attachment?, callback: PanelNotificationCallback): Boolean {
        val target = synchronized(this) { attachment.value?.takeIf { it === owned } } ?: return false
        val session = route ?: return false
        return session.credential == target.credential && session.send(callback)
    }

    fun attach(credential: HaAuthOwner, deliver: suspend (PanelNotification, () -> Boolean) -> String?): Attachment =
        synchronized(this) { Attachment(credential, deliver).also { attachment.value = it } }

    fun detach(owned: Attachment?) {
        synchronized(this) { attachment.compareAndSet(owned, null) }
    }

    /**
     * A dark panel is usually in an empty room, so only an urgent card lights it; any other shows if the screen
     * comes on in time. Waking, the dashboard reconnects to Home Assistant and may reload, and its renderer refuses
     * until it is back, so a refusal is tried again on the next renderer or after [RETRY_MS]. The caller's deadline
     * bounds the wait.
     */
    override suspend fun deliver(notification: PanelNotification, credential: HaAuthOwner, admit: () -> Boolean): String? {
        if (notification.prominence in LIGHTS_SCREEN) wake()
        while (true) {
            val target = attachment.first { it != null }!!
            if (target.credential != credential) return "hardware_unavailable"
            if (!admit()) return "expired"
            val result = target.deliver(notification) { attachment.value === target && admit() }
            if (result == null && attachment.value === target) return null
            // A renderer retired mid-delivery answers "expired" by its own check; only the caller's deadline is final.
            if (!admit()) return "expired"
            if (result == "failed" || result == "invalid_value") return result
            withTimeoutOrNull(RETRY_MS) { attachment.first { it !== target } }
        }
    }

    private const val RETRY_MS = 250L
    private val LIGHTS_SCREEN = setOf("time-sensitive", "critical")
}
