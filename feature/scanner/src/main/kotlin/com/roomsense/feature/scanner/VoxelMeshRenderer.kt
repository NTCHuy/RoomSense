package com.roomsense.feature.scanner

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.google.android.filament.Engine
import com.google.android.filament.RenderableManager
import com.roomsense.core.spatial.ChunkMeshData
import com.roomsense.core.spatial.Vec3
import io.github.sceneview.geometries.Geometry
import io.github.sceneview.math.Direction
import io.github.sceneview.math.Position
import io.github.sceneview.safeDestroyGeometry

/**
 * Builds and owns a SceneView [Geometry] (Filament `VertexBuffer` + `IndexBuffer` + `Box`) for one
 * greedy-meshed [ChunkMeshData], releasing native buffers when the `(chunk, bucket, dirtyVersion)`
 * changes or leaves composition.
 *
 * Returns `null` for empty meshes because SceneView 4.54+ throws `IllegalArgumentException` on
 * zero-vertex geometries. Note that `MeshNode` does NOT own the buffers handed to it, so callers
 * must keep the `MeshNode` scoped inside the same `key(...)` block as this composable.
 */
@Composable
internal fun rememberVoxelGeometry(
    engine: Engine,
    mesh: ChunkMeshData?,
): Geometry? {
    if (mesh == null || mesh.isEmpty) return null

    val geometry = remember(engine, mesh.chunkPackedKey, mesh.bucket.ordinal, mesh.dirtyVersion) {
        val pos = mesh.positions
        val norm = mesh.normals
        val vCount = mesh.vertexCount
        val vertices = ArrayList<Geometry.Vertex>(vCount)
        var i = 0
        while (i < vCount) {
            val o = i * 3
            vertices.add(
                Geometry.Vertex(
                    position = Position(pos[o], pos[o + 1], pos[o + 2]),
                    normal = Direction(norm[o], norm[o + 1], norm[o + 2]),
                ),
            )
            i++
        }
        Geometry.Builder(RenderableManager.PrimitiveType.TRIANGLES)
            .vertices(vertices)
            .indices(mesh.indices.toList())
            .build(engine)
    }

    DisposableEffect(engine, geometry) {
        onDispose {
            engine.safeDestroyGeometry(geometry)
        }
    }

    return geometry
}

/**
 * Smooth pulsing scale factor for active acoustic/RF disturbance spheres.
 *
 * Intentionally skips mounting [rememberInfiniteTransition] when [active] is `false` so SceneView's
 * `FrameRatePolicy.OnDemand()` stays completely idle when no disturbances are visible.
 */
@Composable
internal fun rememberDisturbancePulse(active: Boolean): Float {
    if (!active) return 1f
    val transition = rememberInfiniteTransition(label = "disturbancePulse")
    val scale by transition.animateFloat(
        initialValue = 0.85f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseScale",
    )
    return scale
}

/**
 * Computes the 12 wireframe line segments enclosing an axis-aligned bounding box expanded by [pad].
 */
internal fun aabbWireframeEdges(
    min: Vec3,
    max: Vec3,
    pad: Float = 0.012f,
): List<Pair<Position, Position>> {
    val x0 = min.x - pad; val y0 = min.y - pad; val z0 = min.z - pad
    val x1 = max.x + pad; val y1 = max.y + pad; val z1 = max.z + pad

    val c000 = Position(x0, y0, z0)
    val c100 = Position(x1, y0, z0)
    val c110 = Position(x1, y1, z0)
    val c010 = Position(x0, y1, z0)
    val c001 = Position(x0, y0, z1)
    val c101 = Position(x1, y0, z1)
    val c111 = Position(x1, y1, z1)
    val c011 = Position(x0, y1, z1)

    return listOf(
        // Bottom rectangle
        c000 to c100, c100 to c101, c101 to c001, c001 to c000,
        // Top rectangle
        c010 to c110, c110 to c111, c111 to c011, c011 to c010,
        // Vertical pillars
        c000 to c010, c100 to c110, c101 to c111, c001 to c011,
    )
}
