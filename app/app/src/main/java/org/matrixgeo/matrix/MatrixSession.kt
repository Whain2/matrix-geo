package org.matrixgeo.matrix

import android.content.Context
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.RoomMessageLikeEvent
import org.matrix.rustcomponents.sdk.RoomMessageLikeEventsListener
import org.matrix.rustcomponents.sdk.RoomPreset
import org.matrix.rustcomponents.sdk.RoomVisibility
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SlidingSyncVersionBuilder
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncSettingsV2
import uniffi.matrix_sdk_base.EncryptionState
import uniffi.ruma_events.MessageLikeEventType
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import kotlin.random.Random

/** Точка, принятая наблюдателем. */
data class ReceivedLocation(
    val eventId: String,
    val sender: String,
    val senderDevice: String?,
    val point: GeoPoint,
    // Время снятия точки по часам отправителя, если он его передал.
    val fixTs: Long?,
    val serverTs: Long,
    // true, если событие пришло зашифрованным и SDK его расшифровал.
    val encrypted: Boolean,
)

data class SyncStatus(
    val lastOkAt: Long? = null,
    val lastError: String? = null,
    val failuresInRow: Int = 0,
    val nextRetryAt: Long? = null,
)

// Счётчиков участников здесь нет: при обычном /sync без ленивой загрузки участников
// сервер не присылает сводку комнаты, и SDK показывает нули.
data class RoomStatus(
    val roomId: String,
    val membership: Membership,
    val encryption: EncryptionState,
)

/**
 * Клиент Matrix на matrix-rust-sdk для одной учётной записи и одной комнаты 1:1 с
 * собеседником. Один экземпляр на процесс, создаётся в GeoApp.
 *
 * Синхронизация идёт своим циклом поверх разового syncOnceV2: цикл syncV2 из SDK
 * завершается на первой сетевой ошибке и сам не возобновляется.
 */
