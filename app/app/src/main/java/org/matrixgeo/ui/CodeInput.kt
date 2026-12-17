package org.matrixgeo.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import org.matrixgeo.R
import org.matrixgeo.matrix.PairingCode

/**
 * Ввод кода связывания: сканером QR с экрана собеседника или текстом, который
 * собеседник прислал через мессенджер. Разрешение на камеру спрашивается по
 * нажатию, а не заранее.
 */
@Composable
fun CodeInput(
    onCode: (PairingCode) -> Unit,
    enabled: Boolean = true,
    // Кнопки открытия сканера и ввода: на экране входа это строка кнопок, в
    // настройках пункты панели проверки шифрования. Диалоги и состояние общие.
    buttons: @Composable (scan: () -> Unit, type: () -> Unit) -> Unit = { scan, type ->
        CodeButtons(scan, type, enabled)
    },
) {
    val context = LocalContext.current
    var scanning by rememberSaveable { mutableStateOf(false) }
    var typing by rememberSaveable { mutableStateOf(false) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scanning = granted
        cameraDenied = !granted
    }

    buttons(
        {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) scanning = true else askCamera.launch(Manifest.permission.CAMERA)
        },
        { typing = true },
    )
    if (cameraDenied) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Нет доступа к камере", Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { openAppSettings(context) }) { Text("Открыть настройки") }
        }
    }

    if (scanning) {
        Dialog(
            onDismissRequest = { scanning = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            QrScanner(
                onCode = { code ->
                    scanning = false
                    onCode(code)
                },
                onClose = { scanning = false },
            )
        }
    }
    if (typing) {
        EnterCodeDialog(
            onCode = { code ->
                typing = false
                onCode(code)
            },
            onDismiss = { typing = false },
        )
    }
}

@Composable
private fun CodeButtons(scan: () -> Unit, type: () -> Unit, enabled: Boolean) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = scan, enabled = enabled) {
            Icon(painterResource(R.drawable.ms_qr_code_scanner), contentDescription = null)
            Text("Сканировать QR", Modifier.padding(start = 8.dp))
        }
        TextButton(onClick = type, enabled = enabled) { Text("Ввести код") }
    }
}

@Composable
private fun EnterCodeDialog(onCode: (PairingCode) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    // В коде секрет сверки, поэтому текст не попадает в сохранённое состояние
    // activity: оно передаётся системному процессу.
    var text by remember { mutableStateOf("") }
    val code = remember(text) { PairingCode.find(text) }
    val wrong = text.isNotBlank() && code == null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Код связывания") },
        text = {
            OutlinedTextField(
                text,
                { text = it },
                Modifier.fillMaxWidth(),
                label = { Text("Код") },
                trailingIcon = {
                    IconButton(onClick = { clipboardText(context)?.let { text = it } }) {
                        Icon(painterResource(R.drawable.ms_content_paste), contentDescription = "Вставить")
                    }
                },
                supportingText = if (wrong) ({ Text("Это не код связывания") }) else null,
                isError = wrong,
                maxLines = 4,
            )
        },
        confirmButton = {
            TextButton(onClick = { code?.let(onCode) }, enabled = code != null) { Text("Применить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } },
    )
}

private fun clipboardText(context: Context): String? =
    context.getSystemService(ClipboardManager::class.java).primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(context)
        ?.toString()
