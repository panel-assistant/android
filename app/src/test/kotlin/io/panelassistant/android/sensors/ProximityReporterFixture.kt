package io.panelassistant.android.sensors

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import android.hardware.ProximitySensorManager
import io.panelassistant.android.Config
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.profile.ProfileProximityCalibration
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.lang.reflect.Proxy

/**
 * The service-owned reporter over a scripted proximity HAL, prepared but not started. Calibrated is a deterministic
 * binary model (clear 0, near 1); uncalibrated is the generic profile, so ranged counts are not judged against it.
 */
internal fun proximityReporter(
    sensors: ProximitySensorManager,
    deviceProfile: DeviceProfile? = null,
    calibrated: Boolean = true,
    stkI2cNodePresent: () -> Boolean = { false },
    stkI2cReader: StkI2cProximityReader = StkI2cProximityReader(),
    stkReadDispatcher: ((Long, () -> Unit) -> Unit)? = null,
    stkRawReader: StkRawProximityReader = StkRawProximityReader(),
    /** Shared by two reporters, a restart. */
    prefs: SharedPreferences = memoryPreferences(),
    proximityModels: (Context) -> ProximityModelStore = { SqliteProximityModelStore(EntityCatalogStore(it)) },
): SensorReporter {
    val files = scratchDirectory("proximity-liveness").toFile()
    val context = object : ContextWrapper(null) {
        private val resolver = object : ContentResolver(null) {}
        override fun getApplicationContext(): Context = this
        override fun getSystemService(name: String): Any? = if (name == Context.SENSOR_SERVICE) sensors else null
        override fun getContentResolver(): ContentResolver = resolver
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = files
        override fun getDatabasePath(name: String): File = File(files, name)
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        override fun getPackageName(): String = "io.github.maxlyth.hapaneld"
    }
    val constructor = Config::class.java.declaredConstructors.single {
        it.parameterTypes.contentEquals(arrayOf(
            SharedPreferences::class.java, ContentResolver::class.java,
            SharedPreferences::class.java, SharedPreferences::class.java, Resources::class.java,
        ))
    }.apply { isAccessible = true }
    val config = constructor.newInstance(prefs, context.contentResolver, prefs, prefs, null) as Config
    val profile = if (!calibrated) fakeProfile(id = "generic") else object : DeviceProfile by fakeProfile(id = "generic") {
        override val proximityCalibration = ProfileProximityCalibration(
            revision = 1, mode = "binary", clearRaw = 0f, nearRaw = 1f,
            verification = "Deterministic binary HAL fixture", formatVersion = 2,
            debounceMs = 0, clearArmMs = 0, minimumNearMs = 0,
        )
    }
    return SensorReporter(
        context, config, deviceProfile ?: profile,
        proximityModels = proximityModels,
        stkRawReader = stkRawReader,
        stkI2cNodePresent = stkI2cNodePresent,
        stkI2cReader = stkI2cReader,
        stkReadDispatcher = stkReadDispatcher,
    ).also { it.prepare() }
}

internal fun memoryPreferences(): SharedPreferences {
    val values = mutableMapOf<String, Any>()
    val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
        arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
        when (method.name) {
            "putString", "putInt", "putLong", "putFloat", "putBoolean", "putStringSet" -> {
                val key = args!![0] as String
                args[1]?.let { values[key] = it } ?: values.remove(key)
                proxy
            }
            "remove" -> { values.remove(args!![0] as String); proxy }
            "clear" -> { values.clear(); proxy }
            "commit" -> true
            else -> null
        }
    } as SharedPreferences.Editor
    return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java)) { _, method, args ->
        when (method.name) {
            "getAll" -> values.toMap()
            "getString", "getInt", "getLong", "getFloat", "getBoolean", "getStringSet" -> values[args!![0]] ?: args[1]
            "contains" -> values.containsKey(args!![0])
            "edit" -> editor
            else -> null
        }
    } as SharedPreferences
}
