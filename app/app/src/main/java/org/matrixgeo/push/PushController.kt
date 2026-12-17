package org.matrixgeo.push

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.matrixgeo.GeoApp
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.Profile
import org.matrixgeo.matrix.Role
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.UnifiedPush
import java.util.concurrent.atomic.AtomicInteger

data class PushState(
    val distributors: List<String> = emptyList(),
    val distributor: String? = null,
    val endpoint: String? = null,
    val gateway: String? = null,
    // Учётная запись и устройство, для которых pusher зарегистрирован на сервере.
    val pusherFor: String? = null,
    val lastPushAt: Long? = null,
    val pushes: Int = 0,
    val error: String? = null,
)

/**
 * UnifiedPush для Matrix. Распределитель (ntfy) выдаёт адрес, приложение
 * регистрирует его на Synapse как pusher, и Synapse шлёт на шлюз распределителя
 * уведомление о каждом событии комнаты, которое по правилам push требует
 * уведомления. Шлюз выводится из адреса: тот же сервер, путь
 * /_matrix/push/v1/notify (так делают Element и FluffyChat).
 *
 * По уведомлению приложение делает одну синхронизацию. Отправитель получает так
 * команды наблюдателя, наблюдатель - новые точки, и ни тому, ни другому не нужна
 * постоянная синхронизация в фоне.
 */
