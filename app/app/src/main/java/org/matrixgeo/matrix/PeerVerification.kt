package org.matrixgeo.matrix

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SessionVerificationControllerDelegate
import org.matrix.rustcomponents.sdk.SessionVerificationData
import org.matrix.rustcomponents.sdk.SessionVerificationRequestDetails

/**
 * Сверка собеседника по эмодзи (SAS). После сверки его ключ подписи считается
 * проверенным, и SDK помечает его точки как пришедшие с проверенного устройства.
 * Без сверки шифрование защищает от чтения сервером, но не от подставного
 * устройства, которое сервер мог бы добавить в учётную запись собеседника.
 *
 * Контроллер SDK создаётся сразу после входа: обработчики входящих запросов SDK
 * передают запрос только уже созданному контроллеру. Для сверки другого
 * пользователя SDK требует полной перекрёстной подписи у своей учётной записи,
 * её включает autoEnableCrossSigning при входе.
 */
class PeerVerification(private val scope: CoroutineScope) {
    sealed interface Step {
        data object Idle : Step
        data object Requested : Step
        data class Incoming(val sender: String, val flowId: String, val deviceId: String) : Step
        data object Accepted : Step
        data class Emojis(val items: List<Pair<String, String>>) : Step
        data object Waiting : Step
        data object Done : Step
        data class Failed(val reason: String) : Step
    }

    private val _step = MutableStateFlow<Step>(Step.Idle)
    val step: StateFlow<Step> = _step.asStateFlow()

    private val _peerVerified = MutableStateFlow<Boolean?>(null)

    /** null, пока ключи собеседника неизвестны. */
    val peerVerified: StateFlow<Boolean?> = _peerVerified.asStateFlow()

    private var client: Client? = null
    private var controller: SessionVerificationController? = null
    private var peer: String? = null

    suspend fun attach(c: Client, peerUserId: String) {
        client = c
        peer = peerUserId
        try {
            val ctl = c.getSessionVerificationController()
            ctl.setDelegate(Delegate())
            controller = ctl
        } catch (e: Exception) {
            Log.w(TAG, "контроллер сверки не создан", e)
        }
        refresh(fromServer = true)
    }

    fun detach() {
        controller?.setDelegate(null)
        controller = null
        client = null
        _step.value = Step.Idle
        _peerVerified.value = null
    }

    /** Без fromServer читается только локальное хранилище, без запроса к серверу. */
    suspend fun refresh(fromServer: Boolean = false) {
        val c = client ?: return
        val p = peer ?: return
        _peerVerified.value = try {
            c.encryption().userIdentity(p, fromServer)?.isVerified()
        } catch (e: Exception) {
            null
        }
    }

    fun request() = act("запрос") {
        _step.value = Step.Requested
        it.requestUserVerification(peer ?: error("нет собеседника"))
    }

    fun accept(incoming: Step.Incoming) = act("ответ") {
        it.acknowledgeVerificationRequest(incoming.sender, incoming.flowId)
        it.acceptVerificationRequest()
        _step.value = Step.Accepted
    }

    fun approve() = act("подтверждение") {
        _step.value = Step.Waiting
        it.approveVerification()
    }

    fun decline() = act("отказ") {
        it.declineVerification()
        _step.value = Step.Failed("эмодзи не совпали, сверка отменена")
    }

    fun cancel() = act("отмена") {
        it.cancelVerification()
        _step.value = Step.Idle
    }

    fun reset() {
        _step.value = Step.Idle
    }

    private fun act(name: String, block: suspend (SessionVerificationController) -> Unit) {
        scope.launch {
            val ctl = controller
            if (ctl == null) {
                _step.value = Step.Failed("сверка недоступна: нет контроллера")
                return@launch
            }
            try {
                block(ctl)
            } catch (e: Exception) {
                Log.w(TAG, "сверка: $name не удался", e)
                _step.value = Step.Failed("$name: ${e.message}")
            }
        }
    }

    private inner class Delegate : SessionVerificationControllerDelegate {
        override fun didReceiveVerificationRequest(details: SessionVerificationRequestDetails) {
            // Сверка принимается только от собеседника из профиля.
            if (details.senderProfile.userId != peer) {
                Log.i(TAG, "запрос сверки от ${details.senderProfile.userId} пропущен")
                return
            }
            _step.value = Step.Incoming(details.senderProfile.userId, details.flowId, details.deviceId)
        }

        override fun didAcceptVerificationRequest() {
            _step.value = Step.Accepted
            act("переход к эмодзи") { it.startSasVerification() }
        }

        override fun didStartSasVerification() = Unit

        override fun didReceiveVerificationData(data: SessionVerificationData) {
            _step.value = when (data) {
                is SessionVerificationData.Emojis -> Step.Emojis(data.emojis.map { it.symbol() to it.description() })
                else -> Step.Failed("собеседник предложил сверку числами, приложение показывает только эмодзи")
            }
        }

        override fun didFail() {
            _step.value = Step.Failed("сверка не удалась")
        }

        override fun didCancel() {
            _step.value = Step.Failed("сверка отменена")
        }

        override fun didFinish() {
            _step.value = Step.Done
            scope.launch { refresh() }
        }
    }

    private companion object {
        const val TAG = "PeerVerification"
    }
}
