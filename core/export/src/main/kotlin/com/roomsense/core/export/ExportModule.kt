package com.roomsense.core.export

import com.roomsense.core.sensors.SensorRecorder
import com.roomsense.core.sensors.SensorReplayer
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt module replacing the Phase 1–5 no-op sensor recording/replay stubs with the real
 * `.rslg` binary codec implementations from `:core:export`.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ExportModule {

    @Binds
    @Singleton
    abstract fun bindSensorRecorder(impl: BinarySensorRecorder): SensorRecorder

    @Binds
    @Singleton
    abstract fun bindSensorReplayer(impl: BinarySensorReplayer): SensorReplayer
}
