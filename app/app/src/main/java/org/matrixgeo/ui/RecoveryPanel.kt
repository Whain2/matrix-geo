package org.matrixgeo.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrix.rustcomponents.sdk.RecoveryState

/**
 * Резервная копия ключей: состояние и только что выданный ключ восстановления.
 * Ключ показывается, пока пользователь не нажмёт "Записал", и больше нигде не
 * хранится.
 */
@Composable
fun RecoveryPanel(vm: MainViewModel) {
    val key by vm.session.newRecoveryKey.collectAsStateWithLifecycle()
    val state by vm.session.recovery.collectAsStateWithLifecycle()
    val context = LocalContext.current

    Text("Резервная копия ключей", style = MaterialTheme.typography.titleMedium)
    val k = key
    if (k != null) {
        Text(
            "Ключ восстановления. Запишите его и храните отдельно от телефона. При повторном входе он вернёт ключи " +
                "подписи, и собеседнику не придётся снова сверять эмодзи. Без него ключи создаются заново.",
        )
        SelectionContainer { Text(k, fontFamily = FontFamily.Monospace) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { copySensitive(context, k) }) { Text("Скопировать") }
            Button(onClick = vm.session::recoveryKeySaved) { Text("Записал") }
        }
        return
    }
    Text(
        when (state) {
            RecoveryState.ENABLED -> "Включена: ключи подписи и комнат лежат на сервере зашифрованными ключом восстановления"
            RecoveryState.INCOMPLETE -> "Неполная: в хранилище не все ключи, нужен новый ключ восстановления"
            RecoveryState.DISABLED -> "Выключена: при повторном входе ключи подписи создадутся заново"
            RecoveryState.UNKNOWN -> "Состояние ещё не известно"
        },
    )
    if (state != RecoveryState.UNKNOWN) {
        OutlinedButton(onClick = vm::newRecoveryKey) {
            Text(if (state == RecoveryState.DISABLED) "Включить" else "Выдать новый ключ восстановления")
        }
    }
}

// Android 13+ показывает скопированный текст во всплывающем окне; с пометкой
// sensitive вместо ключа там точки.
private fun copySensitive(context: Context, text: String) {
    val clip = ClipData.newPlainText("ключ восстановления", text)
    clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}
