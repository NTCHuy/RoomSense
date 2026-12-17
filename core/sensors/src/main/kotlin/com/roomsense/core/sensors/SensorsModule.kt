package com.roomsense.core.sensors

import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Hilt entry point for `:core:sensors`.
 *
 * `HardwareCapabilityChecker` is constructor-injected (`@Singleton`). Since Phase 6, the real
 * [SensorRecorder] and [SensorReplayer] bindings live in `:core:export` (`ExportModule`),
 * replacing the Phase 1–5 [NoOpSensorRecorder] / [NoOpSensorReplayer] stubs.
 */
@Module
@InstallIn(SingletonComponent::class)
object SensorsModule
