package org.matrixgeo.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.Fmt
import org.matrixgeo.share.Mode
import org.matrixgeo.share.ShareService
import org.matrixgeo.share.ShareStatus
import org.matrixgeo.share.Strategy

private class ShareDuration(val label: String, val ms: Long)

private val DURATIONS = listOf(
    ShareDuration("15 мин", 15 * 60_000L),
    ShareDuration("1 ч", 60 * 60_000L),
    ShareDuration("8 ч", 8 * 60 * 60_000L),
    ShareDuration("24 ч", 24 * 60 * 60_000L),
)

/** Главный экран отправителя: трансляция одной кнопкой и её состояние. */
@Composable
fun ShareScreen(vm: MainViewModel, padding: PaddingValues, onOpenSettings: () -> Unit) {
    val share by ShareService.status.collectAsStateWithLifecycle()
    val sync by vm.session.sync.collectAsStateWithLifecycle()
    val verified by vm.session.verification.peerVerified.collectAsStateWithLifecycle()
    val continuous by vm.continuousPolling.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var durationIdx by rememberSaveable { mutableIntStateOf(1) }
    var locationDenied by rememberSaveable { mutableStateOf(false) }
    // Разрешение могли выдать в системных настройках, пока экран был скрыт.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (hasFineLocation(context)) locationDenied = false
    }

    val start = {
        val strategy = if (continuous) Strategy.CONTINUOUS else Strategy.ADAPTIVE
        vm.startShare(DURATIONS[durationIdx].ms, strategy)
    }
    val askLocation = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        locationDenied = granted[Manifest.permission.ACCESS_FINE_LOCATION] != true
        if (!locationDenied) start()
    }
    val connectionProblem = syncProblem(sync)

    // Главное действие внизу, под большим пальцем, остальное прокручивается над ним.
    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .padding(16.dp),
    ) {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            connectionProblem?.let { ErrorBanner(it) }
            Text(headline(share), style = MaterialTheme.typography.headlineMedium)
            share.lastError?.let { ErrorBanner(it) }
            if (share.active) {
                ShareFacts(share, showQueue = share.lastError != null || connectionProblem != null)
            } else {
                Text("Длительность", style = MaterialTheme.typography.titleMedium)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    DURATIONS.forEachIndexed { i, d ->
                        SegmentedButton(
                            selected = durationIdx == i,
                            onClick = { durationIdx = i },
                            shape = SegmentedButtonDefaults.itemShape(index = i, count = DURATIONS.size),
                        ) { Text(d.label) }
                    }
                }
            }
        }
        if (verified == false) {
            ActionLine("Шифрование не проверено", "Проверить", onAction = onOpenSettings)
        }
        if (locationDenied && !share.active) {
            ActionLine("Нет доступа к местоположению", "Открыть настройки") { openAppSettings(context) }
        }
        val big = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .height(56.dp)
        if (share.active) {
            FilledTonalButton(onClick = vm::stopShare, modifier = big) { Text("Остановить") }
        } else {
            Button(
                onClick = {
                    if (hasFineLocation(context)) {
                        start()
                    } else {
                        askLocation.launch(
                            arrayOf(
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                            ),
                        )
                    }
                },
                enabled = !share.starting,
                modifier = big,
            ) { Text("Начать трансляцию") }
        }
    }
}

@Composable
private fun ShareFacts(s: ShareStatus, showQueue: Boolean) {
    Column {
        InfoRow("Последняя точка", s.lastFix?.let { f -> Fmt.clock(f.ts) + accuracy(f.point.accuracyM) } ?: "ещё нет")
        // Очередь растёт и пустеет с каждой точкой; на экране она нужна, только когда
        // точки не уходят.
        if (showQueue && s.queued > 0) InfoRow("В очереди", s.queued.toString())
        s.lastCommandAt?.let { InfoRow("Запрос наблюдателя", Fmt.clock(it)) }
    }
}

private fun hasFineLocation(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

private fun headline(s: ShareStatus) = when {
    s.active -> s.expiresAt?.let { "Идёт до ${Fmt.clock(it)}" } ?: "Идёт"
    s.starting -> "Запуск"
    else -> "Выключена"
}

/** Режим опроса для раздела Отладка. */
fun modeName(s: ShareStatus) = when {
    s.strategy == Strategy.CONTINUOUS -> "опрос раз в 5 с"
    s.mode == Mode.MOVING -> "движение"
    s.mode == Mode.STATIONARY -> "стоянка"
    else -> "запуск"
}

fun accuracy(m: Double?): String = m?.let { ", ±${it.toInt()}${Fmt.NBSP}м" }.orEmpty()
