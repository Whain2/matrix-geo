package org.matrixgeo.matrix

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.SessionVerificationController
import org.matrix.rustcomponents.sdk.SessionVerificationControllerDelegate
import org.matrix.rustcomponents.sdk.SessionVerificationData
import org.matrix.rustcomponents.sdk.SessionVerificationRequestDetails
import org.matrixgeo.matrix.PairingMac.Side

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
 *
 * Сверка по QR. Сверки по QR-коду в привязках SDK для Kotlin нет, есть только SAS.
 * Поэтому код связывания ([PairingCode]) несёт одноразовый секрет, а дальше идёт
 * обычная сверка SAS, только эмодзи сравнивает приложение: каждая сторона
 * подписывает свои эмодзи секретом и шлёт подпись собеседнику событием комнаты.
 * Совпала подпись - эмодзи у обоих одинаковые, и сверка подтверждается так же,
 * как кнопкой "Совпадают". Результат - обычная перекрёстная подпись Matrix, её
 * видят и другие клиенты.
 */
class PeerVerification(private val scope: CoroutineScope, private val transport: Transport) {
    /** Что проверке нужно от сессии: комната с собеседником, отправка подписи и смена ключа комнаты. */
    interface Transport {
        suspend fun prepareRoom()

        suspend fun sendPairMac(mac: String)

        /** Следующие события комнаты уйдут с новым ключом Megolm. */
        suspend fun newRoomKey()
    }

    sealed interface Step {
        data object Idle : Step
        data object Requested : Step
        data class Incoming(val sender: String, val flowId: String, val deviceId: String) : Step
        data object Accepted : Step
        data class Emojis(val items: List<Pair<String, String>>) : Step
        data class ShowingCode(val uri: String, val until: Long) : Step
        data object Comparing : Step
        data object Waiting : Step
        data object Done : Step
        data class Failed(val reason: String?) : Step
    }

    private val _step = MutableStateFlow<Step>(Step.Idle)
    val step: StateFlow<Step> = _step.asStateFlow()

    private val _peerVerified = MutableStateFlow<Boolean?>(null)

    /** null, пока ключи собеседника неизвестны. */
    val peerVerified: StateFlow<Boolean?> = _peerVerified.asStateFlow()

    private val _incomingCode = MutableStateFlow<PairingCode?>(null)

    /**
     * Код из открытой ссылки, ещё не пущенный в дело. До входа форма входа берёт из
     * него сервер и собеседника, после входа экран спрашивает, начинать ли сверку.
     */
    val incomingCode: StateFlow<PairingCode?> = _incomingCode.asStateFlow()

    private var client: Client? = null
    private var controller: SessionVerificationController? = null
    private var peer: String? = null
    private var ownUser: String? = null

    // Текущая сверка по QR. Ссылку меняют кнопки экрана и обработчики SDK на
    // разных потоках, поэтому она читается и пишется только под pairingLock.
    private val pairingLock = Any()
    private var pairing: PairingSession? = null

