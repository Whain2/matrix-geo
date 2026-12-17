package org.matrixgeo.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.Fmt
import org.matrixgeo.matrix.PeerVerification.Step
import org.matrixgeo.matrix.Profile

@Composable
fun VerificationPanel(vm: MainViewModel, profile: Profile) {
    val v = vm.session.verification
    val step by v.step.collectAsStateWithLifecycle()
    val verified by v.peerVerified.collectAsStateWithLifecycle()
    val code by v.incomingCode.collectAsStateWithLifecycle()

    Text("Сверка собеседника", style = MaterialTheme.typography.titleMedium)
    Text(
        when (verified) {
            true -> "Собеседник проверен сверкой"
            false -> "Собеседник не проверен: точки зашифрованы, но подмену его устройства сервером приложение не заметит"
            null -> "Ключи собеседника ещё не загружены"
        },
    )
    code?.let { c ->
        if (c.userId == profile.peerUserId) {
            Text("Открыт код связывания от ${c.userId}. Приложения сверят друг друга сами, эмодзи сравнивать не нужно.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { v.startWithCode(c) }) { Text("Сверить по коду") }
                OutlinedButton(onClick = v::dropCode) { Text("Отмена") }
            }
        } else {
            Text(
                "Код связывания от ${c.userId}, а собеседник в профиле ${profile.peerUserId}. Для связывания с ${c.userId} нужно выйти и войти заново.",
                color = MaterialTheme.colorScheme.error,
            )
            OutlinedButton(onClick = v::dropCode) { Text("Закрыть") }
        }
    }
    when (val s = step) {
        Step.Idle -> if (verified != true) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = v::request) { Text("Сверить по эмодзи") }
                OutlinedButton(onClick = { v.showCode(profile.homeserverUrl, profile.role) }) { Text("Показать QR-код") }
            }
            if (code == null) ScanCodeButton(onCode = v::offerCode)
        }
        is Step.ShowingCode -> {
            Text("Код нужно открыть камерой телефона собеседника. Код действует до ${Fmt.time(s.until)}.")
            QrImage(s.uri, Modifier.size(260.dp))
            OutlinedButton(onClick = v::reset) { Text("Убрать код") }
        }
        Step.Requested -> Text("Запрос отправлен, собеседник должен принять его у себя")
        is Step.Incoming -> {
            Text("Собеседник ${s.sender} (устройство ${s.deviceId}) просит сверку")
            Button(onClick = { v.accept(s) }) { Text("Принять") }
        }
        Step.Accepted -> Text("Запрос принят, обмен ключами...")
        Step.Comparing -> Text("Приложения сравнивают эмодзи по коду связывания...")
        is Step.Emojis -> {
            Text("Сравните эмодзи с экраном собеседника:")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for ((symbol, name) in s.items) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(symbol, fontSize = 28.sp)
                        Text(name, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = v::approve) { Text("Совпадают") }
                OutlinedButton(onClick = v::decline) { Text("Не совпадают") }
            }
        }
        Step.Waiting -> Text("Ждём подтверждения собеседника")
        Step.Done -> {
            Text("Сверка завершена")
            OutlinedButton(onClick = v::reset) { Text("Готово") }
        }
        is Step.Failed -> {
            s.reason?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            OutlinedButton(onClick = v::reset, modifier = Modifier) { Text("Закрыть") }
        }
    }
}
