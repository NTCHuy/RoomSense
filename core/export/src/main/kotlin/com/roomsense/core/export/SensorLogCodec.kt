package com.roomsense.core.export

import com.roomsense.core.sensors.DepthSourceMode
import com.roomsense.core.sensors.SensorFrame
import com.roomsense.core.spatial.CoordinateFrame
import com.roomsense.core.spatial.DetectedPlane
import com.roomsense.core.spatial.FrameId
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.HumanPresenceModel
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.Pose3D
import com.roomsense.core.spatial.Quat
import com.roomsense.core.spatial.TrackingQuality
import com.roomsense.core.spatial.Vec3
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.EnumMap
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM binary codec for **RoomSense Sensor Log (`.rslg`, v1)** files.
 *
 * Container layout (big-endian):
 * - **Header:** `magic("RSLG", 4B) | version(u16) | flags(u16) | createdEpochMs(i64) |
 *   appVersion(u16+utf8) | sessionName(u16+utf8) | deviceLabel(u16+utf8)`
 * - **Frame records (0..N):** `frameType(u8: 1..11) | recordFlags(u8: bit0=zlib) |
 *   timestampNanos(i64) | storedLen(i32) | crc32(i32) | storedPayload(storedLen B)`
 * - **Footer (written on clean close):** `0xFF(u8) | frameCount(i64) | firstTs(i64) |
 *   lastTs(i64) | footerMagic("GLSR", 4B)`
 *
 * Crash safety: because compression (zlib) and IEEE CRC-32 are applied per frame rather than
 * wrapping the entire file in a single gzip stream, a recording cut short by battery loss or
 * process termination still replays every complete frame written prior to truncation.
 *
 * Privacy guarantee: raw RGB camera images and raw PCM microphone samples are never represented
 * in [SensorFrame] and therefore can never enter a `.rslg` file.
 */
object SensorLogCodec {

    internal val HEADER_MAGIC = byteArrayOf('R'.code.toByte(), 'S'.code.toByte(), 'L'.code.toByte(), 'G'.code.toByte())
    internal val FOOTER_MAGIC = byteArrayOf('G'.code.toByte(), 'L'.code.toByte(), 'S'.code.toByte(), 'R'.code.toByte())
    internal const val EOF_SENTINEL = 0xFF
    internal const val FLAG_ZLIB = 1 shl 0
    internal const val COMPRESS_THRESHOLD_BYTES = 256
    internal const val MAX_STORED_PAYLOAD_BYTES = 16 * 1024 * 1024
    internal const val MAX_DECOMPRESSED_BYTES = 32 * 1024 * 1024
    internal const val MAX_LIST_SIZE = 16_384
    internal const val MAX_DEPTH_PIXELS = 4_096 * 4_096
    internal const val MAX_STRING_BYTES = 16_384

    fun inspectFile(file: File): Result<SensorLogSummary> = runCatching {
        FileInputStream(file).use { fis ->
            BufferedInputStream(fis, 32 * 1024).use { bis ->
                val reader = SensorLogReader(bis)
                val counts = EnumMap<SensorFrameType, Int>(SensorFrameType::class.java)
                var count = 0
                var firstTs = Long.MAX_VALUE
                var lastTs = Long.MIN_VALUE
                while (true) {
                    val rec = reader.readNextFrame() ?: break
                    val type = SensorFrameType.of(rec)
                    counts[type] = (counts[type] ?: 0) + 1
                    if (rec.timestampNanos < firstTs) firstTs = rec.timestampNanos
                    if (rec.timestampNanos > lastTs) lastTs = rec.timestampNanos
                    count++
                }
                SensorLogSummary(
                    header = reader.header,
                    filePath = file.absolutePath,
                    fileName = file.name,
                    fileSizeBytes = file.length(),
                    frameCount = count,
                    firstTimestampNanos = if (count > 0) firstTs else 0L,
                    lastTimestampNanos = if (count > 0) lastTs else 0L,
                    countsByType = counts,
                    isTruncated = !reader.sawCleanFooter,
                )
            }
        }
    }

    /** Returns a shallow copy of [frame] with its monotonic timestamp rebased to [newTimestampNanos]. */
    fun withTimestamp(frame: SensorFrame, newTimestampNanos: Long): SensorFrame = when (frame) {
        is SensorFrame.VisualPose -> frame.copy(
            timestampNanos = newTimestampNanos,
            arCorePose = frame.arCorePose.copy(timestampNanos = newTimestampNanos),
        )
        is SensorFrame.PlaneBatch -> frame.copy(
            timestampNanos = newTimestampNanos,
            planes = frame.planes.map { it.copy(lastUpdatedNanos = newTimestampNanos) },
        )
        is SensorFrame.RawDepth -> frame.copy(
            timestampNanos = newTimestampNanos,
            arCorePose = frame.arCorePose.copy(timestampNanos = newTimestampNanos),
        )
        is SensorFrame.Imu -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.Environment -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.BleAdvertisement -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.WifiRssiBatch -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.WifiRttRange -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.UwbRange -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.AcousticEchoProfile -> frame.copy(timestampNanos = newTimestampNanos)
        is SensorFrame.HumanDetections -> frame.copy(
            timestampNanos = newTimestampNanos,
            detections = frame.detections.map {
                it.copy(
                    rootPose = it.rootPose.copy(timestampNanos = newTimestampNanos),
                    lastSeenNanos = newTimestampNanos,
                )
            },
        )
    }