class MatrixSession(
    context: Context,
    private val store: SessionStore,
    private val scope: CoroutineScope,
) {
    sealed interface State {
        data object LoggedOut : State
        data object Busy : State
        data class Ready(val profile: Profile) : State
        data class Failed(val message: String) : State
    }

    private val sessionsDir = File(context.applicationContext.filesDir, "sessions")
    private val lock = Mutex()

    private val _state = MutableStateFlow<State>(State.LoggedOut)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _sync = MutableStateFlow(SyncStatus())
    val sync: StateFlow<SyncStatus> = _sync.asStateFlow()

    private val _room = MutableStateFlow<RoomStatus?>(null)
    val room: StateFlow<RoomStatus?> = _room.asStateFlow()

    private var client: Client? = null
    private var syncJob: Job? = null

    private val profile: Profile? get() = (_state.value as? State.Ready)?.profile

    /** Поднимает клиента из сохранённого профиля. false, если профиля нет или он не поднялся. */
    suspend fun restore(): Boolean = lock.withLock {
        val p = store.load() ?: return@withLock false
        _state.value = State.Busy
        try {
            val c = buildClient(p.homeserverUrl, p.storeDir, p.storeKey)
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
            true
        } catch (e: Exception) {
            Log.e(TAG, "сессия не восстановилась", e)
            _state.value = State.Failed("Сессия не восстановилась: ${e.message}")
            false
        }
    }

    suspend fun login(
        homeserverUrl: String,
        username: String,
        password: String,
        role: Role,
        peerUserId: String,
    ) = lock.withLock {
        _state.value = State.Busy
        val dirName = UUID.randomUUID().toString()
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        var c: Client? = null
        try {
            c = buildClient(homeserverUrl, dirName, key)
            c.login(username, password, "matrix_geo ${Build.MODEL}", null)
            val s = c.session()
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
            c?.close()
            File(sessionsDir, dirName).deleteRecursively()
            _state.value = State.Failed("Вход не удался: ${e.message}")
        }
    }

    /**
     * Выход с удалением устройства на сервере. Если сервер недоступен, локальные
     * ключи всё равно стираются: устройство без них на сервере уже ничего не
     * расшифрует, а висящий токен отзывается в настройках учётной записи.
     */
    suspend fun logout() = lock.withLock {
        syncJob?.cancelAndJoin()
        syncJob = null
        val c = client
        client = null
        try {
            c?.logout()
        } catch (e: Exception) {
            Log.w(TAG, "сервер не принял выход", e)
        }
        c?.close()
        forgetLocalSession()
    }

    /**
     * Возвращает комнату 1:1 с собеседником, при необходимости создаёт её. Комната без
     * шифрования не подходит, вместо неё создаётся новая.
     */
    suspend fun ensureRoom(): String {
        val c = client ?: error("нет сессии")
        val p = profile ?: error("нет сессии")
        p.roomId?.let { id ->
            c.getRoom(id)?.use { r ->
                if (r.membership() == Membership.JOINED &&
                    r.latestEncryptionState() == EncryptionState.ENCRYPTED
                ) {
                    return id
                }
            }
        }
        c.getDmRoom(p.peerUserId)?.use { r ->
            if (r.membership() == Membership.JOINED &&
                r.latestEncryptionState() == EncryptionState.ENCRYPTED
            ) {
                rememberRoom(r.id())
                refreshRoom(c)
                return r.id()
            }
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

    /**
     * Отправляет разовую точку сообщением m.location. Возвращает id события.
     *
     * Перед отправкой проверяется шифрование комнаты: координаты в открытом виде не
     * уходят на сервер ни при каком состоянии комнаты.
     */
    suspend fun sendStaticLocation(point: GeoPoint, fixTs: Long): String {
        val c = client ?: error("нет сессии")
        val id = profile?.roomId ?: error("комната с собеседником ещё не создана")
        val room = c.getRoom(id) ?: error("комната $id не найдена")
        return room.use { r ->
            check(r.latestEncryptionState() == EncryptionState.ENCRYPTED) {
                "в комнате $id не включено шифрование"
            }
            r.sendRaw("m.room.message", locationContent(point, fixTs).toString())
        }
    }

    /**
     * Точки m.location из комнаты, начиная с момента подписки. SDK отдаёт события уже
     * расшифрованными. Событие, ключ к которому пришёл позже самого события, сюда не
     * попадёт: подписка видит только то, что расшифровалось во время синхронизации.
     */
    fun locations(roomId: String): Flow<ReceivedLocation> = callbackFlow {
        val room = client?.getRoom(roomId)
        if (room == null) {
            close()
            return@callbackFlow
        }
        val handle = room.subscribeToMessageLikeEvents(
            MessageLikeEventType.RoomMessage,
            object : RoomMessageLikeEventsListener {
                override fun onEvent(event: RoomMessageLikeEvent) {
                    parseLocation(event)?.let { trySend(it) }
                }
            },
        )
        awaitClose {
            handle.cancel()
            handle.close()
            room.close()
        }
    }

    private suspend fun buildClient(homeserverUrl: String, dirName: String, key: ByteArray): Client {
        val dir = File(sessionsDir, dirName)
        val data = File(dir, "data").apply { mkdirs() }
        val cache = File(dir, "cache").apply { mkdirs() }
        return ClientBuilder()
            .homeserverUrl(homeserverUrl)
            .sqliteStore(SqliteStoreBuilder(data.path, cache.path).key(key))
            // Обычный /sync: его поддерживает любой сервер, и им же приложение будет
            // делать разовую синхронизацию после push.
            .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.NONE)
            .autoEnableCrossSigning(true)
            .build()
    }

    private fun start(c: Client, p: Profile) {
        client = c
        _state.value = State.Ready(p)
        _sync.value = SyncStatus()
        syncJob?.cancel()
        syncJob = scope.launch { syncLoop(c) }
    }

    private suspend fun syncLoop(c: Client) {
        var backoffMs = MIN_BACKOFF_MS
        while (currentCoroutineContext().isActive) {
            try {
                val r = c.syncOnceV2(SyncSettingsV2(timeoutMs = SYNC_TIMEOUT_MS.toULong()))
                backoffMs = MIN_BACKOFF_MS
                _sync.value = SyncStatus(lastOkAt = System.currentTimeMillis())
                acceptPeerInvites(c, r.rooms.invited)
                refreshRoom(c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is ClientException.MatrixApi && e.code == "M_UNKNOWN_TOKEN") {
                    // Токен отозван на сервере: повторять бессмысленно, нужен новый вход.
                    Log.w(TAG, "токен отозван сервером", e)
                    lock.withLock {
                        client = null
                        c.close()
                        forgetLocalSession()
                        _state.value = State.Failed("Сервер отозвал сессию, нужен новый вход")
                    }
                    return
                }
                // Разброс задержки, чтобы клиенты после общего сбоя сервера не
                // возвращались все в одну секунду.
                val wait = backoffMs + Random.nextLong(backoffMs / 5 + 1)
                _sync.update {
                    it.copy(
                        lastError = e.message ?: e.javaClass.simpleName,
                        failuresInRow = it.failuresInRow + 1,
                        nextRetryAt = System.currentTimeMillis() + wait,
                    )
                }
                delay(wait)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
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
                roomId = id,
                membership = r.membership(),
                encryption = r.encryptionState(),
            )
        }
    }

    private fun rememberRoom(roomId: String) {
        val p = profile ?: return
        if (p.roomId == roomId) return
        val updated = p.copy(roomId = roomId)
        store.save(updated)
        _state.value = State.Ready(updated)
    }

    private fun forgetLocalSession() {
        store.load()?.let { File(sessionsDir, it.storeDir).deleteRecursively() }
        store.clear()
        _room.value = null
        _sync.value = SyncStatus()
        _state.value = State.LoggedOut
    }

    private fun removeStoresExcept(keep: String) {
        sessionsDir.listFiles()?.filter { it.name != keep }?.forEach { it.deleteRecursively() }
    }

    private fun locationContent(p: GeoPoint, fixTs: Long): JSONObject {
        val uri = GeoUri.format(p)
        val body = "Местоположение: $uri"
        // Поля m.location из спецификации дублируются полями MSC3488: только в них
        // есть время снятия точки.
        return JSONObject()
            .put("msgtype", "m.location")
            .put("body", body)
            .put("geo_uri", uri)
            .put("org.matrix.msc1767.text", body)
            .put("org.matrix.msc3488.location", JSONObject().put("uri", uri))
            .put("org.matrix.msc3488.asset", JSONObject().put("type", "m.self"))
            .put("org.matrix.msc3488.ts", fixTs)
    }

    private fun parseLocation(e: RoomMessageLikeEvent): ReceivedLocation? {
        val content = try {
            JSONObject(e.contentJson)
        } catch (ex: Exception) {
            return null
        }
        if (content.optString("msgtype") != "m.location") return null
        val uri = content.optJSONObject("org.matrix.msc3488.location")?.optString("uri")
            ?.takeIf { it.isNotEmpty() }
            ?: content.optString("geo_uri")
        val point = GeoUri.parse(uri) ?: return null
        return ReceivedLocation(
            eventId = e.eventId,
            sender = e.sender,
            senderDevice = e.encryptionInfo?.senderDeviceId,
            point = point,
            fixTs = if (content.has("org.matrix.msc3488.ts")) content.optLong("org.matrix.msc3488.ts") else null,
            serverTs = e.timestamp.toLong(),
            encrypted = e.encryptionInfo != null,
        )
    }

    private companion object {
        const val TAG = "MatrixSession"
        const val SYNC_TIMEOUT_MS = 30_000L
        const val MIN_BACKOFF_MS = 1_000L
        const val MAX_BACKOFF_MS = 60_000L
    }
}
