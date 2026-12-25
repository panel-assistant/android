package io.panelassistant.android.bluetooth

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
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
import java.util.Collections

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
    private val readBluetoothAddress: () -> String?,
) {
    @Volatile private var onStatusChanged: () -> Unit = {}
    private val thread = HandlerThread("ha-paneld/bluetooth").apply { start() }
    private val handler = Handler(thread.looper)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    val sender = PanelAssistantBluetooth(
        elapsedNanos = SystemClock::elapsedRealtimeNanos,
        source = { prefs.getString(KEY_SOURCE, null) },
        onGrant = { granted ->
            if (granted) handler.post(::resolveSource)
            loop.grantChanged(granted)
        },
    )

    /** The devices heard, newest last: a connection needs the object the scan reported. */
    private val heard = Collections.synchronizedMap(object : LinkedHashMap<String, BluetoothDevice>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, BluetoothDevice>) = size > MAX_HEARD
    })

    /** Bluetooth connections Home Assistant makes through this panel. */
    val connections = PanelGattHub(PanelGattAndroid(context, handler) { heard[it] }, ::connectionLimit)
    private var limitReadAt = 0L // worker only

    private fun connectionLimit(): Int = when {
        !config.bluetoothProxy || !connectPermissionHeld(context) || !bluetoothOn() -> 0
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> CONNECTIONS
        else -> CONNECTIONS_OLDER
    }

    private fun heard(result: ScanResult) {
        val device = result.device ?: return
        heard[device.address] = device
        // Android tells nobody that a permission was allowed, so it is read again while adverts arrive.
        val now = SystemClock.elapsedRealtime()
        if (now - limitReadAt < LIMIT_RECHECK_MS) return
        limitReadAt = now
        connections.refresh()
    }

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
        record = { r ->
            heard(r)
            sender.record(r.device?.address, r.rssi, r.scanRecord?.bytes, r.timestampNanos)
        },
        discard = { sender.discard() },
        publish = { runCatching { onStatusChanged() } },
        // The scan's status can stay the same while the switch or Bluetooth goes off, as when a start is held back.
        checked = { connections.refresh() },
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
        fun manager() = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager().isLocationEnabled
        else legacyLocationOn(
            { Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE) },
            { manager().isProviderEnabled(it) },
        )
    }.getOrDefault(false)

    private fun conditions(startFailed: Boolean) = PanelBleConditions(
        switchOn = config.bluetoothProxy,
        granted = sender.granted(),
        permissionsHeld = permissionsHeld(context),
        locationOn = locationOn(),
        sdkInt = Build.VERSION.SDK_INT,
        bluetoothOn = bluetoothOn(),
        startFailed = startFailed,
    )

    private fun bluetoothOn(): Boolean = runCatching { adapter()?.isEnabled == true }.getOrDefault(false)

    /** The panel's real Bluetooth address, read once through the existing root route and kept. */
    private fun resolveSource() {
        if (prefs.contains(KEY_SOURCE) || !canSu) return
        val read = runCatching(readBluetoothAddress).getOrNull()
        PanelBleWire.address(read)?.let { prefs.edit().putString(KEY_SOURCE, it).apply() }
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
        // Some Android 8.1 panels have only fused and passive providers even with location on.
        internal inline fun legacyLocationOn(readMode: () -> Int, enabled: (String) -> Boolean): Boolean =
            runCatching { readMode() != Settings.Secure.LOCATION_MODE_OFF }.getOrElse {
                enabled(LocationManager.NETWORK_PROVIDER) || enabled(LocationManager.GPS_PROVIDER)
            }

        private const val TAG = "ha-paneld/bluetooth"
        private const val PREFS = "bluetooth_proxy"
        private const val KEY_SOURCE = "source"

        /**
         * Balanced (about a quarter duty cycle) rather than low latency (continuous): the panels' Wi-Fi and
         * Bluetooth share one combo radio, and a continuous scan competes with Wi-Fi and voice streaming.
         * Common proxies scan at a similar or lower duty. Provisional until measured on hardware.
         */
        const val SCAN_MODE = ScanSettings.SCAN_MODE_BALANCED

        /**
         * Connections held at once. Android documents no limit; the older panels share one radio between Wi-Fi
         * and Bluetooth. Provisional until measured on hardware, and stated only here: the panel reports it.
         */
        private const val CONNECTIONS = 3
        private const val CONNECTIONS_OLDER = 2
        private const val MAX_HEARD = 512
        private const val LIMIT_RECHECK_MS = 5_000L

        /** Android's start limit counts per app, so one guard serves every proxy the process makes. */
        private val startGuard = PanelBleStartGuard()

        private fun held(context: Context, permission: String) =
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

        // Android Settings owns these permissions, including on panels with a root route.
        private fun permissionsHeld(context: Context): Boolean = scanPermissions().all { held(context, it) }

        /** Fine location, background location on 10+ for off-screen scans, and Bluetooth scan on 12+. */
        private fun scanPermissions(): List<String> = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_SCAN)
        }

        /** Android 12+ asks for connecting apart from scanning; older versions grant it at install. */
        private fun connectPermissionHeld(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S || held(context, Manifest.permission.BLUETOOTH_CONNECT)

        fun needsPermissionSettings(context: Context, config: Config): Boolean =
            config.bluetoothProxy && !config.kioskLock &&
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) &&
                !(permissionsHeld(context) && connectPermissionHeld(context))

        fun openPermissionSettings(context: Context, config: Config) {
            if (!needsPermissionSettings(context, config)) return
            // Only connecting is missing: Android's page already shows "Nearby devices" as allowed, with nothing
            // to change, while asking for the rest of an allowed group is granted without a question.
            if (context is Activity && permissionsHeld(context) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 0)
                return
            }
            val page = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            runCatching { context.startActivity(page) }
                .onFailure { Log.w(TAG, "could not open Android app permissions", it) }
        }

        /** The proxy for a panel with BLE hardware, else null: no channel, no hello offer. */
        fun create(
            context: Context,
            config: Config,
            canSu: Boolean,
            readBluetoothAddress: () -> String? = { Su.runOutput("settings get secure bluetooth_address") },
        ): PanelBluetoothProxy? {
            if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return null
            return PanelBluetoothProxy(context.applicationContext, config, canSu, readBluetoothAddress)
                .also { it.register() }
        }
    }
}
