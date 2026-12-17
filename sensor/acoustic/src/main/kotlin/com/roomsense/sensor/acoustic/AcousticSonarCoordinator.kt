package com.roomsense.sensor.acoustic

import android.content.Context
import com.roomsense.core.common.AudioDspExecutor
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.sensors.HardwareCapabilityChecker
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.sensors.SensorModality
import com.roomsense.core.sensors.SensorModule
import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.VoxelKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos

/**
 * Coordinates the Phase 4 full-duplex FMCW acoustic sonar pipeline on the dedicated real-time
 * `@AudioDspExecutor` (`THREAD_PRIORITY_URGENT_AUDIO`).
 *
 * Design guarantees:
 * - **Silent by default (opt-in):** active near-ultrasound chirps only emit when the user enables
 *   sonar via [setEnabled], and automatically pause on [onHostPaused] or when headphones/headsets
 *   are routed.
 * - **Privacy-first:** raw PCM buffers live purely in transient scratch arrays and are discarded
 *   immediately after in-band `[f0, f1]` FFT pulse compression (all speech frequencies are zeroed).
 * - **Thread-isolated spatial writes:** emits immutable [AcousticSpatialWrite] packets via
 *   [spatialWrites]; never touches `SparseVoxelGrid` directly.
 * - **Phase 5 & 6 ready:** streams `SensorFrame.AcousticEchoProfile` on [frames] for NLOS human
 *   presence correlation and offline session recording.
 */
