package android.hardware

import android.os.Handler
import android.os.SystemClock

/**
 * A `SensorManager` that declares environmental/proximity sensors, controls whether activating them
 * succeeds, and optionally dispatches `SensorEvent` callbacks on the registered `Handler`.
 *
 * It lives in `android.hardware` because `SensorManager`'s constructor is package-private; the
 * project has no Robolectric, and `ShadowSensorManager.setForceListenersToFail` would be global to
 * every sensor rather than per-sensor.
 */
class FakeSensorManager(
    private val activates: Boolean,
    hasProximity: Boolean = false,
    hasTemperature: Boolean = false,
    hasHumidity: Boolean = false,
    hasLight: Boolean = true,
) : SensorManager() {
    val light: Sensor = Sensor(Sensor.TYPE_LIGHT, Sensor.REPORTING_MODE_ON_CHANGE)
    private val exposedLight: Sensor? = if (hasLight) light else null
    private val proximity: Sensor? = if (hasProximity) Sensor(Sensor.TYPE_PROXIMITY, Sensor.REPORTING_MODE_ON_CHANGE) else null
    private val temperature: Sensor? = if (hasTemperature) Sensor(Sensor.TYPE_AMBIENT_TEMPERATURE, Sensor.REPORTING_MODE_ON_CHANGE) else null
    private val humidity: Sensor? = if (hasHumidity) Sensor(Sensor.TYPE_RELATIVE_HUMIDITY, Sensor.REPORTING_MODE_ON_CHANGE) else null
    private var lightListener: SensorEventListener? = null
    private var lightHandler: Handler? = null
    private var proximityListener: SensorEventListener? = null
    private var proximityHandler: Handler? = null
    private var temperatureListener: SensorEventListener? = null
    private var temperatureHandler: Handler? = null
    private var humidityListener: SensorEventListener? = null
    private var humidityHandler: Handler? = null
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
            sensor === light -> {
                lightRegistrations++
                if (activates) {
                    lightListener = listener
                    lightHandler = handler
                }
            }
            sensor === proximity -> {
                proximityRegistrations++
                if (activates) {
                    proximityListener = listener
                    proximityHandler = handler
                }
            }
            sensor === temperature -> {
                temperatureRegistrations++
                if (activates) {
                    temperatureListener = listener
                    temperatureHandler = handler
                }
            }
            sensor === humidity -> {
                humidityRegistrations++
                if (activates) {
                    humidityListener = listener
                    humidityHandler = handler
                }
            }
        }
        return activates
    }

    override fun unregisterListener(listener: SensorEventListener?) {
        if (lightListener === listener) {
            lightListener = null
            lightHandler = null
        }
        if (proximityListener === listener) {
            proximityListener = null
            proximityHandler = null
        }
        if (temperatureListener === listener) {
            temperatureListener = null
            temperatureHandler = null
        }
        if (humidityListener === listener) {
            humidityListener = null
            humidityHandler = null
        }
    }

    override fun unregisterListener(listener: SensorEventListener?, sensor: Sensor?) {
        if (sensor === light && lightListener === listener) {
            lightListener = null
            lightHandler = null
        }
        if (sensor === proximity && proximityListener === listener) {
            proximityListener = null
            proximityHandler = null
        }
        if (sensor === temperature && temperatureListener === listener) {
            temperatureListener = null
            temperatureHandler = null
        }
        if (sensor === humidity && humidityListener === listener) {
            humidityListener = null
            humidityHandler = null
        }
    }

    fun emitLight(lux: Float) {
        val sensor = checkNotNull(exposedLight) { "light sensor not configured" }
        val target = checkNotNull(lightListener) { "light listener not registered" }
        val event = SensorEvent(sensor, lux, SystemClock.elapsedRealtimeNanos())
        val handler = lightHandler
        if (handler != null) {
            check(handler.post { target.onSensorChanged(event) })
            SystemClock.advanceSensorTest(0)
        } else {
            target.onSensorChanged(event)
        }
    }

    fun emitProximity(raw: Float) {
        val sensor = checkNotNull(proximity) { "proximity sensor not configured" }
        val target = checkNotNull(proximityListener) { "proximity listener not registered" }
        val event = SensorEvent(sensor, raw, SystemClock.elapsedRealtimeNanos())
        val handler = proximityHandler
        if (handler != null) {
            check(handler.post { target.onSensorChanged(event) })
            SystemClock.advanceSensorTest(0)
        } else {
            target.onSensorChanged(event)
        }
    }

    fun emitTemperature(celsius: Float) {
        val sensor = checkNotNull(temperature) { "temperature sensor not configured" }
        val target = checkNotNull(temperatureListener) { "temperature listener not registered" }
        val event = SensorEvent(sensor, celsius, SystemClock.elapsedRealtimeNanos())
        val handler = temperatureHandler
        if (handler != null) {
            check(handler.post { target.onSensorChanged(event) })
            SystemClock.advanceSensorTest(0)
        } else {
            target.onSensorChanged(event)
        }
    }

    fun emitHumidity(percent: Float) {
        val sensor = checkNotNull(humidity) { "humidity sensor not configured" }
        val target = checkNotNull(humidityListener) { "humidity listener not registered" }
        val event = SensorEvent(sensor, percent, SystemClock.elapsedRealtimeNanos())
        val handler = humidityHandler
        if (handler != null) {
            check(handler.post { target.onSensorChanged(event) })
            SystemClock.advanceSensorTest(0)
        } else {
            target.onSensorChanged(event)
        }
    }

    override fun getSensorList(type: Int): List<Sensor> = when (type) {
        Sensor.TYPE_LIGHT -> listOfNotNull(exposedLight)
        Sensor.TYPE_PROXIMITY -> listOfNotNull(proximity)
        Sensor.TYPE_AMBIENT_TEMPERATURE -> listOfNotNull(temperature)
        Sensor.TYPE_RELATIVE_HUMIDITY -> listOfNotNull(humidity)
        else -> emptyList()
    }
}