    /**
     * Generates a self-contained ~6-second synthetic multi-modal `.rslg` session (4.0 m × 3.2 m
     * studio sweep with ray-cast synthetic depth, planes, BLE/Wi-Fi/RTT/IMU/Env, FMCW echo
     * profiles, and a walking/standing generic human silhouette) so users can verify deterministic
     * offline replay on any phone or emulator without live ARCore hardware.
     */
    fun generateSyntheticSampleLog(
        output: OutputStream,
        sessionName: String = "sample-studio-walk",
        createdEpochMillis: Long = System.currentTimeMillis(),
        deviceLabel: String = "Synthetic Replay",
    ): Int {
        val header = SensorLogHeader(
            createdEpochMillis = createdEpochMillis,
            sessionName = sessionName,
            deviceLabel = deviceLabel,
        )
        val planes = listOf(
            DetectedPlane(
                id = 1,
                category = PlaneCategory.FLOOR,
                centerPose = Pose3D(Vec3(0f, 0f, 0f), Quat.IDENTITY, frameId = FrameId.ARCORE_WORLD),
                extentX = 4.0f,
                extentZ = 3.2f,
                polygonXZ = listOf(-2.0f, -1.6f, 2.0f, -1.6f, 2.0f, 1.6f, -2.0f, 1.6f),
            ),
            DetectedPlane(
                id = 2,
                category = PlaneCategory.WALL,
                centerPose = Pose3D(
                    Vec3(0f, 1.2f, -1.6f),
                    Quat.fromAxisAngle(Vec3.RIGHT, (PI / 2.0).toFloat()),
                    frameId = FrameId.ARCORE_WORLD,
                ),
                extentX = 4.0f,
                extentZ = 2.4f,
            ),
            DetectedPlane(
                id = 3,
                category = PlaneCategory.HORIZONTAL_SURFACE,
                centerPose = Pose3D(Vec3(-0.9f, 0.74f, -1.05f), Quat.IDENTITY, frameId = FrameId.ARCORE_WORLD),
                extentX = 1.2f,
                extentZ = 0.65f,
            ),
        )

        val bleBeaconPos = Vec3(1.15f, 0.75f, -0.95f)
        val bleSpeakerPos = Vec3(-1.10f, 0.85f, -1.10f)
        val rttApPos = Vec3(0.10f, 2.05f, -1.45f)
        val baseNs = 10_000_000_000L
        val steps = 48 // 48 × 125 ms = 6.0 s
        val stepNs = 125_000_000L

        var written = 0
        SensorLogWriter(output, header).use { writer ->
            for (i in 0 until steps) {
                val t = i.toFloat() / (steps - 1).toFloat()
                val ts = baseNs + i * stepNs
                val angle = -0.95f + t * 1.90f
                val camPos = Vec3(
                    x = sin(angle) * 1.15f,
                    y = 1.38f + sin(t * PI.toFloat() * 6f) * 0.025f,
                    z = 0.95f - (1f - cos(angle)) * 0.45f,
                )
                val target = Vec3(-0.15f + cos(angle) * 0.25f, 0.88f, -0.95f)
                val camRot = lookAtQuaternion(camPos, target)
                val pose = Pose3D(
                    position = camPos,
                    rotation = camRot,
                    timestampNanos = ts,
                    frameId = FrameId.ARCORE_WORLD,
                    trackingQuality = TrackingQuality.TRACKING,
                )
                writer.writeFrame(SensorFrame.VisualPose(ts, pose)); written++

                if (i == 0 || i == 16 || i == 32) {
                    writer.writeFrame(SensorFrame.PlaneBatch(ts + 1_000_000L, planes)); written++
                }

                // Every 4th tick (~2 Hz), emit a compact 64×48 synthetic ray-cast RawDepth frame.
                if (i % 4 == 0) {
                    writer.writeFrame(synthesizeDepthFrame(ts + 2_000_000L, pose)); written++
                }

                // BLE advertisements from 2 fixed devices using log-distance path loss.
                val d1 = camPos.distanceTo(bleBeaconPos).coerceAtLeast(0.4f)
                val rssi1 = (-59.0 - 22.0 * (ln(d1.toDouble()) / ln(10.0))).toInt().coerceIn(-96, -32)
                writer.writeFrame(
                    SensorFrame.BleAdvertisement(
                        timestampNanos = ts + 4_000_000L,
                        deviceKey = "rs_ble_beacon_01",
                        address = "AA:BB:CC:00:01:01",
                        rssiDbm = rssi1,
                        txPowerDbm = -59,
                        manufacturerId = 0x004C,
                        serviceUuids = emptyList(),
                        deviceName = "Desk-Beacon",
                    ),
                ); written++

                if (i % 2 == 1) {
                    val d2 = camPos.distanceTo(bleSpeakerPos).coerceAtLeast(0.4f)
                    val rssi2 = (-61.0 - 21.0 * (ln(d2.toDouble()) / ln(10.0))).toInt().coerceIn(-96, -35)
                    writer.writeFrame(
                        SensorFrame.BleAdvertisement(
                            timestampNanos = ts + 6_000_000L,
                            deviceKey = "rs_ble_speaker_02",
                            address = "AA:BB:CC:00:01:02",
                            rssiDbm = rssi2,
                            txPowerDbm = -61,
                            manufacturerId = 0x00E0,
                            serviceUuids = emptyList(),
                            deviceName = "Studio-Speaker",
                        ),
                    ); written++
                }

                // Periodic Wi-Fi RSSI batch & RTT anchor.
                if (i % 4 == 2) {
                    val dAp = camPos.distanceTo(rttApPos).coerceAtLeast(0.5f)
                    val apRssi = (-42.0 - 20.0 * (ln(dAp.toDouble()) / ln(10.0))).toInt().coerceIn(-88, -28)
                    writer.writeFrame(
                        SensorFrame.WifiRssiBatch(
                            timestampNanos = ts + 8_000_000L,
                            readings = listOf("02:11:22:33:44:55" to apRssi),
                        ),
                    ); written++
                    writer.writeFrame(
                        SensorFrame.WifiRttRange(
                            timestampNanos = ts + 9_000_000L,
                            bssid = "02:11:22:33:44:55",
                            distanceMeters = dAp,
                            distanceStdDevMeters = 0.22f,
                            rssiDbm = apRssi,
                        ),
                    ); written++
                }

                // IMU + magnetometer + environment.
                val magWorld = Vec3(19.5f, -41.2f, -12.8f)
                writer.writeFrame(
                    SensorFrame.Imu(
                        timestampNanos = ts + 10_000_000L,
                        accelMps2 = Vec3(0.08f * sin(t * 18f), 9.81f, -0.05f * cos(t * 18f)),
                        gyroRadPerSec = Vec3(0f, 0.31f, 0f),
                        magneticMicroTesla = camRot.inverse().rotate(magWorld),
                    ),
                ); written++

                if (i % 8 == 0) {
                    writer.writeFrame(
                        SensorFrame.Environment(
                            timestampNanos = ts + 11_000_000L,
                            pressureHpa = 1013.25f - i * 0.002f,
                            illuminanceLux = 340f + 15f * sin(t * 6f),
                        ),
                    ); written++
                }

                // Synthetic FMCW acoustic echo envelope (peak at front wall + slight NLOS doorway variance).
                if (i % 3 == 0) {
                    val bins = FloatArray(64) { k -> 0.30f + k * (4.20f / 63f) }
                    val wallDist = ((-1.6f - camPos.z) / pose.forward().z.coerceAtMost(-0.25f)).coerceIn(0.6f, 4.0f)
                    val isDisturbed = i in 22..36
                    val env = FloatArray(64) { k ->
                        val r = bins[k]
                        val main = exp(-((r - wallDist) / 0.14f).let { it * it }.toDouble()).toFloat()
                        val door = if (isDisturbed) {
                            0.55f * exp(-((r - 2.35f) / 0.18f).let { it * it }.toDouble()).toFloat()
                        } else {
                            0f
                        }
                        (0.08f + main + door).coerceIn(0f, 1.2f)
                    }
                    writer.writeFrame(
                        SensorFrame.AcousticEchoProfile(
                            timestampNanos = ts + 12_000_000L,
                            sampleRateHz = 48_000,
                            rangeBinsMeters = bins,
                            correlationEnvelope = env,
                            dopplerVariance = if (isDisturbed) 0.92f else 0.14f,
                        ),
                    ); written++
                }

                // Generic featureless NLOS/LOS human silhouette crossing mid-replay.
                if (i in 10..44 && i % 2 == 0) {
                    val hx = -0.35f + ((i - 10) / 34f) * 0.55f
                    val hz = -0.55f
                    val hPose = Pose3D(
                        position = Vec3(hx, 0f, hz),
                        rotation = Quat.fromYawDegrees(18f),
                        timestampNanos = ts + 14_000_000L,
                        frameId = FrameId.ARCORE_WORLD,
                    )
                    writer.writeFrame(
                        SensorFrame.HumanDetections(
                            timestampNanos = ts + 14_000_000L,
                            detections = listOf(
                                HumanPresenceModel(
                                    trackId = "P1",
                                    kind = HumanPresenceKind.LINE_OF_SIGHT_POSE,
                                    rootPose = hPose,
                                    postureLabel = if (i < 30) "Walking" else "Standing",
                                    confidence = 0.89f,
                                    haloRadiusMeters = 0.42f,
                                    estimatedHeightMeters = 1.72f,
                                    sourceSummary = "Recorded Pose",
                                    isOccluded = false,
                                    lastSeenNanos = ts + 14_000_000L,
                                ),
                            ),
                        ),
                    ); written++
                }
            }
        }
        return written
    }