@Singleton
class AcousticSonarCoordinator @Inject constructor(
    @ApplicationContext context: Context,
    private val capabilityChecker: HardwareCapabilityChecker,
    private val clock: MonotonicClock,
    @param:AudioDspExecutor private val audioExecutor: ExecutorService,
) : SensorModule {

    override val modality: SensorModality = SensorModality.ACOUSTIC_SONAR

    private val androidEngine = AndroidAudioDuplexEngine(context)
    private val oboeEngine = OboeAudioEngineBridge(context, androidEngine)
    private val activeEngine: AcousticAudioEngine =
        if (oboeEngine.isAvailable) oboeEngine else androidEngine

    private val lifecycleLock = Any()
    private val loopRunning = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private var workerFuture: Future<*>? = null
    private var hostResumed = false
    private var userEnabled = false

    // Timestamp-indexed pose ring buffer in grid-root frame (ARCORE_WORLD live).
    private val poseLock = Any()
    private val poseHistory = ArrayDeque<Pose3D>(POSE_HISTORY_CAPACITY)

    // Coalesced persistent 3D echo/disturbance markers keyed by coarse 0.25 m bin.
    private val markerLock = Any()
    private val markersByBin = LinkedHashMap<Long, AcousticEchoMarker>(32)

    private var config: AcousticConfig = AcousticConfig(
        sampleRateHz = chooseInitialSampleRate(capabilityChecker.capabilities.value.nativeAudioSampleRateHz),
    )

    private var pingsProcessed = 0L
    private var disturbanceEventsEmitted = 0
    private var lastPublishNanos = 0L
    private var lastDisturbanceWriteNanos = 0L
    private var lastVoxelWriteNanos = 0L

    private val _health = MutableStateFlow<SensorHealth>(SensorHealth.Idle)
    override val health: StateFlow<SensorHealth> = _health.asStateFlow()

    private val _state = MutableStateFlow(
        AcousticSonarState(
            config = config,
            oboeNativeAvailable = oboeEngine.isAvailable,
            telemetry = AcousticTelemetry(
                sampleRateHz = config.sampleRateHz,
                backend = activeEngine.backend,
                headphonesConnected = activeEngine.isHeadphoneOutputConnected(),
            ),
        ),
    )
    val state: StateFlow<AcousticSonarState> = _state.asStateFlow()

    private val _frames = MutableSharedFlow<SensorFrame.AcousticEchoProfile>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val frames: SharedFlow<SensorFrame.AcousticEchoProfile> = _frames.asSharedFlow()

    private val _spatialWrites = MutableSharedFlow<AcousticSpatialWrite>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val spatialWrites: SharedFlow<AcousticSpatialWrite> = _spatialWrites.asSharedFlow()

    init {
        activeEngine.setRouteChangeListener { headphones ->
            _state.update { cur ->
                cur.copy(telemetry = cur.telemetry.copy(headphonesConnected = headphones))
            }
            synchronized(lifecycleLock) {
                if (headphones && loopRunning.get()) {
                    stopStreamInternal(SensorHealth.Degraded("Headphones connected — sonar muted for safety"))
                } else if (!headphones && hostResumed && userEnabled && !loopRunning.get()) {
                    startStreamLocked()
                }
            }
        }
    }

    /** Enables or disables active sonar emission (persists across screen pause/resume). */
    fun setEnabled(enabled: Boolean) {
        synchronized(lifecycleLock) {
            userEnabled = enabled
            _state.update { it.copy(isEnabledByUser = enabled) }
            if (enabled && hostResumed) {
                startStreamLocked()
            } else {
                stopStreamInternal(SensorHealth.Idle)
            }
        }
    }

    override fun start() {
        setEnabled(true)
    }

    override fun stop() {
        setEnabled(false)
    }

    fun onHostResumed() {
        synchronized(lifecycleLock) {
            hostResumed = true
            val headphones = activeEngine.isHeadphoneOutputConnected()
            _state.update { it.copy(telemetry = it.telemetry.copy(headphonesConnected = headphones)) }
            if (userEnabled && !loopRunning.get()) {
                startStreamLocked()
            }
        }
    }

    fun onHostPaused() {
        synchronized(lifecycleLock) {
            hostResumed = false
            stopStreamInternal(SensorHealth.Idle)
        }
    }

    fun refreshPermissionsAndRestart() {
        synchronized(lifecycleLock) {
            if (hostResumed && userEnabled && !loopRunning.get()) {
                startStreamLocked()
            }
        }
    }

    fun updateConfig(transform: (AcousticConfig) -> AcousticConfig) {
        synchronized(lifecycleLock) {
            val next = transform(config).let { c ->
                c.copy(
                    txGain = c.txGain.coerceIn(0.10f, 0.80f),
                    temperatureCelsius = c.temperatureCelsius.coerceIn(-10f, 50f),
                )
            }
            if (next == config) return
            config = next
            _state.update { it.copy(config = next) }
            if (hostResumed && userEnabled) {
                stopStreamInternal(SensorHealth.Starting)
                startStreamLocked()
            }
        }
    }

    fun reset() {
        synchronized(markerLock) { markersByBin.clear() }
        synchronized(lifecycleLock) {
            pingsProcessed = 0L
            disturbanceEventsEmitted = 0
            lastDisturbanceWriteNanos = 0L
            lastVoxelWriteNanos = 0L
        }
        _state.update { cur ->
            cur.copy(
                rangeBinsMeters = emptyList(),
                envelopeNormalized = emptyList(),
                disturbanceCurve = emptyList(),
                latestPeaks = emptyList(),
                markers = emptyList(),
                hasLiveData = false,
                telemetry = cur.telemetry.copy(
                    pingsProcessed = 0L,
                    dopplerVariance = 0f,
                    peakDisturbanceRangeMeters = null,
                    strongestRangeMeters = null,
                    strongestSnrDb = 0f,
                    disturbanceEventsEmitted = 0,
                ),
            )
        }
    }

    /** Records a recent 6-DoF grid-root pose (ARCore SLAM or PDR fallback) for echo tagging. */
    fun onPose(poseGrid: Pose3D) {
        if (poseGrid.trackingQuality != TrackingQuality.TRACKING &&
            poseGrid.trackingQuality != TrackingQuality.PDR_FALLBACK
        ) return
        synchronized(poseLock) {
            if (poseHistory.size >= POSE_HISTORY_CAPACITY) poseHistory.removeFirst()
            poseHistory.addLast(poseGrid)
        }
    }

    /**
     * Feeds a recorded [SensorFrame.AcousticEchoProfile] into the live A-scan plot, telemetry,
     * and 3D marker cache during Phase 6 offline `.rslg` replay without opening audio hardware.
     */
    fun injectReplayProfile(frame: SensorFrame.AcousticEchoProfile) {
        val bins = frame.rangeBinsMeters
        val env = frame.correlationEnvelope
        val n = minOf(bins.size, env.size)
        if (n < 3) return

        var maxVal = 1e-6f
        for (i in 0 until n) if (env[i] > maxVal) maxVal = env[i]
        val norm = FloatArray(n) { i -> (env[i] / maxVal).coerceIn(0f, 1f) }

        val peaks = ArrayList<AcousticEchoPeak>(3)
        for (i in 1 until n - 1) {
            val v = norm[i]
            if (v >= 0.36f && v >= norm[i - 1] && v > norm[i + 1] && bins[i] >= 0.35f) {
                peaks.add(
                    AcousticEchoPeak(
                        rangeMeters = bins[i],
                        relativeAmplitude = v,
                        snrDb = 10f + v * 20f,
                        relativeLagSamples = i.toFloat(),
                        alignedPhaseRad = 0f,
                        azimuthRad = null,
                    ),
                )
            }
        }
        peaks.sortByDescending { it.relativeAmplitude }
        val topPeaks = if (peaks.size > 2) peaks.subList(0, 2) else peaks

        val pose = interpolatePoseAndVelocity(frame.timestampNanos)?.pose
            ?: synchronized(poseLock) { poseHistory.lastOrNull() }
        val now = frame.timestampNanos
        synchronized(lifecycleLock) { pingsProcessed++ }
        val totalPings = synchronized(lifecycleLock) { pingsProcessed }

        var bumpedDisturbance = false
        if (pose != null) {
            synchronized(markerLock) {
                for (pk in topPeaks) {
                    val pt = AcousticGeometry.echoPoint(pose, pk.rangeMeters, azimuthRad = null)
                    val binKey = VoxelKey.fromWorld(pt, MARKER_BIN_METERS).packed
                    markersByBin[binKey] = AcousticEchoMarker(
                        id = "rep_echo_$binKey",
                        position = pt,
                        originGrid = pose.position,
                        strength = pk.relativeAmplitude,
                        variance = 0f,
                        rangeMeters = pk.rangeMeters,
                        snrDb = pk.snrDb,
                        azimuthDegrees = null,
                        isDisturbance = false,
                        lastSeenNanos = now,
                    )
                }
                val strongestRange = topPeaks.firstOrNull()?.rangeMeters
                if (strongestRange != null && frame.dopplerVariance >= DISTURBANCE_THRESHOLD) {
                    val pt = AcousticGeometry.echoPoint(pose, strongestRange, azimuthRad = null)
                    val binKey = VoxelKey.fromWorld(pt, MARKER_BIN_METERS).packed xor DISTURBANCE_KEY_SALT
                    markersByBin[binKey] = AcousticEchoMarker(
                        id = "rep_dist_$binKey",
                        position = pt,
                        originGrid = pose.position,
                        strength = 0.78f,
                        variance = frame.dopplerVariance,
                        rangeMeters = strongestRange,
                        snrDb = topPeaks.first().snrDb,
                        azimuthDegrees = null,
                        isDisturbance = true,
                        lastSeenNanos = now,
                    )
                    bumpedDisturbance = true
                }
                while (markersByBin.size > MAX_MARKERS) {
                    val oldest = markersByBin.entries.minByOrNull { it.value.lastSeenNanos }?.key ?: break
                    markersByBin.remove(oldest)
                }
            }
            pruneExpiredMarkers(now)
        }
        val distCount = synchronized(lifecycleLock) {
            if (bumpedDisturbance) disturbanceEventsEmitted++
            disturbanceEventsEmitted
        }

        val markerList = synchronized(markerLock) {
            markersByBin.values.sortedByDescending { if (it.isDisturbance) 10f + it.variance else it.strength }
        }
        val strongest = topPeaks.firstOrNull()
        val distCurve = List(n) { i ->
            if (strongest != null && abs(bins[i] - strongest.rangeMeters) < 0.25f) {
                frame.dopplerVariance.coerceIn(0f, 1.2f)
            } else {
                0f
            }
        }
        _state.update { cur ->
            cur.copy(
                health = SensorHealth.Active,
                rangeBinsMeters = bins.take(n),
                envelopeNormalized = norm.toList(),
                disturbanceCurve = distCurve,
                latestPeaks = topPeaks,
                markers = markerList,
                hasLiveData = true,
                telemetry = cur.telemetry.copy(
                    pingsProcessed = totalPings,
                    sampleRateHz = frame.sampleRateHz,
                    dopplerVariance = frame.dopplerVariance,
                    peakDisturbanceRangeMeters = if (frame.dopplerVariance >= DISTURBANCE_THRESHOLD) strongest?.rangeMeters else null,
                    strongestRangeMeters = strongest?.rangeMeters,
                    strongestSnrDb = strongest?.snrDb ?: 0f,
                    disturbanceEventsEmitted = distCount,
                ),
            )
        }
    }

    /** Releases route callback and stops active streams on process shutdown. */
    fun shutdown() {
        activeEngine.setRouteChangeListener(null)
        onHostPaused()
    }

    private fun startStreamLocked() {
        val caps = capabilityChecker.capabilities.value
        if (!caps.hasMicrophone) {
            setHealth(SensorHealth.Unavailable, emitting = false)
            return
        }
        if (loopRunning.getAndSet(true)) return

        val gen = sessionGeneration.incrementAndGet()
        val currentCfg = config
        setHealth(SensorHealth.Starting, emitting = false)

        // Audio capture & FFT pulse compression run exclusively on @AudioDspExecutor.
        workerFuture = audioExecutor.submit {
            runCaptureAndDspLoop(gen, currentCfg, caps.hasDualMicrophones, caps.supportsUnprocessedAudio)
        }
    }

    private fun stopStreamInternal(nextHealth: SensorHealth) {
        sessionGeneration.incrementAndGet()
        loopRunning.set(false)
        activeEngine.stop()
        val future = synchronized(lifecycleLock) {
            val f = workerFuture
            workerFuture = null
            f
        }
        runCatching { future?.cancel(true) }
        setHealth(nextHealth, emitting = false)
    }

    private fun runCaptureAndDspLoop(
        gen: Long,
        requestedConfig: AcousticConfig,
        hasDualMic: Boolean,
        supportsUnprocessed: Boolean,
    ) {
        if (sessionGeneration.get() != gen) return
        val initialTemplate = FmcwChirpGenerator.generate(requestedConfig)
        val wantStereo = requestedConfig.useDualMicAzimuth && hasDualMic

        val openResult = activeEngine.start(
            txFramePcm16 = initialTemplate.txFramePcm16,
            sampleRateHz = initialTemplate.sampleRateHz,
            wantStereoInput = wantStereo,
            preferUnprocessed = supportsUnprocessed,
        )
        val info = openResult.getOrElse { err ->
            if (sessionGeneration.get() == gen) {
                loopRunning.set(false)
                val healthState = when {
                    err is SecurityException -> SensorHealth.Idle
                    err.message?.contains("Headphones", ignoreCase = true) == true ->
                        SensorHealth.Degraded(err.message!!)
                    else -> SensorHealth.Error(err.message ?: "Failed to start acoustic engine")
                }
                setHealth(healthState, emitting = false)
            }
            return
        }

        // If the hardware negotiated a different native sample rate (e.g. Oboe forcing 44.1 kHz),
        // regenerate the TX chirp at that exact rate and reopen once so TX and matched filter align.
        var activeInfo = info
        var effectiveConfig = requestedConfig.copy(
            sampleRateHz = activeInfo.sampleRateHz,
            useDualMicAzimuth = requestedConfig.useDualMicAzimuth && activeInfo.inputChannelCount >= 2,
        )
        var template = initialTemplate
        if (activeInfo.sampleRateHz != initialTemplate.sampleRateHz) {
            template = FmcwChirpGenerator.generate(effectiveConfig)
            activeEngine.stop()
            val retry = activeEngine.start(
                txFramePcm16 = template.txFramePcm16,
                sampleRateHz = template.sampleRateHz,
                wantStereoInput = wantStereo,
                preferUnprocessed = supportsUnprocessed,
            )
            activeInfo = retry.getOrElse { err ->
                if (sessionGeneration.get() == gen) {
                    loopRunning.set(false)
                    setHealth(SensorHealth.Error(err.message ?: "Failed to reopen at negotiated rate"), emitting = false)
                }
                return
            }
            effectiveConfig = effectiveConfig.copy(
                sampleRateHz = activeInfo.sampleRateHz,
                useDualMicAzimuth = requestedConfig.useDualMicAzimuth && activeInfo.inputChannelCount >= 2,
            )
        }
        val compressor = FmcwPulseCompressor(effectiveConfig, template)
        val doppler = MicroDopplerTracker(binCount = effectiveConfig.profileBinCount)

        val channels = activeInfo.inputChannelCount.coerceIn(1, 2)
        val frameSamples = compressor.frameSamples
        val pcmScratch = ShortArray(frameSamples * channels)
        val leftFloat = FloatArray(frameSamples)
        val rightFloat = if (channels >= 2) FloatArray(frameSamples) else null

        if (activeInfo.mediaVolumeMuted) {
            setHealth(SensorHealth.Degraded("Media volume muted — raise volume for sonar"), emitting = true)
        } else {
            setHealth(SensorHealth.Active, emitting = true)
        }

        try {
            while (loopRunning.get() && sessionGeneration.get() == gen && !Thread.currentThread().isInterrupted) {
                val framesRead = activeEngine.readFrames(pcmScratch, frameSamples, channels)
                if (!loopRunning.get() || sessionGeneration.get() != gen) break
                if (framesRead < 0) {
                    setHealth(SensorHealth.Error("Audio capture interrupted ($framesRead)"), emitting = false)
                    break
                }
                if (framesRead == 0) continue
                val chunkEndNanos = clock.elapsedNanos()

                // Convert PCM-16 into normalized float scratch (raw PCM is never retained).
                val invScale = 1f / 32768f
                if (channels == 1) {
                    for (i in 0 until framesRead) {
                        leftFloat[i] = pcmScratch[i] * invScale
                    }
                } else {
                    val rBuf = rightFloat!!
                    var s = 0
                    for (i in 0 until framesRead) {
                        leftFloat[i] = pcmScratch[s] * invScale
                        rBuf[i] = pcmScratch[s + 1] * invScale
                        s += 2
                    }
                }

                val compressed = compressor.processChunk(
                    leftChunk = leftFloat,
                    rightChunk = rightFloat,
                    chunkEndTimestampNanos = chunkEndNanos,
                    chunkLength = framesRead,
                ) ?: continue

                pingsProcessed++
                val muted = activeEngine.isMediaVolumeMuted()
                val directLocked = compressed.directSnrDb >= effectiveConfig.minDirectSnrDb

                val poseAndVel = interpolatePoseAndVelocity(compressed.timestampNanos)
                val dopplerRes = if (directLocked) {
                    doppler.update(
                        frame = compressed,
                        linearSpeedMps = poseAndVel?.linearSpeedMps ?: 0f,
                        angularSpeedRadPerSec = poseAndVel?.angularSpeedRadPerSec ?: 0f,
                    )
                } else {
                    MicroDopplerResult(0f, null, FloatArray(compressed.rangeBinsMeters.size), false)
                }

                val currentHealth = when {
                    muted -> SensorHealth.Degraded("Media volume muted — raise volume for sonar")
                    !directLocked -> SensorHealth.Degraded(
                        String.format(Locale.US, "Low direct chirp (%.0f dB) — raise volume", compressed.directSnrDb),
                    )
                    else -> SensorHealth.Active
                }

                if (directLocked) {
                    _frames.tryEmit(
                        SensorFrame.AcousticEchoProfile(
                            timestampNanos = compressed.timestampNanos,
                            sampleRateHz = compressed.sampleRateHz,
                            rangeBinsMeters = compressed.rangeBinsMeters,
                            correlationEnvelope = compressed.normalizedEnvelope,
                            dopplerVariance = dopplerRes.dopplerVariance,
                        ),
                    )

                    if (poseAndVel != null) {
                        updateMarkersAndEmitWrites(
                            pose = poseAndVel.pose,
                            frame = compressed,
                            doppler = dopplerRes,
                        )
                    }
                }

                pruneExpiredMarkers(chunkEndNanos)

                if (chunkEndNanos - lastPublishNanos >= PUBLISH_INTERVAL_NANOS) {
                    lastPublishNanos = chunkEndNanos
                    publishState(
                        health = currentHealth,
                        info = activeInfo.copy(mediaVolumeMuted = muted),
                        effectiveConfig = effectiveConfig,
                        frame = compressed,
                        doppler = dopplerRes,
                    )
                }
            }
        } finally {
            if (sessionGeneration.get() == gen) {
                activeEngine.stop()
                val wasRunning = loopRunning.getAndSet(false)
                if (wasRunning && _health.value !is SensorHealth.Error && _health.value !is SensorHealth.Degraded) {
                    setHealth(SensorHealth.Idle, emitting = false)
                } else if (wasRunning) {
                    _state.update { it.copy(isEmitting = false) }
                }
            }
        }
    }

    private fun updateMarkersAndEmitWrites(
        pose: Pose3D,
        frame: CompressedEchoFrame,
        doppler: MicroDopplerResult,
    ) {
        val now = frame.timestampNanos
        val canWriteVoxels = now - lastVoxelWriteNanos >= VOXEL_WRITE_INTERVAL_NANOS
        var wroteAnyVoxel = false

        val topForWorld = frame.peaks.take(3)
        synchronized(markerLock) {
            for (peak in topForWorld) {
                val pt = AcousticGeometry.echoPoint(pose, peak.rangeMeters, peak.azimuthRad)
                val binKey = VoxelKey.fromWorld(pt, MARKER_BIN_METERS).packed
                val strength = ((peak.snrDb - 10f) / 22f).coerceIn(0.15f, 1f)
                val prev = markersByBin[binKey]
                val blendedPos = if (prev != null && !prev.isDisturbance) {
                    prev.position.lerp(pt, 0.35f)
                } else {
                    pt
                }
                val blendedStrength = if (prev != null) prev.strength * 0.6f + strength * 0.4f else strength
                markersByBin[binKey] = AcousticEchoMarker(
                    id = "echo_$binKey",
                    position = blendedPos,
                    originGrid = pose.position,
                    strength = blendedStrength,
                    variance = prev?.variance ?: 0f,
                    rangeMeters = peak.rangeMeters,
                    snrDb = peak.snrDb,
                    azimuthDegrees = peak.azimuthRad?.let { (it * 180.0 / PI).toFloat() },
                    isDisturbance = false,
                    lastSeenNanos = now,
                )

                // Only fuse confident primary echoes into SparseVoxelGrid to avoid cluttering with multipath.
                if (canWriteVoxels && peak.snrDb >= MIN_VOXEL_FUSION_SNR_DB) {
                    val weight = ((peak.snrDb - MIN_VOXEL_FUSION_SNR_DB) / 16f).coerceIn(0.22f, 0.52f)
                    _spatialWrites.tryEmit(
                        AcousticSpatialWrite.EchoArcHit(
                            originGrid = pose.position,
                            forwardGrid = pose.forward(),
                            rightGrid = pose.right(),
                            upGrid = pose.up(),
                            rangeMeters = peak.rangeMeters,
                            snrDb = peak.snrDb,
                            weight = weight,
                            azimuthRad = peak.azimuthRad,
                            timestampNanos = now,
                        ),
                    )
                    wroteAnyVoxel = true
                }
            }

            val distRange = doppler.peakRangeMeters
            if (distRange != null &&
                doppler.dopplerVariance >= DISTURBANCE_THRESHOLD &&
                now - lastDisturbanceWriteNanos >= DISTURBANCE_WRITE_INTERVAL_NANOS
            ) {
                lastDisturbanceWriteNanos = now
                disturbanceEventsEmitted++
                val distPt = AcousticGeometry.echoPoint(pose, distRange, azimuthRad = null)
                val binKey = VoxelKey.fromWorld(distPt, MARKER_BIN_METERS).packed xor DISTURBANCE_KEY_SALT
                markersByBin[binKey] = AcousticEchoMarker(
                    id = "dist_$binKey",
                    position = distPt,
                    originGrid = pose.position,
                    strength = 0.75f,
                    variance = doppler.dopplerVariance,
                    rangeMeters = distRange,
                    snrDb = frame.peaks.firstOrNull { abs(it.rangeMeters - distRange) < 0.25f }?.snrDb ?: 14f,
                    azimuthDegrees = null,
                    isDisturbance = true,
                    lastSeenNanos = now,
                )
                _spatialWrites.tryEmit(
                    AcousticSpatialWrite.DisturbanceSpike(
                        positionGrid = distPt,
                        variance = doppler.dopplerVariance.coerceIn(0f, 1.5f),
                        timestampNanos = now,
                    ),
                )
            }

            while (markersByBin.size > MAX_MARKERS) {
                val oldestKey = markersByBin.entries.minByOrNull { it.value.lastSeenNanos }?.key ?: break
                markersByBin.remove(oldestKey)
            }
        }
        if (wroteAnyVoxel) lastVoxelWriteNanos = now
    }

    private fun pruneExpiredMarkers(nowNanos: Long) {
        synchronized(markerLock) {
            val it = markersByBin.entries.iterator()
            while (it.hasNext()) {
                if (nowNanos - it.next().value.lastSeenNanos > MARKER_EXPIRY_NANOS) {
                    it.remove()
                }
            }
        }
    }

    private fun publishState(
        health: SensorHealth,
        info: AudioStreamInfo,
        effectiveConfig: AcousticConfig,
        frame: CompressedEchoFrame,
        doppler: MicroDopplerResult,
    ) {
        _health.value = health
        val markerList = synchronized(markerLock) {
            markersByBin.values.sortedByDescending { if (it.isDisturbance) 10f + it.variance else it.strength }
        }
        val strongest = frame.peaks.firstOrNull()
        val bins = frame.rangeBinsMeters.toList()
        val env = frame.normalizedEnvelope.toList()
        val distCurve = doppler.binDisturbance.map { it.coerceIn(0f, 1.2f) }

        _state.update { cur ->
            cur.copy(
                health = health,
                isEnabledByUser = userEnabled,
                isEmitting = loopRunning.get(),
                config = effectiveConfig,
                telemetry = AcousticTelemetry(
                    pingsProcessed = pingsProcessed,
                    sampleRateHz = info.sampleRateHz,
                    actualAudioSourceLabel = info.audioSourceLabel,
                    dualMicActive = frame.usedDualMic,
                    directSnrDb = frame.directSnrDb,
                    lastProcessingMs = frame.processingTimeMs,
                    dopplerVariance = doppler.dopplerVariance,
                    peakDisturbanceRangeMeters = doppler.peakRangeMeters,
                    isMotionAttenuated = doppler.isMotionAttenuated,
                    strongestRangeMeters = strongest?.rangeMeters,
                    strongestSnrDb = strongest?.snrDb ?: 0f,
                    disturbanceEventsEmitted = disturbanceEventsEmitted,
                    headphonesConnected = info.headphonesConnected,
                    mediaVolumeMuted = info.mediaVolumeMuted,
                    backend = info.backend,
                ),
                rangeBinsMeters = bins,
                envelopeNormalized = env,
                disturbanceCurve = distCurve,
                latestPeaks = frame.peaks,
                markers = markerList,
                oboeNativeAvailable = oboeEngine.isAvailable,
                hasLiveData = true,
            )
        }
    }

    private fun setHealth(health: SensorHealth, emitting: Boolean) {
        _health.value = health
        _state.update { cur ->
            cur.copy(
                health = health,
                isEmitting = emitting,
                telemetry = cur.telemetry.copy(
                    headphonesConnected = activeEngine.isHeadphoneOutputConnected(),
                    mediaVolumeMuted = activeEngine.isMediaVolumeMuted(),
                ),
            )
        }
    }

    private data class PoseWithVelocity(
        val pose: Pose3D,
        val linearSpeedMps: Float,
        val angularSpeedRadPerSec: Float,
    )

    private fun interpolatePoseAndVelocity(timestampNanos: Long): PoseWithVelocity? {
        synchronized(poseLock) {
            if (poseHistory.isEmpty()) return null
            val latest = poseHistory.last()
            if (abs(timestampNanos - latest.timestampNanos) > MAX_POSE_STALENESS_NANOS) return null

            var linSpeed = 0f
            var angSpeed = 0f
            if (poseHistory.size >= 2) {
                val prev = poseHistory[poseHistory.size - 2]
                val dtSec = ((latest.timestampNanos - prev.timestampNanos) / 1_000_000_000.0).toFloat()
                if (dtSec > 0.005f) {
                    linSpeed = latest.position.distanceTo(prev.position) / dtSec
                    val a = prev.rotation.normalized()
                    val b = latest.rotation.normalized()
                    val dot = abs(a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w).coerceIn(0f, 1f)
                    val angleRad = 2f * acos(dot)
                    angSpeed = angleRad / dtSec
                }
            }

            if (timestampNanos >= latest.timestampNanos) {
                return PoseWithVelocity(latest, linSpeed, angSpeed)
            }
            val oldest = poseHistory.first()
            if (timestampNanos <= oldest.timestampNanos) {
                return PoseWithVelocity(oldest, linSpeed, angSpeed)
            }

            var before = oldest
            var after = latest
            for (p in poseHistory) {
                if (p.timestampNanos <= timestampNanos) before = p
                if (p.timestampNanos >= timestampNanos) {
                    after = p
                    break
                }
            }
            val span = (after.timestampNanos - before.timestampNanos).coerceAtLeast(1L)
            val t = ((timestampNanos - before.timestampNanos).toDouble() / span).toFloat().coerceIn(0f, 1f)
            val interp = Pose3D(
                position = before.position.lerp(after.position, t),
                rotation = before.rotation.slerp(after.rotation, t),
                timestampNanos = timestampNanos,
                frameId = after.frameId,
                trackingQuality = after.trackingQuality,
            )
            return PoseWithVelocity(interp, linSpeed, angSpeed)
        }
    }

    private fun chooseInitialSampleRate(nativeRate: Int): Int = when {
        nativeRate == 48_000 || nativeRate == 96_000 -> nativeRate
        nativeRate == 44_100 -> 44_100
        else -> 48_000
    }

    companion object {
        private const val POSE_HISTORY_CAPACITY = 64
        private const val MAX_POSE_STALENESS_NANOS = 1_500_000_000L
        private const val PUBLISH_INTERVAL_NANOS = 125_000_000L // ~8 Hz UI A-scan refresh
        private const val VOXEL_WRITE_INTERVAL_NANOS = 250_000_000L // 4 Hz voxel arc integration
        private const val DISTURBANCE_WRITE_INTERVAL_NANOS = 400_000_000L
        private const val MARKER_EXPIRY_NANOS = 12_000_000_000L
        private const val MARKER_BIN_METERS = 0.25f
        private const val MAX_MARKERS = 24
        private const val MIN_VOXEL_FUSION_SNR_DB = 15f
        private const val DISTURBANCE_THRESHOLD = 0.65f
        private const val DISTURBANCE_KEY_SALT = 0x5A5A5A5AL
    }
}
