package com.roomsense.core.common

import android.os.Process
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Qualifier
import javax.inject.Singleton

/**
 * Android main thread — also the JNI submission thread for SceneView 4.x / Filament and
 * ARCore `onSessionUpdated` (Filament's native driver runs its own internal GL/Vulkan thread).
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class MainDispatcher

/** Single-threaded confined dispatcher owning all mutable writes to `RoomMapEngine` / `SparseVoxelGrid`. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class SpatialFusionDispatcher

/** Bounded background dispatcher for BLE Kalman filtering, WNLS trilateration, Wi-Fi RTT, and IMU-PDR. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class RfFusionDispatcher

/** I/O dispatcher for sensor recording/replay streaming and JSON/glTF room export. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoReplayDispatcher

/** Dedicated single-thread, drop-oldest executor for MediaPipe PoseLandmarker inference (Phase 5). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class VisionInferenceExecutor

/** Dedicated real-time-priority executor for full-duplex FMCW acoustic DSP (Phase 4). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AudioDspExecutor

/** Process-lifetime supervisor scope for long-lived sensor orchestration. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

private fun namedThreadFactory(prefix: String, androidThreadPriority: Int): ThreadFactory {
    val counter = AtomicInteger(1)
    return ThreadFactory { runnable ->
        Thread(
            {
                Process.setThreadPriority(androidThreadPriority)
                runnable.run()
            },
            "$prefix-${counter.getAndIncrement()}",
        ).apply { isDaemon = true }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object ThreadingModule {

    @Provides
    @MainDispatcher
    fun provideMainDispatcher(): CoroutineDispatcher = Dispatchers.Main.immediate

    @Provides
    @Singleton
    @SpatialFusionDispatcher
    fun provideSpatialFusionDispatcher(): CoroutineDispatcher =
        Executors.newSingleThreadExecutor(
            namedThreadFactory("rs-spatial", Process.THREAD_PRIORITY_DEFAULT),
        ).asCoroutineDispatcher()

    @Provides
    @Singleton
    @RfFusionDispatcher
    fun provideRfFusionDispatcher(): CoroutineDispatcher =
        Dispatchers.Default.limitedParallelism(2)

    @Provides
    @IoReplayDispatcher
    fun provideIoReplayDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @Singleton
    @VisionInferenceExecutor
    fun provideVisionInferenceExecutor(): ExecutorService = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(2),
        namedThreadFactory("rs-vision-ml", Process.THREAD_PRIORITY_MORE_FAVORABLE),
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    @Provides
    @Singleton
    @AudioDspExecutor
    fun provideAudioDspExecutor(): ExecutorService =
        Executors.newSingleThreadExecutor(
            namedThreadFactory("rs-audio-dsp", Process.THREAD_PRIORITY_URGENT_AUDIO),
        )

    @Provides
    @Singleton
    @ApplicationScope
    fun provideApplicationScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
}
