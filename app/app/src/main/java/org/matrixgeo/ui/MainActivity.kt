package org.matrixgeo.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.Profile
import org.matrixgeo.matrix.ReceivedLocation
import org.matrixgeo.matrix.Role
import org.matrixgeo.matrix.RoomStatus
import org.matrixgeo.matrix.SyncStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Значения по умолчанию для стенда из каталога server/: телефон видит его через adb reverse. */
private object StandDefaults {
    const val HOMESERVER = "http://localhost:8008"
    const val SERVER_NAME = "matrix-geo.local"

    fun peerFor(role: Role) = when (role) {
        Role.SENDER -> "@observer:$SERVER_NAME"
        Role.OBSERVER -> "@phone:$SERVER_NAME"
    }
}

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Root(vm)
                }
            }
        }
    }
}

@Composable
private fun Root(vm: MainViewModel) {
    val state by vm.session.state.collectAsStateWithLifecycle()
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when (val s = state) {
            MatrixSession.State.LoggedOut -> LoginForm(vm, error = null)
            is MatrixSession.State.Failed -> LoginForm(vm, error = s.message)
            MatrixSession.State.Busy -> Text("Подключение к серверу...")
            is MatrixSession.State.Ready -> Home(vm, s.profile)
        }
    }
}

@Composable
private fun LoginForm(vm: MainViewModel, error: String?) {
    var homeserver by rememberSaveable { mutableStateOf(StandDefaults.HOMESERVER) }
    var user by rememberSaveable { mutableStateOf("") }
    val password = rememberTextFieldState()
    var role by rememberSaveable { mutableStateOf(Role.SENDER) }
    var peer by rememberSaveable { mutableStateOf(StandDefaults.peerFor(Role.SENDER)) }

    Text("Вход в Matrix", style = MaterialTheme.typography.headlineSmall)
    if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
    OutlinedTextField(homeserver, { homeserver = it }, Modifier.fillMaxWidth(), label = { Text("Сервер") }, singleLine = true)
    OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), label = { Text("Пользователь") }, singleLine = true)
    OutlinedSecureTextField(password, Modifier.fillMaxWidth(), label = { Text("Пароль") })
    Text("Роль")
    for (r in Role.entries) {
        Row(
            Modifier
                .fillMaxWidth()
                .selectable(selected = role == r, onClick = {
                    role = r
                    peer = StandDefaults.peerFor(r)
                }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = role == r, onClick = null)
            Text(roleName(r), Modifier.padding(start = 8.dp))
        }
    }
    OutlinedTextField(peer, { peer = it }, Modifier.fillMaxWidth(), label = { Text("Собеседник (Matrix ID)") }, singleLine = true)
    Button(
        onClick = { vm.login(homeserver, user, password.text.toString(), role, peer) },
        enabled = user.isNotBlank() && password.text.isNotEmpty() && peer.startsWith("@"),
    ) { Text("Войти") }
}

@Composable
private fun Home(vm: MainViewModel, profile: Profile) {
    val sync by vm.session.sync.collectAsStateWithLifecycle()
    val room by vm.session.room.collectAsStateWithLifecycle()
    val status by vm.actionStatus.collectAsStateWithLifecycle()
    val received by vm.received.collectAsStateWithLifecycle()

    Text(profile.userId, style = MaterialTheme.typography.titleMedium)
    Text("Устройство ${profile.deviceId}, роль: ${roleName(profile.role)}")
    Text("Собеседник ${profile.peerUserId}")
    HorizontalDivider()
    Text(syncText(sync))
    Text(roomText(room, profile))
    HorizontalDivider()

    when (profile.role) {
        Role.SENDER -> SenderActions(vm)
        Role.OBSERVER -> ReceivedList(received)
    }
    status?.let { Text(it) }

    HorizontalDivider()
    OutlinedButton(onClick = vm::logout) { Text("Выйти") }
}

@Composable
private fun SenderActions(vm: MainViewModel) {
    val context = LocalContext.current
    val askPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.any { it }) vm.sendCurrentLocation()
    }
    Button(onClick = vm::ensureRoom) { Text("Создать или найти комнату") }
    Button(onClick = {
        val has = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (has) {
            vm.sendCurrentLocation()
        } else {
            askPermission.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            )
        }
    }) { Text("Отправить текущую точку") }
}

@Composable
private fun ReceivedList(items: List<ReceivedLocation>) {
    if (items.isEmpty()) {
        Text("Точек пока нет. Показываются точки, пришедшие после открытия экрана.")
        return
    }
    for (loc in items) {
        val p = loc.point
        val acc = p.accuracyM?.let { String.format(Locale.ROOT, " ±%.0f м", it) } ?: ""
        Text(
            String.format(Locale.ROOT, "%.6f, %.6f", p.lat, p.lon) + acc + "\n" +
                "снята ${loc.fixTs?.let(::time) ?: "?"}, на сервере ${time(loc.serverTs)}\n" +
                "от ${loc.sender}, устройство ${loc.senderDevice ?: "?"}, " +
                if (loc.encrypted) "пришла зашифрованной" else "пришла БЕЗ шифрования",
        )
    }
}

private fun roleName(r: Role) = when (r) {
    Role.SENDER -> "отправитель"
    Role.OBSERVER -> "наблюдатель"
}

private fun syncText(s: SyncStatus): String {
    val ok = s.lastOkAt?.let { "последняя синхронизация ${time(it)}" } ?: "синхронизации ещё не было"
    if (s.lastError == null) return ok
    val retry = s.nextRetryAt?.let { ", повтор в ${time(it)}" } ?: ""
    return "$ok\nошибка (${s.failuresInRow} подряд)$retry: ${s.lastError}"
}

private fun roomText(r: RoomStatus?, p: Profile): String = when {
    r != null -> "Комната ${r.roomId}\n${r.membership}, шифрование ${r.encryption}"
    p.roomId != null -> "Комната ${p.roomId} ещё не загружена"
    p.role == Role.OBSERVER -> "Ждём приглашения от ${p.peerUserId}"
    else -> "Комнаты пока нет"
}

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

private fun time(ms: Long): String = timeFormat.format(Instant.ofEpochMilli(ms))
