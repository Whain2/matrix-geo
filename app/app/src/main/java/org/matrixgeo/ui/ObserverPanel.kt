package org.matrixgeo.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import org.matrixgeo.observer.ObserverController
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

@Composable
fun ObserverPanel(vm: MainViewModel) {
    val track by vm.track.collectAsStateWithLifecycle()
    val dayTrack by vm.dayTrack.collectAsStateWithLifecycle()
    val days by vm.days.collectAsStateWithLifecycle()
    val shownDay by vm.shownDay.collectAsStateWithLifecycle()
    val follow by vm.follow.collectAsStateWithLifecycle()
    val mapTiles by vm.mapTiles.collectAsStateWithLifecycle()
    val historyDays by vm.historyDays.collectAsStateWithLifecycle()
    val beacon by vm.session.peerBeacon.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
        }
    }
    val saveGpx = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(GPX_MIME)) { uri ->
        if (uri != null) vm.exportGpx(uri)
    }

    Text("Собеседник", style = MaterialTheme.typography.titleMedium)
    Text(beaconText(beacon, now))
    val last = track.firstOrNull()
    silenceText(beacon, last, now)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
        ) { Text("В другом приложении") }
    }
    if (shownDay == null) return

    val index = days.indexOf(shownDay)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Дни идут от новых к старым: "назад" - следующий в списке.
        OutlinedButton(enabled = index in 0 until days.size - 1, onClick = { vm.showDay(days[index + 1]) }) { Text("<") }
        Text("${dayLabel(shownDay!!)}, точек ${dayTrack.size}")
        OutlinedButton(enabled = index > 0, onClick = { vm.showDay(days[index - 1]) }) { Text(">") }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Choice("карта", mapTiles) { vm.setMapTiles(true) }
        Choice("схема без сети", !mapTiles) { vm.setMapTiles(false) }
    }
    if (mapTiles) {
        Row(Modifier.toggleable(value = follow, onValueChange = vm::setFollow), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = follow, onCheckedChange = null)
            Text("следить за последней точкой", Modifier.padding(start = 8.dp))
        }
        TrackMap(
            dayTrack,
            follow,
            onUserMoved = { vm.setFollow(false) },
            Modifier
                .fillMaxWidth()
                .height(360.dp),
        )
        Text(
            "Подложка OpenFreeMap: сервер карт видит запрошенный район, координаты точек ему не передаются",
            style = MaterialTheme.typography.bodySmall,
        )
    } else {
        TrackCanvas(
            dayTrack.takeLast(TRACK_ON_CANVAS),
            Modifier
                .fillMaxWidth()
                .height(320.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
    }
    OutlinedButton(onClick = { saveGpx.launch("matrixgeo-$shownDay.gpx") }) { Text("Выгрузить день в GPX") }

    Text("Последние точки дня", style = MaterialTheme.typography.titleSmall)
    for (p in dayTrack.asReversed().take(HISTORY_SHOWN)) {
        val acc = p.fix.point.accuracyM?.let { " ±${it.toInt()} м" } ?: ""
        val battery = p.fix.battery?.let { ", $it %" } ?: ""
        Text(
            "${Fmt.time(p.fix.ts)}  ${Fmt.coords(p.fix.point.lat, p.fix.point.lon)}$acc$battery",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    Text("Хранить историю")
    Row(verticalAlignment = Alignment.CenterVertically) {
        for (d in HISTORY_CHOICES) Choice(if (d == 0) "всегда" else "$d дн", historyDays == d) { vm.setHistoryDays(d) }
    }
    OutlinedButton(onClick = vm::clearTrack) { Text("Очистить историю") }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .selectable(selected = selected, onClick = onClick)
            .padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, Modifier.padding(start = 4.dp))
    }
}

private fun dayLabel(day: String): String {
    val d = LocalDate.parse(day)
    val today = LocalDate.now()
    val name = when (d) {
        today -> " (сегодня)"
        today.minusDays(1) -> " (вчера)"
        else -> ""
    }
    return d.format(DateTimeFormatter.ofPattern("dd.MM.yyyy")) + name
}

/** Предупреждение на экране: та же граница, что у будильника молчания в ObserverController. */
private fun silenceText(b: Beacon.Info?, last: TrackPoint?, now: Long): String? {
    if (b == null || !b.isLiveAt(now)) return null
    val since = maxOf(last?.fix?.ts ?: 0L, b.startTs)
    if (now - since < ObserverController.SILENCE_MS) return null
    return "Трансляция идёт, но точек нет ${(now - since) / 60_000} мин"
}

private fun beaconText(b: Beacon.Info?, now: Long): String = when {
    b == null -> "Трансляций ещё не было"
    b.isLiveAt(now) -> "Трансляция идёт с ${Fmt.time(b.startTs)} до ${Fmt.dateTime(b.expiresAt)}"
    b.live -> "Трансляция истекла в ${Fmt.dateTime(b.expiresAt)}"
    else -> "Трансляция остановлена (начата ${Fmt.dateTime(b.startTs)})"
}

private fun pointText(p: TrackPoint, now: Long): String {
    val acc = p.fix.point.accuracyM?.let { " ±${it.toInt()} м" } ?: ""
    val battery = p.fix.battery?.let { ", заряд $it %" } ?: ""
    val enc = if (p.encrypted) "пришла зашифрованной" else "пришла БЕЗ шифрования"
    val trust = if (p.verified) "устройство проверено" else "устройство не проверено"
    return "${Fmt.coords(p.fix.point.lat, p.fix.point.lon)}$acc\n" +
        "снята ${Fmt.time(p.fix.ts)} (${Fmt.ago(p.fix.ts, now)})$battery, на сервере ${Fmt.time(p.serverTs)}\n" +
        "устройство ${p.senderDevice ?: "?"}, $enc, $trust"
}

/**
 * Схема трека без подложки карты: ничего не запрашивает в сети. Координаты
 * переводятся в метры от последней точки (равнопромежуточная проекция, на
 * расстояниях в километры искажения незаметны), круг вокруг последней точки
 * показывает её погрешность.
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
private const val TRACK_ON_CANVAS = 2_000
private const val HISTORY_SHOWN = 15
private const val GPX_MIME = "application/gpx+xml"
private val HISTORY_CHOICES = listOf(7, 30, 90, 0)
