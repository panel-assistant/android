package io.panelassistant.android.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.control.Su
import io.panelassistant.android.panelassistant.PanelAssistantBluetooth
import io.panelassistant.android.panelassistant.PanelBleConditions
import io.panelassistant.android.panelassistant.PanelBleResultGate
import io.panelassistant.android.panelassistant.PanelBleStartGuard
import io.panelassistant.android.panelassistant.PanelBleStatus
import io.panelassistant.android.panelassistant.PanelBleWire

/**
 * The panel's Bluetooth proxy: one long-lived BLE scan, held only while the owner's switch is on and the
 * live Panel Assistant session granted `bluetooth`, feeding [sender]. Every start and stop runs on one
 * worker thread; starts go through [PanelBleStartGuard] so Android's silent start limit is never hit.
 */
@SuppressLint("MissingPermission")
internal class PanelBluetoothProxy private constructor(
    private val context: Context,
    private val config: Config,
    private val canSu: Boolean,
) {
    @Volatile private var onStatusChanged: () -> Unit = {}
    private val thread = HandlerThread("ha-paneld/bluetooth").apply { start() }
    private val handler = Handler(thread.looper)
    private val guard = PanelBleStartGuard()
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var callback: ScanCallback? = null
    private var startedAt = 0L
    private var startFailed = false
    private var grantAttempted = false
    @Volatile private var lastStatus: PanelBleStatus? = null
    private val results = PanelBleResultGate<ScanResult>(
        post = { work: () -> Unit -> handler.post(work) },
        current = { callback },
        record = { r -> sender.record(r.device?.address, r.rssi, r.scanRecord?.bytes, r.timestampNanos) },
    )

    val sender = PanelAssistantBluetooth(
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        source = { prefs.getString(KEY_SOURCE, null) },
        // A new grant is a fresh chance for a scan that failed to start on the previous session.
        onGrant = { granted -> handler.post { if (granted) startFailed = false; reconcile() } },
    )

    fun bindStatusSink(sink: () -> Unit) { onStatusChanged = sink }

    fun status(): PanelBleStatus = PanelBleWire.status(conditions())

    /** Re-read the switch and Android, then start or stop the scan to match. Safe from any thread. */
    fun refresh() { handler.post(::reconcile) }

    private fun adapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun held(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun permissionsHeld(): Boolean = held(Manifest.permission.ACCESS_FINE_LOCATION) &&
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || held(Manifest.permission.BLUETOOTH_SCAN))

    private fun locationOn(): Boolean = runCatching {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager.isLocationEnabled
        else manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) || manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    private fun conditions() = PanelBleConditions(
        switchOn = config.bluetoothProxy,
        granted = sender.granted(),
        permissionsHeld = permissionsHeld(),
        locationOn = locationOn(),
        sdkInt = Build.VERSION.SDK_INT,
        bluetoothOn = runCatching { adapter()?.isEnabled == true }.getOrDefault(false),
        startFailed = startFailed,
    )

    private fun reconcile() {
        if (config.bluetoothProxy) {
            if (!permissionsHeld() && canSu && !grantAttempted) grantPermissions()
        } else {
            startFailed = false
        }
        val wanted = status() == PanelBleStatus.SCANNING
        if (wanted && callback == null) start()
        if (!wanted && callback != null) stop()
        publish()
    }

    private fun publish() {
        val now = status()
        if (now != lastStatus) {
            lastStatus = now
            runCatching { onStatusChanged() }
        }
    }

    private fun start() {
        val now = SystemClock.elapsedRealtime()
        guard.admit(now)?.let { next ->
            Log.i(TAG, "scan start deferred by the start-rate guard")
            handler.postDelayed(::reconcile, (next - now).coerceAtLeast(1L))
            return
        }
        val scanner = adapter()?.bluetoothLeScanner ?: run { fail("no LE scanner"); return }
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = results.offer(this, result)
            override fun onBatchScanResults(batch: MutableList<ScanResult>) = batch.forEach { results.offer(this, it) }
            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (callback === this) {
                        callback = null
                        fail("scan start failed with code $errorCode")
                    }
                }
            }
        }
        // A non-empty filter list keeps the scan running with the screen off on API 27+; one empty
        // filter matches every advert.
        val filters = listOf(ScanFilter.Builder().build())
        val settings = ScanSettings.Builder().setScanMode(SCAN_MODE).setReportDelay(0L).build()
        try {
            scanner.startScan(filters, settings, cb)
        } catch (failure: Exception) {
            fail("scan start threw ${failure.javaClass.simpleName}")
            return
        }
        callback = cb
        startedAt = now
        startFailed = false
        Log.i(TAG, "scan started")
        handler.removeCallbacks(downgradeRestart)
        handler.postDelayed(downgradeRestart, DOWNGRADE_AFTER_MS)
    }

    /** Android moves a scan older than 30 minutes to opportunistic mode without a callback; restart it once. */
    private val downgradeRestart = Runnable {
        if (callback == null) return@Runnable
        Log.i(TAG, "restarting the scan after ${DOWNGRADE_AFTER_MS / 60_000} minutes, before Android downgrades it")
        stop()
        reconcile()
    }

    private fun stop() {
        handler.removeCallbacks(downgradeRestart)
        val cb = callback ?: return
        callback = null
        runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) }
        sender.discard()
        Log.i(TAG, "scan stopped")
    }

    private fun fail(detail: String) {
        Log.w(TAG, detail)
        startFailed = true
        publish()
    }

    /** The panel's real Bluetooth address, read once through the existing root route and kept. */
    private fun resolveSource() {
        if (prefs.contains(KEY_SOURCE) || !canSu) return
        val read = runCatching { Su.runOutput("settings get secure bluetooth_address") }.getOrNull()
        PanelBleWire.address(read)?.let { prefs.edit().putString(KEY_SOURCE, it).apply() }
    }

    /** Grant location (and BLUETOOTH_SCAN on 31+) through the existing root route, once per process. */
    private fun grantPermissions() {
        grantAttempted = true
        val permissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_SCAN)
        }
        permissions.filterNot(::held).forEach { permission ->
            runCatching { Su.run("pm grant ${context.packageName} $permission") }
        }
        Log.i(TAG, "location permission ${if (permissionsHeld()) "granted through root" else "still missing"}")
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }

    private fun register() {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        }
        // Resolve the source before the first hello can go out, whatever the switch says, so every session
        // offers the same one; a hello sent before this finishes on first start omits it.
        handler.post(::resolveSource)
        refresh()
    }

    /**
     * Ends the proxy with the service that made it: stops the scan, unregisters the receiver and ends the
     * thread, so a service restarted in the same process never leaves a second scan client running.
     */
    fun close() {
        runCatching { context.unregisterReceiver(receiver) }
        handler.post {
            stop()
            thread.quitSafely()
        }
    }

    companion object {
        private const val TAG = "ha-paneld/bluetooth"
        private const val PREFS = "bluetooth_proxy"
        private const val KEY_SOURCE = "source"
        private const val DOWNGRADE_AFTER_MS = 30 * 60_000L

        /**
         * Balanced (about a quarter duty cycle) rather than low latency (continuous): the panels' Wi-Fi and
         * Bluetooth share one combo radio, and a continuous scan competes with Wi-Fi and voice streaming.
         * Common proxies scan at a similar or lower duty. Provisional until measured on hardware.
         */
        const val SCAN_MODE = ScanSettings.SCAN_MODE_BALANCED

        /** The proxy for a panel with BLE hardware, else null: no channel, no hello offer. */
        fun create(context: Context, config: Config, canSu: Boolean): PanelBluetoothProxy? {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
            return PanelBluetoothProxy(context.applicationContext, config, canSu).also { it.register() }
        }
    }
}
