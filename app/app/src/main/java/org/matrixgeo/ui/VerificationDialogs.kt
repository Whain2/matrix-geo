package org.matrixgeo.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.Fmt
import org.matrixgeo.matrix.PairingCode
import org.matrixgeo.matrix.PeerVerification
import org.matrixgeo.matrix.PeerVerification.Step
import org.matrixgeo.matrix.Profile

/**
 * Сверка собеседника идёт диалогами поверх любого экрана: запрос от собеседника
 * или код из ссылки приходят в любой момент, и на вкладке настроек их бы не
 * заметили. Начинается сверка кнопками в настройках.
 */
@Composable
fun VerificationDialogs(vm: MainViewModel, profile: Profile) {
    val v = vm.session.verification
    val step by v.step.collectAsStateWithLifecycle()
    val code by v.incomingCode.collectAsStateWithLifecycle()

    val c = code
    if (c != null && step == Step.Idle) {
        IncomingCodeDialog(c, profile, v)
        return
    }
    when (val s = step) {
        Step.Idle -> Unit

        is Step.ShowingCode -> ShowCodeDialog(s, onClose = v::reset)

        Step.Requested -> WaitDialog("Запрос нужно принять на втором телефоне", v::cancel)

        is Step.Incoming -> AlertDialog(
            onDismissRequest = {},
            title = { Text("Запрос проверки шифрования") },
            text = { Text("От ${s.sender}") },
            confirmButton = { TextButton(onClick = { v.accept(s) }) { Text("Принять") } },
            dismissButton = { TextButton(onClick = v::cancel) { Text("Отклонить") } },
        )

        // Обмен ключами и проверка по коду идут без участия пользователя, шаги ему не важны.
        Step.Accepted, Step.Comparing -> WaitDialog(null, v::cancel)

        is Step.Emojis -> EmojiDialog(s, v)

        Step.Waiting -> WaitDialog("Собеседник ещё не подтвердил", v::cancel)

        Step.Done -> AlertDialog(
            onDismissRequest = v::reset,
            title = { Text("Шифрование проверено") },
            confirmButton = { TextButton(onClick = v::reset) { Text("Готово") } },
        )

        is Step.Failed -> AlertDialog(
            onDismissRequest = v::reset,
            title = { Text("Проверка не удалась") },
            text = s.reason?.let { reason -> { Text(reason) } },
            confirmButton = { TextButton(onClick = v::reset) { Text("Закрыть") } },
        )
    }
}

/** Код мог прислать кто угодно, поэтому проверка начинается только кнопкой. */
@Composable
private fun IncomingCodeDialog(code: PairingCode, profile: Profile, v: PeerVerification) {
    val ours = code.userId == profile.peerUserId
    AlertDialog(
        onDismissRequest = v::dropCode,
        title = { Text("Код связывания") },
        text = {
            if (ours) {
                Text("От ${code.userId}")
            } else {
                Text(
                    "Код от ${code.userId}, а собеседник ${profile.peerUserId}. Для другого собеседника нужно выйти и войти заново.",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        confirmButton = {
            if (ours) TextButton(onClick = { v.startWithCode(code) }) { Text("Проверить") }
        },
        dismissButton = { TextButton(onClick = v::dropCode) { Text(if (ours) "Отмена" else "Закрыть") } },
    )
}

@Composable
private fun ShowCodeDialog(s: Step.ShowingCode, onClose: () -> Unit) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Код для собеседника") },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                QrImage(s.uri, Modifier.size(260.dp))
                Text("Действует до ${Fmt.clock(s.until)}", style = MaterialTheme.typography.bodySmall)
                // Код текстом для собеседника, который не рядом: его вставляют в
                // "Ввести код" на втором телефоне.
                TextButton(onClick = { copyText(context, "код связывания", s.uri, sensitive = true) }) {
                    Text("Копировать")
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
    )
}

@Composable
private fun EmojiDialog(s: Step.Emojis, v: PeerVerification) {
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("Сравните с экраном собеседника") },
        text = {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for ((symbol, name) in s.items) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(symbol, style = MaterialTheme.typography.headlineLarge)
                        Text(name, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = v::approve) { Text("Совпадают") } },
        dismissButton = { TextButton(onClick = v::decline) { Text("Не совпадают") } },
    )
}

@Composable
private fun WaitDialog(text: String?, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Проверка шифрования") },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator(Modifier.size(24.dp))
                if (text != null) Text(text)
            }
        },
        confirmButton = { TextButton(onClick = onCancel) { Text("Отмена") } },
    )
}
