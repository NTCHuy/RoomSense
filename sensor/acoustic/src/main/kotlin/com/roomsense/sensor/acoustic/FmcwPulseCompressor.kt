package com.roomsense.sensor.acoustic

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure-JVM overlap-save FMCW pulse compressor using complex analytic FFT matched filtering.
 *
 * Key design choices for smartphone near-ultrasound echolocation:
 * 1. **Exact linear correlation without latency calibration:** concatenates `prevTail` with each
 *    incoming PRI chunk so a chirp straddling any buffer boundary is captured intact, then locks
 *    `t = 0` onto the strongest direct speaker-to-microphone arrival (`τ_direct`).
 * 2. **In-band positive-frequency FFT masking:** zeroes all bins outside `[f0 − 400 Hz, f1 + 400 Hz]`
 *    before IFFT, completely rejecting human speech, room rumble, and 50/60 Hz hum without storing
 *    or inspecting audible frequencies.
 * 3. **Analytic I/Q envelope + sub-sample interpolation:** outputs a smooth, carrier-ripple-free
 *    envelope and quadratic-interpolated peak ranges, plus direct-path phase-aligned complex bins
 *    for [MicroDopplerTracker].
 * 4. **1D CA-CFAR peak extraction:** suppresses range sidelobes and adaptive room reverberation
 *    while optionally refining horizontal azimuth via dual-mic TDOA on stereo captures.
 *
 * Single-threaded (owned by `@AudioDspExecutor`); all scratch arrays are pre-allocated and reused.
 */
