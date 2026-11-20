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
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import io.panelassistant.android.Config
import io.panelassistant.android.control.Su
import io.panelassistant.android.panelassistant.PanelAssistantBluetooth
import io.panelassistant.android.panelassistant.PanelBleConditions
import io.panelassistant.android.panelassistant.PanelBleStartGuard
import io.panelassistant.android.panelassistant.PanelBleStatus
import io.panelassistant.android.panelassistant.PanelBleWire

/**
 * The panel's Bluetooth proxy: one long-lived BLE scan, held only while the owner's switch is on and the
 * live Panel Assistant session granted `bluetooth`, feeding [sender]. Every start and stop runs on one
 * worker thread, through [PanelBleScanLoop], which keeps Android's silent start limit and outlives no close.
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
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private var grantAttempted = false // worker only

    val sender = PanelAssistantBluetooth(
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        source = { prefs.getString(KEY_SOURCE, null) },
        onGrant = { granted ->
            // A new session is a fresh chance for a root grant or source read that failed before.
            if (granted) handler.post {
                grantAttempted = false
                resolveSource()
            }
            loop.grantChanged(granted)
        },
    )

    /** Android's scanner, with one [ScanCallback] per [PanelBleScan] so late callbacks name their scan. */
    private val radio = object : PanelBleRadio {
        private val callbacks = HashMap<PanelBleScan, ScanCallback>() // worker only

        override fun start(scan: PanelBleScan): String? {
            val scanner = adapter()?.bluetoothLeScanner ?: return "no LE scanner"
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) = loop.result(scan, result)
                override fun onBatchScanResults(batch: MutableList<ScanResult>) =
                    batch.forEach { loop.result(scan, it) }
                override fun onScanFailed(errorCode: Int) = loop.failed(scan, "scan failed with code $errorCode")
            }
            // A non-empty filter list keeps the scan running with the screen off: AOSP's ScanManager checks
            // only that the list is non-empty (8.1, 11 and 14 read). One empty filter matches every advert.
            val filters = listOf(ScanFilter.Builder().build())
            val settings = ScanSettings.Builder().setScanMode(SCAN_MODE).setReportDelay(0L).build()
            try {
                scanner.startScan(filters, settings, cb)
            } catch (failure: Exception) {
                return "scan start threw ${failure.javaClass.simpleName}"
            }
            callbacks[scan] = cb
            return null
        }

        override fun stop(scan: PanelBleScan) {
            val cb = callbacks.remove(scan) ?: return
            runCatching { adapter()?.bluetoothLeScanner?.stopScan(cb) }
        }
    }

    private val loop: PanelBleScanLoop<ScanResult> = PanelBleScanLoop(
        post = { work -> handler.post(work) },
        postDelayed = { work, delay -> handler.postDelayed(work, delay) },
        cancel = { work -> handler.removeCallbacks(work) },
        now = SystemClock::elapsedRealtime,
        radio = radio,
        status = { failed -> PanelBleWire.status(conditions(failed)) },
        switchOn = { config.bluetoothProxy },
        prepare = { if (canSu && !grantAttempted && !permissionsHeld(context)) grantPermissions() },
        record = { r -> sender.record(r.device?.address, r.rssi, r.scanRecord?.bytes, r.timestampNanos) },
        discard = { sender.discard() },
        publish = { runCatching { onStatusChanged() } },
        log = { message -> Log.i(TAG, message) },
        onClosed = { thread.quitSafely() },
        guard = startGuard,
    )

    fun bindStatusSink(sink: () -> Unit) { onStatusChanged = sink }

    fun status(): PanelBleStatus = loop.status()

    /** Only a live Panel Assistant opt-in can offer the Android permission page remotely. */
    fun refresh(offerPermissions: Boolean = false) =
        loop.refresh(offerPermissions = if (offerPermissions) ({ openPermissionSettings(context, config) }) else null)

    private fun adapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun locationOn(): Boolean = runCatching {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager.isLocationEnabled
        else manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) || manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
    }.getOrDefault(false)

    private fun conditions(startFailed: Boolean) = PanelBleConditions(
        switchOn = config.bluetoothProxy,
        granted = sender.granted(),
        permissionsHeld = permissionsHeld(context),
        locationOn = locationOn(),
        sdkInt = Build.VERSION.SDK_INT,
        bluetoothOn = runCatching { adapter()?.isEnabled == true }.getOrDefault(false),
        startFailed = startFailed,
    )

    /** The panel's real Bluetooth address, read once through the existing root route and kept. */
    private fun resolveSource() {
        if (prefs.contains(KEY_SOURCE) || !canSu) return
        val read = runCatching { Su.runOutput("settings get secure bluetooth_address") }.getOrNull()
        PanelBleWire.address(read)?.let { prefs.edit().putString(KEY_SOURCE, it).apply() }
    }

    /** Grant the scan permissions through the existing root route, once per session. */
    private fun grantPermissions() {
        grantAttempted = true
        scanPermissions().filterNot { held(context, it) }.forEach { permission ->
            runCatching { Su.run("pm grant ${context.packageName} $permission") }
        }
        Log.i(TAG, "location permission ${if (permissionsHeld(context)) "granted through root" else "still missing"}")
    }

    private val receiver = object : BroadcastReceiver() {
        // Bluetooth or location coming back is a fresh chance for a scan that failed.
        override fun onReceive(context: Context, intent: Intent) = loop.retry()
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
        loop.refresh()
    }

    /**
     * Ends the proxy with the service that made it: stops the scan, unregisters the receiver and ends the
     * thread, so a service restarted in the same process never leaves a second scan client running.
     */
    fun close() {
        runCatching { context.unregisterReceiver(receiver) }
        loop.close()
    }

    companion object {
        private const val TAG = "ha-paneld/bluetooth"
        private const val PREFS = "bluetooth_proxy"
        private const val KEY_SOURCE = "source"

        /**
         * Balanced (about a quarter duty cycle) rather than low latency (continuous): the panels' Wi-Fi and
         * Bluetooth share one combo radio, and a continuous scan competes with Wi-Fi and voice streaming.
         * Common proxies scan at a similar or lower duty. Provisional until measured on hardware.
         */
        const val SCAN_MODE = ScanSettings.SCAN_MODE_BALANCED

        /** Android's start limit counts per app, so one guard serves every proxy the process makes. */
        private val startGuard = PanelBleStartGuard()

        private fun held(context: Context, permission: String) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

        private fun permissionsHeld(context: Context): Boolean = scanPermissions().all { held(context, it) }

        /** Fine location, background location on 10+ for off-screen scans, and Bluetooth scan on 12+. */
        private fun scanPermissions(): List<String> = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_SCAN)
        }

        fun needsPermissionSettings(context: Context, config: Config): Boolean =
            config.bluetoothProxy && !config.kioskLock &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && !permissionsHeld(context)

        fun openPermissionSettings(context: Context, config: Config) {
            if (!needsPermissionSettings(context, config)) return
            val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            runCatching { context.startActivity(page) }
                .onFailure { Log.w(TAG, "could not open Android app permissions", it) }
        }

        /** The proxy for a panel with BLE hardware, else null: no channel, no hello offer. */
        fun create(context: Context, config: Config, canSu: Boolean): PanelBluetoothProxy? {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
            return PanelBluetoothProxy(context.applicationContext, config, canSu).also { it.register() }
        }
    }
}
