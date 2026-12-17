package org.matrixgeo.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.matrix.Role

/** Значения по умолчанию для стенда из каталога server/: телефон видит его через adb reverse. */
private object StandDefaults {
    const val HOMESERVER = "http://localhost:8008"
    const val SERVER_NAME = "matrix-geo.local"

    fun peerFor(role: Role) = when (role) {
        Role.SENDER -> "@observer:$SERVER_NAME"
        Role.OBSERVER -> "@phone:$SERVER_NAME"
    }
}

/**
 * Форма входа. Во время входа она остаётся на экране с неактивной кнопкой: при
 * ошибке введённое не пропадает.
 */
@Composable
fun LoginScreen(vm: MainViewModel, error: String?, busy: Boolean) {
    var homeserver by rememberSaveable { mutableStateOf(StandDefaults.HOMESERVER) }
    var user by rememberSaveable { mutableStateOf("") }
    // Пароль и ключ восстановления не попадают в сохранённое состояние activity:
    // оно передаётся системному процессу. После поворота экрана их вводят снова.
    val password = remember { TextFieldState() }
    val recoveryKey = remember { TextFieldState() }
    var role by rememberSaveable { mutableStateOf(Role.SENDER) }
    var peer by rememberSaveable { mutableStateOf(StandDefaults.peerFor(Role.SENDER)) }
    var editPeer by rememberSaveable { mutableStateOf(false) }
    val code by vm.session.verification.incomingCode.collectAsStateWithLifecycle()
    val approvalUrl by vm.session.resetApproval.collectAsStateWithLifecycle()

    // Код связывания задаёт сервер и собеседника, роль берётся обратная его роли.
    LaunchedEffect(code) {
        val c = code ?: return@LaunchedEffect
        homeserver = c.homeserver
        peer = c.userId
        role = if (c.role == Role.OBSERVER) Role.SENDER else Role.OBSERVER
        editPeer = false
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Вход", style = MaterialTheme.typography.headlineMedium)
        if (error != null) ErrorBanner(error)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            Role.entries.forEachIndexed { i, r ->
                SegmentedButton(
                    selected = role == r,
                    onClick = {
                        role = r
                        if (code == null) peer = StandDefaults.peerFor(r)
                    },
                    enabled = !busy,
                    shape = SegmentedButtonDefaults.itemShape(index = i, count = Role.entries.size),
                ) { Text(roleName(r)) }
            }
        }
        if (editPeer) {
            OutlinedTextField(
                homeserver,
                { homeserver = it },
                Modifier.fillMaxWidth(),
                enabled = !busy,
                label = { Text("Сервер") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                singleLine = true,
            )
            OutlinedTextField(
                peer,
                { peer = it },
                Modifier.fillMaxWidth(),
                enabled = !busy,
                label = { Text("Собеседник") },
                placeholder = { Text("@имя:сервер") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                singleLine = true,
            )
        } else {
            PeerSummary(peer, homeserver, enabled = !busy, onEdit = { editPeer = true })
        }
        if (code == null) CodeInput(onCode = vm.session.verification::offerCode, enabled = !busy)
        OutlinedTextField(
            user,
            { user = it },
            Modifier.fillMaxWidth(),
            enabled = !busy,
            label = { Text("Пользователь") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
            singleLine = true,
        )
        OutlinedSecureTextField(password, Modifier.fillMaxWidth(), enabled = !busy, label = { Text("Пароль") })
        OutlinedSecureTextField(
            recoveryKey,
            Modifier.fillMaxWidth(),
            enabled = !busy,
            label = { Text("Ключ восстановления") },
            supportingText = { Text("Для повторного входа") },
        )
        Button(
            onClick = { vm.login(homeserver, user, password.text.toString(), role, peer, recoveryKey.text.toString()) },
            enabled = !busy && user.isNotBlank() && password.text.isNotEmpty() && peer.startsWith("@"),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Text("Войти")
            }
        }
    }
    approvalUrl?.let { ResetApprovalDialog(it) }
}

/**
 * Вход без ключа восстановления пересоздаёт ключи шифрования, и сервер со входом
 * через MAS просит подтвердить это на своём сайте. Вход ждёт до 2 минут.
 */
@Composable
private fun ResetApprovalDialog(url: String) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Подтвердите на сайте сервера") },
        text = { Text("Без ключа восстановления сервер просит подтвердить новые ключи шифрования.") },
        confirmButton = { TextButton(onClick = { uriHandler.openUri(url) }) { Text("Открыть сайт") } },
    )
}

/** Собеседник и сервер одной строкой: обычно они уже подставлены из кода или по роли. */
@Composable
private fun PeerSummary(peer: String, homeserver: String, enabled: Boolean, onEdit: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "Собеседник",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(peer, style = MaterialTheme.typography.bodyLarge)
            Text(
                homeserver,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = onEdit, enabled = enabled) { Text("Изменить") }
    }
}

fun roleName(r: Role) = when (r) {
    Role.SENDER -> "Отправитель"
    Role.OBSERVER -> "Наблюдатель"
}
