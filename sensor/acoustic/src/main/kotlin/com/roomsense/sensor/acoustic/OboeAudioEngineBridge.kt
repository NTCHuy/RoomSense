package com.roomsense.sensor.acoustic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Optional JNI bridge to the native Google Oboe (AAudio / OpenSL ES) full-duplex backend built
 * when `-Proomsense.enableOboe=true` is passed to Gradle (with Android NDK + CMake installed).
 *
 * When the native shared library `libroomsense_oboe.so` is absent (default zero-NDK build),
 * [isAvailable] safely returns `false` and [AcousticSonarCoordinator] uses
 * [AndroidAudioDuplexEngine].
 */
class OboeAudioEngineBridge(
    private val context: Context,
    private val routingDelegate: AndroidAudioDuplexEngine,
) : AcousticAudioEngine {

    override val backend: AcousticBackendKind = AcousticBackendKind.OBOE_NATIVE
    override val isAvailable: Boolean = nativeLoaded

    private val jniLock = ReentrantReadWriteLock()
    private var nativeHandle: Long = 0L

    override fun start(
        txFramePcm16: ShortArray,
        sampleRateHz: Int,
        wantStereoInput: Boolean,
        preferUnprocessed: Boolean,
    ): Result<AudioStreamInfo> {
        if (!nativeLoaded) {
            return Result.failure(IllegalStateException("Native Oboe backend not compiled"))
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return Result.failure(SecurityException("RECORD_AUDIO permission not granted"))
        }
        if (routingDelegate.isHeadphoneOutputConnected()) {
            return Result.failure(IllegalStateException("Headphones connected — sonar muted for safety"))
        }

        stop()
        return jniLock.write {
            val handle = nativeCreate()
            if (handle == 0L) {
                return@write Result.failure(IllegalStateException("Failed to allocate native Oboe engine"))
            }
            val actualRate = nativeStart(handle, txFramePcm16, sampleRateHz, wantStereoInput, preferUnprocessed)
            if (actualRate <= 0) {
                nativeDestroy(handle)
                return@write Result.failure(IllegalStateException("Oboe failed to open full-duplex streams ($actualRate)"))
            }
            nativeHandle = handle
            val channels = nativeGetActualChannels(handle).coerceIn(1, 2)
            val usedUnprocessed = nativeUsedUnprocessed(handle)
            Result.success(
                AudioStreamInfo(
                    sampleRateHz = actualRate,
                    inputChannelCount = channels,
                    audioSourceLabel = if (usedUnprocessed) "OBOE_UNPROC" else "OBOE_RECOG",
                    backend = backend,
                    headphonesConnected = false,
                    mediaVolumeMuted = routingDelegate.isMediaVolumeMuted(),
                ),
            )
        }
    }

    override fun readFrames(outInterleaved: ShortArray, frameSamples: Int, inputChannelCount: Int): Int {
        if (!nativeLoaded) return 0
        val totalSamples = frameSamples * inputChannelCount
        if (outInterleaved.size < totalSamples) return -1
        var collected = 0
        while (collected < totalSamples) {
            // Non-blocking SPSC ring read held under read lock so stop() cannot destroy nativeHandle mid-call.
            val got = jniLock.read {
                val h = nativeHandle
                if (h == 0L) Int.MIN_VALUE else nativeReadChunk(h, outInterleaved, collected, totalSamples - collected)
            }
            if (got == Int.MIN_VALUE) break
            if (got < 0) return got
            if (got == 0) {
                try {
                    Thread.sleep(4L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            } else {
                collected += got
            }
        }
        return collected / inputChannelCount
    }

    override fun stop() {
        if (!nativeLoaded) return
        jniLock.write {
            val h = nativeHandle
            nativeHandle = 0L
            if (h != 0L) {
                nativeStop(h)
                nativeDestroy(h)
            }
        }
    }

    override fun isHeadphoneOutputConnected(): Boolean = routingDelegate.isHeadphoneOutputConnected()

    override fun isMediaVolumeMuted(): Boolean = routingDelegate.isMediaVolumeMuted()

    override fun setRouteChangeListener(listener: ((Boolean) -> Unit)?) {
        routingDelegate.setRouteChangeListener(listener)
    }

    private external fun nativeCreate(): Long
    private external fun nativeStart(
        handle: Long,
        txPcm: ShortArray,
        sampleRateHz: Int,
        wantStereo: Boolean,
        useUnprocessed: Boolean,
    ): Int
    private external fun nativeGetActualChannels(handle: Long): Int
    private external fun nativeUsedUnprocessed(handle: Long): Boolean
    private external fun nativeReadChunk(
        handle: Long,
        outInterleaved: ShortArray,
        offset: Int,
        maxSamples: Int,
    ): Int
    private external fun nativeStop(handle: Long)
    private external fun nativeDestroy(handle: Long)

    companion object {
        val nativeLoaded: Boolean = runCatching {
            System.loadLibrary("roomsense_oboe")
            true
        }.getOrDefault(false)
    }
}
