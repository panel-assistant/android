package android.hardware

import android.os.Handler
import android.os.SystemClock

/** An on-change HAL may accept registration yet stay silent while its reading remains unchanged. */
class ProximitySensorManager(reportingMode: Int, withLight: Boolean = false) : SensorManager() {
    val proximity = Sensor(Sensor.TYPE_PROXIMITY, reportingMode)
    /** An ambient light sensor beside the proximity one, as on the NSPanel family. */
    val light: Sensor? = if (withLight) Sensor(Sensor.TYPE_LIGHT, Sensor.REPORTING_MODE_ON_CHANGE) else null
    private var lightListener: SensorEventListener? = null
    private var lightHandler: Handler? = null
    var acceptsRegistration = true
    var successfulRegistrations = 0
        private set
    var proximityLookups = 0
        private set
    var onSuccessfulRegistration: ((Int) -> Unit)? = null
    private var listener: SensorEventListener? = null
    private var handler: Handler? = null

    override fun getDefaultSensor(type: Int): Sensor? = when (type) {
        Sensor.TYPE_PROXIMITY -> { proximityLookups++; proximity }
        Sensor.TYPE_LIGHT -> light
        else -> null
    }
    override fun getSensorList(type: Int): List<Sensor> =
        if (type == Sensor.TYPE_PROXIMITY) { proximityLookups++; listOf(proximity) } else emptyList()

    override fun registerListener(listener: SensorEventListener?, sensor: Sensor?, samplingPeriodUs: Int, handler: Handler?): Boolean {
        if (sensor != null && sensor === light) {
            lightListener = listener; lightHandler = handler
            return true
        }
        if (sensor !== proximity || !acceptsRegistration) return false
        successfulRegistrations++
        this.listener = listener
        this.handler = handler
        onSuccessfulRegistration?.invoke(successfulRegistrations)
        return true
    }

    override fun unregisterListener(listener: SensorEventListener?) {
        if (this.listener === listener) this.listener = null
        if (lightListener === listener) lightListener = null
    }
    override fun unregisterListener(listener: SensorEventListener?, sensor: Sensor?) {
        if (sensor === proximity && this.listener === listener) this.listener = null
        if (sensor != null && sensor === light && lightListener === listener) lightListener = null
    }

    fun emitLight(lux: Float) {
        val target = lightListener ?: return
        val event = SensorEvent(checkNotNull(light), lux, SystemClock.elapsedRealtimeNanos())
        check(lightHandler?.post { target.onSensorChanged(event) } == true)
        SystemClock.advanceSensorTest(0)
    }

    fun emit(raw: Float) {
        val target = listener ?: return
        val event = SensorEvent(proximity, raw, SystemClock.elapsedRealtimeNanos())
        check(handler?.post { target.onSensorChanged(event) } == true)
        SystemClock.advanceSensorTest(0)
    }
}
