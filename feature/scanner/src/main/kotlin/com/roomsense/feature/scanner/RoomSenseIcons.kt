package com.roomsense.feature.scanner

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight inline Material-style vector icons (24 dp, 1.8 dp stroke) so the app avoids bundling
 * the 30+ MB `material-icons-extended` artifact.
 */
internal object RoomSenseIcons {

    val Layers: ImageVector by lazy {
        strokeIcon("Layers") {
            moveTo(12f, 3f); lineTo(3f, 8f); lineTo(12f, 13f); lineTo(21f, 8f); close()
            moveTo(3f, 12.5f); lineTo(12f, 17.5f); lineTo(21f, 12.5f)
            moveTo(3f, 16.5f); lineTo(12f, 21.5f); lineTo(21f, 16.5f)
        }
    }

    val Shield: ImageVector by lazy {
        strokeIcon("Shield") {
            moveTo(12f, 2.5f)
            lineTo(4.5f, 5.8f)
            verticalLineTo(11.5f)
            curveTo(4.5f, 16.2f, 7.7f, 20.3f, 12f, 21.5f)
            curveTo(16.3f, 20.3f, 19.5f, 16.2f, 19.5f, 11.5f)
            verticalLineTo(5.8f)
            close()
            moveTo(9.2f, 12.2f); lineTo(11.1f, 14.1f); lineTo(15f, 10.1f)
        }
    }

    val Crosshair: ImageVector by lazy {
        strokeIcon("Crosshair") {
            moveTo(12f, 5f); arcTo(7f, 7f, 0f, true, false, 12f, 19f)
            arcTo(7f, 7f, 0f, true, false, 12f, 5f)
            moveTo(12f, 2f); verticalLineTo(5.5f)
            moveTo(12f, 18.5f); verticalLineTo(22f)
            moveTo(2f, 12f); horizontalLineTo(5.5f)
            moveTo(18.5f, 12f); horizontalLineTo(22f)
        }
    }

    val Cube: ImageVector by lazy {
        strokeIcon("Cube") {
            moveTo(12f, 2.8f); lineTo(20f, 7.3f); verticalLineTo(16.7f)
            lineTo(12f, 21.2f); lineTo(4f, 16.7f); verticalLineTo(7.3f); close()
            moveTo(4f, 7.3f); lineTo(12f, 11.8f); lineTo(20f, 7.3f)
            moveTo(12f, 11.8f); verticalLineTo(21.2f)
        }
    }

    val Camera: ImageVector by lazy {
        strokeIcon("Camera") {
            moveTo(4f, 7.5f); lineTo(7.5f, 7.5f); lineTo(9.2f, 5f); lineTo(14.8f, 5f)
            lineTo(16.5f, 7.5f); lineTo(20f, 7.5f); verticalLineTo(19f); horizontalLineTo(4f); close()
            moveTo(12f, 10f); arcTo(3.2f, 3.2f, 0f, true, false, 12f, 16.4f)
            arcTo(3.2f, 3.2f, 0f, true, false, 12f, 10f)
        }
    }

    val Refresh: ImageVector by lazy {
        strokeIcon("Refresh") {
            moveTo(19.5f, 12f); arcTo(7.5f, 7.5f, 0f, true, true, 17.2f, 6.6f)
            moveTo(19.5f, 3.5f); verticalLineTo(7.5f); horizontalLineTo(15.5f)
        }
    }

    val Bookmark: ImageVector by lazy {
        strokeIcon("Bookmark") {
            moveTo(6.5f, 3.5f); horizontalLineTo(17.5f); verticalLineTo(20.5f)
            lineTo(12f, 16.5f); lineTo(6.5f, 20.5f); close()
        }
    }

    val Trash: ImageVector by lazy {
        strokeIcon("Trash") {
            moveTo(4.5f, 6.5f); horizontalLineTo(19.5f)
            moveTo(9f, 6.5f); verticalLineTo(4.2f); horizontalLineTo(15f); verticalLineTo(6.5f)
            moveTo(6.8f, 6.5f); lineTo(7.6f, 19.5f); horizontalLineTo(16.4f); lineTo(17.2f, 6.5f)
        }
    }

