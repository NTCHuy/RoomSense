package com.roomsense.core.common

import android.os.SystemClock
import com.roomsense.core.spatial.RoomMapEngine
import com.roomsense.core.spatial.VoxelGridConfig
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides timestamps aligned with Android `CLOCK_BOOTTIME` (`elapsedRealtimeNanos`), matching
 * ARCore `Frame.timestamp` and `SensorEvent.timestamp` on the same monotonic timeline.
 */
interface MonotonicClock {
    fun elapsedNanos(): Long
    fun epochMillis(): Long
}

@Singleton
class SystemMonotonicClock @Inject constructor() : MonotonicClock {
    override fun elapsedNanos(): Long = SystemClock.elapsedRealtimeNanos()
    override fun epochMillis(): Long = System.currentTimeMillis()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ClockModule {
    @Binds
    @Singleton
    abstract fun bindMonotonicClock(impl: SystemMonotonicClock): MonotonicClock
}

@Module
@InstallIn(SingletonComponent::class)
object SpatialModule {
    @Provides
    @Singleton
    fun provideVoxelGridConfig(): VoxelGridConfig = VoxelGridConfig.BALANCED_8CM

    @Provides
    @Singleton
    fun provideRoomMapEngine(config: VoxelGridConfig): RoomMapEngine =
        RoomMapEngine(initialConfig = config)
}
