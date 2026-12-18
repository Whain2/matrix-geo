package org.matrixgeo.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.PairingCode
import org.matrixgeo.ui.theme.GeoTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // После поворота экрана и пересоздания активности интент тот же, код из него
        // уже принят.
        if (savedInstanceState == null) takePairingCode(intent)
        setContent {
            GeoTheme {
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
        val code = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.dataString?.let(PairingCode::parse)
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let(PairingCode::find)
            else -> return
        }
        if (code == null) {
            Log.w("MainActivity", "ссылка не похожа на код связывания")
            return
        }
        vm.session.verification.offerCode(code)
    }

    companion object {
        /** Открывает приложение по нажатию на уведомление. */
        fun pendingOpen(context: Context): PendingIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

@Composable
private fun Root(vm: MainViewModel) {
    val state by vm.session.state.collectAsStateWithLifecycle()
    // У формы входа одно место вызова на все её состояния: иначе при смене Busy на
    // Failed Compose создал бы её заново, и введённое пропало бы.
    when (val s = state) {
        MatrixSession.State.Starting -> Connecting()

        is MatrixSession.State.Ready -> HomeScreen(vm, s.profile)

        else -> LoginScreen(
            vm,
            error = (s as? MatrixSession.State.Failed)?.message,
            busy = s == MatrixSession.State.Busy,
        )
    }
}

@Composable
private fun Connecting() {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        Text("Подключение к серверу", style = MaterialTheme.typography.bodyLarge)
    }
}
