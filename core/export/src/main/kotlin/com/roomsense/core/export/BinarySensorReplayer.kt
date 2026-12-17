package com.roomsense.core.export

import com.roomsense.core.common.IoReplayDispatcher
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorReplayer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Timestamp-paced offline [SensorReplayer] streaming `.rslg` recordings on `@IoReplayDispatcher`.
 *
 * Features:
 * - Preserves exact relative inter-frame `dt` while rebasing timestamps onto the current boot's
 *   `CLOCK_BOOTTIME` timeline so Kalman filters, PDR integration, and tracker coast windows stay
 *   deterministic across device reboots.
 * - Live playback controls: pause/resume, variable speed (`0.5×`, `1×`, `2×`, `4×`), and looping.
 * - Deterministic seek via [openSessionDetailed] (`fastForwardToFraction`): emits all frames from
 *   index `0` up to the target offset with zero wall-clock delay (`isFastForward = true`) so the
 *   incremental `SparseVoxelGrid` reaches the exact state at the scrub point before resuming pace.
 */
@Singleton
class BinarySensorReplayer @Inject constructor(
    private val clock: MonotonicClock,
    @param:IoReplayDispatcher private val ioDispatcher: CoroutineDispatcher,
) : SensorReplayer {

    private val activeRunId = AtomicLong(0L)
    @Volatile
    private var paused: Boolean = false
    @Volatile
    private var speed: Float = 1f
    @Volatile
    private var looping: Boolean = false

    private val _state = MutableStateFlow(ReplayPlaybackState())
    val state: StateFlow<ReplayPlaybackState> = _state.asStateFlow()

    val isReplayingNow: Boolean get() = _state.value.isReplaying

    fun setPaused(isPaused: Boolean) {
        paused = isPaused
        _state.value = _state.value.copy(isPaused = isPaused)
    }

    fun togglePaused() {
        setPaused(!paused)
    }

    fun setSpeed(multiplier: Float) {
        val clamped = multiplier.coerceIn(0.25f, 8f)
        speed = clamped
        _state.value = _state.value.copy(speedMultiplier = clamped)
    }

    fun cycleSpeed(): Float {
        val next = when {
            speed < 0.75f -> 1f
            speed < 1.5f -> 2f
            speed < 3f -> 4f
            else -> 0.5f
        }
        setSpeed(next)
        return next
    }

    fun setLooping(enabled: Boolean) {
        looping = enabled
        _state.value = _state.value.copy(isLooping = enabled)
    }

    fun toggleLooping() {
        setLooping(!looping)
    }

    override fun openSession(sessionPath: String): Flow<SensorFrame> =
        openSessionDetailed(sessionPath).map { it.frame }

    fun openSessionDetailed(
        sessionPath: String,
        fastForwardToFraction: Float = 0f,
    ): Flow<ReplayPacket> = flow {
        val myRunId = activeRunId.incrementAndGet()
        fun isStillCurrent(): Boolean = activeRunId.get() == myRunId
        val file = File(sessionPath)
        val summary = SensorLogCodec.inspectFile(file).getOrThrow()
        paused = false

        val total = summary.frameCount
        if (total == 0) {
            if (isStillCurrent()) _state.value = ReplayPlaybackState(speedMultiplier = speed, isLooping = looping)
            return@flow
        }

        val targetIndex = ((total - 1) * fastForwardToFraction.coerceIn(0f, 1f)).toInt()
        val durationMs = summary.durationMillis
        val firstOrigTs = summary.firstTimestampNanos

        var firstPass = true
        try {
            while (currentCoroutineContext().isActive && isStillCurrent()) {
                val rebaseStartNs = clock.elapsedNanos()
                val passTargetIndex = if (firstPass) targetIndex else 0
                firstPass = false

                if (isStillCurrent()) {
                    _state.value = ReplayPlaybackState(
                        isReplaying = true,
                        isPaused = paused,
                        sessionName = summary.header.sessionName,
                        filePath = file.absolutePath,
                        speedMultiplier = speed,
                        currentFrameIndex = 0,
                        totalFrames = total,
                        elapsedMillis = 0L,
                        durationMillis = durationMs,
                        isLooping = looping,
                    )
                }

                var prevOrigTs = firstOrigTs
                var lastUiMs = 0L

                FileInputStream(file).use { fis ->
                    BufferedInputStream(fis, 64 * 1024).use { bis ->
                        SensorLogReader(bis).use { reader ->
                            var idx = 0
                            while (currentCoroutineContext().isActive && isStillCurrent()) {
                                val raw = reader.readNextFrame() ?: break
                                val isFastFwd = idx < passTargetIndex

                                if (!isFastFwd && idx > 0) {
                                    while (paused && currentCoroutineContext().isActive && isStillCurrent()) {
                                        delay(40L)
                                    }
                                    if (!isStillCurrent()) break
                                    val deltaNs = (raw.timestampNanos - prevOrigTs).coerceAtLeast(0L)
                                    val waitMs = ((deltaNs / speed.toDouble()) / 1_000_000.0)
                                        .toLong()
                                        .coerceIn(0L, MAX_GAP_SLEEP_MS)
                                    if (waitMs > 0L) delay(waitMs)
                                    if (!isStillCurrent()) break
                                }

                                prevOrigTs = raw.timestampNanos
                                val relNs = (raw.timestampNanos - firstOrigTs).coerceAtLeast(0L)
                                val elapsedMs = relNs / 1_000_000L
                                val rebased = SensorLogCodec.withTimestamp(raw, rebaseStartNs + relNs)

                                emit(
                                    ReplayPacket(
                                        frame = rebased,
                                        frameIndex = idx,
                                        totalFrames = total,
                                        elapsedMillis = elapsedMs,
                                        isFastForward = isFastFwd,
                                    ),
                                )

                                val nowWall = clock.epochMillis()
                                if (!isFastFwd && isStillCurrent() && (nowWall - lastUiMs >= UI_UPDATE_INTERVAL_MS || idx == total - 1)) {
                                    lastUiMs = nowWall
                                    _state.value = _state.value.copy(
                                        isReplaying = true,
                                        isPaused = paused,
                                        speedMultiplier = speed,
                                        currentFrameIndex = idx,
                                        elapsedMillis = elapsedMs,
                                        isLooping = looping,
                                    )
                                }
                                idx++
                            }
                        }
                    }
                }

                if (!looping || !isStillCurrent()) break
                delay(250L)
            }
        } finally {
            if (isStillCurrent()) {
                _state.value = ReplayPlaybackState(
                    isReplaying = false,
                    speedMultiplier = speed,
                    isLooping = looping,
                )
            }
        }
    }.flowOn(ioDispatcher)

    override fun stop() {
        activeRunId.incrementAndGet()
        paused = false
        _state.value = ReplayPlaybackState(
            isReplaying = false,
            speedMultiplier = speed,
            isLooping = looping,
        )
    }

    companion object {
        private const val MAX_GAP_SLEEP_MS = 1_500L
        private const val UI_UPDATE_INTERVAL_MS = 100L
    }
}
