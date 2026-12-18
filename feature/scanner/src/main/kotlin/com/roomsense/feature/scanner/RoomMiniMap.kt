package com.roomsense.feature.scanner

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roomsense.core.export.RoomExportMetrics
import com.roomsense.core.spatial.HumanPresenceKind
import com.roomsense.core.spatial.MapLayer
import com.roomsense.core.spatial.PlaneCategory
import com.roomsense.core.spatial.RfNodeKind
import com.roomsense.core.spatial.RoomMapSnapshot
import com.roomsense.core.spatial.Vec3
import com.roomsense.core.spatial.VoxelDiffStatus
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin

private val MiniGlass = Color(0xCC0B131E)
private val MiniBorder = Color(0x4D64748B)
private val MiniGrid = Color(0x2E475569)
private val MiniFloor = Color(0x2438BDF8)
private val MiniWall = Color(0xB3818CF8)
private val MiniSurface = Color(0x400EA5E9)
private val MiniPath = Color(0xCC22D3EE)
private val MiniCyan = Color(0xFF38BDF8)
private val MiniEmerald = Color(0xFF34D399)
private val MiniCoral = Color(0xFFF87171)
private val MiniAmber = Color(0xFFFBBF24)
private val MiniViolet = Color(0xFFA78BFA)
private val MiniTeal = Color(0xFF2DD4BF)
private val MiniRose = Color(0xFFFB7185)
private val MiniPearl = Color(0xFFE2F1FF)

/**
 * Compact top-down 2D tactical floorplan & sensor radar drawn in `ROOM_WORLD` `(X, Z)` (`+X` right,
 * `-Z` up). Tap to cycle scale (`FIT` / `5m` / `10m`).
 */
