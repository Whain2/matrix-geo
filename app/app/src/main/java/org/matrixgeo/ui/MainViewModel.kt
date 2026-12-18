package org.matrixgeo.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.edit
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

/** Сообщение в Snackbar; с retry у него кнопка "Повторить". */
class Notice(val text: String, val retry: (() -> Unit)? = null)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val geo = app as GeoApp
    val session: MatrixSession = geo.matrix
    val push = geo.push

    private val _notice = MutableStateFlow<Notice?>(null)
    val notice: StateFlow<Notice?> = _notice.asStateFlow()

    /** Последняя точка собеседника. */
    val lastPoint: StateFlow<TrackPoint?> = geo.db.changes
        .map { withContext(Dispatchers.IO) { geo.db.latestTrack(1).firstOrNull() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val uiPrefs = app.getSharedPreferences("ui", Context.MODE_PRIVATE)

    /** Дни с точками, ГГГГ-ММ-ДД, новые первыми. */
    val days: StateFlow<List<String>> = geo.db.changes
        .map { withContext(Dispatchers.IO) { geo.db.trackDays() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // null - самый новый день с точками, он сам сменится, когда начнутся новые сутки.
    private val pickedDay = MutableStateFlow<String?>(null)

    /** День на карте и в выгрузке. */
    val shownDay: StateFlow<String?> = combine(days, pickedDay) { d, picked ->
        picked?.takeIf { it in d }
            ?: d.firstOrNull()
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Показан не самый новый день: карта показывает его, а не последний трек. */
    val pastDayShown: StateFlow<Boolean> = combine(days, shownDay) { d, shown ->
        shown != null &&
            shown != d.firstOrNull()
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Точки показанного дня, старые первыми. */
    val dayTrack: StateFlow<List<TrackPoint>> = combine(geo.db.changes, shownDay) { _, day -> day }
        .map { day ->
            day?.let { withContext(Dispatchers.IO) { geo.db.trackBetween(dayStart(it), dayStart(it, 1)) } }
                ?: emptyList()
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _follow = MutableStateFlow(true)

    /** Камера карты идёт за последней точкой, пока пользователь не сдвинет карту сам. */
    val follow: StateFlow<Boolean> = _follow.asStateFlow()

    private val _mapTiles = MutableStateFlow(uiPrefs.getBoolean(KEY_MAP_TILES, true))

    /** true - карта с подложкой OpenFreeMap, false - схема без обращений к серверу карт. */
    val mapTiles: StateFlow<Boolean> = _mapTiles.asStateFlow()

    private val _historyDays = MutableStateFlow(geo.observer.historyDays)
    val historyDays: StateFlow<Int> = _historyDays.asStateFlow()

    // Опрос раз в 5 с без экономии нужен только для сравнения в замерах и не сохраняется.
    private val _continuousPolling = MutableStateFlow(false)
    val continuousPolling: StateFlow<Boolean> = _continuousPolling.asStateFlow()

    private val _locating = MutableStateFlow(false)

    /** Запрос точки отправлен, ответ ещё не пришёл. */
    val locating: StateFlow<Boolean> = _locating.asStateFlow()

    fun showDay(day: String) {
        pickedDay.value = day
        _follow.value = day == days.value.firstOrNull()
    }

    fun showLatestDay() {
        pickedDay.value = null
        _follow.value = true
    }

    fun setFollow(on: Boolean) {
        _follow.value = on
    }

    fun setMapTiles(on: Boolean) {
        uiPrefs.edit { putBoolean(KEY_MAP_TILES, on) }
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
        runAction("GPX не записан") {
            withContext(Dispatchers.IO) {
                val out = getApplication<Application>().contentResolver.openOutputStream(uri)
                    ?: error("файл не открылся")
                out.bufferedWriter().use {
                    Gpx.write("${session.profile?.peerUserId ?: "трек"} $day", points.map { it.fix }, it)
                }
            }
            // Файл уходит в чужое приложение, на экране его запись не видна.
            "Записано точек: ${points.size}"
        }
    }

    fun login(homeserver: String, user: String, password: String, role: Role, peer: String, recoveryKey: String) {
        viewModelScope.launch {
            session.login(homeserver.trim(), user.trim(), password, role, peer.trim(), recoveryKey)
        }
    }

    // Сам ключ показывает диалог, отдельное сообщение не нужно.
    fun newRecoveryKey() = runAction("Ключ не создан") {
        session.newRecoveryKey()
        null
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
            _notice.value = null
        }
    }

    fun startShare(durationMs: Long, strategy: Strategy, endless: Boolean) {
        _notice.value = null
        ShareService.start(getApplication(), durationMs, strategy, endless)
    }

    fun stopShare() = ShareService.stop(getApplication())

    /**
     * Просит отправителя прислать точку сейчас. Пока ответа нет, кнопка неактивна:
     * успех виден новой точкой на карте, сообщение появляется только при ошибке.
     */
    fun locateNow() {
        if (_locating.value) return
        _locating.value = true
        viewModelScope.launch {
            try {
                val sentAt = System.currentTimeMillis()
                session.sendCommand(Beacon.CMD_LOCATE_NOW)
                val answered = withTimeoutOrNull(LOCATE_WAIT_MS) {
                    lastPoint.first { (it?.receivedAt ?: 0L) >= sentAt }
                }
                if (answered == null) _notice.value = Notice("Точка не пришла", ::locateNow)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "запрос точки не отправлен", e)
                _notice.value = Notice("Запрос не отправлен", ::locateNow)
            } finally {
                _locating.value = false
            }
        }
    }

    fun notice(text: String) {
        _notice.value = Notice(text)
    }

    fun noticeShown() {
        _notice.value = null
    }

    fun setContinuousPolling(on: Boolean) {
        _continuousPolling.value = on
    }

    fun clearTrack() {
        viewModelScope.launch(Dispatchers.IO) { geo.db.clearTrack() }
    }

    /**
     * Действие в фоне; итог уходит в Snackbar, null - без сообщения. При ошибке на
     * экране только failure, подробности в журнале.
     */
    private fun runAction(failure: String, block: suspend () -> String?) {
        viewModelScope.launch {
            val text = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, failure, e)
                failure
            }
            _notice.value = text?.let { Notice(it) }
        }
    }

    private fun dayStart(day: String, plusDays: Long = 0): Long =
        LocalDate.parse(day).plusDays(plusDays).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private companion object {
        const val TAG = "MainViewModel"
        const val KEY_MAP_TILES = "map_tiles"

        // Служба ждёт отправки последних точек до 15 с, плюс beacon_info.
        const val STOP_WAIT_MS = 25_000L

        // Отправитель ищет точку до 60 с после команды, ещё 15 с на доставку обоих событий.
        const val LOCATE_WAIT_MS = 75_000L
    }
}
