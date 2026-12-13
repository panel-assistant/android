package android.hardware

import android.os.Handler

/**
 * A `SensorManager` that declares a light sensor and controls whether activating it succeeds, so the
 * declared-but-dead part of #138 can be reproduced in a JVM unit test.
 *
 * It lives in `android.hardware` because `SensorManager`'s constructor is package-private; the
 * project has no Robolectric, and `ShadowSensorManager.setForceListenersToFail` would be global to
 * every sensor rather than the light one.
 */
class FakeSensorManager(
    private val activates: Boolean,
    hasProximity: Boolean = false,
    hasTemperature: Boolean = false,
    hasHumidity: Boolean = false,
    hasLight: Boolean = true,
) : SensorManager() {
    val light: Sensor = allocate(Sensor::class.java)
    private val exposedLight: Sensor? = if (hasLight) light else null
    private val proximity: Sensor? = if (hasProximity) allocate(Sensor::class.java) else null
    private val temperature: Sensor? = if (hasTemperature) allocate(Sensor::class.java) else null
    private val humidity: Sensor? = if (hasHumidity) allocate(Sensor::class.java) else null
    var lightRegistrations = 0
        private set
    var proximityRegistrations = 0
        private set
    var temperatureRegistrations = 0
        private set
    var humidityRegistrations = 0
        private set

    override fun getDefaultSensor(type: Int): Sensor? = when (type) {
        Sensor.TYPE_LIGHT -> exposedLight
        Sensor.TYPE_PROXIMITY -> proximity
        Sensor.TYPE_AMBIENT_TEMPERATURE -> temperature
        Sensor.TYPE_RELATIVE_HUMIDITY -> humidity
        else -> null
    }

    override fun registerListener(
        listener: SensorEventListener?,
        sensor: Sensor?,
        samplingPeriodUs: Int,
        handler: Handler?,
    ): Boolean {
        when {
            sensor === light -> lightRegistrations++
            sensor === proximity -> proximityRegistrations++
            sensor === temperature -> temperatureRegistrations++
            sensor === humidity -> humidityRegistrations++
        }
        return activates
    }

    override fun unregisterListener(listener: SensorEventListener?) = Unit

    override fun unregisterListener(listener: SensorEventListener?, sensor: Sensor?) = Unit

    override fun getSensorList(type: Int): List<Sensor> = when (type) {
        Sensor.TYPE_LIGHT -> listOfNotNull(exposedLight)
        Sensor.TYPE_PROXIMITY -> listOfNotNull(proximity)
        Sensor.TYPE_AMBIENT_TEMPERATURE -> listOfNotNull(temperature)
        Sensor.TYPE_RELATIVE_HUMIDITY -> listOfNotNull(humidity)
        else -> emptyList()
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun <T> allocate(type: Class<T>): T {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            return unsafeClass.getMethod("allocateInstance", Class::class.java)
                .invoke(field.get(null), type) as T
        }
    }
}