    private fun synthesizeDepthFrame(timestampNanos: Long, pose: Pose3D): SensorFrame.RawDepth {
        val w = 64
        val h = 48
        val fx = 52f
        val fy = 52f
        val cx = w * 0.5f
        val cy = h * 0.5f
        val depthMm = ShortArray(w * h)
        val conf = ByteArray(w * h)
        val o = pose.position
        for (v in 0 until h) {
            for (u in 0 until w) {
                val rayCam = CoordinateFrame.unprojectDepthPixel(u + 0.5f, v + 0.5f, fx, fy, cx, cy, 1f)
                val d = pose.transformDirection(rayCam) // length = sqrt(dx^2 + dy^2 + 1), ray z = -1
                var bestT = Float.POSITIVE_INFINITY
                // Floor y = 0
                if (d.y < -1e-4f) {
                    val t = (0f - o.y) / d.y
                    if (t > 0.35f && t < bestT) bestT = t
                }
                // Front wall z = -1.6
                if (d.z < -1e-4f) {
                    val t = (-1.6f - o.z) / d.z
                    if (t > 0.35f && t < bestT) bestT = t
                }
                // Left/right walls x = ±2.0
                if (abs(d.x) > 1e-4f) {
                    val tx1 = (-2.0f - o.x) / d.x
                    val tx2 = (2.0f - o.x) / d.x
                    if (tx1 > 0.35f && tx1 < bestT) bestT = tx1
                    if (tx2 > 0.35f && tx2 < bestT) bestT = tx2
                }
                // Desk box [-1.5, -0.3] × [0.0, 0.74] × [-1.38, -0.72]
                val tDesk = intersectAabb(o, d, -1.5f, 0f, -1.38f, -0.3f, 0.74f, -0.72f)
                if (tDesk > 0.35f && tDesk < bestT) bestT = tDesk

                // Because rayCam.z == -1, bestT equals exact optical-axis depth z in meters.
                val idx = v * w + u
                if (bestT.isFinite() && bestT in 0.35f..4.0f) {
                    depthMm[idx] = (bestT * 1_000f).toInt().coerceIn(1, 65_535).toShort()
                    conf[idx] = 230.toByte()
                }
            }
        }
        return SensorFrame.RawDepth(
            timestampNanos = timestampNanos,
            arCorePose = pose,
            width = w,
            height = h,
            fx = fx,
            fy = fy,
            cx = cx,
            cy = cy,
            depthMillimeters = depthMm,
            confidence = conf,
            sourceMode = DepthSourceMode.RAW_DEPTH,
        )
    }

