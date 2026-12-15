package org.matrixgeo.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.Fmt
import org.matrixgeo.share.Mode
import org.matrixgeo.share.ShareService
import org.matrixgeo.share.ShareStatus
import org.matrixgeo.share.Strategy

private val DURATIONS = listOf(
    "15 мин" to 15 * 60_000L,
    "1 ч" to 60 * 60_000L,
    "8 ч" to 8 * 60 * 60_000L,
    "24 ч" to 24 * 60 * 60_000L,
)

@Composable
fun SenderPanel(vm: MainViewModel) {
    val share by ShareService.status.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var durationIdx by rememberSaveable { mutableIntStateOf(1) }
    var continuous by rememberSaveable { mutableStateOf(false) }
    val strategy = if (continuous) Strategy.CONTINUOUS else Strategy.ADAPTIVE

    val askLocation = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
            vm.startShare(DURATIONS[durationIdx].second, strategy)
        }
    }

    Text("Трансляция", style = MaterialTheme.typography.titleMedium)
    when {
        share.active -> {
            Text(statusText(share))
            Button(onClick = vm::stopShare) { Text("Остановить трансляцию") }
        }
        share.starting -> Text("Запуск трансляции...")
        else -> {
            share.lastError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("Длительность")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DURATIONS.forEachIndexed { i, (label, _) ->
                    FilterChip(selected = durationIdx == i, onClick = { durationIdx = i }, label = { Text(label) })
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(value = continuous, onValueChange = { continuous = it }),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = continuous, onCheckedChange = null)
                Text("Опрос раз в 5 с без экономии (для сравнения в замерах)", Modifier.padding(start = 8.dp))
            }
            Button(onClick = {
                val has = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
                if (has) {
                    vm.startShare(DURATIONS[durationIdx].second, strategy)
                } else {
                    askLocation.launch(
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                    )
                }
            }) { Text("Начать трансляцию") }
        }
    }
    OutlinedButton(onClick = vm::ensureRoom) { Text("Создать или найти комнату") }
}

private fun statusText(s: ShareStatus): String = buildString {
    val mode = when {
        s.strategy == Strategy.CONTINUOUS -> "опрос раз в 5 с"
        s.mode == Mode.MOVING -> "движение (опрос раз в 10 с)"
        s.mode == Mode.STATIONARY -> "стоянка (GPS выключен, контрольная точка раз в 5-9 мин)"
        else -> "запуск"
    }
    appendLine("Режим: $mode")
    appendLine("Источник: ${s.source ?: "выбирается"}")
    s.lastFix?.let { f ->
        val acc = f.point.accuracyM?.let { ", ±${it.toInt()} м" } ?: ""
        appendLine("Последняя точка снята в ${Fmt.time(f.ts)}$acc")
    }
    appendLine("Отправлено точек: ${s.sentPoints}" + (s.lastSentAt?.let { ", последняя отправка ${Fmt.time(it)}" } ?: ""))
    appendLine("В очереди: ${s.queued}")
    s.expiresAt?.let { appendLine("Трансляция до ${Fmt.dateTime(it)}") }
    s.lastCommandAt?.let { appendLine("Запрос точки от наблюдателя в ${Fmt.time(it)}") }
    s.lastError?.let { append("Ошибка: $it") }
}.trimEnd()
