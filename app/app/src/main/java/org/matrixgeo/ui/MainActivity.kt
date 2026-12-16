package org.matrixgeo.ui

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.Fmt
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.PairingCode
import org.matrixgeo.matrix.Profile
import org.matrixgeo.matrix.Role
import org.matrixgeo.matrix.RoomStatus
import org.matrixgeo.matrix.SyncStatus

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
        // После поворота экрана и пересоздания активности интент тот же, код из него
        // уже принят.
        if (savedInstanceState == null) takePairingCode(intent)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Root(vm)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takePairingCode(intent)
    }

    /**
     * Код приходит ссылкой matrixgeo://pair или текстом через "Поделиться". И то и
     * другое может прислать любое приложение или страница, поэтому код только
     * запоминается, а сверку или вход запускает человек кнопкой, видя, от кого код.
     */
    private fun takePairingCode(intent: Intent?) {
        val data = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            else -> null
        } ?: return
        val code = PairingCode.parse(data)
        if (code == null) {
            Log.w("MainActivity", "ссылка не похожа на код связывания")
            return
        }
        vm.session.verification.offerCode(code)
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
            MatrixSession.State.Starting, MatrixSession.State.Busy -> Text("Подключение к серверу...")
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
    val recoveryKey = rememberTextFieldState()
    val code by vm.session.verification.incomingCode.collectAsStateWithLifecycle()

    // Код связывания задаёт сервер и собеседника, роль берётся обратная его роли.
    LaunchedEffect(code) {
        val c = code ?: return@LaunchedEffect
        homeserver = c.homeserver
        peer = c.userId
        role = if (c.role == Role.OBSERVER) Role.SENDER else Role.OBSERVER
    }

    Text("Вход в Matrix", style = MaterialTheme.typography.headlineSmall)
    if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
    val c = code
    if (c != null) {
        Text("Сервер и собеседник взяты из кода связывания ${c.userId}. После входа сверку по коду запускает кнопка в разделе сверки.")
    } else {
        ScanCodeButton(onCode = vm.session.verification::offerCode)
    }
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
    OutlinedSecureTextField(recoveryKey, Modifier.fillMaxWidth(), label = { Text("Ключ восстановления, если входили раньше") })
    Text(
        "Без ключа при повторном входе ключи подписи создаются заново, и собеседника придётся сверить снова, по эмодзи или QR-коду.",
        style = MaterialTheme.typography.bodySmall,
    )
    Button(
        onClick = { vm.login(homeserver, user, password.text.toString(), role, peer, recoveryKey.text.toString()) },
        enabled = user.isNotBlank() && password.text.isNotEmpty() && peer.startsWith("@"),
    ) { Text("Войти") }
}

@Composable
private fun Home(vm: MainViewModel, profile: Profile) {
    val sync by vm.session.sync.collectAsStateWithLifecycle()
    val room by vm.session.room.collectAsStateWithLifecycle()
    val status by vm.actionStatus.collectAsStateWithLifecycle()

    Text(profile.userId, style = MaterialTheme.typography.titleMedium)
    Text("Устройство ${profile.deviceId}, роль: ${roleName(profile.role)}")
    Text("Собеседник ${profile.peerUserId}")
    Text(syncText(sync))
    Text(roomText(room, profile))
    HorizontalDivider()

    when (profile.role) {
        Role.SENDER -> SenderPanel(vm)
        Role.OBSERVER -> ObserverPanel(vm)
    }
    status?.let { Text(it) }

    HorizontalDivider()
    VerificationPanel(vm, profile)
    HorizontalDivider()
    RecoveryPanel(vm)
    HorizontalDivider()
    SetupPanel(vm, profile.role)
    HorizontalDivider()
    OutlinedButton(onClick = vm::logout) { Text("Выйти") }
}

fun roleName(r: Role) = when (r) {
    Role.SENDER -> "отправитель"
    Role.OBSERVER -> "наблюдатель"
}

private fun syncText(s: SyncStatus): String {
    val mode = if (s.continuous) "постоянная" else "по push"
    val ok = s.lastOkAt?.let { "синхронизация $mode, последняя ${Fmt.time(it)}" }
        ?: "синхронизации ещё не было ($mode)"
    if (s.lastError == null) return ok
    val retry = s.nextRetryAt?.let { ", повтор в ${Fmt.time(it)}" } ?: ""
    return "$ok\nошибка (${s.failuresInRow} подряд)$retry: ${s.lastError}"
}

private fun roomText(r: RoomStatus?, p: Profile): String = when {
    r != null -> "Комната ${r.roomId}\n${r.membership}, шифрование ${r.encryption}"
    p.roomId != null -> "Комната ${p.roomId} ещё не загружена"
    p.role == Role.OBSERVER -> "Ждём приглашения от ${p.peerUserId}"
    else -> "Комнаты пока нет"
}