    private fun intersectAabb(
        o: Vec3, d: Vec3,
        minX: Float, minY: Float, minZ: Float,
        maxX: Float, maxY: Float, maxZ: Float,
    ): Float {
        var tMin = 0f
        var tMax = Float.POSITIVE_INFINITY
        fun slab(ov: Float, dv: Float, lo: Float, hi: Float): Boolean {
            if (abs(dv) < 1e-6f) return ov in lo..hi
            var t1 = (lo - ov) / dv
            var t2 = (hi - ov) / dv
            if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp }
            if (t1 > tMin) tMin = t1
            if (t2 < tMax) tMax = t2
            return tMin <= tMax
        }
        return if (slab(o.x, d.x, minX, maxX) && slab(o.y, d.y, minY, maxY) && slab(o.z, d.z, minZ, maxZ)) tMin else -1f
    }

    private fun lookAtQuaternion(eye: Vec3, target: Vec3): Quat {
        val fwd = (target - eye).normalized()
        val back = -fwd
        val right = Vec3.UP.cross(back).normalized()
        val up = back.cross(right).normalized()
        // Matrix columns = [right, up, back] -> Shepperd trace conversion.
        val m00 = right.x; val m01 = up.x; val m02 = back.x
        val m10 = right.y; val m11 = up.y; val m12 = back.y
        val m20 = right.z; val m21 = up.z; val m22 = back.z
        val tr = m00 + m11 + m22
        return when {
            tr > 0f -> {
                val s = sqrt(tr + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            }
            m00 > m11 && m00 > m22 -> {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            }
            m11 > m22 -> {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            }
            else -> {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }
        }.normalized()
    }

    internal fun compressZlib(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            deflater.setInput(raw)
            deflater.finish()
            val out = ByteArrayOutputStream(raw.size / 2 + 32)
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    internal fun decompressZlib(compressed: ByteArray): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(compressed)
            val out = ByteArrayOutputStream(min(compressed.size * 3 + 64, MAX_DECOMPRESSED_BYTES))
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    total += n
                    if (total > MAX_DECOMPRESSED_BYTES) {
                        throw IOException("Decompressed frame exceeds $MAX_DECOMPRESSED_BYTES byte safety cap")
                    }
                    out.write(buf, 0, n)
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        throw IOException("Truncated or invalid zlib frame payload")
                    }
                }
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}

