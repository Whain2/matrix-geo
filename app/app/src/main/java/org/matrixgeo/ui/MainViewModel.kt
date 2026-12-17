package org.matrixgeo.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.matrixgeo.GeoApp
import org.matrixgeo.data.Gpx
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.matrix.Beacon
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.Role
import org.matrixgeo.share.ShareService
import org.matrixgeo.share.Strategy
import java.time.LocalDate
import java.time.ZoneId

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val geo = app as GeoApp
    val session: MatrixSession = geo.matrix
    val push = geo.push

    private val _actionStatus = MutableStateFlow<String?>(null)
    val actionStatus: StateFlow<String?> = _actionStatus.asStateFlow()

    /** Последние точки собеседника из базы, новые первыми. */
    val track: StateFlow<List<TrackPoint>> = geo.db.changes
        .map { withContext(Dispatchers.IO) { geo.db.latestTrack(TRACK_LIMIT) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val uiPrefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    /** Дни с точками, ГГГГ-ММ-ДД, новые первыми. */
    val days: StateFlow<List<String>> = geo.db.changes
        .map { withContext(Dispatchers.IO) { geo.db.trackDays() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // null - самый новый день с точками, он сам сменится, когда начнутся новые сутки.
    private val pickedDay = MutableStateFlow<String?>(null)

    /** День на карте и в выгрузке. */
    val shownDay: StateFlow<String?> = combine(days, pickedDay) { d, picked -> picked?.takeIf { it in d } ?: d.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Точки показанного дня, старые первыми. */
    val dayTrack: StateFlow<List<TrackPoint>> = combine(geo.db.changes, shownDay) { _, day -> day }
        .map { day -> day?.let { withContext(Dispatchers.IO) { geo.db.trackBetween(dayStart(it), dayStart(it, 1)) } } ?: emptyList() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _follow = MutableStateFlow(true)

    /** Камера карты идёт за последней точкой, пока пользователь не сдвинет карту сам. */
    val follow: StateFlow<Boolean> = _follow.asStateFlow()

    private val _mapTiles = MutableStateFlow(uiPrefs.getBoolean(KEY_MAP_TILES, true))

    /** true - карта с подложкой OpenFreeMap, false - схема без обращений к серверу карт. */
    val mapTiles: StateFlow<Boolean> = _mapTiles.asStateFlow()

    private val _historyDays = MutableStateFlow(geo.observer.historyDays)
    val historyDays: StateFlow<Int> = _historyDays.asStateFlow()

    fun showDay(day: String) {
        pickedDay.value = day
        _follow.value = day == days.value.firstOrNull()
    }

    fun setFollow(on: Boolean) {
        _follow.value = on
    }

    fun setMapTiles(on: Boolean) {
        uiPrefs.edit().putBoolean(KEY_MAP_TILES, on).apply()
        _mapTiles.value = on
    }

    fun setHistoryDays(days: Int) {
        _historyDays.value = days
        viewModelScope.launch(Dispatchers.IO) { geo.observer.setHistoryDays(days) }
    }

    /** Пишет точки показанного дня в выбранный пользователем файл. */
    fun exportGpx(uri: Uri) {
        val points = dayTrack.value
        val day = shownDay.value ?: return
        runAction("Выгрузка GPX") {
            withContext(Dispatchers.IO) {
                val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                    ?: error("файл не открылся")
                out.bufferedWriter().use { Gpx.write("${session.profile?.peerUserId ?: "трек"} $day", points.map { it.fix }, it) }
            }
            "записано точек: ${points.size}"
        }
    }

    fun login(homeserver: String, user: String, password: String, role: Role, peer: String, recoveryKey: String) {
        viewModelScope.launch {
            session.login(homeserver.trim(), user.trim(), password, role, peer.trim(), recoveryKey)
        }
    }

    fun newRecoveryKey() = runAction("Ключ восстановления") {
        session.newRecoveryKey()
        "выдан, запишите его"
    }

    fun logout() {
        viewModelScope.launch {
            if (ShareService.status.value.active) {
                ShareService.stop(getApplication())
                // Конец трансляции (beacon_info с live=false) уходит от имени этого
                // устройства: выход раньше времени оставил бы у наблюдателя
                // трансляцию, которая идёт до истечения срока.
                withTimeoutOrNull(STOP_WAIT_MS) { ShareService.status.first { !it.active && !it.starting } }
            }
            push.unregisterForLogout()
            session.logout()
            withContext(Dispatchers.IO) { geo.db.clearAll() }
            _actionStatus.value = null
        }
    }

    fun ensureRoom() = runAction("Комната") { "готова: ${session.ensureRoom()}" }

    fun startShare(durationMs: Long, strategy: Strategy) {
        _actionStatus.value = null
        ShareService.start(getApplication(), durationMs, strategy)
    }

    fun stopShare() = ShareService.stop(getApplication())

    fun locateNow() = runAction("Запрос точки") {
        "отправлен, событие ${session.sendCommand(Beacon.CMD_LOCATE_NOW)}"
    }

    fun notice(text: String) {
        _actionStatus.value = text
    }

    fun clearTrack() {
        viewModelScope.launch(Dispatchers.IO) { geo.db.clearTrack() }
    }

    private fun runAction(name: String, block: suspend () -> String) {
        viewModelScope.launch {
            _actionStatus.value = "$name: выполняется"
            _actionStatus.value = try {
                "$name: ${block()}"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "$name: ошибка: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun dayStart(day: String, plusDays: Long = 0): Long =
        LocalDate.parse(day).plusDays(plusDays).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private companion object {
        const val TRACK_LIMIT = 500
        const val KEY_MAP_TILES = "map_tiles"

        // Служба ждёт отправки последних точек до 15 с, плюс beacon_info.
        const val STOP_WAIT_MS = 25_000L
    }
}
