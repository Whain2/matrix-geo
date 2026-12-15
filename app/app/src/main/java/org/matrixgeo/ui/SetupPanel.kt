package org.matrixgeo.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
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
import org.matrixgeo.location.MicrogLocationSource
import org.matrixgeo.matrix.Role

/**
 * Что нужно для работы в фоне, и кнопки, чтобы это дать. Состояние перечитывается
 * при каждом возврате на экран: разрешения и исключение из оптимизации батареи
 * пользователь меняет в системных настройках.
 */
@Composable
fun SetupPanel(vm: MainViewModel, role: Role) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        tick++
        vm.push.refreshDistributors()
    }
    val push by vm.push.state.collectAsStateWithLifecycle()
    val registered by vm.push.registered.collectAsStateWithLifecycle()

    val fine = remember(tick) { granted(context, Manifest.permission.ACCESS_FINE_LOCATION) }
    val background = remember(tick) { granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
    val notifications = remember(tick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || granted(context, Manifest.permission.POST_NOTIFICATIONS)
    }
    val battery = remember(tick) {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }
    val microg = remember(tick) { MicrogLocationSource.findTarget(context) }

    val bump: (Any) -> Unit = { tick++ }
    val askFine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions(), bump)
    val askSingle = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), bump)

    Text("Работа в фоне", style = MaterialTheme.typography.titleMedium)
    if (role == Role.SENDER) {
        Check("Геолокация", fine) {
            askFine.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        // Android 11+ даёт "разрешить всегда" только отдельным запросом после
        // обычного разрешения и открывает для этого свои настройки.
        Check("Геолокация всегда (продолжение после перезагрузки)", background, enabled = fine) {
            askSingle.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        Text(
            if (microg != null) "Источник: microG, пакет $microg" else "microG не найден, источник: системный LocationManager",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Check("Уведомления", notifications) { askSingle.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }
    Check("Без ограничений батареи (push и перезапуск в фоне)", battery) {
        requestBatteryExemption(context)
    }
    Text(pushText(push, registered), style = MaterialTheme.typography.bodySmall)
    if (push.distributors.size > 1 && push.distributor == null) {
        OutlinedButton(onClick = { (context as? Activity)?.let(vm.push::pickDistributor) }) {
            Text("Выбрать распределитель push")
        }
    }
}

@Composable
private fun Check(label: String, ok: Boolean, enabled: Boolean = true, onFix: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text((if (ok) "да  " else "нет  ") + label, Modifier.weight(1f))
        if (!ok) OutlinedButton(onClick = onFix, enabled = enabled) { Text("Дать") }
    }
}

private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

// Прямой запрос исключения требует разрешения REQUEST_IGNORE_BATTERY_OPTIMIZATIONS;
// для трансляции геолокации и мессенджера это допустимый случай по правилам Android.
@SuppressLint("BatteryLife")
private fun requestBatteryExemption(context: Context) {
    context.startActivity(
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
    )
}

private fun pushText(s: org.matrixgeo.push.PushState, registered: Boolean): String = buildString {
    append("Push: ")
    when {
        s.distributors.isEmpty() -> append("нет распределителя UnifiedPush, нужно приложение ntfy")
        s.distributor == null -> append("распределитель не выбран")
        else -> append("распределитель ${s.distributor}")
    }
    append(if (registered) ", pusher на сервере есть" else ", pusher не зарегистрирован")
    if (s.pushes > 0) append(", получено ${s.pushes}, последний в ${Fmt.time(s.lastPushAt ?: 0)}")
    s.error?.let { append("\n$it") }
}
