package org.matrixgeo.ui

import android.annotation.SuppressLint
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.matrixgeo.GeoApp
import org.matrixgeo.location.OneShotLocation
import org.matrixgeo.matrix.GeoPoint
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.ReceivedLocation
import org.matrixgeo.matrix.Role

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val session: MatrixSession = (app as GeoApp).matrix

    private val _actionStatus = MutableStateFlow<String?>(null)
    val actionStatus: StateFlow<String?> = _actionStatus.asStateFlow()

    private val _received = MutableStateFlow<List<ReceivedLocation>>(emptyList())
    val received: StateFlow<List<ReceivedLocation>> = _received.asStateFlow()

    init {
        observeRoom()
    }

    fun login(homeserver: String, user: String, password: String, role: Role, peer: String) {
        viewModelScope.launch {
            session.login(homeserver.trim(), user.trim(), password, role, peer.trim())
        }
    }

    fun logout() {
        viewModelScope.launch {
            session.logout()
            _received.value = emptyList()
            _actionStatus.value = null
        }
    }

    fun ensureRoom() = runAction("Комната") { "готова: ${session.ensureRoom()}" }

    /** Вызывается только после того, как экран получил разрешение на геолокацию. */
    @SuppressLint("MissingPermission")
    fun sendCurrentLocation() = runAction("Точка") {
        val loc = OneShotLocation.current(getApplication())
            ?: error("местоположение не определилось за 30 с")
        val point = GeoPoint(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy.toDouble() else null)
        val eventId = session.sendStaticLocation(point, loc.time)
        "отправлена, событие $eventId"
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

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeRoom() {
        viewModelScope.launch {
            session.state
                .map { (it as? MatrixSession.State.Ready)?.profile?.roomId }
                .distinctUntilChanged()
                .flatMapLatest { id -> if (id == null) emptyFlow() else session.locations(id) }
                .collect { loc -> _received.update { (listOf(loc) + it).take(MAX_SHOWN) } }
        }
    }

    private companion object {
        const val MAX_SHOWN = 50
    }
}