    val Pause: ImageVector by lazy {
        strokeIcon("Pause") {
            moveTo(8.5f, 5.5f); verticalLineTo(18.5f)
            moveTo(15.5f, 5.5f); verticalLineTo(18.5f)
        }
    }

    val Play: ImageVector by lazy {
        strokeIcon("Play") {
            moveTo(7.5f, 5.5f); lineTo(18.5f, 12f); lineTo(7.5f, 18.5f); close()
        }
    }

    val History: ImageVector by lazy {
        strokeIcon("History") {
            moveTo(4.5f, 12f); arcTo(7.5f, 7.5f, 0f, true, true, 6.8f, 17.4f)
            moveTo(4.5f, 7.5f); verticalLineTo(12f); horizontalLineTo(9f)
            moveTo(12f, 8f); verticalLineTo(12.2f); lineTo(15f, 14f)
        }
    }

    val Sparkles: ImageVector by lazy {
        strokeIcon("Sparkles") {
            moveTo(12f, 3.5f); lineTo(13.8f, 9.2f); lineTo(19.5f, 11f)
            lineTo(13.8f, 12.8f); lineTo(12f, 18.5f); lineTo(10.2f, 12.8f)
            lineTo(4.5f, 11f); lineTo(10.2f, 9.2f); close()
            moveTo(18f, 16f); verticalLineTo(20f)
            moveTo(16f, 18f); horizontalLineTo(20f)
        }
    }

    val SonarWave: ImageVector by lazy {
        strokeIcon("SonarWave") {
            moveTo(12f, 10.5f); arcTo(1.5f, 1.5f, 0f, true, false, 12f, 13.5f)
            arcTo(1.5f, 1.5f, 0f, true, false, 12f, 10.5f)
            moveTo(8.5f, 8.5f); arcTo(5f, 5f, 0f, false, false, 8.5f, 15.5f)
            moveTo(15.5f, 8.5f); arcTo(5f, 5f, 0f, false, true, 15.5f, 15.5f)
            moveTo(5.6f, 5.6f); arcTo(9f, 9f, 0f, false, false, 5.6f, 18.4f)
            moveTo(18.4f, 5.6f); arcTo(9f, 9f, 0f, false, true, 18.4f, 18.4f)
        }
    }

    val PersonPose: ImageVector by lazy {
        strokeIcon("PersonPose") {
            moveTo(12f, 3.6f); arcTo(2.2f, 2.2f, 0f, true, false, 12f, 8f)
            arcTo(2.2f, 2.2f, 0f, true, false, 12f, 3.6f)
            moveTo(6.2f, 10.8f); lineTo(12f, 9.6f); lineTo(17.8f, 10.8f)
            moveTo(12f, 9.6f); verticalLineTo(14.8f)
            moveTo(12f, 14.8f); lineTo(8.5f, 20.6f)
            moveTo(12f, 14.8f); lineTo(15.5f, 20.6f)
        }
    }

    val Export: ImageVector by lazy {
        strokeIcon("Export") {
            moveTo(12f, 15f); verticalLineTo(4f)
            moveTo(7.5f, 8.5f); lineTo(12f, 4f); lineTo(16.5f, 8.5f)
            moveTo(4.5f, 15.5f); verticalLineTo(19f); horizontalLineTo(19.5f); verticalLineTo(15.5f)
        }
    }

    val Download: ImageVector by lazy {
        strokeIcon("Download") {
            moveTo(12f, 4f); verticalLineTo(15f)
            moveTo(7.5f, 10.5f); lineTo(12f, 15f); lineTo(16.5f, 10.5f)
            moveTo(4.5f, 15.5f); verticalLineTo(19f); horizontalLineTo(19.5f); verticalLineTo(15.5f)
        }
    }

    val Record: ImageVector by lazy {
        strokeIcon("Record") {
            moveTo(12f, 4f); arcTo(8f, 8f, 0f, true, false, 12f, 20f)
            arcTo(8f, 8f, 0f, true, false, 12f, 4f)
            moveTo(12f, 9.2f); arcTo(2.8f, 2.8f, 0f, true, false, 12f, 14.8f)
            arcTo(2.8f, 2.8f, 0f, true, false, 12f, 9.2f)
        }
    }

