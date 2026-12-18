package org.matrixgeo.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.Fmt
import org.matrixgeo.R
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.matrix.Beacon
import org.matrixgeo.matrix.GeoUri
import org.matrixgeo.observer.ObserverController
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Карта на весь экран и карточка последней точки поверх неё. */
@Composable
fun MapScreen(vm: MainViewModel, padding: PaddingValues, onOpenSettings: () -> Unit) {
    val last by vm.lastPoint.collectAsStateWithLifecycle()
    val dayTrack by vm.dayTrack.collectAsStateWithLifecycle()
    val shownDay by vm.shownDay.collectAsStateWithLifecycle()
    val pastDayShown by vm.pastDayShown.collectAsStateWithLifecycle()
    val follow by vm.follow.collectAsStateWithLifecycle()
    val mapTiles by vm.mapTiles.collectAsStateWithLifecycle()
    val beacon by vm.session.peerBeacon.collectAsStateWithLifecycle()
    val sync by vm.session.sync.collectAsStateWithLifecycle()
    val now = rememberNow()
    DarkStatusBarIcons(enabled = mapTiles)

    Box(
        Modifier
            .fillMaxSize()
            .padding(padding),
    ) {
        if (mapTiles) {
            TrackMap(
                dayTrack,
                follow,
                onUserMoved = { vm.setFollow(false) },
                description = mapDescription(last),
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            TrackCanvas(
                dayTrack.takeLast(TRACK_ON_CANVAS),
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow),
            )
        }
        // День из Истории остаётся на карте, пока его не закрыть: без метки
        // вчерашний трек читался бы как сегодняшний рядом с последней точкой.
        val day = shownDay
        if (pastDayShown && day != null) {
            InputChip(
                selected = true,
                onClick = vm::showLatestDay,
                label = { Text(dayLabel(day)) },
                trailingIcon = {
                    Icon(painterResource(R.drawable.ms_close), contentDescription = "Вернуть последний день")
                },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        // Баннер ошибки внизу, над карточкой: сверху он закрыл бы атрибуцию карты.
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (mapTiles && !follow && dayTrack.isNotEmpty()) {
                SmallFloatingActionButton(onClick = { vm.setFollow(true) }) {
                    Icon(painterResource(R.drawable.ms_my_location), contentDescription = "Показать последнюю точку")
                }
            }
            syncProblem(sync)?.let { ErrorBanner(it) }
            LastPointCard(vm, beacon, last, now, onOpenSettings)
        }
    }
}

@Composable
private fun LastPointCard(
    vm: MainViewModel,
    beacon: Beacon.Info?,
    last: TrackPoint?,
    now: Long,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val peerVerified by vm.session.verification.peerVerified.collectAsStateWithLifecycle()
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier
                .padding(start = 16.dp, end = 16.dp, top = 16.dp)
                .semantics(mergeDescendants = true) {},
        ) {
            Text(beaconText(beacon, now), style = MaterialTheme.typography.bodyMedium, color = secondary)
            if (last == null) {
                Text("Точек пока нет", style = MaterialTheme.typography.titleLarge)
            } else {
                // Устаревшую точку выдаёт сам возраст и тон потише, без красного.
                val stale = now - last.fix.ts >= ObserverController.SILENCE_MS
                // Возраст меняется каждую секунду: цифры одной ширины, чтобы строка не дёргалась.
                Text(
                    Fmt.ago(last.fix.ts, now),
                    style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                    color = if (stale) secondary else Color.Unspecified,
                )
                Text(pointDetails(last), style = MaterialTheme.typography.bodyMedium, color = secondary)
                trustProblem(last, peerVerified)?.let { (text, isError) ->
                    Text(
                        text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isError) MaterialTheme.colorScheme.error else secondary,
                    )
                }
            }
        }
        if (peerVerified == false) {
            ActionLine(
                "Шифрование не проверено",
                "Проверить",
                Modifier.padding(start = 16.dp, end = 8.dp),
                onOpenSettings,
            )
        }
        Row(
            Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LocateButton(vm, live = beacon?.isLiveAt(now) == true)
            Spacer(Modifier.weight(1f))
            if (last != null) {
                IconButton(onClick = { if (!openGeo(context, last)) vm.notice("Нет приложения карт") }) {
                    Icon(painterResource(R.drawable.ms_open_in_new), contentDescription = "Открыть в другом приложении")
                }
            }
        }
    }
}

/**
 * Запрос точки. Команду выполняет только идущая трансляция, без неё запрос бы
 * потерялся, поэтому кнопка тогда неактивна. Пока ответа нет, в кнопке индикатор.
 */
