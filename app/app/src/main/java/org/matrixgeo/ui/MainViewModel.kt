package org.matrixgeo.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.matrixgeo.GeoApp
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.matrix.Beacon
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.Role
import org.matrixgeo.share.ShareService
import org.matrixgeo.share.Strategy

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

    fun login(homeserver: String, user: String, password: String, role: Role, peer: String) {
        viewModelScope.launch {
            session.login(homeserver.trim(), user.trim(), password, role, peer.trim())
        }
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
            } catch (e: Exception) {
                "$name: ошибка: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private companion object {
        const val TRACK_LIMIT = 500

        // Служба ждёт отправки последних точек до 15 с, плюс beacon_info.
        const val STOP_WAIT_MS = 25_000L
    }
}
