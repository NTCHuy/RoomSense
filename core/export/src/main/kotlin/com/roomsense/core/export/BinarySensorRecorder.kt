package com.roomsense.core.export

import com.roomsense.core.common.ApplicationScope
import com.roomsense.core.common.IoReplayDispatcher
import com.roomsense.core.common.MonotonicClock
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.sensors.SensorRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Non-blocking, drop-oldest [SensorRecorder] writing crash-safe `.rslg` binary logs on
 * `@IoReplayDispatcher`.
 *
 * [record] is safe to call from any thread (ARCore render callback, `@RfFusionDispatcher`,
 * `@AudioDspExecutor`, or `@SpatialFusionDispatcher`) and never acquires a disk lock or blocks.
 */
@Singleton
class BinarySensorRecorder @Inject constructor(
    private val storage: RoomExportStorage,
    private val clock: MonotonicClock,
    @param:ApplicationScope private val appScope: CoroutineScope,
    @param:IoReplayDispatcher private val ioDispatcher: CoroutineDispatcher,
) : SensorRecorder {

    private val queue = ArrayBlockingQueue<Any>(QUEUE_CAPACITY)
    private val active = AtomicBoolean(false)
    private val droppedCounter = AtomicLong(0L)
    private val lifecycleLock = Any()

    private var activeFile: File? = null
    private var activeSessionName: String = ""
    private var startedEpochMillis: Long = 0L
    private var drainDone: CompletableDeferred<Result<String>>? = null
    @Volatile
    private var lastCompletedResult: Result<String>? = null

    private val _state = MutableStateFlow(RecordingStatus())
    val state: StateFlow<RecordingStatus> = _state.asStateFlow()

    val isRecordingNow: Boolean get() = active.get()

    override fun startSession(sessionName: String): Result<Unit> = synchronized(lifecycleLock) {
        if (active.get()) {
            return@synchronized Result.failure(IllegalStateException("A recording session is already active"))
        }
        val cleanName = sessionName.trim().ifEmpty { storage.defaultSessionName(clock.epochMillis()) }
        val file = runCatching { storage.allocateRecordingFile(cleanName) }.getOrElse {
            return@synchronized Result.failure(it)
        }
        val nowEpoch = clock.epochMillis()
        queue.clear()
        droppedCounter.set(0L)
        activeFile = file
        activeSessionName = cleanName
        startedEpochMillis = nowEpoch
        val done = CompletableDeferred<Result<String>>()
        drainDone = done
        lastCompletedResult = null
        active.set(true)

        _state.value = RecordingStatus(
            isRecording = true,
            sessionName = cleanName,
            filePath = file.absolutePath,
            framesWritten = 0L,
            framesDropped = 0L,
            bytesWritten = 0L,
            elapsedMillis = 0L,
        )

        val header = SensorLogHeader(
            createdEpochMillis = nowEpoch,
            sessionName = cleanName,
            deviceLabel = storage.deviceLabel,
        )

        appScope.launch(ioDispatcher) {
            runDrainLoop(file, header, cleanName, nowEpoch, done)
        }
        Result.success(Unit)
    }

    override fun record(frame: SensorFrame) {
        if (!active.get()) return
        if (!queue.offer(frame)) {
            // Drop oldest pending frame so callers never block; never evict STOP_SENTINEL.
            val evicted = queue.poll()
            if (evicted === STOP_SENTINEL) {
                queue.offer(STOP_SENTINEL)
                return
            }
            droppedCounter.incrementAndGet()
            queue.offer(frame)
        }
    }

    /** Non-blocking suspend stop preferred by ViewModels (waits cleanly for footer flush). */
    suspend fun stopSessionAsync(): Result<String> {
        val deferred = signalStop() ?: return Result.failure(IllegalStateException("No active recording"))
        return deferred.await()
    }

    /** Synchronous [SensorRecorder] contract; flushes and waits up to 2.5 s when stopping. */
    override fun stopSession(): Result<String> {
        val deferred = signalStop() ?: return Result.failure(IllegalStateException("No active recording"))
        val deadline = System.currentTimeMillis() + 2_500L
        while (!deferred.isCompleted && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(15L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val path = synchronized(lifecycleLock) { activeFile?.absolutePath ?: "" }
        return lastCompletedResult ?: Result.success(path)
    }

    private fun signalStop(): CompletableDeferred<Result<String>>? = synchronized(lifecycleLock) {
        if (!active.compareAndSet(true, false)) return@synchronized null
        while (!queue.offer(STOP_SENTINEL)) {
            queue.poll()
        }
        drainDone
    }

    private fun runDrainLoop(
        file: File,
        header: SensorLogHeader,
        sessionName: String,
        startEpoch: Long,
        done: CompletableDeferred<Result<String>>,
    ) {
        var lastUiUpdateMs = startEpoch
        var finalFrames = 0L
        val result = runCatching {
            BufferedOutputStream(FileOutputStream(file), 64 * 1024).use { bos ->
                SensorLogWriter(bos, header).use { writer ->
                    while (true) {
                        val item = queue.poll(120L, TimeUnit.MILLISECONDS)
                        if (item === STOP_SENTINEL) break
                        if (item is SensorFrame) {
                            writer.writeFrame(item)
                        } else if (!active.get() && queue.isEmpty()) {
                            break
                        }
                        val nowMs = clock.epochMillis()
                        if (nowMs - lastUiUpdateMs >= UI_UPDATE_INTERVAL_MS) {
                            lastUiUpdateMs = nowMs
                            writer.flush()
                            _state.value = RecordingStatus(
                                isRecording = true,
                                sessionName = sessionName,
                                filePath = file.absolutePath,
                                framesWritten = writer.framesWritten,
                                framesDropped = droppedCounter.get(),
                                bytesWritten = writer.bytesWritten,
                                elapsedMillis = (nowMs - startEpoch).coerceAtLeast(0L),
                            )
                        }
                    }
                    finalFrames = writer.framesWritten
                    // Final flush + clean EOF footer written by SensorLogWriter.close().
                }
            }
            file.absolutePath
        }

        active.set(false)
        lastCompletedResult = result
        val finalErr = result.exceptionOrNull()?.message
        _state.value = RecordingStatus(
            isRecording = false,
            sessionName = sessionName,
            filePath = result.getOrNull(),
            framesWritten = finalFrames,
            framesDropped = droppedCounter.get(),
            bytesWritten = if (file.isFile) file.length() else 0L,
            elapsedMillis = (clock.epochMillis() - startEpoch).coerceAtLeast(0L),
            lastError = finalErr,
        )
        done.complete(result)
    }

    companion object {
        private const val QUEUE_CAPACITY = 512
        private const val UI_UPDATE_INTERVAL_MS = 250L
        private val STOP_SENTINEL = Any()
    }
}