@Composable
private fun LocateButton(vm: MainViewModel, live: Boolean, tonal: Boolean = false) {
    val locating by vm.locating.collectAsStateWithLifecycle()
    val enabled = live && !locating
    val content: @Composable RowScope.() -> Unit = {
        if (locating) {
            CircularProgressIndicator(Modifier.size(18.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
        }
        Text("Запросить точку")
    }
    if (tonal) {
        FilledTonalButton(onClick = vm::locateNow, enabled = enabled, content = content)
    } else {
        Button(onClick = vm::locateNow, enabled = enabled, content = content)
    }
}

/** Точки выбранного дня списком и выгрузка дня в GPX. */
@Composable
fun HistoryScreen(vm: MainViewModel, padding: PaddingValues) {
    val days by vm.days.collectAsStateWithLifecycle()
    val shownDay by vm.shownDay.collectAsStateWithLifecycle()
    val dayTrack by vm.dayTrack.collectAsStateWithLifecycle()
    val saveGpx = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(GPX_MIME)) { uri ->
        if (uri != null) vm.exportGpx(uri)
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(padding),
    ) {
        val day = shownDay
        if (day == null) {
            EmptyHistory(vm)
            return@Column
        }
        // Дни идут от новых к старым: предыдущий день - следующий в списке.
        val index = days.indexOf(day)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(enabled = index in 0 until days.size - 1, onClick = { vm.showDay(days[index + 1]) }) {
                Icon(painterResource(R.drawable.ms_chevron_left), contentDescription = "Предыдущий день")
            }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(dayLabel(day), style = MaterialTheme.typography.titleMedium)
                Text(
                    "точек: ${dayTrack.size}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(enabled = index > 0, onClick = { vm.showDay(days[index - 1]) }) {
                Icon(painterResource(R.drawable.ms_chevron_right), contentDescription = "Следующий день")
            }
        }
        TextButton(
            onClick = { saveGpx.launch("matrixgeo-$day.gpx") },
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
            Icon(painterResource(R.drawable.ms_download), contentDescription = null)
            Text("Выгрузить в GPX", Modifier.padding(start = 8.dp))
        }
        LazyColumn(Modifier.weight(1f)) {
            items(dayTrack.asReversed(), key = { it.key }) { p ->
                ListItem(
                    supportingContent = {
                        Text(pointCoords(p))
                    },
                    trailingContent = { p.fix.battery?.let { Text(Fmt.battery(it)) } },
                ) { Text(Fmt.time(p.fix.ts)) }
            }
        }
    }
}

/** Отдельная функция: время в ней обновляется каждую секунду, и пересобирается только она. */
@Composable
private fun EmptyHistory(vm: MainViewModel) {
    val beacon by vm.session.peerBeacon.collectAsStateWithLifecycle()
    val now = rememberNow()
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Точек пока нет", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (beacon?.isLiveAt(now) == true) LocateButton(vm, live = true, tonal = true)
    }
}

/** Точка в приложении карт; false, если такого приложения нет. */
private fun openGeo(context: Context, p: TrackPoint): Boolean {
    val c = GeoUri.coords(p.fix.point)
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:$c?q=$c")))
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

private fun dayLabel(day: String): String {
    val d = LocalDate.parse(day)
    val today = LocalDate.now()
    return when (d) {
        today -> "Сегодня"
        today.minusDays(1) -> "Вчера"
        else -> d.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
    }
}

private fun beaconText(b: Beacon.Info?, now: Long): String = when {
    b == null -> "Трансляций ещё не было"
    b.isLiveAt(now) && b.endless -> "Трансляция без срока"
    b.isLiveAt(now) -> "Трансляция до ${Fmt.clock(b.expiresAt, now)}"
    b.live -> "Трансляция закончилась в ${Fmt.clock(b.expiresAt, now)}"
    else -> "Трансляция остановлена"
}

private fun pointDetails(p: TrackPoint): String = listOfNotNull(
    Fmt.clock(p.fix.ts),
    p.fix.point.accuracyM?.let(Fmt::accuracy),
    p.fix.battery?.let { "заряд ${Fmt.battery(it)}" },
).joinToString(", ")

private fun pointCoords(p: TrackPoint): String = listOfNotNull(
    Fmt.coords(p.fix.point.lat, p.fix.point.lon),
    p.fix.point.accuracyM?.let(Fmt::accuracy),
).joinToString(", ")

/**
 * Что не так с доверием к точке: текст и признак ошибки. Непроверенного
 * собеседника показывает отдельная строка со сверкой. Здесь остаётся точка,
 * которую SDK при получении не связал с проверенным устройством: с нового
 * устройства собеседника или полученная до сверки.
 */
private fun trustProblem(p: TrackPoint, peerVerified: Boolean?): TrustProblem? = when {
    !p.encrypted -> TrustProblem("Точка пришла без шифрования", isError = true)
    !p.verified && peerVerified != false -> TrustProblem("Точка с непроверенного устройства", isError = false)
    else -> null
}

private data class TrustProblem(val text: String, val isError: Boolean)

private fun mapDescription(last: TrackPoint?): String =
    last?.let { "Карта, последняя точка в ${Fmt.clock(it.fix.ts)}" } ?: "Карта, точек нет"

private const val TRACK_ON_CANVAS = 2_000
private const val GPX_MIME = "application/gpx+xml"