class PushController(private val app: GeoApp) {
    private val prefs = app.getSharedPreferences("push", Context.MODE_PRIVATE)
    private val lock = Mutex()
    private val wakeLock = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "matrixgeo:push")
        .apply { setReferenceCounted(false) }

    // Синхронизаций по push может идти несколько сразу, а wake lock без счёта
    // ссылок снимается первым же release. Отпускает его последняя закончившаяся.
    private val pushSyncs = AtomicInteger()

    private val _state = MutableStateFlow(
        PushState(
            endpoint = prefs.getString("endpoint", null),
            gateway = prefs.getString("gateway", null),
            pusherFor = prefs.getString("pusher_for", null),
        ),
    )
    val state: StateFlow<PushState> = _state.asStateFlow()

    /** Pusher зарегистрирован для текущей сессии: фоновой постоянной синхронизации не нужно. */
    val registered: StateFlow<Boolean> = combine(_state, app.matrix.state) { s, m ->
        val p = (m as? MatrixSession.State.Ready)?.profile
        p != null && s.endpoint != null && s.pusherFor == key(p)
    }.stateIn(app.scope, SharingStarted.Eagerly, false)

    fun start() {
        app.scope.launch {
            // Ready повторяется при каждом изменении профиля (например, при запоминании
            // комнаты), регистрация нужна только при смене сессии.
            app.matrix.state
                .map { (it as? MatrixSession.State.Ready)?.profile }
                .distinctUntilChangedBy { it?.let(::key) }
                .collect { p -> if (p != null) onSessionReady(p) }
        }
    }

    private fun onSessionReady(p: Profile) {
        refreshDistributors()
        val saved = UnifiedPush.getAckDistributor(app) ?: UnifiedPush.getSavedDistributor(app)
        val distributors = _state.value.distributors
        when {
            saved != null -> UnifiedPush.register(app, messageForDistributor = "Matrix Geo")

            distributors.size == 1 -> {
                UnifiedPush.saveDistributor(app, distributors.first())
                UnifiedPush.register(app, messageForDistributor = "Matrix Geo")
            }

            else -> Log.i(TAG, "распределитель не выбран, найдено ${distributors.size}")
        }
        refreshDistributors()
        val endpoint = _state.value.endpoint
        if (endpoint != null && _state.value.pusherFor != key(p)) {
            app.scope.launch { registerPusher(endpoint) }
        }
    }

    /** Выбор распределителя из нескольких: диалог даёт сама библиотека. */
    fun pickDistributor(activity: Activity) {
        UnifiedPush.tryUseCurrentOrDefaultDistributor(activity) { ok ->
            if (ok) UnifiedPush.register(app, messageForDistributor = "Matrix Geo")
            refreshDistributors()
        }
    }

    fun refreshDistributors() {
        _state.update {
            it.copy(
                distributors = UnifiedPush.getDistributors(app),
                distributor = UnifiedPush.getAckDistributor(app) ?: UnifiedPush.getSavedDistributor(app),
            )
        }
    }

    /**
     * Библиотека UnifiedPush вызывает это после каждой регистрации, то есть при
     * каждом запуске процесса, даже если адрес прежний. Pusher всё равно
     * перерегистрируется: Synapse молча удаляет pusher, когда шлюз отвечает отказом,
     * и повтор при запуске возвращает доставку без участия пользователя.
     */
    fun onNewEndpoint(url: String) {
        Log.i(TAG, if (url == _state.value.endpoint) "адрес UnifiedPush прежний" else "новый адрес UnifiedPush")
        prefs.edit().putString("endpoint", url).apply()
        _state.update { it.copy(endpoint = url, error = null) }
        app.scope.launch { registerPusher(url) }
    }

    fun onRegistrationFailed(reason: FailedReason) {
        Log.w(TAG, "распределитель отказал: $reason")
        _state.update { it.copy(error = "Распределитель отказал: $reason") }
    }

    fun onUnregistered() {
        val endpoint = _state.value.endpoint
        prefs.edit().remove("endpoint").remove("pusher_for").apply()
        _state.update { it.copy(endpoint = null, pusherFor = null) }
        if (endpoint != null) {
            app.scope.launch { deletePusherQuietly(endpoint) }
        }
    }

    /**
     * Уведомление от Synapse через распределитель. Содержимое формата event_id_only:
     * id события и комнаты, счётчики. Синхронизация идёт под wake lock: без него
     * процесс, разбуженный push в Doze, засыпает посреди запроса.
     */
    fun onMessage(content: ByteArray) {
        val eventId = runCatching {
            JSONObject(String(content)).optJSONObject("notification")?.optString("event_id")
        }.getOrNull()
        Log.i(TAG, "push о событии $eventId")
        if (!eventId.isNullOrEmpty()) app.observer.onPushed(eventId)
        _state.update { it.copy(lastPushAt = System.currentTimeMillis(), pushes = it.pushes + 1) }
        pushSyncs.incrementAndGet()
        wakeLock.acquire(PUSH_WAKELOCK_MS)
        app.scope.launch {
            try {
                if (app.matrix.awaitStarted() is MatrixSession.State.Ready) app.matrix.syncOnce()
            } finally {
                if (pushSyncs.decrementAndGet() == 0 && wakeLock.isHeld) wakeLock.release()
            }
        }
    }

    /** Снимает pusher перед выходом: после выхода устройство на сервере удаляется вместе с ним. */
    suspend fun unregisterForLogout() {
        val endpoint = _state.value.endpoint ?: return
        deletePusherQuietly(endpoint)
        UnifiedPush.unregister(app)
        prefs.edit().clear().apply()
        _state.update { PushState(distributors = it.distributors) }
    }

    // Ошибка снятия pusher не должна мешать выходу и смене адреса UnifiedPush.
    private suspend fun deletePusherQuietly(endpoint: String) {
        try {
            app.matrix.deletePusher(endpoint)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pusher не снят", e)
        }
    }

    private suspend fun registerPusher(endpoint: String) = lock.withLock {
        if (app.matrix.awaitStarted() !is MatrixSession.State.Ready) return@withLock
        val p = app.matrix.profile ?: return@withLock
        val gateway = gatewayFor(endpoint)
        try {
            app.matrix.setPusher(endpoint, gateway)
            prefs.edit().putString("pusher_for", key(p)).putString("gateway", gateway).apply()
            _state.update { it.copy(pusherFor = key(p), gateway = gateway, error = null) }
            Log.i(TAG, "pusher зарегистрирован, шлюз $gateway")
            if (p.role == Role.OBSERVER) {
                try {
                    app.matrix.ensureBeaconInfoPushRule()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "правило push для beacon_info не задано", e)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "pusher не зарегистрирован", e)
            _state.update { it.copy(error = "Pusher не зарегистрирован: ${e.message}") }
        }
    }

    companion object {
        private const val TAG = "Push"
        private const val PUSH_WAKELOCK_MS = 30_000L

        private fun key(p: Profile) = "${p.userId}|${p.deviceId}"

        fun gatewayFor(endpoint: String): String {
            val u = Uri.parse(endpoint)
            return "${u.scheme}://${u.encodedAuthority}/_matrix/push/v1/notify"
        }
    }
}
