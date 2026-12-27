package io.panelassistant.android

import java.util.concurrent.CopyOnWriteArraySet

/**
 * The `dashboard_zoom` default the service's resolved device profile declares, shared with the dashboard
 * Activity's own Config, which the service never attaches. Profile activations are restart-bound, so the
 * service publishes it once per process; the dashboard may already be showing a page by then.
 */
internal object ServiceProfileZoom {
    @Volatile
    var declared: Int? = null
        private set
    private val listeners = CopyOnWriteArraySet<(previous: Int?, next: Int?) -> Unit>()

    fun publish(value: Int?) {
        val previous = declared
        declared = value
        listeners.forEach { runCatching { it(previous, value) } }
    }

    /** Hear [publish] with the value it replaced; close the result to stop. */
    fun onPublish(listener: (previous: Int?, next: Int?) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }
}
