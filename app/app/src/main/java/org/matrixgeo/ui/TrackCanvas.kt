package org.matrixgeo.ui

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import org.matrixgeo.Fmt
import org.matrixgeo.data.TrackPoint
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Схема трека без подложки карты: ничего не запрашивает в сети. Координаты
 * переводятся в метры от последней точки (равнопромежуточная проекция, на
 * расстояниях в километры искажения незаметны), круг вокруг последней точки
 * показывает её погрешность.
 */
@Composable
fun TrackCanvas(points: List<TrackPoint>, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val line = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onSurface
    val text = MaterialTheme.typography.bodySmall
    Canvas(modifier) {
        if (points.isEmpty()) return@Canvas
        val ordered = points.sortedBy { it.fix.ts }
        val origin = ordered.last().fix.point
        val k = cos(Math.toRadians(origin.lat))
        val xy = ordered.map {
            Meters((it.fix.point.lon - origin.lon) * k * M_PER_DEG, (it.fix.point.lat - origin.lat) * M_PER_DEG)
        }
        val extent = max(MIN_EXTENT_M, xy.maxOf { max(abs(it.east), abs(it.north)) }) * 1.15
        val scale = (min(size.width, size.height) / 2 / extent).toFloat()
        val c = center
        fun off(p: Meters) = Offset(c.x + (p.east * scale).toFloat(), c.y - (p.north * scale).toFloat())

        if (xy.size > 1) {
            val path = Path().apply {
                moveTo(off(xy.first()).x, off(xy.first()).y)
                xy.drop(1).forEach { lineTo(off(it).x, off(it).y) }
            }
            drawPath(path, line, style = Stroke(width = 3f))
        }
        xy.forEach { drawCircle(line, radius = 4f, center = off(it)) }
        origin.accuracyM?.let { acc ->
            drawCircle(line.copy(alpha = 0.15f), radius = (acc * scale).toFloat(), center = c)
        }
        drawCircle(ink, radius = 11f, center = c)
        drawCircle(line, radius = 8f, center = c)

        val bar = niceLength(extent / 2)
        val barPx = (bar * scale).toFloat()
        val y = size.height - 24f
        val label = if (bar >= 1000) "${(bar / 1000).toInt()}${Fmt.NBSP}км" else "${bar.toInt()}${Fmt.NBSP}м"
        drawLine(ink, Offset(24f, y), Offset(24f + barPx, y), strokeWidth = 4f)
        drawText(measurer, label, Offset(24f, y - 44f), text.copy(color = ink))
    }
}

// Смещение от последней точки на восток и на север.
private class Meters(val east: Double, val north: Double)

private fun niceLength(m: Double): Double {
    val steps = listOf(10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1_000.0, 2_000.0, 5_000.0, 10_000.0, 20_000.0, 50_000.0)
    return steps.lastOrNull { it <= m } ?: steps.first()
}

private const val MIN_EXTENT_M = 50.0

// Метров в градусе широты, для долготы умножается на косинус широты.
internal const val M_PER_DEG = 111_195.0
