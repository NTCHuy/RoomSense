package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.roomsense.core.sensors.DeviceCapabilities
import com.roomsense.core.sensors.SensorHealth
import com.roomsense.core.spatial.AcousticEchoMarker
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.sensor.acoustic.AcousticBandPreset
import com.roomsense.sensor.acoustic.AcousticConfig
import com.roomsense.sensor.acoustic.AcousticEchoPeak
import com.roomsense.sensor.acoustic.AcousticGeometry
import com.roomsense.sensor.acoustic.AcousticSonarState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val AcBg = Color(0xFF0F1722)
private val AcCard = Color(0xFF152030)
private val AcBorder = Color(0x3864748B)
private val AcTeal = Color(0xFF2DD4BF)
private val AcCyan = Color(0xFF38BDF8)
private val AcAmber = Color(0xFFFBBF24)
private val AcCoral = Color(0xFFF87171)
private val AcEmerald = Color(0xFF34D399)
private val AcMuted = Color(0xFF94A3B8)
private val AcSlate = Color(0xFF64748B)

/**
 * Phase 4 FMCW Acoustic Sonar Inspector & Control dialog.
 *
 * Displays the live (or offline synthetic demo) A-scan pulse-compressed echo envelope overlaid with
 * the coherent micro-Doppler disturbance curve, opt-in emission toggle, sweep band presets, gain
 * slider, ambient temperature / speed-of-sound tuning, dual-mic TDOA toggle, and mapped 3D markers.
 */
