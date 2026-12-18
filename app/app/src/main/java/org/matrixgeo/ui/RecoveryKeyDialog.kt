package org.matrixgeo.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Только что выданный ключ восстановления. Ключ виден, пока не нажато "Готово",
 * и больше нигде не хранится, поэтому случайным касанием мимо диалог не закрывается.
 */
@Composable
fun RecoveryKeyDialog(vm: MainViewModel) {
    val key by vm.session.newRecoveryKey.collectAsStateWithLifecycle()
    val k = key ?: return
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text("Ключ восстановления") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Нужен при следующем входе. Храните отдельно от телефона.")
                SelectionContainer {
                    Text(k, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { copyText(context, "ключ восстановления", k, sensitive = true) }) {
                Text("Копировать")
            }
        },
        confirmButton = { TextButton(onClick = vm.session::recoveryKeySaved) { Text("Готово") } },
    )
}
