package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelNotification
import io.panelassistant.android.panelassistant.PanelNotificationCallback
import io.panelassistant.android.panelassistant.PanelNotificationSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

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
     * Nobody watches a wall panel, so a card lights a dark screen first. A frozen or reconnecting dashboard
     * detaches its renderer, so this waits for one; the caller's deadline bounds the wait.
     */
    override suspend fun deliver(notification: PanelNotification, credential: HaAuthOwner, admit: () -> Boolean): String? {
        wake()
        val target = attachment.first { it != null }!!
        if (target.credential != credential) return "hardware_unavailable"
        if (!admit()) return "expired"
        val result = target.deliver(notification) { attachment.value === target && admit() }
        return if (attachment.value === target) result else "hardware_unavailable"
    }
}
