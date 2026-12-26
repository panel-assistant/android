package io.panelassistant.android.control

import java.util.concurrent.atomic.AtomicLong

/**
 * One process-wide order for events that race across queues: a room light's observed off-to-on and a screen-off.
 * A light wakes only a screen-off it was observed after, whenever the edge is delivered.
 */
internal object PanelEventOrder {
    private val counter = AtomicLong()

    fun next(): Long = counter.incrementAndGet()
}
