package org.matrixgeo.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import org.matrixgeo.Fmt
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.matrix.Beacon
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

@Composable
fun ObserverPanel(vm: MainViewModel) {
    val track by vm.track.collectAsStateWithLifecycle()
    val beacon by vm.session.peerBeacon.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }

    Text("Собеседник", style = MaterialTheme.typography.titleMedium)
    Text(beaconText(beacon, now))
    val last = track.firstOrNull()
    if (last == null) {
        Text("Точек пока нет")
    } else {
        Text(pointText(last, now))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = vm::locateNow) { Text("Точку сейчас") }
        OutlinedButton(
            enabled = last != null,
            onClick = {
                val p = last?.fix?.point ?: return@OutlinedButton
                val c = String.format(Locale.ROOT, "%.6f,%.6f", p.lat, p.lon)
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$c?q=$c")))
                } catch (e: ActivityNotFoundException) {
                    vm.notice("Нет приложения карт для geo:")
                }
            },
        ) { Text("На карте") }
    }
    if (last != null) {
        val session = track.filter { it.beaconId == last.beaconId }.take(TRACK_ON_CANVAS)
        TrackCanvas(
            session,
            Modifier
                .fillMaxWidth()
                .height(280.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Text("История, точек ${track.size}")
        for (p in track.take(HISTORY_SHOWN)) {
            val acc = p.fix.point.accuracyM?.let { " ±${it.toInt()} м" } ?: ""
            Text(
                "${Fmt.time(p.fix.ts)}  ${Fmt.coords(p.fix.point.lat, p.fix.point.lon)}$acc",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        OutlinedButton(onClick = vm::clearTrack) { Text("Очистить историю") }
    }
}

private fun beaconText(b: Beacon.Info?, now: Long): String = when {
    b == null -> "Трансляций ещё не было"
    b.isLiveAt(now) -> "Трансляция идёт с ${Fmt.time(b.startTs)} до ${Fmt.dateTime(b.expiresAt)}"
    b.live -> "Трансляция истекла в ${Fmt.dateTime(b.expiresAt)}"
    else -> "Трансляция остановлена (начата ${Fmt.dateTime(b.startTs)})"
}

private fun pointText(p: TrackPoint, now: Long): String {
    val acc = p.fix.point.accuracyM?.let { " ±${it.toInt()} м" } ?: ""
    val enc = if (p.encrypted) "пришла зашифрованной" else "пришла БЕЗ шифрования"
    val trust = if (p.verified) "устройство проверено" else "устройство не проверено"
    return "${Fmt.coords(p.fix.point.lat, p.fix.point.lon)}$acc\n" +
        "снята ${Fmt.time(p.fix.ts)} (${Fmt.ago(p.fix.ts, now)}), на сервере ${Fmt.time(p.serverTs)}\n" +
        "устройство ${p.senderDevice ?: "?"}, $enc, $trust"
}

/**
 * Трек последней трансляции без подложки карты: тайлы карты потребовали бы
 * обращений к стороннему серверу. Координаты переводятся в метры от последней
 * точки (равнопромежуточная проекция, на расстояниях в километры искажения
 * незаметны), круг вокруг последней точки показывает её погрешность.
 */
@Composable
private fun TrackCanvas(points: List<TrackPoint>, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val line = MaterialTheme.colorScheme.primary
    val text = MaterialTheme.typography.bodySmall
    Canvas(modifier) {
        if (points.isEmpty()) return@Canvas
        val ordered = points.sortedBy { it.fix.ts }
        val origin = ordered.last().fix.point
        val k = cos(Math.toRadians(origin.lat))
        val xy = ordered.map {
            Pair((it.fix.point.lon - origin.lon) * k * M_PER_DEG, (it.fix.point.lat - origin.lat) * M_PER_DEG)
        }
        val extent = max(MIN_EXTENT_M, xy.maxOf { max(abs(it.first), abs(it.second)) }) * 1.15
        val scale = (min(size.width, size.height) / 2 / extent).toFloat()
        val c = center
        fun off(p: Pair<Double, Double>) = Offset(c.x + (p.first * scale).toFloat(), c.y - (p.second * scale).toFloat())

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
        drawCircle(Color.Red, radius = 9f, center = c)

        val bar = niceLength(extent / 2)
        val barPx = (bar * scale).toFloat()
        val y = size.height - 24f
        drawLine(Color.Black, Offset(24f, y), Offset(24f + barPx, y), strokeWidth = 4f)
        drawText(measurer, if (bar >= 1000) "${(bar / 1000).toInt()} км" else "${bar.toInt()} м", Offset(24f, y - 44f), text)
    }
}

private fun niceLength(m: Double): Double {
    val steps = listOf(10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1_000.0, 2_000.0, 5_000.0, 10_000.0, 20_000.0, 50_000.0)
    return steps.lastOrNull { it <= m } ?: steps.first()
}

private const val M_PER_DEG = 111_195.0
private const val MIN_EXTENT_M = 50.0
private const val TRACK_ON_CANVAS = 300
private const val HISTORY_SHOWN = 15
