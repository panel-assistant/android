package io.panelassistant.android.control

import android.util.Log
import io.panelassistant.android.util.MonotonicDeadline
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Service lifetime owner. Replacing the network runtime never interrupts the native lease. */
internal class ZigbeeSupervision(
    private val controller: ZigbeeController,
    private val routerOn: () -> Boolean,
    private val optedIn: () -> Boolean,
    private val serviceOpen: () -> Boolean,
    private val intervalMs: Long = 5_000L,
) {
    private val executor = Executors.newSingleThreadScheduledExecutor { work ->
        Thread(work, "zigbee-supervision").apply { isDaemon = true }
    }
    private val running = AtomicBoolean()

    @Synchronized
    fun start() {
        if (executor.isShutdown || !running.compareAndSet(false, true)) return
        executor.scheduleWithFixedDelay(::reconcileOnce, 0L, intervalMs, TimeUnit.MILLISECONDS)
    }

    /** Trigger an immediate reconciliation on the supervision thread when the owner toggles opt-in. */
    fun reconcileNow() {
        if (!running.get() || executor.isShutdown) return
        runCatching { executor.execute(::reconcileOnce) }
    }

    private fun reconcileOnce() {
        if (!running.get()) return
        try {
            controller.reconcileSupervision(routerOn, optedIn) { running.get() && serviceOpen() }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "Zigbee supervision reconciliation failed", e)
        }
    }

    @Synchronized
    fun stop(deadline: MonotonicDeadline): Boolean {
        if (!running.getAndSet(false)) {
            executor.shutdownNow()
            return true
        }
        val handback = executor.submit<Boolean> {
            controller.finishSupervision(routerOn) { deadline.remainingMs() > 0L }
        }
        executor.shutdown()
        return try {
            handback.get(deadline.remainingMs(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (e: Exception) {
            Log.w(TAG, "Zigbee supervision handback did not settle", e)
            false
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        const val TAG = "ha-paneld/zigbee"
    }
}
