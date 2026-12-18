package com.roomsense.sensor.rf

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.Vec3
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.sqrt

/**
 * Streams accelerometer, gyroscope, hardware rotation vector (~50 Hz), calibrated 3-axis
 * magnetometer (~20 Hz), barometer (~5 Hz), and ambient light (~2 Hz) on a dedicated background
 * [HandlerThread] so high-rate inertial callbacks never contend with the Android main thread or
 * Filament JNI submission.
 */
@Singleton
class InertialEnvironmentScanner @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: MonotonicClock,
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

    private val latestOrientationRef = AtomicReference<Quat?>(null)
    @Volatile
    private var displayRotationDegrees: Int = 0

    fun setDisplayRotationDegrees(deg: Int) {
        displayRotationDegrees = ((deg % 360) + 360) % 360
    }

    /** Latest gravity-aligned Y-up camera orientation quaternion from hardware sensor fusion. */
    fun latestWorldOrientation(): Quat? = latestOrientationRef.get()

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
    private val rotMatrixEnu = FloatArray(9)
    private val rotMatrixRemapped = FloatArray(9)

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            // Normalize onto MonotonicClock (elapsedRealtimeNanos) so IMU/PDR timestamps match
            // BLE ScanResult.timestampNanos and WifiRfScanner across all Android vendors.
            val ts = clock.elapsedNanos()
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    lastAccel = Vec3(event.values[0], event.values[1], event.values[2])
                    maybeEmitImu(ts)
                }
                Sensor.TYPE_GYROSCOPE -> {
                    lastGyro = Vec3(event.values[0], event.values[1], event.values[2])
                    maybeEmitImu(ts)
                }
                Sensor.TYPE_ROTATION_VECTOR,
                Sensor.TYPE_GAME_ROTATION_VECTOR,
                -> {
                    updateOrientationFromRotationVector(event.values)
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

    private fun updateOrientationFromRotationVector(values: FloatArray) {
        SensorManager.getRotationMatrixFromVector(rotMatrixEnu, values)
        val ok = when (displayRotationDegrees) {
            90 -> SensorManager.remapCoordinateSystem(
                rotMatrixEnu, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, rotMatrixRemapped,
            )
            180 -> SensorManager.remapCoordinateSystem(
                rotMatrixEnu, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, rotMatrixRemapped,
            )
            270 -> SensorManager.remapCoordinateSystem(
                rotMatrixEnu, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, rotMatrixRemapped,
            )
            else -> {
                System.arraycopy(rotMatrixEnu, 0, rotMatrixRemapped, 0, 9)
                true
            }
        }
        val r = if (ok) rotMatrixRemapped else rotMatrixEnu
        // Convert ENU (+X East, +Y North, +Z Up) to Y-up right-handed (+X East, +Y Up, -Z North).
        val m00 = r[0]; val m01 = r[1]; val m02 = r[2]
        val m10 = r[6]; val m11 = r[7]; val m12 = r[8]
        val m20 = -r[3]; val m21 = -r[4]; val m22 = -r[5]
        latestOrientationRef.set(matrix3x3ToQuat(m00, m01, m02, m10, m11, m12, m20, m21, m22))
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
            val rotVec = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
                ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            val mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            val baro = sm.getDefaultSensor(Sensor.TYPE_PRESSURE)
            val light = sm.getDefaultSensor(Sensor.TYPE_LIGHT)

            if (accel == null && gyro == null && rotVec == null && mag == null && baro == null && light == null) {
                _health.value = SensorHealth.Unavailable
                _magHealth.value = SensorHealth.Unavailable
                return
            }

            val thread = HandlerThread("rs-imu-sensors", Process.THREAD_PRIORITY_MORE_FAVORABLE).apply { start() }
            val handler = Handler(thread.looper)
            handlerThread = thread

            accel?.let { sm.registerListener(listener, it, IMU_SAMPLING_US, handler) }
            gyro?.let { sm.registerListener(listener, it, IMU_SAMPLING_US, handler) }
            rotVec?.let { sm.registerListener(listener, it, IMU_SAMPLING_US, handler) }
            mag?.let { sm.registerListener(listener, it, MAG_SAMPLING_US, handler) }
            baro?.let { sm.registerListener(listener, it, BARO_SAMPLING_US, handler) }
            light?.let { sm.registerListener(listener, it, LIGHT_SAMPLING_US, handler) }

            isStarted = true
            _health.value = when {
                (accel != null && gyro != null) || rotVec != null -> SensorHealth.Active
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

        internal fun matrix3x3ToQuat(
            m00: Float, m01: Float, m02: Float,
            m10: Float, m11: Float, m12: Float,
            m20: Float, m21: Float, m22: Float,
        ): Quat {
            val trace = m00 + m11 + m22
            return when {
                trace > 0f -> {
                    val s = sqrt(trace + 1f) * 2f
                    Quat(
                        x = (m21 - m12) / s,
                        y = (m02 - m20) / s,
                        z = (m10 - m01) / s,
                        w = 0.25f * s,
                    ).normalized()
                }
                m00 > m11 && m00 > m22 -> {
                    val s = sqrt(1f + m00 - m11 - m22) * 2f
                    Quat(
                        x = 0.25f * s,
                        y = (m01 + m10) / s,
                        z = (m02 + m20) / s,
                        w = (m21 - m12) / s,
                    ).normalized()
                }
                m11 > m22 -> {
                    val s = sqrt(1f + m11 - m00 - m22) * 2f
                    Quat(
                        x = (m01 + m10) / s,
                        y = 0.25f * s,
                        z = (m12 + m21) / s,
                        w = (m02 - m20) / s,
                    ).normalized()
                }
                else -> {
                    val s = sqrt(1f + m22 - m00 - m11) * 2f
                    Quat(
                        x = (m02 + m20) / s,
                        y = (m12 + m21) / s,
                        z = 0.25f * s,
                        w = (m10 - m01) / s,
                    ).normalized()
                }
            }
        }
    }
}