    val Stop: ImageVector by lazy {
        strokeIcon("Stop") {
            moveTo(6.5f, 6.5f); horizontalLineTo(17.5f); verticalLineTo(17.5f)
            horizontalLineTo(6.5f); close()
        }
    }

    val SkipBack: ImageVector by lazy {
        strokeIcon("SkipBack") {
            moveTo(6.5f, 5.5f); verticalLineTo(18.5f)
            moveTo(17.5f, 6f); lineTo(9.5f, 12f); lineTo(17.5f, 18f); close()
        }
    }

    val Repeat: ImageVector by lazy {
        strokeIcon("Repeat") {
            moveTo(17f, 4.5f); lineTo(20f, 7.5f); lineTo(17f, 10.5f)
            moveTo(4.5f, 11.5f); verticalLineTo(9.5f); curveTo(4.5f, 8.4f, 5.4f, 7.5f, 6.5f, 7.5f); horizontalLineTo(20f)
            moveTo(7f, 19.5f); lineTo(4f, 16.5f); lineTo(7f, 13.5f)
            moveTo(19.5f, 12.5f); verticalLineTo(14.5f); curveTo(19.5f, 15.6f, 18.6f, 16.5f, 17.5f, 16.5f); horizontalLineTo(4f)
        }
    }

    val Share: ImageVector by lazy {
        strokeIcon("Share") {
            moveTo(17.5f, 4f); arcTo(2.2f, 2.2f, 0f, true, false, 17.5f, 8.4f)
            arcTo(2.2f, 2.2f, 0f, true, false, 17.5f, 4f)
            moveTo(6.5f, 9.8f); arcTo(2.2f, 2.2f, 0f, true, false, 6.5f, 14.2f)
            arcTo(2.2f, 2.2f, 0f, true, false, 6.5f, 9.8f)
            moveTo(17.5f, 15.6f); arcTo(2.2f, 2.2f, 0f, true, false, 17.5f, 20f)
            arcTo(2.2f, 2.2f, 0f, true, false, 17.5f, 15.6f)
            moveTo(8.5f, 10.9f); lineTo(15.5f, 7.3f)
            moveTo(8.5f, 13.1f); lineTo(15.5f, 16.7f)
        }
    }

    val Eye: ImageVector by lazy {
        strokeIcon("Eye") {
            moveTo(2.5f, 12f); curveTo(5.5f, 6.8f, 9f, 5.2f, 12f, 5.2f)
            curveTo(15f, 5.2f, 18.5f, 6.8f, 21.5f, 12f)
            curveTo(18.5f, 17.2f, 15f, 18.8f, 12f, 18.8f)
            curveTo(9f, 18.8f, 5.5f, 17.2f, 2.5f, 12f); close()
            moveTo(12f, 9.4f); arcTo(2.6f, 2.6f, 0f, true, false, 12f, 14.6f)
            arcTo(2.6f, 2.6f, 0f, true, false, 12f, 9.4f)
        }
    }

    val EyeOff: ImageVector by lazy {
        strokeIcon("EyeOff") {
            moveTo(3.5f, 3.5f); lineTo(20.5f, 20.5f)
            moveTo(9.9f, 5.6f); curveTo(10.6f, 5.3f, 11.3f, 5.2f, 12f, 5.2f)
            curveTo(15f, 5.2f, 18.5f, 6.8f, 21.5f, 12f)
            curveTo(20.4f, 13.9f, 19.2f, 15.4f, 17.8f, 16.5f)
            moveTo(14.1f, 18.4f); curveTo(13.4f, 18.7f, 12.7f, 18.8f, 12f, 18.8f)
            curveTo(9f, 18.8f, 5.5f, 17.2f, 2.5f, 12f)
            curveTo(3.6f, 10.1f, 4.8f, 8.6f, 6.2f, 7.5f)
        }
    }

    private inline fun strokeIcon(
        name: String,
        block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.White),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block,
        )
    }.build()
}