/** Streaming crash-safe writer for `.rslg` v1 files. Not thread-safe; confine to one I/O lane. */
class SensorLogWriter(
    output: OutputStream,
    header: SensorLogHeader,
) : Closeable {
    private val out = DataOutputStream(output)
    private val scratch = ByteArrayOutputStream(4096)
    private val crc = CRC32()
    private var closed = false

    var framesWritten: Long = 0L
        private set
    var bytesWritten: Long = 0L
        private set
    var firstTimestampNanos: Long = Long.MAX_VALUE
        private set
    var lastTimestampNanos: Long = Long.MIN_VALUE
        private set

    init {
        val start = out.size().toLong()
        out.write(SensorLogCodec.HEADER_MAGIC)
        out.writeShort(header.version)
        out.writeShort(header.flags)
        out.writeLong(header.createdEpochMillis)
        writeUtf(out, header.appVersion)
        writeUtf(out, header.sessionName)
        writeUtf(out, header.deviceLabel)
        bytesWritten += (out.size().toLong() - start)
    }

    fun writeFrame(frame: SensorFrame) {
        if (closed) throw IOException("SensorLogWriter is closed")
        scratch.reset()
        DataOutputStream(scratch).use { body ->
            encodePayload(body, frame)
        }
        val raw = scratch.toByteArray()
        var flags = 0
        val stored = if (raw.size >= SensorLogCodec.COMPRESS_THRESHOLD_BYTES) {
            val deflated = SensorLogCodec.compressZlib(raw)
            if (deflated.size < raw.size) {
                flags = flags or SensorLogCodec.FLAG_ZLIB
                deflated
            } else {
                raw
            }
        } else {
            raw
        }

        crc.reset()
        crc.update(stored)
        val checksum = crc.value.toInt()
        val type = SensorFrameType.of(frame)

        out.writeByte(type.tag)
        out.writeByte(flags)
        out.writeLong(frame.timestampNanos)
        out.writeInt(stored.size)
        out.writeInt(checksum)
        out.write(stored)

        framesWritten++
        bytesWritten += (18L + stored.size.toLong())
        if (frame.timestampNanos < firstTimestampNanos) firstTimestampNanos = frame.timestampNanos
        if (frame.timestampNanos > lastTimestampNanos) lastTimestampNanos = frame.timestampNanos
    }

    fun flush() {
        if (!closed) out.flush()
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            out.writeByte(SensorLogCodec.EOF_SENTINEL)
            out.writeLong(framesWritten)
            out.writeLong(if (framesWritten > 0L) firstTimestampNanos else 0L)
            out.writeLong(if (framesWritten > 0L) lastTimestampNanos else 0L)
            out.write(SensorLogCodec.FOOTER_MAGIC)
            bytesWritten += 29L
            out.flush()
        } finally {
            out.close()
        }
    }

    private fun encodePayload(o: DataOutputStream, frame: SensorFrame) {
        when (frame) {
            is SensorFrame.VisualPose -> writePose(o, frame.arCorePose)
            is SensorFrame.PlaneBatch -> {
                o.writeInt(frame.planes.size)
                for (p in frame.planes) writePlane(o, p)
            }
            is SensorFrame.RawDepth -> {
                writePose(o, frame.arCorePose)
                o.writeInt(frame.width)
                o.writeInt(frame.height)
                o.writeFloat(frame.fx)
                o.writeFloat(frame.fy)
                o.writeFloat(frame.cx)
                o.writeFloat(frame.cy)
                o.writeByte(frame.sourceMode.ordinal)
                val count = frame.width * frame.height
                require(frame.width > 0 && frame.height > 0 &&
                    frame.depthMillimeters.size >= count && frame.confidence.size >= count) {
                    "RawDepth array length shorter than ${frame.width}x${frame.height}"
                }
                o.writeInt(count)
                for (i in 0 until count) o.writeShort(frame.depthMillimeters[i].toInt())
                o.write(frame.confidence, 0, count)
            }
            is SensorFrame.Imu -> {
                writeVec3(o, frame.accelMps2)
                writeVec3(o, frame.gyroRadPerSec)
                val mag = frame.magneticMicroTesla
                o.writeBoolean(mag != null)
                if (mag != null) writeVec3(o, mag)
            }
            is SensorFrame.Environment -> {
                writeNullableFloat(o, frame.pressureHpa)
                writeNullableFloat(o, frame.illuminanceLux)
            }
            is SensorFrame.BleAdvertisement -> {
                writeUtf(o, frame.deviceKey)
                writeUtf(o, frame.address)
                o.writeInt(frame.rssiDbm)
                writeNullableInt(o, frame.txPowerDbm)
                writeNullableInt(o, frame.manufacturerId)
                o.writeInt(frame.serviceUuids.size)
                for (u in frame.serviceUuids) writeUtf(o, u)
                writeNullableUtf(o, frame.deviceName)
            }
            is SensorFrame.WifiRssiBatch -> {
                o.writeInt(frame.readings.size)
                for ((bssid, rssi) in frame.readings) {
                    writeUtf(o, bssid)
                    o.writeInt(rssi)
                }
            }
            is SensorFrame.WifiRttRange -> {
                writeUtf(o, frame.bssid)
                o.writeFloat(frame.distanceMeters)
                o.writeFloat(frame.distanceStdDevMeters)
                o.writeInt(frame.rssiDbm)
            }
            is SensorFrame.UwbRange -> {
                writeUtf(o, frame.peerAddressHex)
                o.writeFloat(frame.distanceMeters)
                writeNullableFloat(o, frame.azimuthDegrees)
                writeNullableFloat(o, frame.elevationDegrees)
            }
            is SensorFrame.AcousticEchoProfile -> {
                o.writeInt(frame.sampleRateHz)
                o.writeFloat(frame.dopplerVariance)
                o.writeInt(frame.rangeBinsMeters.size)
                for (v in frame.rangeBinsMeters) o.writeFloat(v)
                o.writeInt(frame.correlationEnvelope.size)
                for (v in frame.correlationEnvelope) o.writeFloat(v)
            }
            is SensorFrame.HumanDetections -> {
                o.writeInt(frame.detections.size)
                for (h in frame.detections) writeHuman(o, h)
            }
        }
    }
}

