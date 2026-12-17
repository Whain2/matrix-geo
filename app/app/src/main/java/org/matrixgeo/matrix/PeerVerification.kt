package org.matrixgeo.matrix

import android.util.Log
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
    /** Что сверке по QR нужно от сессии: комната с собеседником и отправка подписи. */
    interface Transport {
        suspend fun prepareRoom()

        suspend fun sendPairMac(mac: String)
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
        data class Failed(val reason: String) : Step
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

    /** Сверка по QR: секрет, своя сторона, свои эмодзи и подпись собеседника. */
    private class Pairing(
        val secret: ByteArray,
        val side: Side,
        val showerUser: String,
        val scannerUser: String,
        val until: Long,
    ) {
        var sas: String? = null
        var peerMac: String? = null
        var macSent = false
        var decided = false
    }

    private val pairingLock = Any()
    private var pairing: Pairing? = null

    suspend fun attach(c: Client, ownUserId: String, peerUserId: String) {
        client = c
        ownUser = ownUserId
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
        synchronized(pairingLock) { pairing = null }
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
        synchronized(pairingLock) { pairing = Pairing(secret, Side.SHOWER, own, p, until) }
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
            _step.value = Step.Failed("собеседник уже проверен, сверка по коду не нужна")
            return@act
        }
        synchronized(pairingLock) {
            pairing = Pairing(code.secret, Side.SCANNER, code.userId, own, System.currentTimeMillis() + CODE_TTL_MS)
        }
        _step.value = Step.Requested
        transport.prepareRoom()
        it.requestUserVerification(code.userId)
    }

    /** Подпись собеседника из события комнаты. Чужие события сессия сюда не передаёт. */
    fun onPeerMac(mac: String, eventId: String) {
        val pr = synchronized(pairingLock) {
            activePairing()?.also { if (it.peerMac == null) it.peerMac = mac }
        }
        if (pr == null) {
            Log.i(TAG, "подпись сверки $eventId пришла без кода связывания, пропущена")
            return
        }
        Log.i(TAG, "подпись сверки $eventId принята")
        decide(pr)
    }

    private fun activePairing(): Pairing? {
        val pr = pairing ?: return null
        if (System.currentTimeMillis() > pr.until) {
            pairing = null
            return null
        }
        return pr
    }

    /** Решение принимается один раз, когда есть и свои эмодзи, и подпись собеседника. */
    private fun decide(pr: Pairing) {
        val (sas, received) = synchronized(pairingLock) {
            val sas = pr.sas ?: return
            val received = pr.peerMac ?: return
            if (pr.decided) return
            pr.decided = true
            sas to received
        }
        val other = if (pr.side == Side.SHOWER) Side.SCANNER else Side.SHOWER
        val expected = PairingMac.compute(pr.secret, other, pr.showerUser, pr.scannerUser, sas)
        if (PairingMac.matches(expected, received)) {
            Log.i(TAG, "подпись собеседника совпала, сверка подтверждается")
            approve()
        } else {
            Log.w(TAG, "подпись собеседника не совпала")
            act("отказ по коду") {
                synchronized(pairingLock) { pairing = null }
                it.declineVerification()
                _step.value = Step.Failed("эмодзи у собеседника другие: возможна подмена ключей, сверка отменена")
            }
        }
    }

    private fun sendOwnMac(pr: Pairing, sas: String) = act("отправка подписи") {
        transport.sendPairMac(PairingMac.compute(pr.secret, pr.side, pr.showerUser, pr.scannerUser, sas))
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
            val incoming = Step.Incoming(details.senderProfile.userId, details.flowId, details.deviceId)
            // Пока показан код, запрос от собеседника принимается без кнопки: его
            // подлинность всё равно решит подпись эмодзи секретом из кода.
            if (synchronized(pairingLock) { activePairing() } != null) accept(incoming) else _step.value = incoming
        }

        override fun didAcceptVerificationRequest() {
            _step.value = Step.Accepted
            act("переход к эмодзи") { it.startSasVerification() }
        }

        override fun didStartSasVerification() = Unit

        override fun didReceiveVerificationData(data: SessionVerificationData) {
            if (data !is SessionVerificationData.Emojis) {
                _step.value = Step.Failed("собеседник предложил сверку числами, приложение показывает только эмодзи")
                return
            }
            val sas = sasString(data)
            // Своя подпись уходит один раз, даже если SDK сообщит эмодзи повторно.
            val (pr, firstSend) = synchronized(pairingLock) {
                val pr = activePairing() ?: return@synchronized null to false
                pr.sas = sas
                val first = !pr.macSent
                pr.macSent = true
                pr to first
            }
            if (pr == null) {
                _step.value = Step.Emojis(data.emojis.map { it.symbol() to it.description() })
                return
            }
            _step.value = Step.Comparing
            if (firstSend) sendOwnMac(pr, sas)
            decide(pr)
        }

        override fun didFail() {
            synchronized(pairingLock) { pairing = null }
            _step.value = Step.Failed("сверка не удалась")
        }

        override fun didCancel() {
            synchronized(pairingLock) { pairing = null }
            _step.value = Step.Failed("сверка отменена")
        }

        override fun didFinish() {
            synchronized(pairingLock) { pairing = null }
            _step.value = Step.Done
            scope.launch { refresh() }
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
