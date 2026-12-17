package com.roomsense.sensor.acoustic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class FmcwChirpAndCompressorTest {

    @Test
    fun `chirp uses zero-tapered Tukey endpoints and clamps sweep below Nyquist`() {
        val cfg48 = AcousticConfig(sampleRateHz = 48_000, bandPreset = AcousticBandPreset.WIDE_17_22)
        val tpl48 = FmcwChirpGenerator.generate(cfg48)
        assertEquals(0f, tpl48.txUnit.first(), 1e-5f)
        assertEquals(0f, tpl48.txUnit.last(), 1e-5f)
        assertEquals(1152, tpl48.chirpSamples)
        assertEquals(4800, tpl48.frameSamples)

        // At 44.1 kHz, 22 kHz would approach Nyquist (22.05 kHz); must clamp to <= 0.46 * 44100 ≈ 20.286 kHz.
        val cfg44 = AcousticConfig(sampleRateHz = 44_100, bandPreset = AcousticBandPreset.WIDE_17_22)
        assertTrue(cfg44.effectiveEndHz <= 44_100f * 0.46f + 1f)
        assertTrue(cfg44.effectiveStartHz <= cfg44.effectiveEndHz - 1_499f)
    }

    @Test
    fun `recovers two target ranges under strong low-frequency speech hum and noise`() {
        val config = AcousticConfig(
            sampleRateHz = 48_000,
            bandPreset = AcousticBandPreset.STANDARD_18_21_5,
            directPathOffsetMeters = 0.06f,
            temperatureCelsius = 20f,
        )
        val template = FmcwChirpGenerator.generate(config)
        val compressor = FmcwPulseCompressor(config, template)

        val bufLen = 6400
        val rx = FloatArray(bufLen)
        val rng = Random(42L)
        // Inject heavy out-of-band low-frequency hum + speech-band tones (amplitude 0.35!) + mild white noise.
        for (i in 0 until bufLen) {
            val t = i / 48_000.0
            rx[i] = (
                0.20 * sin(2.0 * PI * 180.0 * t) +
                    0.15 * sin(2.0 * PI * 920.0 * t) +
                    0.008 * rng.nextGaussian()
                ).toFloat()
        }

        val c = config.speedOfSoundMps
        val directStart = 420
        val target1Meters = 1.25f
        val target2Meters = 3.15f
        val lag1 = ((target1Meters - config.directPathOffsetMeters) * 2f * 48_000f / c).roundToInt()
        val lag2 = ((target2Meters - config.directPathOffsetMeters) * 2f * 48_000f / c).roundToInt()

        addChirp(rx, template.txUnit, directStart, gain = 0.70f)
        addChirp(rx, template.txUnit, directStart + lag1, gain = 0.14f)
        addChirp(rx, template.txUnit, directStart + lag2, gain = 0.09f)

        val frame = compressor.compressLinearBuffer(rx)
        assertNotNull(frame)
        val f = frame!!
        assertTrue("Expected strong direct-path SNR, got ${f.directSnrDb}", f.directSnrDb > 30f)
        assertEquals(directStart.toFloat(), f.directPeakLagSamples, 0.5f)
        assertEquals(0.70f, f.directPeakAmplitude, 0.05f)

        val near1 = f.peaks.minByOrNull { abs(it.rangeMeters - target1Meters) }
        val near2 = f.peaks.minByOrNull { abs(it.rangeMeters - target2Meters) }
        assertNotNull(near1)
        assertNotNull(near2)
        assertEquals("Expected zero false direct-path sidelobe ghost peaks: ${f.peaks}", 2, f.peaks.size)
        assertTrue("Target 1 error too large: got ${near1!!.rangeMeters}", abs(near1.rangeMeters - target1Meters) < 0.025f)
        assertTrue("Target 2 error too large: got ${near2!!.rangeMeters}", abs(near2.rangeMeters - target2Meters) < 0.025f)
    }

    @Test
    fun `adaptive CFAR guard detects both targets across all band presets and 44_1 kHz`() {
        val cases = listOf(
            48_000 to AcousticBandPreset.WIDE_17_22,
            48_000 to AcousticBandPreset.QUIET_19_22,
            44_100 to AcousticBandPreset.STANDARD_18_21_5,
        )
        for ((fs, preset) in cases) {
            val cfg = AcousticConfig(sampleRateHz = fs, bandPreset = preset, directPathOffsetMeters = 0.06f)
            val tpl = FmcwChirpGenerator.generate(cfg)
            val comp = FmcwPulseCompressor(cfg, tpl)
            val rx = FloatArray(6000)
            val c = cfg.speedOfSoundMps
            addChirp(rx, tpl.txUnit, 420, 0.70f)
            addChirp(rx, tpl.txUnit, 420 + ((1.25f - 0.06f) * 2f * fs / c).roundToInt(), 0.14f)
            addChirp(rx, tpl.txUnit, 420 + ((3.15f - 0.06f) * 2f * fs / c).roundToInt(), 0.09f)
            val f = comp.compressLinearBuffer(rx)
            assertNotNull("Expected frame for $fs/$preset", f)
            assertEquals("Expected 2 clean peaks for $fs/$preset, got ${f!!.peaks}", 2, f.peaks.size)
        }
    }

    @Test
    fun `overlap-save streaming captures chirp straddling consecutive PRI chunk boundaries`() {
        val config = AcousticConfig(sampleRateHz = 48_000, directPathOffsetMeters = 0.06f)
        val template = FmcwChirpGenerator.generate(config)
        val compressor = FmcwPulseCompressor(config, template)
        val pri = template.frameSamples // 4800

        // Place periodic chirps starting near sample 4500 of each PRI so every chirp crosses a chunk boundary.
        val stream = FloatArray(pri * 4)
        val targetMeters = 2.00f
        val lag = ((targetMeters - config.directPathOffsetMeters) * 2f * 48_000f / config.speedOfSoundMps).roundToInt()
        for (p in 0 until 4) {
            val base = p * pri + 4500
            addChirp(stream, template.txUnit, base, gain = 0.65f)
            addChirp(stream, template.txUnit, base + lag, gain = 0.12f)
        }

        val outputs = mutableListOf<CompressedEchoFrame>()
        for (cIdx in 0 until 4) {
            val chunk = stream.copyOfRange(cIdx * pri, (cIdx + 1) * pri)
            val out = compressor.processChunk(chunk, null, (cIdx + 1) * 100_000_000L)
            if (out != null) outputs.add(out)
        }

        assertTrue("Expected at least 2 straddling pings decoded, got ${outputs.size}", outputs.size >= 2)
        val detected = outputs.last().peaks.any { abs(it.rangeMeters - targetMeters) < 0.03f }
        assertTrue("Expected 2.0 m echo across chunk boundary", detected)
    }

    @Test
    fun `reports low direct SNR on pure noise when speaker is muted`() {
        val config = AcousticConfig(sampleRateHz = 48_000)
        val compressor = FmcwPulseCompressor(config)
        val rng = Random(7L)
        val noise = FloatArray(6000) { (rng.nextGaussian() * 0.002).toFloat() }
        val frame = compressor.compressLinearBuffer(noise)
        if (frame != null) {
            assertTrue("Muted noise SNR should stay below 12 dB, got ${frame.directSnrDb}", frame.directSnrDb < 12f)
        }
    }

    @Test
    fun `dual-mic TDOA estimates positive right-side azimuth`() {
        val config = AcousticConfig(
            sampleRateHz = 48_000,
            useDualMicAzimuth = true,
            dualMicBaselineMeters = 0.14f,
            directPathOffsetMeters = 0.06f,
        )
        val template = FmcwChirpGenerator.generate(config)
        val compressor = FmcwPulseCompressor(config, template)
        val c = config.speedOfSoundMps

        val len = 6000
        val left = FloatArray(len)
        val right = FloatArray(len)
        val direct = 400
        val targetM = 1.80f
        val lagL = ((targetM - config.directPathOffsetMeters) * 2f * 48_000f / c).roundToInt()
        // Target at +30 deg right: reaches right mic earlier by (baseline * sin(30°) / c) * fs ≈ 9.8 samples.
        val expectedAngleRad = (30.0 * PI / 180.0)
        val tdoaSamples = (config.dualMicBaselineMeters * sin(expectedAngleRad) / c * 48_000.0).roundToInt()

        addChirp(left, template.txUnit, direct, 0.70f)
        addChirp(right, template.txUnit, direct, 0.70f)
        addChirp(left, template.txUnit, direct + lagL, 0.18f)
        addChirp(right, template.txUnit, direct + lagL - tdoaSamples, 0.18f)

        val frame = compressor.compressLinearBuffer(left, right)
        assertNotNull(frame)
        val peak = frame!!.peaks.firstOrNull { abs(it.rangeMeters - targetM) < 0.05f }
        assertNotNull("Expected target peak near $targetM m", peak)
        assertNotNull("Expected dual-mic azimuth estimate", peak!!.azimuthRad)
        val estDeg = (peak.azimuthRad!! * 180.0 / PI).toFloat()
        assertEquals(30f, estDeg, 5.5f)
    }

    private fun addChirp(dst: FloatArray, chirp: FloatArray, start: Int, gain: Float) {
        for (i in chirp.indices) {
            val idx = start + i
            if (idx in dst.indices) {
                dst[idx] += chirp[i] * gain
            }
        }
    }
}
