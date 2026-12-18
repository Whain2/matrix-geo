package org.matrixgeo.matrix

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Action
import org.matrix.rustcomponents.sdk.AuthData
import org.matrix.rustcomponents.sdk.AuthDataPasswordDetails
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.CrossSigningResetAuthType
import org.matrix.rustcomponents.sdk.EnableRecoveryProgress
import org.matrix.rustcomponents.sdk.EnableRecoveryProgressListener
import org.matrix.rustcomponents.sdk.Encryption
import org.matrix.rustcomponents.sdk.HttpPusherData
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.MembershipState
import org.matrix.rustcomponents.sdk.PushCondition
import org.matrix.rustcomponents.sdk.PushFormat
import org.matrix.rustcomponents.sdk.PusherIdentifiers
import org.matrix.rustcomponents.sdk.PusherKind
import org.matrix.rustcomponents.sdk.RecoveryException
import org.matrix.rustcomponents.sdk.RecoveryState
import org.matrix.rustcomponents.sdk.RecoveryStateListener
import org.matrix.rustcomponents.sdk.RequestConfigOverride
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomMessageLikeEvent
import org.matrix.rustcomponents.sdk.RoomMessageLikeEventsListener
import org.matrix.rustcomponents.sdk.RoomPreset
import org.matrix.rustcomponents.sdk.RoomVisibility
import org.matrix.rustcomponents.sdk.RuleKind
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.ShieldState
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SlidingSyncVersionBuilder
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncSettingsV2
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.VerificationState
import org.matrixgeo.R
import uniffi.matrix_sdk_base.EncryptionState
import uniffi.ruma_events.MessageLikeEventType
import uniffi.ruma_events.StateEventType
import uniffi.ruma_events.messageLikeEventTypeFromString
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import kotlin.random.Random

/** Событие из комнаты собеседников, уже расшифрованное SDK. */
data class RoomEvent(
    val type: String,
    val eventId: String,
    val sender: String,
    val senderDevice: String?,
    val serverTs: Long,
    val contentJson: String,
    val encrypted: Boolean,
    val verified: Boolean,
)

/** Отправленный beacon_info своей трансляции. */
data class SentBeaconInfo(val roomId: String, val eventId: String, val startTs: Long)

data class SyncStatus(
    val lastOkAt: Long? = null,
    val lastError: String? = null,
    val nextRetryAt: Long? = null,
    val continuous: Boolean = false,
)

// Счётчиков участников здесь нет: при обычном /sync без ленивой загрузки участников
// сервер не присылает сводку комнаты, и SDK показывает нули.
data class RoomStatus(
    val membership: Membership,
    val encryption: EncryptionState,
)

/**
 * Клиент Matrix на matrix-rust-sdk для одной учётной записи и одной комнаты 1:1 с
 * собеседником. Один экземпляр на процесс, создаётся в GeoApp.
 *
 * Синхронизация двух видов. Постоянная (длинный опрос по 30 с) идёт, пока её кто-то
 * держит: открытый экран или служба трансляции без настроенного push. Без держателей
 * приложение синхронизируется разово: по push от UnifiedPush и изредка из службы.
 * Так телефон в фоне не держит постоянное соединение с сервером Matrix, его держит
 * только распределитель push, общий для всех приложений.
 *
 * Постоянная синхронизация идёт своим циклом поверх syncOnceV2: цикл syncV2 из SDK
 * завершается на первой сетевой ошибке и сам не возобновляется.
 */
