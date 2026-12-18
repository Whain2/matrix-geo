package org.matrixgeo.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.matrixgeo.Fmt
import org.matrixgeo.location.MicrogLocationSource
import org.matrixgeo.matrix.Profile
import org.matrixgeo.matrix.Role
import org.matrixgeo.matrix.SyncStatus
import org.matrixgeo.share.ShareService
import org.matrixgeo.share.Strategy

/** Сведения для разбора и показа: учётная запись, синхронизация, источники точек и push. */
@Composable
fun DebugScreen(vm: MainViewModel, profile: Profile, padding: PaddingValues) {
    val context = LocalContext.current
    val sync by vm.session.sync.collectAsStateWithLifecycle()
    val room by vm.session.room.collectAsStateWithLifecycle()
    val push by vm.push.state.collectAsStateWithLifecycle()
    val share by ShareService.status.collectAsStateWithLifecycle()
    val continuous by vm.continuousPolling.collectAsStateWithLifecycle()
    val microg by produceState("проверяется") {
        value = withContext(Dispatchers.IO) { MicrogLocationSource.detectTarget(context) } ?: "не найден"
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState()),
    ) {
        if (profile.role == Role.SENDER) {
            ListItem(
                checked = continuous,
                onCheckedChange = vm::setContinuousPolling,
                trailingContent = { Switch(checked = continuous, onCheckedChange = null) },
            ) { Text("Опрос раз в 5 с") }
        }
        CopyableItem("Учётная запись", profile.userId)
        CopyableItem("Устройство", profile.deviceId)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            InfoRow("Синхронизация", syncText(sync))
            InfoRow("Комната", room?.let { "${it.membership}, ${it.encryption}" } ?: "нет")
            if (profile.role == Role.SENDER) {
                InfoRow(
                    "Режим",
                    when {
                        !share.active -> "нет трансляции"
                        share.strategy == Strategy.CONTINUOUS -> "опрос раз в 5 с"
                        else -> share.modeName
                    },
                )
                InfoRow("Отправлено точек", share.sentPoints.toString())
                InfoRow("В очереди", share.queued.toString())
                InfoRow("microG", microg)
            }
            InfoRow("Push", push.distributor ?: "нет")
            push.error?.let { InfoRow("Ошибка push", it) }
            push.lastPushAt?.let { InfoRow("Push получено", "${push.pushes}, последний в ${Fmt.time(it)}") }
        }
    }
}

private fun syncText(s: SyncStatus): String {
    val mode = if (s.continuous) "постоянная" else "по push"
    val last = s.lastOkAt?.let { ", ${Fmt.time(it)}" }.orEmpty()
    return mode + last
}
