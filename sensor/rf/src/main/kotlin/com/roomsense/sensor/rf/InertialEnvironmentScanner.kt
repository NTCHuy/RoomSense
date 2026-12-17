package com.roomsense.sensor.rf

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import com.roomsense.core.spatial.Vec3
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Streams accelerometer, gyroscope (~50 Hz), calibrated 3-axis magnetometer (~20 Hz), barometer
 * (~5 Hz), and ambient light (~2 Hz) on a dedicated background [HandlerThread] so high-rate
 * inertial callbacks never contend with the Android main thread or Filament JNI submission.
 */
@Singleton
class InertialEnvironmentScanner @Inject constructor(
    @ApplicationContext private val context: Context,
) : SensorModule {

    override val modality: SensorModality = SensorModality.IMU_BAROMETER

    private val _health = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    override val health: StateFlow<SensorHealth> = _health.asStateFlow()

    private val _magHealth = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    val magHealth: StateFlow<SensorHealth> = _magHealth.asStateFlow()

    private val _imuFrames = MutableSharedFlow<SensorFrame.Imu>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val imuFrames: SharedFlow<SensorFrame.Imu> = _imuFrames.asSharedFlow()

    private val _envFrames = MutableSharedFlow<SensorFrame.Environment>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val envFrames: SharedFlow<SensorFrame.Environment> = _envFrames.asSharedFlow()

    private val lock = Any()
    private var isStarted = false
    private var handlerThread: HandlerThread? = null

    // Only mutated on handlerThread
    private var lastAccel: Vec3? = null
    private var lastGyro: Vec3? = null
    private var lastMag: Vec3? = null
    private var lastPressureHpa: Float? = null
    private var lastLux: Float? = null
    private var lastImuEmitNanos = 0L
    private var lastEnvEmitNanos = 0L

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val ts = event.timestamp
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    lastAccel = Vec3(event.values[0], event.values[1], event.values[2])
                    maybeEmitImu(ts)
                }
                Sensor.TYPE_GYROSCOPE -> {
                    lastGyro = Vec3(event.values[0], event.values[1], event.values[2])
                    maybeEmitImu(ts)
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    lastMag = Vec3(event.values[0], event.values[1], event.values[2])
                    if (_magHealth.value !is SensorHealth.Active) {
                        _magHealth.value = SensorHealth.Active
                    }
                }
                Sensor.TYPE_PRESSURE -> {
                    lastPressureHpa = event.values[0]
                    maybeEmitEnv(ts)
                }
                Sensor.TYPE_LIGHT -> {
                    lastLux = event.values[0]
                    maybeEmitEnv(ts)
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            if (sensor?.type == Sensor.TYPE_MAGNETIC_FIELD &&
                accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE &&
                isStarted
            ) {
                _magHealth.value = SensorHealth.Degraded("Uncalibrated (figure-8)")
            }
        }
    }

    private fun maybeEmitImu(ts: Long) {
        if (ts - lastImuEmitNanos < IMU_MIN_INTERVAL_NANOS) return
        val a = lastAccel ?: return
        val g = lastGyro ?: Vec3.ZERO
        lastImuEmitNanos = ts
        _imuFrames.tryEmit(SensorFrame.Imu(ts, a, g, lastMag))
        lastMag = null
    }

    private fun maybeEmitEnv(ts: Long) {
        if (ts - lastEnvEmitNanos < ENV_MIN_INTERVAL_NANOS) return
        if (lastPressureHpa == null && lastLux == null) return
        lastEnvEmitNanos = ts
        _envFrames.tryEmit(SensorFrame.Environment(ts, lastPressureHpa, lastLux))
    }

    override fun start() {
        synchronized(lock) {
            if (isStarted) return
            val sm = context.getSystemService(SensorManager::class.java)
            if (sm == null) {
                _health.value = SensorHealth.Unavailable
                _magHealth.value = SensorHealth.Unavailable
                return
            }

            val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            val baro = sm.getDefaultSensor(Sensor.TYPE_PRESSURE)
            val light = sm.getDefaultSensor(Sensor.TYPE_LIGHT)

            if (accel == null && gyro == null && mag == null && baro == null && light == null) {
                _health.value = SensorHealth.Unavailable
                _magHealth.value = SensorHealth.Unavailable
                return
            }

            val thread = HandlerThread("rs-imu-sensors", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
            val handler = Handler(thread.looper)
            handlerThread = thread

            accel?.let { sm.registerListener(listener, it, IMU_SAMPLING_US, handler) }
            gyro?.let { sm.registerListener(listener, it, IMU_SAMPLING_US, handler) }
            mag?.let { sm.registerListener(listener, it, MAG_SAMPLING_US, handler) }
            baro?.let { sm.registerListener(listener, it, BARO_SAMPLING_US, handler) }
            light?.let { sm.registerListener(listener, it, LIGHT_SAMPLING_US, handler) }

            isStarted = true
            _health.value = when {
                accel != null && gyro != null -> SensorHealth.Active
                accel != null || baro != null -> SensorHealth.Degraded("Partial IMU")
                else -> SensorHealth.Unavailable
            }
            _magHealth.value = if (mag != null) SensorHealth.Starting else SensorHealth.Unavailable
        }
    }

    override fun stop() {
        synchronized(lock) {
            if (!isStarted) return
            isStarted = false
            val sm = context.getSystemService(SensorManager::class.java)
            runCatching { sm?.unregisterListener(listener) }
            handlerThread?.quitSafely()
            handlerThread = null
            if (_health.value is SensorHealth.Active) _health.value = SensorHealth.Idle
            if (_magHealth.value is SensorHealth.Active || _magHealth.value is SensorHealth.Starting) {
                _magHealth.value = SensorHealth.Idle
            }
        }
    }

    companion object {
        private const val IMU_SAMPLING_US = 20_000        // 50 Hz
        private const val MAG_SAMPLING_US = 50_000        // 20 Hz
        private const val BARO_SAMPLING_US = 200_000      // 5 Hz
        private const val LIGHT_SAMPLING_US = 500_000     // 2 Hz
        private const val IMU_MIN_INTERVAL_NANOS = 18_000_000L
        private const val ENV_MIN_INTERVAL_NANOS = 450_000_000L
    }
}