class MatrixSession(
    context: Context,
    private val store: SessionStore,
    private val scope: CoroutineScope,
) {
    sealed interface State {
        data object Starting : State
        data object LoggedOut : State
        data object Busy : State
        data class Ready(val profile: Profile) : State
        data class Failed(val message: String) : State
    }

    private val sessionsDir = File(context.applicationContext.filesDir, "sessions")
    private val appName = context.getString(R.string.app_name)
    private val lock = Mutex()

    // Один запрос /sync за раз: параллельные запросы с одним токеном получили бы одни
    // и те же события дважды.
    private val syncCall = Mutex()

    private val _state = MutableStateFlow<State>(State.Starting)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _sync = MutableStateFlow(SyncStatus())
    val sync: StateFlow<SyncStatus> = _sync.asStateFlow()

    private val _room = MutableStateFlow<RoomStatus?>(null)
    val room: StateFlow<RoomStatus?> = _room.asStateFlow()

    private val _peerBeacon = MutableStateFlow<Beacon.Info?>(null)

    /** beacon_info собеседника из состояния комнаты: идёт ли его трансляция. */
    val peerBeacon: StateFlow<Beacon.Info?> = _peerBeacon.asStateFlow()

    // Буфер с запасом: подписчики (служба, наблюдатель) пишут в базу и могут
    // отставать от пачки событий после долгого отсутствия связи.
    private val _events = MutableSharedFlow<RoomEvent>(extraBufferCapacity = 1024)
    val events: SharedFlow<RoomEvent> = _events.asSharedFlow()

    // client и syncJob читаются из корутин на разных потоках и из обработчиков SDK.
    // Запуск и остановка цикла синхронизации и подписки меняются только в методах
    // под монитором объекта (@Synchronized): иначе два одновременных запуска
    // оставили бы второй цикл без ссылки, и остановить его было бы нечем.
    @Volatile
    private var client: Client? = null

    @Volatile
    private var syncJob: Job? = null
    private val syncHolders = MutableStateFlow<Set<String>>(emptySet())
    private var subscriptions: List<TaskHandle> = emptyList()
    private var subscribedRoom: String? = null

    val profile: Profile? get() = (_state.value as? State.Ready)?.profile

    val verification = PeerVerification(
        scope,
        object : PeerVerification.Transport {
            override suspend fun prepareRoom() {
                ensureRoom()
            }

            override suspend fun sendPairMac(mac: String) {
                val c = requireClient()
                val content = JSONObject().put("mac", mac).toString()
                withEncryptedRoom(c, ensureRoom()) { r -> r.sendRaw(PairingMac.EVENT_TYPE, content, REQUEST) }
            }

            override suspend fun newRoomKey() {
                val c = client ?: return
                c.getRoom(profile?.roomId ?: return)?.use { it.discardRoomKey() }
            }
        },
    )

    private val _newRecoveryKey = MutableStateFlow<String?>(null)

    /**
     * Только что созданный ключ восстановления, который пользователь ещё не записал.
     * Хранится только в памяти: на диске телефона он лежал бы рядом с тем, что
     * защищает, и копия потеряла бы смысл.
     */
    val newRecoveryKey: StateFlow<String?> = _newRecoveryKey.asStateFlow()

    private val _resetApproval = MutableStateFlow<String?>(null)

    /**
     * Адрес страницы сервера, где человек подтверждает сброс ключей подписи, пока
     * вход его ждёт. Так устроены серверы со входом через MAS (matrix.org): пароль
     * для сброса они не принимают.
     */
    val resetApproval: StateFlow<String?> = _resetApproval.asStateFlow()

    private val _recovery = MutableStateFlow(RecoveryState.UNKNOWN)

    /** Есть ли на сервере резервная копия ключей под ключом восстановления. */
    val recovery: StateFlow<RecoveryState> = _recovery.asStateFlow()

    init {
        scope.launch {
            syncHolders.collect { holders -> updateSyncLoop(holders.isNotEmpty()) }
        }
    }

    /** Ждёт окончания восстановления сессии при старте процесса. */
    suspend fun awaitStarted(timeoutMs: Long = 30_000): State =
        withTimeoutOrNull(timeoutMs) {
            state.first { it !is State.Starting && it !is State.Busy }
        } ?: state.value

    /** Поднимает клиента из сохранённого профиля. false, если профиля нет или он не поднялся. */
    suspend fun restore(): Boolean = withContext(Dispatchers.IO) { lock.withLock { restoreLocked() } }

    private suspend fun restoreLocked(): Boolean {
        try {
            val p = store.load()
            if (p == null) {
                _state.value = State.LoggedOut
                return false
            }
            val c = buildClient(p.storeDir, p.storeKey) { homeserverUrl(p.homeserverUrl) }
            c.restoreSession(
                Session(
                    accessToken = p.accessToken,
                    refreshToken = p.refreshToken,
                    userId = p.userId,
                    deviceId = p.deviceId,
                    homeserverUrl = p.homeserverUrl,
                    oauthData = null,
                    slidingSyncVersion = SlidingSyncVersion.NONE,
                ),
            )
            start(c, p)
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "сессия не восстановилась", e)
            _state.value = State.Failed("Сессия не восстановилась, нужен новый вход")
            return false
        }
    }

    /** server - имя сервера ("matrix.org") или полный адрес API. */
    suspend fun login(
        server: String,
        username: String,
        password: String,
        role: Role,
        peerUserId: String,
        recoveryKey: String = "",
    ) = withContext(Dispatchers.IO) {
        lock.withLock { loginLocked(server, username, password, role, peerUserId, recoveryKey) }
    }

    private suspend fun loginLocked(
        server: String,
        username: String,
        password: String,
        role: Role,
        peerUserId: String,
        recoveryKey: String,
    ) {
        // По HTTP пароль и токен доступа ушли бы открытым текстом.
        if (server.trim().startsWith("http://", ignoreCase = true)) {
            _state.value = State.Failed("Нужен адрес сервера по HTTPS")
            return
        }
        _state.value = State.Busy
        val dirName = UUID.randomUUID().toString()
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        var c: Client? = null
        var loggedIn = false
        try {
            // Человек вводит имя сервера ("matrix.org"), а API может жить на другом
            // адресе: его подсказывает .well-known/matrix/client. Полный URL
            // принимается как есть. В профиль идёт найденный адрес API, поэтому
            // восстановление сессии от .well-known не зависит.
            c = buildClient(dirName, key) { serverNameOrHomeserverUrl(server) }
            c.login(username, password, "matrix_geo ${Build.MODEL}", null)
            loggedIn = true
            val s = c.session()
            ensureOwnIdentity(c, s.userId, password, recoveryKey.trim())
            val p = Profile(
                homeserverUrl = s.homeserverUrl,
                userId = s.userId,
                deviceId = s.deviceId,
                accessToken = s.accessToken,
                refreshToken = s.refreshToken,
                storeDir = dirName,
                storeKey = key,
                role = role,
                peerUserId = peerUserId,
                roomId = null,
            )
            store.save(p)
            removeStoresExcept(dirName)
            start(c, p)
        } catch (e: Exception) {
            Log.e(TAG, "вход не удался", e)
            // Устройство уже создано на сервере: без выхода оно висело бы в списке
            // сеансов, и отправитель шифровал бы точки и для него. Выход нужен и
            // при отмене входа, поэтому идёт вне отмены.
            if (loggedIn) withContext(NonCancellable) { runCatching { c?.logout() } }
            c?.close()
            File(sessionsDir, dirName).deleteRecursively()
            if (e is CancellationException) {
                _state.value = State.LoggedOut
                throw e
            }
            _state.value = State.Failed(loginFailureText(e))
        }
    }

    // Текст для экрана входа. Подробности исключения остаются в журнале.
    private fun loginFailureText(e: Exception): String = when {
        e is RecoveryException -> "Ключ восстановления не подошёл"
        e is IdentityNotReset -> "Без ключа восстановления нужен сброс ключей, он не подтверждён"
        e is ClientException.MatrixApi && e.code == "M_FORBIDDEN" -> "Неверное имя пользователя или пароль"
        e is ClientException.MatrixApi -> "Сервер отклонил вход"
        else -> "Вход не удался, проверьте адрес сервера и сеть"
    }

    /**
     * Делает новое устройство пригодным для сверки собеседника и заводит резервную
     * копию ключей.
     *
     * При первом входе SDK создаёт ключи перекрёстной подписи сам
     * (autoEnableCrossSigning). При повторном входе ключи на сервере уже есть, а их
     * закрытых частей у нового устройства нет: оно остаётся неподписанным, и SDK
     * отказывается сверять других пользователей. Закрытые ключи достаются из
     * хранилища секретов на сервере ключом восстановления, тогда подпись
     * собеседника, поставленная сверкой, остаётся в силе. Без ключа они
     * пересоздаются, и собеседнику нужно сверять учётную запись заново. Synapse
     * подтверждает сброс паролем, который у приложения есть только в момент входа,
     * сервер с MAS (matrix.org) пароль не принимает и ждёт подтверждения на своей
     * странице, ссылку на неё показывает диалог через [resetApproval].
     *
     * Неверный ключ восстановления прерывает вход: молча пересоздавать ключи, когда
     * пользователь хотел их восстановить, хуже, чем попросить ввести ключ снова.
     */
    private suspend fun ensureOwnIdentity(c: Client, userId: String, password: String, recoveryKey: String) {
        val enc = c.encryption()
        enc.waitForE2eeInitializationTasks()
        if (enc.verificationState() != VerificationState.VERIFIED) {
            if (recoveryKey.isNotEmpty()) {
                enc.recover(recoveryKey)
                Log.i(TAG, "ключи подписи и резервная копия восстановлены ключом восстановления")
            } else {
                // Без ключей подписи на этом устройстве новый ключ восстановления
                // затёр бы хранилище секретов, где они лежат, и у учётной записи
                // остался бы мастер-ключ, которым никто не может подписать устройство.
                try {
                    resetIdentity(enc, userId, password)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "ключи перекрёстной подписи не пересозданы", e)
                    throw IdentityNotReset()
                }
            }
        }
        try {
            ensureRecovery(enc)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "резервная копия ключей не включена", e)
        }
    }

    private suspend fun resetIdentity(enc: Encryption, userId: String, password: String) {
        // Сброс удаляет и старую резервную копию с её ключом восстановления:
        // она зашифрована под ключи, которых больше нет.
        val handle = enc.resetIdentity() ?: return
        when (val auth = handle.authType()) {
            is CrossSigningResetAuthType.Uiaa -> handle.reset(
                AuthData.Password(AuthDataPasswordDetails(userId, password, auth.info.session)),
            )

            // SDK повторяет запрос дважды в секунду, пока сервер не увидит
            // подтверждение, и сдаётся через 2 минуты.
            is CrossSigningResetAuthType.OAuth -> {
                _resetApproval.value = auth.info.approvalUrl
                try {
                    handle.reset(auth.info.asAuthData())
                } finally {
                    _resetApproval.value = null
                }
            }
        }
        Log.i(TAG, "ключи перекрёстной подписи пересозданы")
    }

    /**
     * Включает хранилище секретов и резервную копию комнатных ключей, если их нет.
     * Новый ключ восстановления показывается пользователю один раз (newRecoveryKey).
     * INCOMPLETE значит, что хранилище есть, но в нём не все секреты (например, оно
     * осталось от прежнего сброса): тогда ключ выпускается заново.
     */
    private suspend fun ensureRecovery(enc: Encryption) {
        val state = knownRecoveryState(enc)
        _recovery.value = state
        val created = when (state) {
            RecoveryState.DISABLED -> enc.enableRecovery(false, null, RecoveryProgressLog)
            RecoveryState.INCOMPLETE -> enc.resetRecoveryKey()
            RecoveryState.ENABLED, RecoveryState.UNKNOWN -> null
        } ?: return
        _newRecoveryKey.value = created
        // SDK в этом процессе продолжает отдавать прежнее состояние (DISABLED или
        // INCOMPLETE) до перезапуска, и экран звал бы создать ключ ещё раз.
        _recovery.value = RecoveryState.ENABLED
        Log.i(TAG, "резервная копия ключей включена, ключ восстановления выдан пользователю")
    }

    // Сразу после входа SDK ещё не прочитал данные учётной записи с сервера, и
    // состояние UNKNOWN; оно уточняется в течение секунд.
    private suspend fun knownRecoveryState(enc: Encryption): RecoveryState {
        val current = enc.recoveryState()
        if (current != RecoveryState.UNKNOWN) return current
        val seen = MutableStateFlow(RecoveryState.UNKNOWN)
        val handle = enc.recoveryStateListener(
            object : RecoveryStateListener {
                override fun onUpdate(status: RecoveryState) {
                    seen.value = status
                }
            },
        )
        return try {
            withTimeoutOrNull(RECOVERY_STATE_WAIT_MS) { seen.first { it != RecoveryState.UNKNOWN } }
                ?: enc.recoveryState()
        } finally {
            handle.cancel()
        }
    }

    /** Новый ключ восстановления вместо прежнего, например если прежний не записан. */
    suspend fun newRecoveryKey(): String {
        val enc = requireClient().encryption()
        val key = when (knownRecoveryState(enc)) {
            RecoveryState.ENABLED, RecoveryState.INCOMPLETE -> enc.resetRecoveryKey()
            else -> enc.enableRecovery(false, null, RecoveryProgressLog)
        }
        _newRecoveryKey.value = key
        _recovery.value = RecoveryState.ENABLED
        return key
    }

    /** Пользователь записал ключ: из памяти он убирается. */
    fun recoveryKeySaved() {
        _newRecoveryKey.value = null
    }

    private object RecoveryProgressLog : EnableRecoveryProgressListener {
        override fun onUpdate(status: EnableRecoveryProgress) {
            if (status is EnableRecoveryProgress.RoomKeyUploadError) {
                Log.w(TAG, "ключи комнат не выгружены в резервную копию")
            }
        }
    }

    /**
     * Выход с удалением устройства на сервере. Если сервер недоступен, локальные
     * ключи всё равно стираются: устройство без них на сервере уже ничего не
     * расшифрует, а висящий токен отзывается в настройках учётной записи.
     */
    suspend fun logout() = withContext(Dispatchers.IO + NonCancellable) {
        // Вне отмены: выход, прерванный закрытием экрана, оставил бы профиль на
        // диске, и при следующем запуске сессия поднялась бы снова.
        lock.withLock {
            val c = client
            client = null
            stopSyncLoop()?.join()
            dropSubscriptions()
            try {
                c?.logout()
            } catch (e: Exception) {
                Log.w(TAG, "сервер не принял выход", e)
            }
            c?.close()
            forgetLocalSession()
        }
    }

    /** Включает постоянную синхронизацию от имени держателя (экран, служба). */
    fun holdSync(holder: String, on: Boolean) {
        syncHolders.update { if (on) it + holder else it - holder }
    }

    /**
     * Разовая синхронизация без ожидания новых событий. Если постоянная уже идёт,
     * второй запрос не нужен: длинный опрос вернёт события сразу, как они появятся.
     */
    suspend fun syncOnce(): Boolean {
        val c = client ?: return false
        if (syncJob?.isActive == true) return true
        return syncCall.withLock {
            try {
                doSync(c, 0)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "разовая синхронизация не удалась", e)
                _sync.update { it.copy(lastError = e.message ?: e.javaClass.simpleName) }
                handleAuthError(c, e)
                false
            }
        }
    }

    /**
     * Возвращает комнату 1:1 с собеседником, при необходимости создаёт её. Комната без
     * шифрования не подходит, вместо неё создаётся новая.
     */
    private suspend fun ensureRoom(): String {
        val c = requireClient()
        val p = requireProfile()
        p.roomId?.let { id ->
            c.getRoom(id)?.use { r ->
                if (r.membership() == Membership.JOINED &&
                    r.latestEncryptionState() == EncryptionState.ENCRYPTED
                ) {
                    return id
                }
            }
        }
        findJoinedRoom(c)?.let { id ->
            rememberRoom(id)
            refreshRoom(c)
            return id
        }
        val id = c.createRoom(
            CreateRoomParameters(
                name = null,
                isEncrypted = true,
                isDirect = true,
                visibility = RoomVisibility.Private,
                preset = RoomPreset.TRUSTED_PRIVATE_CHAT,
                invite = listOf(p.peerUserId),
            ),
        )
        rememberRoom(id)
        refreshRoom(c)
        return id
    }

    /** Начало трансляции: beacon_info с live=true. */
    suspend fun startShare(durationMs: Long, endless: Boolean): SentBeaconInfo {
        val c = requireClient()
        val p = requireProfile()
        val roomId = ensureRoom()
        val now = System.currentTimeMillis()
        val content = Beacon.infoContent(true, now, durationMs, DESCRIPTION, endless)
        val id = withEncryptedRoom(c, roomId) { r ->
            // Ключ Megolm, полученный собеседником до проверки шифрования, остаётся у
            // него непроверенным навсегда. С новым ключом на трансляцию точки
            // помечаются по доверию на её начало, а не на время прежнего ключа.
            r.discardRoomKey()
            r.sendStateEventRaw(Beacon.INFO_TYPE, p.userId, content.toString(), REQUEST)
        }
        return SentBeaconInfo(roomId, id, now)
    }

    /**
     * Следующий отрезок трансляции без срока: новый beacon_info заменяет прежний в
     * состоянии комнаты, следующие точки ссылаются на него. Ключ Megolm не меняется:
     * доверие к собеседнику за отрезок не менялось.
     */
    suspend fun renewShare(roomId: String, timeoutMs: Long): SentBeaconInfo {
        val now = System.currentTimeMillis()
        val id = sendBeaconInfo(roomId, Beacon.infoContent(true, now, timeoutMs, DESCRIPTION, endless = true))
        return SentBeaconInfo(roomId, id, now)
    }

    /** Конец трансляции: тот же beacon_info с live=false, как требует MSC3489. */
    suspend fun stopShare(roomId: String, startTs: Long, timeoutMs: Long) {
        sendBeaconInfo(roomId, Beacon.infoContent(false, startTs, timeoutMs, DESCRIPTION))
    }

    private suspend fun sendBeaconInfo(roomId: String, content: JSONObject): String {
        val userId = requireProfile().userId
        val room = requireClient().getRoom(roomId) ?: error("комната $roomId не найдена")
        return room.use { r -> r.sendStateEventRaw(Beacon.INFO_TYPE, userId, content.toString(), REQUEST) }
    }

    /**
     * Отправляет точки трансляции. Одна точка уходит событием m.beacon; если их
     * накопилось больше, все кроме последней уходят пачками трека, а последняя
     * отдельным m.beacon, чтобы её видели и другие клиенты Matrix.
     *
     * Перед отправкой проверяется шифрование комнаты: координаты в открытом виде не
     * уходят на сервер ни при каком состоянии комнаты.
     */
    suspend fun sendFixes(roomId: String, beaconId: String, fixes: List<Fix>) {
        if (fixes.isEmpty()) return
        val c = requireClient()
        withEncryptedRoom(c, roomId) { r ->
            r.sendTrack(beaconId, fixes.dropLast(1))
            r.sendRaw(Beacon.BEACON_TYPE, Beacon.beaconContent(beaconId, fixes.last()).toString(), REQUEST)
        }
    }

    /**
     * Повтор уже отправленных точек одними пачками трека, без m.beacon: m.beacon
     * означает текущее положение, а здесь точки старые.
     */
    suspend fun sendTrack(roomId: String, beaconId: String, fixes: List<Fix>) {
        if (fixes.isEmpty()) return
        val c = requireClient()
        withEncryptedRoom(c, roomId) { r -> r.sendTrack(beaconId, fixes) }
    }

    private suspend fun Room.sendTrack(beaconId: String, fixes: List<Fix>) {
        fixes.chunked(Beacon.TRACK_MAX_POINTS).forEach { chunk ->
            sendRaw(Beacon.TRACK_TYPE, Beacon.trackContent(beaconId, chunk).toString(), REQUEST)
        }
    }

    /**
     * Правило push для beacon_info. Начало и конец трансляции идут открытым событием
     * состояния, а стандартные правила Synapse в комнате на двоих присылают push
     * только на сообщения и зашифрованные события: без своего правила наблюдатель
     * в фоне не узнал бы, что трансляция закончилась.
     */
    suspend fun ensureBeaconInfoPushRule() {
        val c = requireClient()
        c.getNotificationSettings().setCustomPushRule(
            ruleId = "org.matrixgeo.beacon_info",
            ruleKind = RuleKind.Override,
            actions = listOf(Action.Notify),
            conditions = listOf(PushCondition.EventMatch(key = "type", pattern = Beacon.INFO_TYPE)),
        )
    }

    /** Команда собеседнику, шифруется как любое событие комнаты. */
    suspend fun sendCommand(action: String, since: Long? = null): String {
        val c = requireClient()
        val roomId = profile?.roomId ?: error("комната с собеседником ещё не создана")
        val content = Beacon.commandContent(action, UUID.randomUUID().toString(), since)
        return withEncryptedRoom(c, roomId) { r ->
            r.sendRaw(Beacon.COMMAND_TYPE, content.toString(), REQUEST)
        }
    }

    /**
     * Регистрирует на сервере адрес UnifiedPush. Формат event_id_only: в уведомление
     * попадают только id комнаты и события, содержимое приложение забирает само
     * синхронизацией, так что распределитель push не видит даже зашифрованного текста.
     */
    suspend fun setPusher(endpoint: String, gatewayUrl: String) {
        val c = requireClient()
        c.setPusher(
            identifiers = PusherIdentifiers(pushkey = endpoint, appId = PUSH_APP_ID),
            kind = PusherKind.Http(
                HttpPusherData(url = gatewayUrl, format = PushFormat.EVENT_ID_ONLY, defaultPayload = null),
            ),
            appDisplayName = appName,
            deviceDisplayName = Build.MODEL,
            profileTag = null,
            lang = "ru",
            append = false,
        )
    }

    suspend fun deletePusher(endpoint: String) {
        val c = client ?: return
        c.deletePusher(PusherIdentifiers(pushkey = endpoint, appId = PUSH_APP_ID))
    }

    private fun requireClient(): Client = client ?: error("нет сессии")

    private fun requireProfile(): Profile = profile ?: error("нет сессии")

    private suspend fun <T> withEncryptedRoom(c: Client, roomId: String, block: suspend (Room) -> T): T {
        val room = c.getRoom(roomId) ?: error("комната $roomId не найдена")
        return room.use { r ->
            check(r.latestEncryptionState() == EncryptionState.ENCRYPTED) {
                "в комнате $roomId не включено шифрование"
            }
            block(r)
        }
    }

    private suspend fun buildClient(
        dirName: String,
        key: ByteArray,
        server: ClientBuilder.() -> ClientBuilder,
    ): Client {
        val dir = File(sessionsDir, dirName)
        val data = File(dir, "data").apply { mkdirs() }
        val cache = File(dir, "cache").apply { mkdirs() }
        return ClientBuilder()
            .server()
            .sqliteStore(SqliteStoreBuilder(data.path, cache.path).key(key))
            // Обычный /sync: его поддерживает любой сервер, и им же приложение
            // делает разовую синхронизацию после push.
            .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.NONE)
            .autoEnableCrossSigning(true)
            .build()
    }

    private fun start(c: Client, p: Profile) {
        client = c
        _state.value = State.Ready(p)
        _sync.value = SyncStatus()
        ensureSubscriptions(c)
        // Вызовы SDK бросают ClientException, а исключение, не пойманное в launch,
        // роняет весь процесс вместе с идущей трансляцией. Состояние комнаты
        // обновит следующая синхронизация.
        scope.launch {
            try {
                verification.attach(c, p.userId, p.peerUserId)
                refreshRoom(c)
                refreshBeacons(c)
                // После входа состояние уже выставил ensureRecovery, а SDK отдал бы устаревшее.
                if (_recovery.value == RecoveryState.UNKNOWN) _recovery.value = knownRecoveryState(c.encryption())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "состояние после входа не прочитано", e)
            }
        }
        updateSyncLoop(syncHolders.value.isNotEmpty())
    }

    @Synchronized
    private fun updateSyncLoop(wanted: Boolean) {
        val c = client
        if (!wanted || c == null) {
            stopSyncLoop()
            return
        }
        if (syncJob?.isActive == true) return
        syncJob = scope.launch { syncLoop(c) }
        _sync.update { it.copy(continuous = true) }
    }

    /** Отменяет цикл синхронизации и возвращает его, чтобы можно было дождаться конца. */
    @Synchronized
    private fun stopSyncLoop(): Job? {
        val job = syncJob
        job?.cancel()
        syncJob = null
        _sync.update { it.copy(continuous = false) }
        return job
    }

    private suspend fun syncLoop(c: Client) {
        var backoffMs = MIN_BACKOFF_MS
        while (currentCoroutineContext().isActive) {
            try {
                syncCall.withLock { doSync(c, SYNC_TIMEOUT_MS) }
                backoffMs = MIN_BACKOFF_MS
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (handleAuthError(c, e)) return
                // Разброс задержки, чтобы клиенты после общего сбоя сервера не
                // возвращались все в одну секунду.
                val wait = backoffMs + Random.nextLong(backoffMs / 5 + 1)
                _sync.update {
                    it.copy(
                        lastError = e.message ?: e.javaClass.simpleName,
                        nextRetryAt = System.currentTimeMillis() + wait,
                    )
                }
                delay(wait)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }

    private suspend fun doSync(c: Client, timeoutMs: Long) {
        val r = c.syncOnceV2(SyncSettingsV2(timeoutMs = timeoutMs.toULong()))
        _sync.update {
            it.copy(lastOkAt = System.currentTimeMillis(), lastError = null, nextRetryAt = null)
        }
        acceptPeerInvites(c, r.rooms.invited)
        if (profile?.roomId == null) findJoinedRoom(c)?.let { rememberRoom(it) }
        refreshRoom(c)
        refreshBeacons(c)
        verification.refresh()
    }

    /** true, если сессия отозвана и клиент закрыт: повторять бессмысленно, нужен новый вход. */
    private suspend fun handleAuthError(c: Client, e: Exception): Boolean {
        if (e !is ClientException.MatrixApi || e.code != "M_UNKNOWN_TOKEN") return false
        Log.w(TAG, "токен отозван сервером", e)
        lock.withLock {
            if (client === c) {
                client = null
                dropSubscriptions()
                c.close()
                forgetLocalSession()
                _state.value = State.Failed("Сервер отозвал сессию, нужен новый вход")
            }
        }
        return true
    }

    /**
     * Уже существующая комната с собеседником с включённым шифрованием. Нужна при
     * повторном входе: приглашения больше не будет, а комната в профиле нового
     * устройства пуста. Сначала комната из m.direct, затем любая, где собеседник
     * состоит или приглашён (m.direct у приглашённой стороны SDK заполняет не всегда).
     */
    private suspend fun findJoinedRoom(c: Client): String? {
        val peer = profile?.peerUserId ?: return null
        suspend fun fits(r: Room): Boolean =
            r.membership() == Membership.JOINED &&
                r.latestEncryptionState() == EncryptionState.ENCRYPTED &&
                try {
                    val m = r.member(peer).membership
                    m is MembershipState.Join || m is MembershipState.Invite
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
        c.getDmRoom(peer)?.use { r -> if (fits(r)) return r.id() }
        for (room in c.rooms()) {
            room.use { r -> if (fits(r)) return r.id() }
        }
        return null
    }

    /**
     * Принимаются только приглашения от собеседника из профиля. Кроме комнат из
     * последнего ответа, пока своей комнаты нет, просматриваются все висящие
     * приглашения: неудачный вход в комнату в следующем ответе сервера не повторится.
     */
    private suspend fun acceptPeerInvites(c: Client, invitedNow: List<String>) {
        val p = profile ?: return
        val candidates = if (p.roomId == null) {
            invitedNow + c.rooms().mapNotNull { room ->
                room.use { if (it.membership() == Membership.INVITED) it.id() else null }
            }
        } else {
            invitedNow
        }
        for (id in candidates.distinct()) {
            val room = c.getRoom(id) ?: continue
            room.use { r ->
                val inviter = try {
                    r.inviter()?.userId
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (inviter != p.peerUserId) {
                    Log.i(TAG, "приглашение в $id от $inviter пропущено")
                    return@use
                }
                try {
                    r.join()
                    rememberRoom(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "вход в $id не удался", e)
                }
            }
        }
    }

    private suspend fun refreshRoom(c: Client) {
        val id = profile?.roomId
        val room = id?.let { c.getRoom(it) }
        if (id == null || room == null) {
            _room.value = null
            return
        }
        room.use { r ->
            _room.value = RoomStatus(
                membership = r.membership(),
                encryption = r.encryptionState(),
            )
        }
    }

    private suspend fun refreshBeacons(c: Client) {
        val p = profile ?: return
        val id = p.roomId ?: return
        val events = try {
            c.getRoom(id)?.use { it.stateEvents(StateEventType.BeaconInfo) } ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "beacon_info не прочитан", e)
            return
        }
        _peerBeacon.value = events.firstOrNull { it.stateKey == p.peerUserId }
            ?.let { Beacon.parseInfo(it.eventId, it.sender, it.contentJson) }
    }

    /**
     * Подписки на события комнаты ставятся до первой синхронизации: SDK отдаёт
     * подписчику только то, что пришло и расшифровалось после подписки.
     */
    @Synchronized
    private fun ensureSubscriptions(c: Client) {
        val roomId = profile?.roomId
        if (roomId == subscribedRoom) return
        dropSubscriptions()
        if (roomId == null) return
        val room = c.getRoom(roomId) ?: return
        val types = listOf(
            MessageLikeEventType.Beacon,
            MessageLikeEventType.RoomMessage,
            messageLikeEventTypeFromString(Beacon.TRACK_TYPE),
            messageLikeEventTypeFromString(Beacon.COMMAND_TYPE),
            messageLikeEventTypeFromString(PairingMac.EVENT_TYPE),
        ) + VERIFICATION_TYPES
        subscriptions = room.use { r ->
            types.map { t -> r.subscribeToMessageLikeEvents(t, Listener()) }
        }
        subscribedRoom = roomId
    }

    private inner class Listener : RoomMessageLikeEventsListener {
        override fun onEvent(event: RoomMessageLikeEvent) {
            val content = jsonOrNull(event.contentJson) ?: return
            val info = event.encryptionInfo
            val type = typeOf(event, content)
            val shield = info?.shieldStateStrict
            if (shield != null && shield !is ShieldState.None) {
                Log.i(TAG, "событие ${event.eventId} от ${info.senderDeviceId}: $shield")
            }
            if (type == PairingMac.EVENT_TYPE && event.sender == profile?.peerUserId) {
                verification.onPeerMac(content.optString("mac"), event.eventId)
            }
            // Подписчик, отставший на весь буфер, теряет событие. Если id события
            // пришёл в push, наблюдатель заметит пропуск и дозапросит трек; в
            // остальных случаях пропуск виден только в журнале.
            val accepted = _events.tryEmit(
                RoomEvent(
                    type = type,
                    eventId = event.eventId,
                    sender = event.sender,
                    senderDevice = info?.senderDeviceId,
                    serverTs = event.timestamp.toLong(),
                    contentJson = event.contentJson,
                    encrypted = info != null,
                    verified = shield is ShieldState.None,
                ),
            )
            if (!accepted) Log.w(TAG, "событие ${event.eventId} потеряно: буфер подписчиков полон")
        }
    }

    // Тип события приходит вариантом перечисления. Имя своего типа лежит в варианте
    // Custom в закрытом поле (PrivateString), из Kotlin его не прочитать, поэтому
    // свои типы различаются по полям содержимого.
    private fun typeOf(e: RoomMessageLikeEvent, content: JSONObject): String = when (e.eventType) {
        MessageLikeEventType.Beacon -> Beacon.BEACON_TYPE

        MessageLikeEventType.RoomMessage -> Beacon.MESSAGE_TYPE

        in VERIFICATION_TYPES -> "m.key.verification"

        else -> when {
            content.has("points") -> Beacon.TRACK_TYPE
            content.has("action") -> Beacon.COMMAND_TYPE
            content.has("mac") -> PairingMac.EVENT_TYPE
            else -> "unknown"
        }
    }

    @Synchronized
    private fun dropSubscriptions() {
        subscriptions.forEach {
            it.cancel()
            it.close()
        }
        subscriptions = emptyList()
        subscribedRoom = null
    }

    private fun rememberRoom(roomId: String) {
        val p = profile ?: return
        if (p.roomId == roomId) return
        val updated = p.copy(roomId = roomId)
        store.save(updated)
        _state.value = State.Ready(updated)
        client?.let { ensureSubscriptions(it) }
    }

    private suspend fun forgetLocalSession() {
        verification.detach()
        withContext(Dispatchers.IO) {
            store.load()?.let { File(sessionsDir, it.storeDir).deleteRecursively() }
            store.clear()
        }
        _room.value = null
        _peerBeacon.value = null
        _sync.value = SyncStatus()
        _newRecoveryKey.value = null
        _recovery.value = RecoveryState.UNKNOWN
        _state.value = State.LoggedOut
    }

    private fun removeStoresExcept(keep: String) {
        sessionsDir.listFiles()?.filter { it.name != keep }?.forEach { it.deleteRecursively() }
    }

    private companion object {
        // Сверка с другим пользователем идёт зашифрованными событиями комнаты, и по
        // ним приходит push. Подписка нужна, чтобы наблюдатель отметил их как
        // полученные и не принял за пропущенные точки.
        val VERIFICATION_TYPES = listOf(
            MessageLikeEventType.KeyVerificationReady,
            MessageLikeEventType.KeyVerificationStart,
            MessageLikeEventType.KeyVerificationCancel,
            MessageLikeEventType.KeyVerificationAccept,
            MessageLikeEventType.KeyVerificationKey,
            MessageLikeEventType.KeyVerificationMac,
            MessageLikeEventType.KeyVerificationDone,
        )

        const val TAG = "MatrixSession"
        const val SYNC_TIMEOUT_MS = 30_000L
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val PUSH_APP_ID = "org.matrixgeo"
        const val DESCRIPTION = "Matrix Geo"
        const val RECOVERY_STATE_WAIT_MS = 10_000L

        // Свои повторы у очереди точек: повтор внутри SDK без предела держал бы
        // отправку, пока сети нет, и очередь не узнала бы о сбое.
        val REQUEST = RequestConfigOverride(retryLimit = 1u, timeout = 30_000u)
    }
}

/** Вход без ключа восстановления, при котором ключи подписи пересоздать не удалось. */
private class IdentityNotReset : Exception("ключи перекрёстной подписи не пересозданы")