class FmcwPulseCompressor(
    val config: AcousticConfig,
    val template: FmcwChirpTemplate = FmcwChirpGenerator.generate(config),
) {
    val sampleRateHz: Int = template.sampleRateHz
    val frameSamples: Int = template.frameSamples
    val chirpSamples: Int = template.chirpSamples
    private val speedOfSound: Float = config.speedOfSoundMps
    private val metersPerSample: Float = speedOfSound / (2f * sampleRateHz)

    private val minEchoLag: Int =
        ((config.minRangeMeters - config.directPathOffsetMeters).coerceAtLeast(0.08f) / metersPerSample)
            .toInt()
            .coerceAtLeast(8)
    private val maxEchoLag: Int =
        ceil(((config.maxRangeMeters - config.directPathOffsetMeters).coerceAtLeast(0.5f) / metersPerSample).toDouble())
            .toInt()
            .coerceAtLeast(minEchoLag + 32)
    private val echoWindowLen: Int = maxEchoLag - minEchoLag + 1

    /** Number of trailing samples retained between consecutive PRI chunks for overlap-save. */
    val tailSamples: Int = maxEchoLag + chirpSamples + 128
    private val workLen: Int = tailSamples + frameSamples
    val fftSize: Int = Radix2Fft.nextPowerOfTwo(workLen)
    private val fft = Radix2Fft(fftSize)

    // Conjugated, band-masked FFT of the analytic chirp template h[n] = refReal + j * refImag.
    private val refConjRe = DoubleArray(fftSize)
    private val refConjIm = DoubleArray(fftSize)
    private val bandBinMin: Int
    private val bandBinMax: Int

    // Pre-allocated streaming buffers
    private val prevTailLeft = FloatArray(tailSamples)
    private val prevTailRight = FloatArray(tailSamples)
    private val workLeft = FloatArray(workLen)
    private val workRight = FloatArray(workLen)
    private var hasPrevTail = false
    private var totalSamplesReceived = 0L
    private var lastDirectAbsSample = Long.MIN_VALUE / 4

    // Pre-allocated FFT & CFAR scratch buffers
    private val bufRe = DoubleArray(fftSize)
    private val bufIm = DoubleArray(fftSize)
    private val rightRe = DoubleArray(fftSize)
    private val rightIm = DoubleArray(fftSize)
    private val envSortScratch = DoubleArray(echoWindowLen)
    private val echoEnvScratch = DoubleArray(echoWindowLen)
    private val prefixSum = DoubleArray(echoWindowLen + 1)

    // Fixed uniform output range grid
    private val profileBinCount: Int = config.profileBinCount.coerceIn(32, 512)
    private val rangeGrid = FloatArray(profileBinCount) { i ->
        config.minRangeMeters + (config.maxRangeMeters - config.minRangeMeters) *
            (i.toFloat() / (profileBinCount - 1).coerceAtLeast(1))
    }

    init {
        for (n in 0 until chirpSamples) {
            refConjRe[n] = template.refReal[n]
            refConjIm[n] = template.refImag[n]
        }
        fft.forward(refConjRe, refConjIm)
        val marginHz = 400.0
        val minK = floor(((template.startHz - marginHz).coerceAtLeast(1_000.0)) * fftSize / sampleRateHz).toInt()
            .coerceIn(1, fftSize / 2 - 2)
        val maxK = ceil(((template.endHz + marginHz).coerceAtMost(sampleRateHz * 0.49)) * fftSize / sampleRateHz).toInt()
            .coerceIn(minK + 1, fftSize / 2 - 1)
        bandBinMin = minK
        bandBinMax = maxK

        for (k in 0 until fftSize) {
            if (k in bandBinMin..bandBinMax) {
                refConjIm[k] = -refConjIm[k] // conj(H[k])
            } else {
                refConjRe[k] = 0.0
                refConjIm[k] = 0.0
            }
        }
    }

    fun reset() {
        hasPrevTail = false
        totalSamplesReceived = 0L
        lastDirectAbsSample = Long.MIN_VALUE / 4
        Arrays.fill(prevTailLeft, 0f)
        Arrays.fill(prevTailRight, 0f)
    }

    /**
     * Ingests one newly captured mono/stereo chunk (typically length [frameSamples]) normalized to
     * `[-1, 1]` and returns a [CompressedEchoFrame] whenever a synchronized ping is available.
     *
     * Returns `null` during the initial warm-up chunk or if a boundary-straddling ping was already
     * emitted by the immediately preceding chunk.
     */
    fun processChunk(
        leftChunk: FloatArray,
        rightChunk: FloatArray? = null,
        chunkEndTimestampNanos: Long,
        chunkLength: Int = leftChunk.size,
    ): CompressedEchoFrame? {
        if (chunkLength <= 0) return null
        val len = chunkLength.coerceAtMost(frameSamples)
        val hasRight = rightChunk != null && rightChunk.size >= len && config.useDualMicAzimuth

        if (!hasPrevTail) {
            if (len >= tailSamples) {
                System.arraycopy(leftChunk, len - tailSamples, prevTailLeft, 0, tailSamples)
                if (hasRight) {
                    System.arraycopy(rightChunk!!, len - tailSamples, prevTailRight, 0, tailSamples)
                }
                hasPrevTail = true
            }
            totalSamplesReceived += len
            return null
        }

        val totalLen = tailSamples + len
        val bufferStartAbs = totalSamplesReceived - tailSamples
        System.arraycopy(prevTailLeft, 0, workLeft, 0, tailSamples)
        System.arraycopy(leftChunk, 0, workLeft, tailSamples, len)
        if (hasRight) {
            System.arraycopy(prevTailRight, 0, workRight, 0, tailSamples)
            System.arraycopy(rightChunk!!, 0, workRight, tailSamples, len)
        }

        // Slide tail forward for the next call
        System.arraycopy(workLeft, totalLen - tailSamples, prevTailLeft, 0, tailSamples)
        if (hasRight) {
            System.arraycopy(workRight, totalLen - tailSamples, prevTailRight, 0, tailSamples)
        }
        totalSamplesReceived += len

        // Search strictly inside [0, len) so every chirp is visited once with the full echo window ahead.
        val searchEnd = len.coerceAtMost(totalLen - chirpSamples - maxEchoLag)
        if (searchEnd <= 2) return null

        val frame = compressLinearBuffer(
            left = workLeft,
            right = if (hasRight) workRight else null,
            sampleCount = totalLen,
            directSearchStart = 0,
            directSearchEnd = searchEnd,
            timestampNanos = chunkEndTimestampNanos,
        ) ?: return null

        val absLag = bufferStartAbs + frame.directPeakLagSamples.roundToInt()
        if (absLag - lastDirectAbsSample < frameSamples / 2) {
            // Same ping straddling the PRI boundary — skip duplicate.
            return null
        }
        lastDirectAbsSample = absLag

        // Re-anchor timestamp to the actual direct-path emission instant inside this buffer.
        val samplesBeforeChunkEnd = (totalLen - frame.directPeakLagSamples).coerceAtLeast(0f)
        val pingTimestampNanos = chunkEndTimestampNanos -
            ((samplesBeforeChunkEnd / sampleRateHz.toDouble()) * 1_000_000_000.0).toLong()

        return CompressedEchoFrame(
            timestampNanos = pingTimestampNanos,
            sampleRateHz = frame.sampleRateHz,
            directPeakLagSamples = frame.directPeakLagSamples,
            directPeakAmplitude = frame.directPeakAmplitude,
            directSnrDb = frame.directSnrDb,
            noiseFloor = frame.noiseFloor,
            rangeBinsMeters = frame.rangeBinsMeters,
            envelopeSnrDb = frame.envelopeSnrDb,
            normalizedEnvelope = frame.normalizedEnvelope,
            rawBinMagnitude = frame.rawBinMagnitude,
            alignedBinReal = frame.alignedBinReal,
            alignedBinImag = frame.alignedBinImag,
            peaks = frame.peaks,
            usedDualMic = frame.usedDualMic,
            processingTimeMs = frame.processingTimeMs,
        )
    }

    /**
     * Stateless single-buffer pulse compression (useful for deterministic unit tests and offline
     * buffer replay). Requires `sampleCount <= fftSize` and enough trailing room after
     * [directSearchEnd] for `maxEchoLag + chirpSamples`.
     */
    fun compressLinearBuffer(
        left: FloatArray,
        right: FloatArray? = null,
        sampleCount: Int = left.size,
        directSearchStart: Int = 0,
        directSearchEnd: Int = (sampleCount - chirpSamples - maxEchoLag).coerceAtLeast(0),
        timestampNanos: Long = 0L,
    ): CompressedEchoFrame? {
        val t0 = System.nanoTime()
        val nValid = sampleCount.coerceAtMost(left.size).coerceAtMost(fftSize)
        val maxSearch = (nValid - chirpSamples - maxEchoLag).coerceAtMost(directSearchEnd)
        val minSearch = directSearchStart.coerceIn(0, maxSearch.coerceAtLeast(0))
        if (maxSearch <= minSearch + 1) return null

        // 1. FFT matched filter on primary (left/mono) channel
        correlateInPlace(left, nValid, bufRe, bufIm)

        // 2. Locate strongest direct speaker-to-microphone arrival inside [minSearch, maxSearch)
        var bestIdx = minSearch
        var bestMagSq = -1.0
        for (i in minSearch until maxSearch) {
            val re = bufRe[i]
            val im = bufIm[i]
            val m2 = re * re + im * im
            if (m2 > bestMagSq) {
                bestMagSq = m2
                bestIdx = i
            }
        }
        val directMagInt = kotlin.math.sqrt(bestMagSq.coerceAtLeast(0.0))
        if (directMagInt <= 1e-9) return null

        val directDelta = parabolicOffset(bufRe, bufIm, bestIdx, minSearch, maxSearch - 1)
        val directLagExact = bestIdx + directDelta
        val directPhase = atan2(bufIm[bestIdx], bufRe[bestIdx])
        val rotCos = cos(-directPhase)
        val rotSin = sin(-directPhase)

        // 3. Extract echo-window envelope & compute robust median noise floor
        var windowMax = 1e-9
        for (k in 0 until echoWindowLen) {
            val idx = bestIdx + minEchoLag + k
            val mag = hypot(bufRe[idx], bufIm[idx])
            echoEnvScratch[k] = mag
            envSortScratch[k] = mag
            if (mag > windowMax) windowMax = mag
        }
        Arrays.sort(envSortScratch, 0, echoWindowLen)
        val rawMedian = envSortScratch[echoWindowLen / 2]
        // Floor prevents log10(0) on noiseless synthetic buffers while staying tiny (~ -100 dB).
        val noiseFloor = rawMedian.coerceAtLeast(1e-5)
        val directSnrDb = (20.0 * log10((directMagInt / noiseFloor).coerceAtLeast(1.0))).toFloat()

        // 4. Optional secondary (right) channel correlation for dual-mic TDOA azimuth hints
        val useRight = right != null && right.size >= nValid && config.useDualMicAzimuth
        if (useRight) {
            correlateInPlace(right!!, nValid, rightRe, rightIm)
        }

        // 5. Prefix-sum 1D CA-CFAR peak detection across echo window
        prefixSum[0] = 0.0
        for (k in 0 until echoWindowLen) {
            prefixSum[k + 1] = prefixSum[k] + echoEnvScratch[k]
        }

        // Scale CFAR guard & NMS half-width from theoretical range resolution and window taper so
        // narrower sweeps (e.g. 19–22 kHz or 44.1 kHz Nyquist-clamped) never self-mask in training cells.
        val guardMeters = (config.theoreticalResolutionMeters * (1.1f + 0.5f * config.tukeyAlpha))
            .coerceIn(0.05f, 0.14f)
        val nmsMeters = (guardMeters * 0.9f).coerceIn(0.055f, 0.13f)
        val guard = (guardMeters / metersPerSample).toInt().coerceIn(4, 64)
        val train = (0.100f / metersPerSample).toInt().coerceIn(8, 64)
        val nmsRadius = (nmsMeters / metersPerSample).toInt().coerceIn(5, 64)
        val minEchoLinearFromSnr = noiseFloor * Math.pow(10.0, config.minEchoSnrDb / 20.0)
        val minEchoLinearFromDirect = directMagInt * MIN_ECHO_TO_DIRECT_RATIO
        val minAbsThreshold = maxOf(minEchoLinearFromSnr, minEchoLinearFromDirect)
        val cfarMul = config.cfarMultiplier.toDouble()

        // Ensure the direct-path mainlobe/first-sidelobe is cleared when bandwidth narrows (e.g. 44.1 kHz).
        val minEchoRangeMeters = maxOf(
            config.minRangeMeters,
            config.directPathOffsetMeters + guardMeters * 2.3f,
        )
        val candidates = ArrayList<AcousticEchoPeak>(16)
        for (k in 1 until echoWindowLen - 1) {
            val v = echoEnvScratch[k]
            if (v < minAbsThreshold) continue

            // Local maximum check over ±nmsRadius
            val loNms = (k - nmsRadius).coerceAtLeast(0)
            val hiNms = (k + nmsRadius).coerceAtMost(echoWindowLen - 1)
            var isLocalMax = true
            for (j in loNms..hiNms) {
                if (j == k) continue
                if (echoEnvScratch[j] > v || (echoEnvScratch[j] == v && j < k)) {
                    isLocalMax = false
                    break
                }
            }
            if (!isLocalMax) continue

            // Leading & lagging training cells excluding guard zone
            val leftStart = (k - guard - train).coerceAtLeast(0)
            val leftEnd = (k - guard).coerceAtLeast(leftStart)
            val rightStart = (k + guard + 1).coerceAtMost(echoWindowLen)
            val rightEnd = (k + guard + 1 + train).coerceAtMost(echoWindowLen)
            val count = (leftEnd - leftStart) + (rightEnd - rightStart)
            if (count >= 4) {
                val sum = (prefixSum[leftEnd] - prefixSum[leftStart]) +
                    (prefixSum[rightEnd] - prefixSum[rightStart])
                val trainMean = (sum / count).coerceAtLeast(noiseFloor)
                if (v < cfarMul * trainMean) continue
            }

            val absIdx = bestIdx + minEchoLag + k
            val sub = parabolicOffset(bufRe, bufIm, absIdx, bestIdx + minEchoLag, bestIdx + maxEchoLag)
            val relLag = (minEchoLag + k + sub - directDelta).toFloat()
            val rangeM = relLag * metersPerSample + config.directPathOffsetMeters
            if (rangeM !in minEchoRangeMeters..config.maxRangeMeters) continue

            val re = bufRe[absIdx]
            val im = bufIm[absIdx]
            val alignedRe = re * rotCos - im * rotSin
            val alignedIm = re * rotSin + im * rotCos
            val snrDb = (20.0 * log10((v / noiseFloor).coerceAtLeast(1.0))).toFloat()

            val azimuth = if (useRight) {
                estimateDualMicAzimuth(absIdx, sub, nValid)
            } else {
                null
            }

            candidates.add(
                AcousticEchoPeak(
                    rangeMeters = rangeM,
                    relativeAmplitude = (v / directMagInt).toFloat().coerceIn(0f, 1f),
                    snrDb = snrDb,
                    relativeLagSamples = relLag,
                    alignedPhaseRad = atan2(alignedIm, alignedRe).toFloat(),
                    azimuthRad = azimuth,
                ),
            )
        }
        candidates.sortByDescending { it.snrDb }
        val topPeaks = if (candidates.size <= config.maxPeaksPerPing) {
            candidates
        } else {
            candidates.subList(0, config.maxPeaksPerPing).toList()
        }

        // 6. Resample into fixed uniform profile bins (with mild TVG clamping for display legibility)
        val envSnrDb = FloatArray(profileBinCount)
        val normEnv = FloatArray(profileBinCount)
        val rawMag = FloatArray(profileBinCount)
        val alignedReal = FloatArray(profileBinCount)
        val alignedImag = FloatArray(profileBinCount)
        val displayScale = maxOf(windowMax, minEchoLinearFromSnr).coerceAtLeast(1e-6)
        val binStepLag = (echoWindowLen.toFloat() / profileBinCount).coerceAtLeast(1f)
        val halfWin = (binStepLag * 0.5f).toInt().coerceAtLeast(0)

        for (b in 0 until profileBinCount) {
            val r = rangeGrid[b]
            val targetRel = ((r - config.directPathOffsetMeters) / metersPerSample).roundToInt()
                .coerceIn(minEchoLag, maxEchoLag)
            val lo = (targetRel - halfWin).coerceAtLeast(minEchoLag)
            val hi = (targetRel + halfWin).coerceAtMost(maxEchoLag)
            // Pick strongest sample within the bin so narrow echoes are never blurred out.
            var peakRel = targetRel
            var peakM = -1.0
            for (rel in lo..hi) {
                val m = echoEnvScratch[rel - minEchoLag]
                if (m > peakM) {
                    peakM = m
                    peakRel = rel
                }
            }
            val absIdx = bestIdx + peakRel
            val re = bufRe[absIdx]
            val im = bufIm[absIdx]
            rawMag[b] = peakM.toFloat()
            alignedReal[b] = (re * rotCos - im * rotSin).toFloat()
            alignedImag[b] = (re * rotSin + im * rotCos).toFloat()
            envSnrDb[b] = (20.0 * log10((peakM / noiseFloor).coerceAtLeast(1.0))).toFloat()
            normEnv[b] = (peakM / displayScale).toFloat().coerceIn(0f, 1f)
        }

        val elapsedMs = ((System.nanoTime() - t0) / 1_000_000.0).toFloat()
        return CompressedEchoFrame(
            timestampNanos = timestampNanos,
            sampleRateHz = sampleRateHz,
            directPeakLagSamples = directLagExact.toFloat(),
            directPeakAmplitude = directMagInt.toFloat(),
            directSnrDb = directSnrDb,
            noiseFloor = noiseFloor.toFloat(),
            rangeBinsMeters = rangeGrid.copyOf(),
            envelopeSnrDb = envSnrDb,
            normalizedEnvelope = normEnv,
            rawBinMagnitude = rawMag,
            alignedBinReal = alignedReal,
            alignedBinImag = alignedImag,
            peaks = topPeaks,
            usedDualMic = useRight,
            processingTimeMs = elapsedMs,
        )
    }

    private fun correlateInPlace(signal: FloatArray, nValid: Int, outRe: DoubleArray, outIm: DoubleArray) {
        for (i in 0 until nValid) {
            outRe[i] = signal[i].toDouble()
            outIm[i] = 0.0
        }
        Arrays.fill(outRe, nValid, fftSize, 0.0)
        Arrays.fill(outIm, nValid, fftSize, 0.0)

        fft.forward(outRe, outIm)
        // Zero everything outside [bandBinMin, bandBinMax] and multiply by conj(H[k]).
        Arrays.fill(outRe, 0, bandBinMin, 0.0)
        Arrays.fill(outIm, 0, bandBinMin, 0.0)
        for (k in bandBinMin..bandBinMax) {
            val xr = outRe[k]
            val xi = outIm[k]
            val hr = refConjRe[k]
            val hi = refConjIm[k]
            outRe[k] = xr * hr - xi * hi
            outIm[k] = xr * hi + xi * hr
        }
        Arrays.fill(outRe, bandBinMax + 1, fftSize, 0.0)
        Arrays.fill(outIm, bandBinMax + 1, fftSize, 0.0)

        fft.inverse(outRe, outIm)
    }

    /**
     * Estimates horizontal azimuth `θ` from the inter-channel arrival time difference between the
     * left (`-X`) and right (`+X`) compressed envelopes around [leftAbsIdx].
     *
     * A target on the right (`+X`, `θ > 0`) reaches the right mic earlier than the left mic, so
     * `sin(θ) = (τ_L − τ_R) * c / (baseline * f_s)`.
     */
    private fun estimateDualMicAzimuth(leftAbsIdx: Int, leftSub: Double, nValid: Int): Float? {
        val baseline = config.dualMicBaselineMeters.coerceIn(0.03f, 0.30f)
        val maxTdoaSamples = ceil((baseline / speedOfSound) * sampleRateHz.toDouble()).toInt() + 2
        val lo = (leftAbsIdx - maxTdoaSamples).coerceAtLeast(1)
        val hi = (leftAbsIdx + maxTdoaSamples).coerceAtMost(nValid - chirpSamples - 1)
        if (hi <= lo) return null

        var bestR = leftAbsIdx
        var bestMagSq = -1.0
        for (i in lo..hi) {
            val m2 = rightRe[i] * rightRe[i] + rightIm[i] * rightIm[i]
            if (m2 > bestMagSq) {
                bestMagSq = m2
                bestR = i
            }
        }
        val leftMag = hypot(bufRe[leftAbsIdx], bufIm[leftAbsIdx])
        val rightMag = kotlin.math.sqrt(bestMagSq.coerceAtLeast(0.0))
        // Reject when channels strongly disagree (indicates occluded secondary mic or multipath null).
        if (leftMag <= 1e-9 || rightMag < leftMag * 0.25 || rightMag > leftMag * 4.0) return null

        val rightSub = parabolicOffset(rightRe, rightIm, bestR, lo, hi)
        val deltaSamples = (leftAbsIdx + leftSub) - (bestR + rightSub)
        val sinTheta = (deltaSamples * speedOfSound) / (baseline * sampleRateHz.toDouble())
        if (abs(sinTheta) > 1.15) return null
        return asin(sinTheta.coerceIn(-1.0, 1.0)).toFloat()
            .coerceIn(-(PI * 0.42).toFloat(), (PI * 0.42).toFloat())
    }

    private fun parabolicOffset(re: DoubleArray, im: DoubleArray, idx: Int, minIdx: Int, maxIdx: Int): Double {
        if (idx <= minIdx || idx >= maxIdx) return 0.0
        val yL = hypot(re[idx - 1], im[idx - 1])
        val yC = hypot(re[idx], im[idx])
        val yR = hypot(re[idx + 1], im[idx + 1])
        val denom = yL - 2.0 * yC + yR
        if (abs(denom) < 1e-12) return 0.0
        return (0.5 * (yL - yR) / denom).coerceIn(-0.5, 0.5)
    }

    companion object {
        /** Rejects numerical dust below −52 dB relative to the direct speaker-to-mic peak. */
        private const val MIN_ECHO_TO_DIRECT_RATIO = 0.0025
    }
}
