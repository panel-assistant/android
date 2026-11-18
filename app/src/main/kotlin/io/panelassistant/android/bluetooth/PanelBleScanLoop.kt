package io.panelassistant.android.bluetooth

import io.panelassistant.android.panelassistant.PanelBleStartGuard
import io.panelassistant.android.panelassistant.PanelBleStatus

/** One started scan. Results and failures name the scan they belong to, so a stale one is recognised. */
internal class PanelBleScan

/** The radio the loop drives; Android's in production, a fake in tests. */
internal interface PanelBleRadio {
    /** Start [scan]; a failure message when it could not start, else null. */
    fun start(scan: PanelBleScan): String?
    fun stop(scan: PanelBleScan)
}

/**
 * The scan lifecycle of the Bluetooth proxy, with no Android types so every trigger can be tested.
 *
 * Invariant: a scan runs only while the proxy is open and [status] says SCANNING, and only the scan that is
 * current records results. Every change runs on one worker, reached through [post]; [close] retires the loop
 * before its own stop runs, so work already queued behind it, such as a grant, can never start a scan again.
 */
internal class PanelBleScanLoop<T>(
    private val post: (Runnable) -> Unit,
    private val postDelayed: (Runnable, Long) -> Unit,
    private val cancel: (Runnable) -> Unit,
    private val now: () -> Long,
    private val radio: PanelBleRadio,
    /** Status for the current Android conditions, given whether the last start failed. */
    private val status: (startFailed: Boolean) -> PanelBleStatus,
    private val switchOn: () -> Boolean,
    /** Runs on the worker before each decision while the switch is on, e.g. to grant permissions. */
    private val prepare: () -> Unit,
    private val record: (T) -> Unit,
    /** Drops what the sender holds from a scan that stopped. */
    private val discard: () -> Unit,
    private val publish: (PanelBleStatus) -> Unit,
    private val log: (String) -> Unit,
    /** Runs on the worker once the loop has stopped for good, e.g. to end the thread. */
    private val onClosed: () -> Unit,
    private val guard: PanelBleStartGuard = PanelBleStartGuard(),
    private val restartAfterMs: Long = 30 * 60_000L,
) {
    @Volatile private var closed = false
    @Volatile private var startFailed = false
    private var current: PanelBleScan? = null // worker only
    private var lastStatus: PanelBleStatus? = null // worker only

    fun status(): PanelBleStatus = status(startFailed)

    /** Re-read the switch and Android, then start or stop the scan to match. Safe from any thread. */
    fun refresh() = post(Runnable(::reconcile))

    /** A grant arrived or was lost; a new grant is a fresh chance for a scan that failed to start. */
    fun grantChanged(granted: Boolean) = post(Runnable {
        if (granted) startFailed = false
        reconcile()
    })

    /** Bluetooth or location changed: clear a failed start and try again. */
    fun retry() = post(Runnable {
        startFailed = false
        reconcile()
    })

    fun result(scan: PanelBleScan, result: T) = post(Runnable { if (!closed && current === scan) record(result) })

    fun failed(scan: PanelBleScan, detail: String) = post(Runnable {
        if (current === scan) {
            // Released as a normal stop is: its buffered adverts and its restart go with it.
            stop()
            fail(detail)
        }
    })

    /** Ends the loop: no scan starts after this call, and the running one stops on the worker. */
    fun close() {
        closed = true
        post(Runnable {
            stop()
            onClosed()
        })
    }

    private fun reconcile() {
        if (closed) return
        if (switchOn()) prepare() else startFailed = false
        val wanted = status() == PanelBleStatus.SCANNING
        if (wanted && current == null) start()
        if (!wanted && current != null) stop()
        val now = status()
        if (now != lastStatus) {
            lastStatus = now
            publish(now)
        }
    }

    private fun start() {
        val at = now()
        guard.admit(at)?.let { next ->
            log("scan start deferred by the start-rate guard")
            postDelayed(Runnable(::reconcile), (next - at).coerceAtLeast(1L))
            return
        }
        val scan = PanelBleScan()
        radio.start(scan)?.let { detail ->
            fail(detail)
            return
        }
        current = scan
        startFailed = false
        log("scan started")
        cancel(restart)
        postDelayed(restart, restartAfterMs)
    }

    /** Android moves a scan older than 30 minutes to opportunistic mode without a callback; restart it. */
    private val restart = Runnable {
        if (current == null) return@Runnable
        log("restarting the scan after ${restartAfterMs / 60_000} minutes, before Android downgrades it")
        stop()
        reconcile()
    }

    private fun stop() {
        cancel(restart)
        val scan = current ?: return
        current = null
        radio.stop(scan)
        discard()
        log("scan stopped")
    }

    private fun fail(detail: String) {
        log(detail)
        startFailed = true
        val now = status()
        if (now != lastStatus) {
            lastStatus = now
            publish(now)
        }
    }
}
