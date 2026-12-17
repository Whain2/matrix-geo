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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.matrix.rustcomponents.sdk.RecoveryState
import org.matrixgeo.Fmt
import org.matrixgeo.R
import org.matrixgeo.location.MicrogLocationSource
import org.matrixgeo.matrix.Profile
import org.matrixgeo.matrix.Role
import org.matrixgeo.matrix.SyncStatus
import org.matrixgeo.push.PushState
import org.matrixgeo.share.ShareService

@Composable
fun SettingsScreen(vm: MainViewModel, profile: Profile, padding: PaddingValues, onOpenDebug: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(padding)
            .verticalScroll(rememberScrollState()),
    ) {
        PeerSection(vm, profile)
        KeySection(vm)
        BackgroundSection(vm, profile.role)
        if (profile.role == Role.OBSERVER) MapSection(vm)
        Spacer(Modifier.height(16.dp))
        ListItem(
            onClick = onOpenDebug,
            trailingContent = { Icon(painterResource(R.drawable.ms_chevron_right), contentDescription = null) },
        ) { Text("Отладка") }
        LogoutButton(vm, profile.role)
    }
}

@Composable
private fun PeerSection(vm: MainViewModel, profile: Profile) {
    val v = vm.session.verification
    val verified by v.peerVerified.collectAsStateWithLifecycle()
    var methods by rememberSaveable { mutableStateOf(false) }

    SectionTitle("Собеседник")
    ListItem(
        supportingContent = {
            Text(
                when (verified) {
                    true -> "Шифрование проверено"
                    false -> "Шифрование не проверено"
                    null -> "Проверяется"
                },
            )
        },
        leadingContent = {
            if (verified == true) {
                Icon(painterResource(R.drawable.ms_verified_user), null, tint = MaterialTheme.colorScheme.primary)
            } else {
                Icon(painterResource(R.drawable.ms_gpp_maybe), null, tint = MaterialTheme.colorScheme.error)
            }
        },
    ) { Text(profile.peerUserId) }
    if (verified != false) return
    Column(Modifier.padding(horizontal = 16.dp)) {
        CodeInput(onCode = v::offerCode) { scan, type ->
            OutlinedButton(onClick = { methods = true }) { Text("Проверить шифрование") }
            if (methods) {
                VerifyMethodsSheet(
                    onDismiss = { methods = false },
                    onShowCode = { v.showCode(profile.homeserverUrl, profile.role) },
                    onScan = scan,
                    onType = type,
                    onEmoji = v::request,
                )
            }
        }
    }
}

/**
 * Способы проверки ключей собеседника. Кто показывает код, а кто его вводит,
 * неважно: проверка симметрична. Эмодзи нужны, когда код передать нечем, но
 * есть голосовая связь.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VerifyMethodsSheet(
    onDismiss: () -> Unit,
    onShowCode: () -> Unit,
    onScan: () -> Unit,
    onType: () -> Unit,
    onEmoji: () -> Unit,
) {
    val state = rememberModalBottomSheetState()
    val scope = rememberCoroutineScope()
    // Действие после того, как панель уехала: иначе диалог или запрос разрешения
    // камеры открывается под ней.
    val pick = { action: () -> Unit ->
        scope.launch { state.hide() }.invokeOnCompletion {
            onDismiss()
            action()
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Text(
            "Проверить шифрование",
            Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            style = MaterialTheme.typography.titleMedium,
        )
        Method(R.drawable.ms_qr_code_2, "Показать код", "Собеседник сканирует его или вводит") { pick(onShowCode) }
        Method(R.drawable.ms_qr_code_scanner, "Сканировать QR", "С экрана собеседника") { pick(onScan) }
        Method(R.drawable.ms_content_paste, "Ввести код", "Присланный собеседником") { pick(onType) }
        Method(R.drawable.ms_mood, "Сравнить эмодзи", "Вместе с собеседником, например по телефону") { pick(onEmoji) }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun Method(icon: Int, title: String, hint: String, onClick: () -> Unit) {
    ListItem(
        onClick = onClick,
        leadingContent = { Icon(painterResource(icon), contentDescription = null) },
        supportingContent = { Text(hint) },
        // Строки лежат на панели и берут её фон, а не свой.
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    ) { Text(title) }
}

@Composable
private fun KeySection(vm: MainViewModel) {
    val state by vm.session.recovery.collectAsStateWithLifecycle()

    SectionTitle("Ключ восстановления")
    ListItem(
        trailingContent = {
            if (state != RecoveryState.UNKNOWN) {
                TextButton(onClick = vm::newRecoveryKey) {
                    Text(if (state == RecoveryState.DISABLED) "Создать" else "Новый ключ")
                }
            }
        },
    ) {
        Text(
            when (state) {
                RecoveryState.ENABLED -> "Создан"
                RecoveryState.INCOMPLETE -> "Нужен новый"
                RecoveryState.DISABLED -> "Не создан"
                RecoveryState.UNKNOWN -> "Проверяется"
            },
        )
    }
}

/**
 * Что нужно для работы в фоне. Состояние перечитывается при каждом возврате на
 * экран: разрешения и исключение из оптимизации батареи меняются в системных
 * настройках.
 */