@Composable
internal fun AcousticInspectorDialog(
    snapshot: RoomMapSnapshot,
    liveState: AcousticSonarState,
    capabilities: DeviceCapabilities,
    hasAudioPermission: Boolean,
    onToggleEnabled: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onUpdateConfig: ((AcousticConfig) -> AcousticConfig) -> Unit,
    onResetAcoustic: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isDemo = snapshot.isDemoRoomLoaded && !liveState.isEmitting && !liveState.hasLiveData
    val displayState = remember(isDemo, liveState) {
        if (isDemo) AcousticGeometry.syntheticDemoState(liveState.config) else liveState
    }
    val cfg = liveState.config
    val tel = displayState.telemetry
    val markers = snapshot.acousticMarkers
    val alignment = snapshot.originAlignment

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 22.dp),
            shape = RoundedCornerShape(20.dp),
            color = AcBg,
            border = BorderStroke(1.dp, AcBorder),
        ) {
            Column(
                modifier = Modifier
                    .padding(18.dp)
                    .heightIn(max = 680.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(AcTeal.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = RoomSenseIcons.SonarWave,
                                contentDescription = "Acoustic sonar",
                                tint = AcTeal,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Column {
                            Text(
                                text = "FMCW Acoustic Sonar",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = buildString {
                                    append(if (isDemo) "Demo A-Scan" else tel.backend.label)
                                    append(" · ")
                                    append("${tel.sampleRateHz / 1000}kHz")
                                    append(" · ")
                                    append(tel.actualAudioSourceLabel)
                                    if (liveState.oboeNativeAvailable) append(" · NDK")
                                },
                                color = AcMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                            )
                        }
                    }

                    // Opt-in Emit / Off pill button
                    val emitAccent = when {
                        !capabilities.hasMicrophone -> AcSlate
                        !hasAudioPermission -> AcAmber
                        liveState.isEmitting -> AcTeal
                        liveState.isEnabledByUser -> AcAmber
                        else -> AcCyan
                    }
                    val emitLabel = when {
                        !capabilities.hasMicrophone -> "No Mic"
                        !hasAudioPermission -> "Grant Mic"
                        liveState.isEmitting -> "Emitting"
                        liveState.isEnabledByUser -> "Standby"
                        else -> "Start Emit"
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = emitAccent.copy(alpha = if (liveState.isEmitting) 0.25f else 0.14f),
                        border = BorderStroke(1.dp, emitAccent.copy(alpha = 0.7f)),
                        modifier = Modifier.clickable(enabled = capabilities.hasMicrophone) {
                            if (!hasAudioPermission) onRequestAudioPermission() else onToggleEnabled()
                        },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(emitAccent),
                            )
                            Text(
                                text = emitLabel,
                                color = emitAccent,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Scrollable body
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Status / safety banner if degraded or error
                    val warningText = when {
                        liveState.telemetry.headphonesConnected ->
                            "Headphones or Bluetooth headset detected — near-ultrasound chirps are muted for safety."
                        liveState.health is SensorHealth.Degraded ->
                            (liveState.health as SensorHealth.Degraded).reason
                        liveState.health is SensorHealth.Error ->
                            (liveState.health as SensorHealth.Error).message
                        !liveState.isEnabledByUser && !isDemo ->
                            "Silent by default. Tap Start Emit to send soft Hann-windowed ${cfg.bandPreset.shortLabel} chirps (auto-pauses in background & on headphones)."
                        else -> null
                    }
                    if (warningText != null) {
                        val warnColor = when {
                            liveState.health is SensorHealth.Error -> AcCoral
                            liveState.telemetry.headphonesConnected || liveState.health is SensorHealth.Degraded -> AcAmber
                            else -> AcCyan
                        }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = warnColor.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, warnColor.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = warningText,
                                color = Color(0xFFE2E8F0),
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                            )
                        }
                    }

                    // Live / Demo A-Scan Echo Profile Canvas
                    AScanPlotCard(
                        rangeBins = displayState.rangeBinsMeters,
                        envelope = displayState.envelopeNormalized,
                        disturbance = displayState.disturbanceCurve,
                        peaks = displayState.latestPeaks,
                        minRange = cfg.minRangeMeters,
                        maxRange = cfg.maxRangeMeters,
                        isDemo = isDemo,
                    )

                    // 4-cell telemetry grid
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TelemetryTile(
                            label = "PINGS",
                            value = "${tel.pingsProcessed}",
                            sub = String.format(Locale.US, "%.1f ms DSP", tel.lastProcessingMs),
                            accent = AcCyan,
                            modifier = Modifier.weight(1f),
                        )
                        TelemetryTile(
                            label = "DIRECT SNR",
                            value = if (tel.directSnrDb > 0f) String.format(Locale.US, "%.0f dB", tel.directSnrDb) else "—",
                            sub = if (tel.directSnrDb >= cfg.minDirectSnrDb) "timing locked" else "no lock",
                            accent = if (tel.directSnrDb >= cfg.minDirectSnrDb) AcEmerald else AcMuted,
                            modifier = Modifier.weight(1f),
                        )
                        TelemetryTile(
                            label = "STRONGEST",
                            value = tel.strongestRangeMeters?.let { String.format(Locale.US, "%.2f m", it) } ?: "—",
                            sub = if (tel.strongestSnrDb > 0f) String.format(Locale.US, "%.1f dB", tel.strongestSnrDb) else "no echo",
                            accent = AcTeal,
                            modifier = Modifier.weight(1f),
                        )
                        val dopplerHot = tel.dopplerVariance >= 0.65f
                        TelemetryTile(
                            label = "DOPPLER VAR",
                            value = String.format(Locale.US, "%.2f", tel.dopplerVariance),
                            sub = when {
                                tel.isMotionAttenuated -> "ego-muted"
                                dopplerHot -> "disturbance!"
                                else -> "calm"
                            },
                            accent = when {
                                dopplerHot -> AcAmber
                                tel.isMotionAttenuated -> AcMuted
                                else -> AcEmerald
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    // Band Preset & Tuning Card
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = AcCard,
                        border = BorderStroke(1.dp, AcBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "SWEEP BAND · ΔR ≈ ${String.format(Locale.US, "%.1f", cfg.theoreticalResolutionMeters * 100f)} cm",
                                color = AcMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                AcousticBandPreset.entries.forEach { preset ->
                                    val selected = cfg.bandPreset == preset
                                    Surface(
                                        shape = RoundedCornerShape(9.dp),
                                        color = if (selected) AcTeal.copy(alpha = 0.22f) else Color(0x440F172A),
                                        border = BorderStroke(1.dp, if (selected) AcTeal else AcBorder),
                                        modifier = Modifier.clickable {
                                            onUpdateConfig { it.copy(bandPreset = preset) }
                                        },
                                    ) {
                                        Text(
                                            text = preset.shortLabel,
                                            color = if (selected) AcTeal else Color(0xFFCBD5E1),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = cfg.bandPreset.description,
                                color = AcMuted,
                                fontSize = 10.5.sp,
                            )

                            HorizontalDivider(color = AcBorder)

                            // TX Gain Slider (commit only on drag end to avoid restarting audio mid-drag)
                            var sliderGain by remember(cfg.txGain) { mutableFloatStateOf(cfg.txGain) }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "TX Gain (Chirp Amplitude)",
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 11.5.sp,
                                )
                                Text(
                                    text = "${(sliderGain * 100f).roundToInt()}%",
                                    color = AcTeal,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Slider(
                                value = sliderGain,
                                onValueChange = { v -> sliderGain = v },
                                onValueChangeFinished = {
                                    onUpdateConfig { it.copy(txGain = sliderGain) }
                                },
                                valueRange = 0.15f..0.75f,
                                colors = SliderDefaults.colors(
                                    thumbColor = AcTeal,
                                    activeTrackColor = AcTeal,
                                    inactiveTrackColor = Color(0xFF334155),
                                ),
                                modifier = Modifier.height(26.dp),
                            )

                            // Ambient Temperature (speed of sound)
                            val temps = listOf(18f, 20f, 23f, 26f)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = String.format(Locale.US, "Air Temp (c = %.1f m/s)", cfg.speedOfSoundMps),
                                    color = Color(0xFFE2E8F0),
                                    fontSize = 11.sp,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                    temps.forEach { t ->
                                        val sel = abs(cfg.temperatureCelsius - t) < 0.5f
                                        Surface(
                                            shape = RoundedCornerShape(7.dp),
                                            color = if (sel) AcCyan.copy(alpha = 0.22f) else Color(0x440F172A),
                                            border = BorderStroke(1.dp, if (sel) AcCyan else AcBorder),
                                            modifier = Modifier.clickable {
                                                onUpdateConfig { it.copy(temperatureCelsius = t) }
                                            },
                                        ) {
                                            Text(
                                                text = "${t.toInt()}°C",
                                                color = if (sel) AcCyan else AcMuted,
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.sp,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            // Dual-Mic TDOA toggle
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Dual-Mic TDOA Azimuth",
                                        color = if (capabilities.hasDualMicrophones) Color(0xFFE2E8F0) else AcSlate,
                                        fontSize = 11.5.sp,
                                    )
                                    Text(
                                        text = if (capabilities.hasDualMicrophones) {
                                            "${capabilities.microphoneCount} mics detected · experimental stereo steering"
                                        } else {
                                            "Requires >= 2 microphones (using mono)"
                                        },
                                        color = AcMuted,
                                        fontSize = 10.sp,
                                    )
                                }
                                Switch(
                                    checked = cfg.useDualMicAzimuth && capabilities.hasDualMicrophones,
                                    enabled = capabilities.hasDualMicrophones,
                                    onCheckedChange = { checked ->
                                        onUpdateConfig { it.copy(useDualMicAzimuth = checked) }
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = Color(0xFF04131E),
                                        checkedTrackColor = AcTeal,
                                    ),
                                )
                            }
                        }
                    }

                    // Mapped 3D Echo Markers list
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = AcCard,
                        border = BorderStroke(1.dp, AcBorder),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "MAPPED ECHO RETURNS (${markers.size})",
                                color = AcMuted,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            if (markers.isEmpty()) {
                                Text(
                                    text = "No mapped echoes yet. Enable emission and point the phone at a blank wall, glass panel, or doorway while SLAM is locked.",
                                    color = AcMuted,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                )
                            } else {
                                markers.take(8).forEach { m ->
                                    EchoMarkerRow(marker = m, roomPos = alignment.toRoomPoint(m.position))
                                }
                            }
                        }
                    }

                    Text(
                        text = "Privacy: All FFT bins outside the near-ultrasound sweep band are zeroed before pulse compression. Raw audio buffers are never written to disk.",
                        color = AcSlate,
                        fontSize = 10.sp,
                        lineHeight = 13.5.sp,
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(onClick = onResetAcoustic) {
                        Text("Clear Echoes", color = AcCoral)
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Close", color = AcCyan)
                    }
                }
            }
        }
    }
}