@Composable
internal fun RoomMiniMap(
    snapshot: RoomMapSnapshot,
    metrics: RoomExportMetrics,
    enabledLayers: Set<MapLayer>,
    modifier: Modifier = Modifier,
) {
    var zoomMode by remember { mutableIntStateOf(0) } // 0=FIT, 1=5m, 2=10m
    val zoomLabel = when (zoomMode) {
        1 -> "5m"
        2 -> "10m"
        else -> "FIT"
    }

    Surface(
        modifier = modifier
            .size(124.dp)
            .clickable { zoomMode = (zoomMode + 1) % 3 },
        shape = RoundedCornerShape(14.dp),
        color = MiniGlass,
        border = BorderStroke(1.dp, MiniBorder),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(6.dp),
            ) {
                val align = snapshot.originAlignment
                val dev = snapshot.devicePose
                val (centerX, centerZ, spanMeters) = when (zoomMode) {
                    1 -> Triple(dev.position.x, dev.position.z, 5.0f)
                    2 -> Triple(dev.position.x, dev.position.z, 10.0f)
                    else -> {
                        if (metrics.hasBounds) {
                            val cx = (metrics.boundsMinRoom.x + metrics.boundsMaxRoom.x) * 0.5f
                            val cz = (metrics.boundsMinRoom.z + metrics.boundsMaxRoom.z) * 0.5f
                            val span = max(metrics.dimensionsMeters.x, metrics.dimensionsMeters.z) * 1.28f
                            Triple(cx, cz, span.coerceIn(3.2f, 16.0f))
                        } else {
                            Triple(dev.position.x, dev.position.z, 5.0f)
                        }
                    }
                }

                val pxPerMeter = minOf(size.width, size.height) / spanMeters
                val halfW = size.width * 0.5f
                val halfH = size.height * 0.5f
                fun toPx(rx: Float, rz: Float): Offset = Offset(
                    x = halfW + (rx - centerX) * pxPerMeter,
                    y = halfH + (rz - centerZ) * pxPerMeter, // -Z is up on screen
                )

                // 1 m reference grid
                val gridStep = if (spanMeters > 9f) 2 else 1
                val minGx = floor((centerX - spanMeters * 0.6f) / gridStep).toInt() * gridStep
                val maxGx = ceil((centerX + spanMeters * 0.6f) / gridStep).toInt() * gridStep
                val minGz = floor((centerZ - spanMeters * 0.6f) / gridStep).toInt() * gridStep
                val maxGz = ceil((centerZ + spanMeters * 0.6f) / gridStep).toInt() * gridStep
                var gx = minGx
                while (gx <= maxGx) {
                    val x = toPx(gx.toFloat(), 0f).x
                    drawLine(MiniGrid, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                    gx += gridStep
                }
                var gz = minGz
                while (gz <= maxGz) {
                    val y = toPx(0f, gz.toFloat()).y
                    drawLine(MiniGrid, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                    gz += gridStep
                }

                // Detected planes (floors, horizontal surfaces, walls)
                if (MapLayer.VISUAL_PLANES in enabledLayers) {
                    for (plane in snapshot.planes) {
                        if (plane.category == PlaneCategory.CEILING) continue
                        val poseRoom = align.toRoomPose(plane.centerPose)
                        val hx = plane.extentX * 0.5f
                        val hz = plane.extentZ * 0.5f
                        if (plane.category == PlaneCategory.WALL) {
                            val a = poseRoom.transformPoint(Vec3(-hx, 0f, 0f))
                            val b = poseRoom.transformPoint(Vec3(hx, 0f, 0f))
                            drawLine(MiniWall, toPx(a.x, a.z), toPx(b.x, b.z), strokeWidth = 2.6f, cap = StrokeCap.Round)
                        } else {
                            val c0 = poseRoom.transformPoint(Vec3(-hx, 0f, -hz))
                            val c1 = poseRoom.transformPoint(Vec3(hx, 0f, -hz))
                            val c2 = poseRoom.transformPoint(Vec3(hx, 0f, hz))
                            val c3 = poseRoom.transformPoint(Vec3(-hx, 0f, hz))
                            val p = Path().apply {
                                val o0 = toPx(c0.x, c0.z); moveTo(o0.x, o0.y)
                                val o1 = toPx(c1.x, c1.z); lineTo(o1.x, o1.y)
                                val o2 = toPx(c2.x, c2.z); lineTo(o2.x, o2.y)
                                val o3 = toPx(c3.x, c3.z); lineTo(o3.x, o3.y)
                                close()
                            }
                            drawPath(p, color = if (plane.category == PlaneCategory.FLOOR) MiniFloor else MiniSurface)
                            drawPath(p, color = MiniCyan.copy(alpha = 0.28f), style = Stroke(width = 1f))
                        }
                    }
                }

                // Dynamic diff cluster markers
                if (MapLayer.CHANGE_DIFF in enabledLayers && snapshot.hasBaseline) {
                    for (cluster in snapshot.changeClusters) {
                        val c = cluster.centroidRoom
                        val col = when (cluster.status) {
                            VoxelDiffStatus.ADDED -> MiniEmerald
                            VoxelDiffStatus.REMOVED -> MiniCoral
                            VoxelDiffStatus.DISTURBED -> MiniAmber
                        }
                        drawCircle(col.copy(alpha = 0.78f), radius = 3.2f, center = toPx(c.x, c.z))
                    }
                }

                // Camera trajectory breadcrumb
                if (MapLayer.CAMERA_TRAJECTORY in enabledLayers && snapshot.trajectoryGrid.size >= 2) {
                    val path = Path()
                    val step = max(1, snapshot.trajectoryGrid.size / 120)
                    var first = true
                    var i = 0
                    while (i < snapshot.trajectoryGrid.size) {
                        val r = align.toRoomPoint(snapshot.trajectoryGrid[i])
                        val o = toPx(r.x, r.z)
                        if (first) { path.moveTo(o.x, o.y); first = false } else path.lineTo(o.x, o.y)
                        i += step
                    }
                    val lastR = align.toRoomPoint(snapshot.trajectoryGrid.last())
                    val lastO = toPx(lastR.x, lastR.z)
                    path.lineTo(lastO.x, lastO.y)
                    drawPath(path, color = MiniPath, style = Stroke(width = 1.6f, cap = StrokeCap.Round))
                }

                // RF emitter nodes
                if (MapLayer.BLE_RADAR in enabledLayers) {
                    for (node in snapshot.rfNodes) {
                        val r = align.toRoomPoint(node.estimatedPosition)
                        val o = toPx(r.x, r.z)
                        val col = when {
                            node.kind == RfNodeKind.WIFI_RTT -> MiniViolet
                            node.kind == RfNodeKind.UWB -> MiniEmerald
                            node.isPersonalDeviceHint -> MiniRose
                            else -> MiniCyan
                        }
                        val haloR = (node.uncertaintyRadiusMeters * pxPerMeter).coerceIn(3f, 18f)
                        drawCircle(col.copy(alpha = 0.16f), radius = haloR, center = o)
                        drawCircle(col, radius = 2.6f, center = o)
                    }
                }

                // Acoustic echo / disturbance markers
                if (MapLayer.ACOUSTIC_WAVES in enabledLayers) {
                    for (m in snapshot.acousticMarkers) {
                        val r = align.toRoomPoint(m.position)
                        drawCircle(
                            color = if (m.isDisturbance) MiniAmber else MiniTeal,
                            radius = if (m.isDisturbance) 3.4f else 2.2f,
                            center = toPx(r.x, r.z),
                        )
                    }
                }

                // Generic human presence markers
                if (MapLayer.HUMAN_MODELS in enabledLayers) {
                    for (h in snapshot.humans) {
                        val r = align.toRoomPoint(h.rootPose.position)
                        val o = toPx(r.x, r.z)
                        if (h.kind == HumanPresenceKind.INFERRED_NLOS_SILHOUETTE) {
                            drawCircle(MiniAmber, radius = 5.5f, center = o, style = Stroke(width = 1.6f))
                            drawCircle(MiniAmber.copy(alpha = 0.55f), radius = 2.5f, center = o)
                        } else {
                            drawCircle(MiniCyan.copy(alpha = 0.35f), radius = 5.5f, center = o)
                            drawCircle(MiniPearl, radius = 3.2f, center = o)
                        }
                    }
                }

                // High-contrast 60° FOV radar cone + directional look chevron (yaw=0 faces -Z -> screen up)
                val devO = toPx(dev.position.x, dev.position.z)
                val yaw = dev.rotation.toYawRadians()
                val fx = -sin(yaw)
                val fz = -cos(yaw)
                val rx = cos(yaw)
                val rz = -sin(yaw)
                val fovLen = 30.dp.toPx()
                val fovHalf = fovLen * 0.58f
                val leftRay = Offset(devO.x + fx * fovLen - rx * fovHalf, devO.y + fz * fovLen - rz * fovHalf)
                val rightRay = Offset(devO.x + fx * fovLen + rx * fovHalf, devO.y + fz * fovLen + rz * fovHalf)
                val fov = Path().apply {
                    moveTo(devO.x, devO.y)
                    lineTo(rightRay.x, rightRay.y)
                    lineTo(leftRay.x, leftRay.y)
                    close()
                }
                drawPath(fov, color = MiniCyan.copy(alpha = 0.26f))
                drawLine(MiniCyan.copy(alpha = 0.72f), devO, leftRay, strokeWidth = 1.3f, cap = StrokeCap.Round)
                drawLine(MiniCyan.copy(alpha = 0.72f), devO, rightRay, strokeWidth = 1.3f, cap = StrokeCap.Round)

                // Crisp directional chevron pointing in exact camera look direction
                val tipLen = 10.dp.toPx()
                val wingBack = 4.5.dp.toPx()
                val wingSide = 5.5.dp.toPx()
                val notchBack = 1.8.dp.toPx()
                val arrow = Path().apply {
                    moveTo(devO.x + fx * tipLen, devO.y + fz * tipLen)
                    lineTo(devO.x - fx * wingBack + rx * wingSide, devO.y - fz * wingBack + rz * wingSide)
                    lineTo(devO.x - fx * notchBack, devO.y - fz * notchBack)
                    lineTo(devO.x - fx * wingBack - rx * wingSide, devO.y - fz * wingBack - rz * wingSide)
                    close()
                }
                drawPath(arrow, color = Color.White)
                drawPath(arrow, color = MiniCyan, style = Stroke(width = 1.4f))
            }

            val headingDeg = (((-snapshot.devicePose.rotation.toYawDegrees()) % 360f) + 360f) % 360f
            val cardinal = when (((headingDeg + 22.5f) / 45f).toInt() % 8) {
                0 -> "N"
                1 -> "NE"
                2 -> "E"
                3 -> "SE"
                4 -> "S"
                5 -> "SW"
                6 -> "W"
                else -> "NW"
            }
            Text(
                text = "$cardinal ${headingDeg.toInt()}°",
                color = MiniCyan,
                fontFamily = FontFamily.Monospace,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 5.dp, top = 3.dp),
            )
            Text(
                text = "N",
                color = Color(0xCC94A3B8),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 2.dp),
            )
            Text(
                text = zoomLabel,
                color = MiniCyan.copy(alpha = 0.85f),
                fontFamily = FontFamily.Monospace,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 5.dp, bottom = 3.dp),
            )
        }
    }
}