/** Streaming reader for `.rslg` v1 files with CRC-32 validation and truncated-tail tolerance. */
class SensorLogReader(input: InputStream) : Closeable {
    private val inp = DataInputStream(input)
    private val crc = CRC32()
    val header: SensorLogHeader
    var sawCleanFooter: Boolean = false
        private set

    init {
        val magic = ByteArray(4)
        inp.readFully(magic)
        if (!magic.contentEquals(SensorLogCodec.HEADER_MAGIC)) {
            throw IOException("Not a RoomSense .rslg file (invalid magic header)")
        }
        val version = inp.readUnsignedShort()
        if (version != ROOMSENSE_LOG_FORMAT_VERSION) {
            throw IOException("Unsupported .rslg version $version (expected $ROOMSENSE_LOG_FORMAT_VERSION)")
        }
        val flags = inp.readUnsignedShort()
        val created = inp.readLong()
        val appVer = readUtf(inp)
        val sessionName = readUtf(inp)
        val deviceLabel = readUtf(inp)
        header = SensorLogHeader(
            version = version,
            flags = flags,
            createdEpochMillis = created,
            appVersion = appVer,
            sessionName = sessionName,
            deviceLabel = deviceLabel,
        )
    }

    /**
     * Reads the next valid [SensorFrame], or returns `null` upon clean EOF footer or safely
     * upon encountering a truncated/corrupt tail record (leaving [sawCleanFooter] `false`).
     */
    fun readNextFrame(): SensorFrame? {
        while (true) {
            val tag = inp.read()
            if (tag < 0) return null
            if (tag == SensorLogCodec.EOF_SENTINEL) {
                try {
                    inp.readLong() // frameCount
                    inp.readLong() // firstTs
                    inp.readLong() // lastTs
                    val fm = ByteArray(4)
                    inp.readFully(fm)
                    sawCleanFooter = fm.contentEquals(SensorLogCodec.FOOTER_MAGIC)
                } catch (_: EOFException) {
                    sawCleanFooter = false
                }
                return null
            }
            val type = SensorFrameType.fromTag(tag) ?: return null
            val recordFlags: Int
            val ts: Long
            val storedLen: Int
            val expectedCrc: Int
            val stored: ByteArray
            try {
                recordFlags = inp.readUnsignedByte()
                ts = inp.readLong()
                storedLen = inp.readInt()
                expectedCrc = inp.readInt()
                if (storedLen < 0 || storedLen > SensorLogCodec.MAX_STORED_PAYLOAD_BYTES) return null
                stored = ByteArray(storedLen)
                inp.readFully(stored)
            } catch (_: EOFException) {
                return null
            }

            crc.reset()
            crc.update(stored)
            if (crc.value.toInt() != expectedCrc) {
                return null
            }

            val raw = if ((recordFlags and SensorLogCodec.FLAG_ZLIB) != 0) {
                try {
                    SensorLogCodec.decompressZlib(stored)
                } catch (_: Exception) {
                    return null
                }
            } else {
                stored
            }

            return try {
                decodePayload(DataInputStream(ByteArrayInputStream(raw)), type, ts)
            } catch (_: Exception) {
                null
            }
        }
    }