@Composable
private fun BackgroundSection(vm: MainViewModel, role: Role) {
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
    // Поиск microG опрашивает PackageManager через binder, поэтому не в композиции.
    var microgMissing by remember { mutableStateOf(false) }
    LaunchedEffect(tick) {
        microgMissing = withContext(Dispatchers.IO) { MicrogLocationSource.detectTarget(context) == null }
    }

    val bump: (Any) -> Unit = { tick++ }
    val askFine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions(), bump)
    val askSingle = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), bump)

    SectionTitle("Работа в фоне")
    if (role == Role.SENDER) {
        CheckItem("Геолокация", fine, okText = "Разрешена") {
            askFine.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
        // Android 11+ даёт "разрешить всегда" только отдельным запросом после
        // обычного разрешения и открывает для этого свои настройки.
        CheckItem("Геолокация в фоне", background, okText = "Всегда", enabled = fine) {
            askSingle.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        if (microgMissing) {
            ListItem(
                supportingContent = { Text("Не найден", color = MaterialTheme.colorScheme.error) },
            ) { Text("microG") }
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        CheckItem("Уведомления", notifications, okText = "Разрешены") {
            askSingle.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    CheckItem("Батарея", battery, okText = "Без ограничений", failText = "Ограничена", fixLabel = "Снять") {
        requestBatteryExemption(context)
    }
    val distributorName = remember(push.distributor) { push.distributor?.let { appLabel(context, it) } }
    val pushProblem = push.distributors.isEmpty() || push.distributor == null || !registered
    ListItem(
        supportingContent = {
            val text = pushText(push, distributorName, registered)
            if (pushProblem) Text(text, color = MaterialTheme.colorScheme.error) else Text(text)
        },
        trailingContent = {
            if (push.distributors.size > 1 && push.distributor == null) {
                TextButton(onClick = { (context as? Activity)?.let(vm.push::pickDistributor) }) { Text("Выбрать") }
            }
        },
    ) { Text("Push") }
}

@Composable
private fun CheckItem(
    label: String,
    ok: Boolean,
    okText: String,
    enabled: Boolean = true,
    failText: String = "Нет",
    fixLabel: String = "Разрешить",
    onFix: () -> Unit,
) {
    ListItem(
        supportingContent = {
            if (ok) Text(okText) else Text(failText, color = MaterialTheme.colorScheme.error)
        },
        trailingContent = {
            if (!ok) TextButton(onClick = onFix, enabled = enabled) { Text(fixLabel) }
        },
    ) { Text(label) }
}

@Composable
private fun MapSection(vm: MainViewModel) {
    val mapTiles by vm.mapTiles.collectAsStateWithLifecycle()
    val historyDays by vm.historyDays.collectAsStateWithLifecycle()
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    SectionTitle("Карта и история")
    // Переключатель внутри строки без своего обработчика: строка целиком и есть
    // переключатель, и TalkBack читает его вместе с подписью.
    ListItem(
        checked = mapTiles,
        onCheckedChange = vm::setMapTiles,
        supportingContent = { Text("OpenFreeMap") },
        trailingContent = { Switch(checked = mapTiles, onCheckedChange = null) },
    ) { Text("Подложка карты") }
    Column(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Хранить историю", style = MaterialTheme.typography.bodyLarge)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            HISTORY_CHOICES.forEachIndexed { i, days ->
                SegmentedButton(
                    selected = historyDays == days,
                    onClick = { vm.setHistoryDays(days) },
                    shape = SegmentedButtonDefaults.itemShape(index = i, count = HISTORY_CHOICES.size),
                ) { Text(if (days == 0) "всегда" else "$days дн") }
            }
        }
    }
    TextButton(
        onClick = { confirmClear = true },
        modifier = Modifier.padding(horizontal = 8.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) { Text("Очистить историю") }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Удалить все точки?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    vm.clearTrack()
                }) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Отмена") } },
        )
    }
}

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
            // Режим без экономии нужен для сравнения в замерах и не сохраняется.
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
                InfoRow("Режим", if (share.active) modeName(share) else "нет трансляции")
                InfoRow("Отправлено точек", share.sentPoints.toString())
                InfoRow("В очереди", share.queued.toString())
                InfoRow("microG", microg)
            }
            InfoRow("Push", push.distributor ?: "нет")
            push.error?.let { InfoRow("Ошибка push", it) }
            if (push.pushes >
                0
            ) {
                InfoRow("Push получено", "${push.pushes}, последний в ${Fmt.time(push.lastPushAt ?: 0)}")
            }
        }
    }
}

@Composable
private fun LogoutButton(vm: MainViewModel, role: Role) {
    var confirm by rememberSaveable { mutableStateOf(false) }
    TextButton(
        onClick = { confirm = true },
        modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 16.dp),
    ) {
        Icon(painterResource(R.drawable.ms_logout), contentDescription = null)
        Text("Выйти", Modifier.padding(start = 8.dp))
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Выйти?") },
            text = {
                Text(
                    when (role) {
                        Role.SENDER -> "Трансляция остановится."
                        Role.OBSERVER -> "История точек на этом телефоне удалится."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    vm.logout()
                }) { Text("Выйти") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
        )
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

/** Имя приложения вместо пакета. Распределители видны по queries из манифеста библиотеки UnifiedPush. */
private fun appLabel(context: Context, pkg: String): String = try {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
} catch (e: PackageManager.NameNotFoundException) {
    pkg
}

private fun pushText(s: PushState, name: String?, registered: Boolean): String = when {
    s.distributors.isEmpty() -> "Нет приложения ntfy"
    s.distributor == null -> "Приложение не выбрано"
    !registered -> "$name, не подключено к серверу"
    else -> name ?: s.distributor
}

private fun syncText(s: SyncStatus): String {
    val mode = if (s.continuous) "постоянная" else "по push"
    val last = s.lastOkAt?.let { ", ${Fmt.time(it)}" }.orEmpty()
    return mode + last
}

private val HISTORY_CHOICES = listOf(7, 30, 90, 0)
