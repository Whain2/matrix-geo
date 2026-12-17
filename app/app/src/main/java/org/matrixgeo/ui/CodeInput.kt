package org.matrixgeo.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
 * Ввод кода связывания сканером QR с экрана собеседника. Разрешение на камеру
 * спрашивается по нажатию, а не заранее.
 */
@Composable
fun CodeInput(onCode: (PairingCode) -> Unit) {
    val context = LocalContext.current
    var scanning by rememberSaveable { mutableStateOf(false) }
    var cameraDenied by rememberSaveable { mutableStateOf(false) }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scanning = granted
        cameraDenied = !granted
    }

    OutlinedButton(onClick = {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) scanning = true else askCamera.launch(Manifest.permission.CAMERA)
    }) {
        Icon(painterResource(R.drawable.ms_qr_code_scanner), contentDescription = null)
        Text("Сканировать QR", Modifier.padding(start = 8.dp))
    }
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
}
