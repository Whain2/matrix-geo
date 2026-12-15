package org.matrixgeo.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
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
import org.matrixgeo.matrix.PeerVerification.Step

@Composable
fun VerificationPanel(vm: MainViewModel) {
    val v = vm.session.verification
    val step by v.step.collectAsStateWithLifecycle()
    val verified by v.peerVerified.collectAsStateWithLifecycle()

    Text("Сверка собеседника", style = MaterialTheme.typography.titleMedium)
    Text(
        when (verified) {
            true -> "Собеседник проверен сверкой эмодзи"
            false -> "Собеседник не проверен: точки зашифрованы, но подмену его устройства сервером приложение не заметит"
            null -> "Ключи собеседника ещё не загружены"
        },
    )
    when (val s = step) {
        Step.Idle -> if (verified != true) {
            OutlinedButton(onClick = v::request) { Text("Сверить по эмодзи") }
        }
        Step.Requested -> Text("Запрос отправлен, собеседник должен принять его у себя")
        is Step.Incoming -> {
            Text("Собеседник ${s.sender} (устройство ${s.deviceId}) просит сверку")
            Button(onClick = { v.accept(s) }) { Text("Принять") }
        }
        Step.Accepted -> Text("Запрос принят, обмен ключами...")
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
            Text(s.reason, color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = v::reset, modifier = Modifier) { Text("Закрыть") }
        }
    }
}