@Composable
private fun AScanPlotCard(
    rangeBins: List<Float>,
    envelope: List<Float>,
    disturbance: List<Float>,
    peaks: List<AcousticEchoPeak>,
    minRange: Float,
    maxRange: Float,
    isDemo: Boolean,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF0A121C),
        border = BorderStroke(1.dp, AcBorder),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isDemo) "A-SCAN ENVELOPE (DEMO)" else "A-SCAN ECHO ENVELOPE",
                    color = AcMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LegendDot("Echo", AcTeal)
                    LegendDot("Doppler", AcAmber)
                }
            }
            Spacer(modifier = Modifier.height(6.dp))

            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(128.dp),
            ) {
                val w = size.width
                val h = size.height
                val span = (maxRange - minRange).coerceAtLeast(0.5f)
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)

                // Horizontal grid lines (25%, 50%, 75%)
                for (frac in floatArrayOf(0.25f, 0.50f, 0.75f)) {
                    val y = h * (1f - frac)
                    drawLine(Color(0x28475569), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                }
                // Vertical 1 m range grid lines
                var rTick = 1f
                while (rTick < maxRange) {
                    if (rTick > minRange) {
                        val x = ((rTick - minRange) / span) * w
                        drawLine(Color(0x28475569), Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                    }
                    rTick += 1f
                }
                // Disturbance threshold line (0.65 / 1.2 scale ≈ 0.54 of height)
                val thrY = h * (1f - (0.65f / 1.2f))
                drawLine(AcAmber.copy(alpha = 0.45f), Offset(0f, thrY), Offset(w, thrY), strokeWidth = 1.2f, pathEffect = dash)

                val n = minOf(rangeBins.size, envelope.size)
                if (n >= 2) {
                    val envLine = Path()
                    val envFill = Path()
                    for (i in 0 until n) {
                        val x = ((rangeBins[i] - minRange) / span).coerceIn(0f, 1f) * w
                        val y = h * (1f - envelope[i].coerceIn(0f, 1f))
                        if (i == 0) {
                            envLine.moveTo(x, y)
                            envFill.moveTo(x, h)
                            envFill.lineTo(x, y)
                        } else {
                            envLine.lineTo(x, y)
                            envFill.lineTo(x, y)
                        }
                    }
                    val lastX = ((rangeBins[n - 1] - minRange) / span).coerceIn(0f, 1f) * w
                    envFill.lineTo(lastX, h)
                    envFill.close()

                    drawPath(
                        path = envFill,
                        brush = Brush.verticalGradient(
                            colors = listOf(AcTeal.copy(alpha = 0.35f), AcTeal.copy(alpha = 0.02f)),
                        ),
                    )
                    drawPath(path = envLine, color = AcTeal, style = Stroke(width = 2.2f))
                }

                val nd = minOf(rangeBins.size, disturbance.size)
                if (nd >= 2) {
                    val dPath = Path()
                    for (i in 0 until nd) {
                        val x = ((rangeBins[i] - minRange) / span).coerceIn(0f, 1f) * w
                        val y = h * (1f - (disturbance[i] / 1.2f).coerceIn(0f, 1f))
                        if (i == 0) dPath.moveTo(x, y) else dPath.lineTo(x, y)
                    }
                    drawPath(path = dPath, color = AcAmber.copy(alpha = 0.85f), style = Stroke(width = 1.6f))
                }

                // Highlight detected CA-CFAR peak dots
                for (pk in peaks) {
                    val x = ((pk.rangeMeters - minRange) / span).coerceIn(0f, 1f) * w
                    val nearestIdx = ((pk.rangeMeters - minRange) / span * (n - 1).coerceAtLeast(1))
                        .roundToInt()
                        .coerceIn(0, (n - 1).coerceAtLeast(0))
                    val yVal = if (n > 0) envelope[nearestIdx] else 0.5f
                    val y = h * (1f - yVal.coerceIn(0f, 1f))
                    drawCircle(color = Color.White, radius = 3.5f, center = Offset(x, y))
                    drawCircle(color = AcTeal, radius = 6.5f, center = Offset(x, y), style = Stroke(width = 1.5f))
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(String.format(Locale.US, "%.1fm", minRange), color = AcSlate, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                Text("1.5m", color = AcSlate, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                Text("3.0m", color = AcSlate, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                Text("4.5m", color = AcSlate, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
                Text(String.format(Locale.US, "%.1fm", maxRange), color = AcSlate, fontFamily = FontFamily.Monospace, fontSize = 9.sp)
            }
        }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
        Text(text = label, color = AcMuted, fontSize = 9.5.sp)
    }
}

@Composable
private fun TelemetryTile(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = AcCard,
        border = BorderStroke(1.dp, AcBorder),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Text(label, color = AcMuted, fontFamily = FontFamily.Monospace, fontSize = 8.5.sp)
            Spacer(modifier = Modifier.height(2.dp))
            Text(value, color = accent, fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(sub, color = AcSlate, fontSize = 9.sp, maxLines = 1)
        }
    }
}

@Composable
private fun EchoMarkerRow(
    marker: AcousticEchoMarker,
    roomPos: com.roomsense.core.spatial.Vec3,
) {
    val accent = if (marker.isDisturbance) AcAmber else AcTeal
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x550F172A))
            .padding(horizontal = 9.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(accent))
            Spacer(modifier = Modifier.width(8.dp))
            Column {
                Text(
                    text = if (marker.isDisturbance) {
                        String.format(Locale.US, "NLOS Motion · %.2f m", marker.rangeMeters)
                    } else {
                        val azText = marker.azimuthDegrees?.let { String.format(Locale.US, " · %+.0f°", it) } ?: ""
                        String.format(Locale.US, "Echo · %.2f m%s", marker.rangeMeters, azText)
                    },
                    color = Color.White,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "ROOM (%.2f, %.2f, %.2f) m",
                        roomPos.x,
                        roomPos.y,
                        roomPos.z,
                    ),
                    color = AcMuted,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                )
            }
        }
        Text(
            text = if (marker.isDisturbance) {
                String.format(Locale.US, "var %.2f", marker.variance)
            } else {
                String.format(Locale.US, "%.1f dB", marker.snrDb)
            },
            color = accent,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
