package com.roomsense.sensor.acoustic

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Metadata describing the actually opened full-duplex audio stream configuration. */
data class AudioStreamInfo(
    val sampleRateHz: Int,
    val inputChannelCount: Int,
    val audioSourceLabel: String,
    val backend: AcousticBackendKind,
    val headphonesConnected: Boolean,
    val mediaVolumeMuted: Boolean,
)

/**
 * Abstraction over full-duplex acoustic I/O backends ([AndroidAudioDuplexEngine] by default,
 * [OboeAudioEngineBridge] when compiled with `-Proomsense.enableOboe=true`).
 */
interface AcousticAudioEngine {
    val backend: AcousticBackendKind
    val isAvailable: Boolean

    /** Opens and starts emitting [txFramePcm16] continuously while capturing microphone audio. */
    fun start(
        txFramePcm16: ShortArray,
        sampleRateHz: Int,
        wantStereoInput: Boolean,
        preferUnprocessed: Boolean,
    ): Result<AudioStreamInfo>

    /**
     * Reads up to [frameSamples] frames (interleaved when `inputChannelCount == 2`) into
     * [outInterleaved]. Returns the number of **frames** read, `0` when stopped/timeout, or `< 0`
     * on fatal stream error.
     */
    fun readFrames(outInterleaved: ShortArray, frameSamples: Int, inputChannelCount: Int): Int

    /** Stops both playback and capture and releases hardware resources. */
    fun stop()

    /** Checks whether ear-worn headphones/headsets are currently routed as an audio output. */
    fun isHeadphoneOutputConnected(): Boolean

    /** Checks whether `STREAM_MUSIC` volume is currently zero. */
    fun isMediaVolumeMuted(): Boolean

    /** Registers a callback invoked when audio output routing changes (e.g. plugging in earbuds). */
    fun setRouteChangeListener(listener: ((headphonesConnected: Boolean) -> Unit)?)
}

/**
 * Zero-NDK full-duplex near-ultrasound audio engine built on Android `AudioTrack` (`MODE_STREAM` +
 * `PERFORMANCE_MODE_LOW_LATENCY` FastMixer) and `AudioRecord` (`UNPROCESSED` with automatic
 * fallback to `VOICE_RECOGNITION` and `MIC`).
 *
 * Uses `USAGE_MEDIA` / `CONTENT_TYPE_SONIFICATION` (never `USAGE_VOICE_COMMUNICATION`) and
 * explicitly disables hardware AEC, NS, and AGC when exposed so 17–22 kHz chirps are preserved.
 */