    suspend fun attach(c: Client, ownUserId: String, peerUserId: String) {
        client = c
        ownUser = ownUserId
        peer = peerUserId
        try {
            val ctl = c.getSessionVerificationController()
            ctl.setDelegate(Delegate())
            controller = ctl
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "контроллер сверки не создан", e)
        }
        refresh(fromServer = true)
    }

    fun detach() {
        controller?.setDelegate(null)
        controller = null
        client = null
        synchronized(pairingLock) { pairing = null }
        _step.value = Step.Idle
        _peerVerified.value = null
    }

    /**
     * Без fromServer читается только локальное хранилище. Пока ключей собеседника
     * в нём нет, запрос всё равно идёт на сервер: если собеседник впервые вошёл
     * позже этого устройства, локально его ключи не появятся, и состояние
     * осталось бы "Проверяется" до перезапуска.
     */
    suspend fun refresh(fromServer: Boolean = false) {
        val c = client ?: return
        val p = peer ?: return
        val ask = fromServer || _peerVerified.value == null
        _peerVerified.value = try {
            c.encryption().userIdentity(p, ask)?.isVerified()
        } catch (e: CancellationException) {
            throw e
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
        _step.value = Step.Failed("Эмодзи не совпали, проверка отменена")
    }

    fun cancel() = act("отмена") {
        synchronized(pairingLock) { pairing = null }
        it.cancelVerification()
        _step.value = Step.Idle
    }

    fun reset() {
        if (_step.value is Step.ShowingCode) synchronized(pairingLock) { pairing = null }
        _step.value = Step.Idle
    }

    /**
     * Показать код связывания. Код действует [CODE_TTL_MS]: дольше держать секрет
     * незачем, а снимок экрана со старым кодом после этого ничего не даёт.
     */
    fun showCode(homeserver: String, role: Role) {
        val own = ownUser ?: return
        val p = peer ?: return
        val secret = PairingCode.newSecret()
        val until = System.currentTimeMillis() + CODE_TTL_MS
        synchronized(pairingLock) { pairing = PairingSession(secret, Side.SHOWER, own, p, until) }
        val step = Step.ShowingCode(PairingCode(homeserver, own, role, secret).toUri(), until)
        _step.value = step
        scope.launch {
            delay(CODE_TTL_MS)
            if (_step.value == step) reset()
        }
    }

    /** Код из ссылки; вызывается и до входа. */
    fun offerCode(code: PairingCode) {
        _incomingCode.value = code
    }

    fun dropCode() {
        _incomingCode.value = null
    }

    /**
     * Начать сверку по коду, открытому на этом устройстве. Сначала нужна комната с
     * собеседником: и запрос сверки, и подписи идут через неё.
     */
    fun startWithCode(code: PairingCode) = act("запрос по коду") {
        val own = ownUser ?: error("нет сессии")
        check(code.userId == peer) { "код от ${code.userId}, а собеседник $peer" }
        _incomingCode.value = null
        // SDK не начинает сверку с уже проверенным пользователем и отвечает
        // ошибкой, которую человеку не понять.
        refresh(fromServer = true)
        if (_peerVerified.value == true) {
            _step.value = Step.Failed("Собеседник уже проверен")
            return@act
        }
        val until = System.currentTimeMillis() + CODE_TTL_MS
        synchronized(pairingLock) { pairing = PairingSession(code.secret, Side.SCANNER, code.userId, own, until) }
        _step.value = Step.Requested
        transport.prepareRoom()
        it.requestUserVerification(code.userId)
    }

    /** Подпись собеседника из события комнаты. Чужие события сессия сюда не передаёт. */
    fun onPeerMac(mac: String, eventId: String) {
        val pr = activePairing()
        if (pr == null) {
            Log.i(TAG, "подпись сверки $eventId пришла без кода связывания, пропущена")
            return
        }
        pr.onPeerMac(mac)
        Log.i(TAG, "подпись сверки $eventId принята")
        decide(pr)
    }

    /** Сверка по QR, если код ещё действует; просроченная забывается. */
    private fun activePairing(): PairingSession? = synchronized(pairingLock) {
        val pr = pairing
        if (pr != null && !pr.isActiveAt(System.currentTimeMillis())) pairing = null
        pairing
    }

    private fun decide(pr: PairingSession) {
        when (pr.decide()) {
            null -> Unit

            PairingSession.Verdict.MATCH -> {
                Log.i(TAG, "подпись собеседника совпала, сверка подтверждается")
                approve()
            }

            PairingSession.Verdict.MISMATCH -> {
                Log.w(TAG, "подпись собеседника не совпала")
                act("отказ по коду") {
                    synchronized(pairingLock) { pairing = null }
                    it.declineVerification()
                    _step.value = Step.Failed("Эмодзи у собеседника другие, проверка отменена")
                }
            }
        }
    }

    private fun act(name: String, block: suspend (SessionVerificationController) -> Unit) {
        scope.launch {
            val ctl = controller
            if (ctl == null) {
                Log.w(TAG, "сверка: $name без контроллера SDK")
                _step.value = Step.Failed(null)
                return@launch
            }
            try {
                block(ctl)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "сверка: $name не удался", e)
                _step.value = Step.Failed(null)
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
            val incoming = Step.Incoming(details.senderProfile.userId, details.flowId, details.deviceId)
            // Пока показан код, запрос от собеседника принимается без кнопки: его
            // подлинность всё равно решит подпись эмодзи секретом из кода.
            if (activePairing() != null) {
                accept(incoming)
            } else {
                _step.value = incoming
            }
        }

        override fun didAcceptVerificationRequest() {
            _step.value = Step.Accepted
            act("переход к эмодзи") { it.startSasVerification() }
        }

        override fun didStartSasVerification() = Unit

        override fun didReceiveVerificationData(data: SessionVerificationData) {
            if (data !is SessionVerificationData.Emojis) {
                _step.value = Step.Failed("Проверка числами не поддерживается")
                return
            }
            val pr = activePairing()
            if (pr == null) {
                _step.value = Step.Emojis(data.emojis.map { it.symbol() to it.description() })
                return
            }
            _step.value = Step.Comparing
            val ownMac = pr.onOwnSas(sasString(data))
            if (ownMac != null) act("отправка подписи") { transport.sendPairMac(ownMac) }
            decide(pr)
        }

        override fun didFail() {
            synchronized(pairingLock) { pairing = null }
            _step.value = Step.Failed(null)
        }

        override fun didCancel() {
            synchronized(pairingLock) { pairing = null }
            _step.value = Step.Failed("Проверка отменена")
        }

        override fun didFinish() {
            synchronized(pairingLock) { pairing = null }
            _step.value = Step.Done
            scope.launch {
                refresh()
                // События проверки шли в комнате, и собеседник получил ключ комнаты
                // ещё до её конца. SDK не пересчитывает доверие к уже полученному
                // ключу, поэтому до его смены точки помечались бы непроверенными.
                try {
                    transport.newRoomKey()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "ключ комнаты не сменён", e)
                }
            }
        }
    }

    companion object {
        private const val TAG = "PeerVerification"
        const val CODE_TTL_MS = 10 * 60_000L

        // Описания эмодзи из таблицы SAS спецификации, у обоих устройств одинаковые.
        private fun sasString(data: SessionVerificationData.Emojis) =
            data.emojis.joinToString(" ") { it.description() }
    }
}