    override fun close() {
        inp.close()
    }

    private fun decodePayload(i: DataInputStream, type: SensorFrameType, ts: Long): SensorFrame = when (type) {
        SensorFrameType.VISUAL_POSE -> SensorFrame.VisualPose(ts, readPose(i))
        SensorFrameType.PLANE_BATCH -> {
            val n = readBoundedCount(i)
            SensorFrame.PlaneBatch(ts, List(n) { readPlane(i) })
        }
        SensorFrameType.RAW_DEPTH -> {
            val pose = readPose(i)
            val w = i.readInt()
            val h = i.readInt()
            if (w <= 0 || h <= 0 || w.toLong() * h.toLong() > SensorLogCodec.MAX_DEPTH_PIXELS) {
                throw IOException("Invalid depth dimensions ${w}x$h")
            }
            val fx = i.readFloat(); val fy = i.readFloat()
            val cx = i.readFloat(); val cy = i.readFloat()
            val modeOrd = i.readUnsignedByte()
            val mode = DepthSourceMode.entries.getOrElse(modeOrd) { DepthSourceMode.RAW_DEPTH }
            val count = i.readInt()
            if (count != w * h) throw IOException("Depth buffer count mismatch")
            val depth = ShortArray(count) { i.readShort() }
            val conf = ByteArray(count)
            i.readFully(conf)
            SensorFrame.RawDepth(ts, pose, w, h, fx, fy, cx, cy, depth, conf, mode)
        }
        SensorFrameType.IMU -> {
            val accel = readVec3(i)
            val gyro = readVec3(i)
            val mag = if (i.readBoolean()) readVec3(i) else null
            SensorFrame.Imu(ts, accel, gyro, mag)
        }
        SensorFrameType.ENVIRONMENT -> SensorFrame.Environment(
            timestampNanos = ts,
            pressureHpa = readNullableFloat(i),
            illuminanceLux = readNullableFloat(i),
        )
        SensorFrameType.BLE_ADVERTISEMENT -> {
            val key = readUtf(i)
            val addr = readUtf(i)
            val rssi = i.readInt()
            val tx = readNullableInt(i)
            val mfg = readNullableInt(i)
            val nUuids = readBoundedCount(i)
            val uuids = List(nUuids) { readUtf(i) }
            val name = readNullableUtf(i)
            SensorFrame.BleAdvertisement(ts, key, addr, rssi, tx, mfg, uuids, name)
        }
        SensorFrameType.WIFI_RSSI_BATCH -> {
            val n = readBoundedCount(i)
            SensorFrame.WifiRssiBatch(ts, List(n) { readUtf(i) to i.readInt() })
        }
        SensorFrameType.WIFI_RTT_RANGE -> SensorFrame.WifiRttRange(
            timestampNanos = ts,
            bssid = readUtf(i),
            distanceMeters = i.readFloat(),
            distanceStdDevMeters = i.readFloat(),
            rssiDbm = i.readInt(),
        )
        SensorFrameType.UWB_RANGE -> SensorFrame.UwbRange(
            timestampNanos = ts,
            peerAddressHex = readUtf(i),
            distanceMeters = i.readFloat(),
            azimuthDegrees = readNullableFloat(i),
            elevationDegrees = readNullableFloat(i),
        )
        SensorFrameType.ACOUSTIC_ECHO_PROFILE -> {
            val sr = i.readInt()
            val doppler = i.readFloat()
            val nBins = readBoundedCount(i)
            val bins = FloatArray(nBins) { i.readFloat() }
            val nEnv = readBoundedCount(i)
            val env = FloatArray(nEnv) { i.readFloat() }
            SensorFrame.AcousticEchoProfile(ts, sr, bins, env, doppler)
        }
        SensorFrameType.HUMAN_DETECTIONS -> {
            val n = readBoundedCount(i)
            SensorFrame.HumanDetections(ts, List(n) { readHuman(i) })
        }
    }
}

private fun writeUtf(o: DataOutputStream, value: String) {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    val len = min(bytes.size, SensorLogCodec.MAX_STRING_BYTES)
    o.writeShort(len)
    o.write(bytes, 0, len)
}

private fun readUtf(i: DataInputStream): String {
    val len = i.readUnsignedShort()
    if (len > SensorLogCodec.MAX_STRING_BYTES) throw IOException("String length $len exceeds cap")
    val bytes = ByteArray(len)
    i.readFully(bytes)
    return String(bytes, StandardCharsets.UTF_8)
}

private fun writeNullableUtf(o: DataOutputStream, value: String?) {
    o.writeBoolean(value != null)
    if (value != null) writeUtf(o, value)
}