class AndroidAudioDuplexEngine(
    private val context: Context,
) : AcousticAudioEngine {

    override val backend: AcousticBackendKind = AcousticBackendKind.ANDROID_AUDIO_DUPLEX
    override val isAvailable: Boolean = true

    private val audioManager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val stateLock = Any()

    private var audioTrack: AudioTrack? = null
    private var audioRecord: AudioRecord? = null
    private var txThread: Thread? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @Volatile
    private var routeListener: ((Boolean) -> Unit)? = null
    private var deviceCallbackRegistered = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            routeListener?.invoke(isHeadphoneOutputConnected())
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            routeListener?.invoke(isHeadphoneOutputConnected())
        }
    }

    override fun setRouteChangeListener(listener: ((Boolean) -> Unit)?) {
        routeListener = listener
        synchronized(stateLock) {
            val am = audioManager ?: return
            if (listener != null && !deviceCallbackRegistered) {
                runCatching { am.registerAudioDeviceCallback(deviceCallback, mainHandler) }
                    .onSuccess { deviceCallbackRegistered = true }
            } else if (listener == null && deviceCallbackRegistered) {
                runCatching { am.unregisterAudioDeviceCallback(deviceCallback) }
                deviceCallbackRegistered = false
            }
        }
    }

    override fun isHeadphoneOutputConnected(): Boolean {
        val am = audioManager ?: return false
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return false
        return outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_HEARING_AID,
                -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }

    override fun isMediaVolumeMuted(): Boolean {
        val am = audioManager ?: return false
        return runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    override fun start(
        txFramePcm16: ShortArray,
        sampleRateHz: Int,
        wantStereoInput: Boolean,
        preferUnprocessed: Boolean,
    ): Result<AudioStreamInfo> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return Result.failure(SecurityException("RECORD_AUDIO permission not granted"))
        }

        stop()

        val headphones = isHeadphoneOutputConnected()
        if (headphones) {
            return Result.failure(IllegalStateException("Headphones connected — sonar muted for safety"))
        }

        val sliceSamples = (sampleRateHz * 0.020).roundToInt().coerceIn(256, txFramePcm16.size.coerceAtLeast(256))
        val txMinBytes = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (txMinBytes <= 0) {
            return Result.failure(IllegalStateException("Unsupported output sample rate: $sampleRateHz Hz"))
        }
        val txBufBytes = maxOf(txMinBytes * 2, sliceSamples * 2 * 4)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(txBufBytes)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        }.getOrElse { err ->
            return Result.failure(err)
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return Result.failure(IllegalStateException("AudioTrack failed to initialize"))
        }

        val openedRec = openBestAudioRecord(sampleRateHz, wantStereoInput, preferUnprocessed, sliceSamples)
        if (openedRec == null) {
            track.release()
            return Result.failure(IllegalStateException("AudioRecord failed to initialize at $sampleRateHz Hz"))
        }
        val (record, actualChannels, sourceLabel) = openedRec
        disableCaptureEffects(record.audioSessionId)

        val txCopy = txFramePcm16.copyOf()
        synchronized(stateLock) {
            audioTrack = track
            audioRecord = record
            running.set(true)
        }

        return runCatching {
            record.startRecording()
            track.play()

            val writer = Thread(
                {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    var cursor = 0
                    val total = txCopy.size
                    while (running.get()) {
                        val remaining = total - cursor
                        val toWrite = minOf(sliceSamples, remaining)
                        val written = runCatching {
                            track.write(txCopy, cursor, toWrite, AudioTrack.WRITE_BLOCKING)
                        }.getOrDefault(-1)
                        if (written <= 0) break
                        cursor += written
                        if (cursor >= total) cursor = 0
                    }
                },
                "rs-audio-tx",
            ).apply {
                isDaemon = true
                start()
            }
            synchronized(stateLock) { txThread = writer }

            AudioStreamInfo(
                sampleRateHz = record.sampleRate,
                inputChannelCount = actualChannels,
                audioSourceLabel = sourceLabel,
                backend = backend,
                headphonesConnected = false,
                mediaVolumeMuted = isMediaVolumeMuted(),
            )
        }.onFailure {
            stop()
        }
    }

    override fun readFrames(outInterleaved: ShortArray, frameSamples: Int, inputChannelCount: Int): Int {
        val rec = audioRecord ?: return 0
        if (!running.get()) return 0
        val totalSamples = frameSamples * inputChannelCount
        if (outInterleaved.size < totalSamples) return -1

        // Read in ~20 ms slices so stop() unblocks quickly without waiting for a full PRI.
        val sliceFrames = (rec.sampleRate * 0.020).roundToInt().coerceIn(256, frameSamples)
        var samplesRead = 0
        while (samplesRead < totalSamples && running.get()) {
            val remaining = totalSamples - samplesRead
            val request = minOf(sliceFrames * inputChannelCount, remaining)
            val n = runCatching {
                rec.read(outInterleaved, samplesRead, request, AudioRecord.READ_BLOCKING)
            }.getOrDefault(-1)
            if (n < 0) return n
            if (n == 0) break
            samplesRead += n
        }
        return samplesRead / inputChannelCount
    }

    override fun stop() {
        running.set(false)
        val trackToClose: AudioTrack?
        val recToClose: AudioRecord?
        val threadToJoin: Thread?
        synchronized(stateLock) {
            trackToClose = audioTrack; audioTrack = null
            recToClose = audioRecord; audioRecord = null
            threadToJoin = txThread; txThread = null
        }

        runCatching {
            if (trackToClose?.playState == AudioTrack.PLAYSTATE_PLAYING) {
                trackToClose.pause()
                trackToClose.flush()
                trackToClose.stop()
            }
        }
        runCatching {
            if (recToClose?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                recToClose.stop()
            }
        }
        runCatching { threadToJoin?.join(150L) }
        releaseCaptureEffects()
        runCatching { trackToClose?.release() }
        runCatching { recToClose?.release() }
    }

    @SuppressLint("MissingPermission")
    private fun openBestAudioRecord(
        sampleRateHz: Int,
        wantStereo: Boolean,
        preferUnprocessed: Boolean,
        sliceSamples: Int,
    ): Triple<AudioRecord, Int, String>? {
        val sources = buildList {
            if (preferUnprocessed) add(MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED")
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOG")
            add(MediaRecorder.AudioSource.MIC to "MIC")
        }
        val channelPlans = if (wantStereo) {
            listOf(AudioFormat.CHANNEL_IN_STEREO to 2, AudioFormat.CHANNEL_IN_MONO to 1)
        } else {
            listOf(AudioFormat.CHANNEL_IN_MONO to 1)
        }

        for ((channelMask, channelCount) in channelPlans) {
            val minBytes = AudioRecord.getMinBufferSize(sampleRateHz, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            if (minBytes <= 0) continue
            val bufBytes = maxOf(minBytes * 3, sliceSamples * channelCount * 2 * 6)
            for ((source, label) in sources) {
                val rec = runCatching {
                    AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRateHz)
                                .setChannelMask(channelMask)
                                .build(),
                        )
                        .setBufferSizeInBytes(bufBytes)
                        .build()
                }.getOrNull() ?: continue
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    return Triple(rec, channelCount, label)
                }
                rec.release()
            }
        }
        return null
    }

    private fun disableCaptureEffects(audioSessionId: Int) {
        releaseCaptureEffects()
        synchronized(stateLock) {
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(audioSessionId)?.apply { enabled = false }
                }
            }
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(audioSessionId)?.apply { enabled = false }
                }
            }
            runCatching {
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(audioSessionId)?.apply { enabled = false }
                }
            }
        }
    }

    private fun releaseCaptureEffects() {
        synchronized(stateLock) {
            runCatching { aec?.release() }; aec = null
            runCatching { ns?.release() }; ns = null
            runCatching { agc?.release() }; agc = null
        }
    }
}