private fun readNullableUtf(i: DataInputStream): String? = if (i.readBoolean()) readUtf(i) else null

private fun writeNullableInt(o: DataOutputStream, value: Int?) {
    o.writeBoolean(value != null)
    if (value != null) o.writeInt(value)
}

private fun readNullableInt(i: DataInputStream): Int? = if (i.readBoolean()) i.readInt() else null

private fun writeNullableFloat(o: DataOutputStream, value: Float?) {
    o.writeBoolean(value != null)
    if (value != null) o.writeFloat(value)
}

private fun readNullableFloat(i: DataInputStream): Float? = if (i.readBoolean()) i.readFloat() else null

private fun readBoundedCount(i: DataInputStream): Int {
    val n = i.readInt()
    if (n < 0 || n > SensorLogCodec.MAX_LIST_SIZE) throw IOException("List count $n out of bounds")
    return n
}

private fun writeVec3(o: DataOutputStream, v: Vec3) {
    o.writeFloat(v.x); o.writeFloat(v.y); o.writeFloat(v.z)
}

private fun readVec3(i: DataInputStream): Vec3 = Vec3(i.readFloat(), i.readFloat(), i.readFloat())

private fun writePose(o: DataOutputStream, p: Pose3D) {
    writeVec3(o, p.position)
    o.writeFloat(p.rotation.x); o.writeFloat(p.rotation.y)
    o.writeFloat(p.rotation.z); o.writeFloat(p.rotation.w)
    o.writeLong(p.timestampNanos)
    o.writeByte(p.frameId.ordinal)
    o.writeByte(p.trackingQuality.ordinal)
}

private fun readPose(i: DataInputStream): Pose3D {
    val pos = readVec3(i)
    val rot = Quat(i.readFloat(), i.readFloat(), i.readFloat(), i.readFloat())
    val ts = i.readLong()
    val frameId = FrameId.entries.getOrElse(i.readUnsignedByte()) { FrameId.ARCORE_WORLD }
    val quality = TrackingQuality.entries.getOrElse(i.readUnsignedByte()) { TrackingQuality.TRACKING }
    return Pose3D(pos, rot, ts, frameId, quality)
}

private fun writePlane(o: DataOutputStream, p: DetectedPlane) {
    o.writeInt(p.id)
    o.writeByte(p.category.ordinal)
    writePose(o, p.centerPose)
    o.writeFloat(p.extentX)
    o.writeFloat(p.extentZ)
    o.writeInt(p.polygonXZ.size)
    for (v in p.polygonXZ) o.writeFloat(v)
    o.writeLong(p.lastUpdatedNanos)
}

private fun readPlane(i: DataInputStream): DetectedPlane {
    val id = i.readInt()
    val cat = PlaneCategory.entries.getOrElse(i.readUnsignedByte()) { PlaneCategory.HORIZONTAL_SURFACE }
    val pose = readPose(i)
    val ex = i.readFloat(); val ez = i.readFloat()
    val polyN = readBoundedCount(i)
    val poly = List(polyN) { i.readFloat() }
    val ts = i.readLong()
    return DetectedPlane(id, cat, pose, ex, ez, poly, ts)
}

private fun writeHuman(o: DataOutputStream, h: HumanPresenceModel) {
    writeUtf(o, h.trackId)
    o.writeByte(h.kind.ordinal)
    writePose(o, h.rootPose)
    writeUtf(o, h.postureLabel)
    o.writeFloat(h.confidence)
    o.writeFloat(h.haloRadiusMeters)
    o.writeInt(h.landmarksGrid.size)
    for (v in h.landmarksGrid) writeVec3(o, v)
    o.writeInt(h.landmarksRoom.size)
    for (v in h.landmarksRoom) writeVec3(o, v)
    o.writeFloat(h.estimatedHeightMeters)
    writeUtf(o, h.sourceSummary)
    o.writeBoolean(h.isOccluded)
    o.writeLong(h.lastSeenNanos)
}

private fun readHuman(i: DataInputStream): HumanPresenceModel {
    val id = readUtf(i)
    val kind = HumanPresenceKind.entries.getOrElse(i.readUnsignedByte()) { HumanPresenceKind.LINE_OF_SIGHT_POSE }
    val pose = readPose(i)
    val posture = readUtf(i)
    val conf = i.readFloat()
    val halo = i.readFloat()
    val nGrid = readBoundedCount(i)
    val gridLm = List(nGrid) { readVec3(i) }
    val nRoom = readBoundedCount(i)
    val roomLm = List(nRoom) { readVec3(i) }
    val height = i.readFloat()
    val summary = readUtf(i)
    val occ = i.readBoolean()
    val last = i.readLong()
    return HumanPresenceModel(id, kind, pose, posture, conf, halo, gridLm, roomLm, height, summary, occ, last)
}
