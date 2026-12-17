package org.matrixgeo.observer

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.matrixgeo.Fmt
import org.matrixgeo.GeoApp
import org.matrixgeo.R
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.matrix.Beacon
import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoUri
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.Role
import org.matrixgeo.matrix.RoomEvent
import org.matrixgeo.ui.MainActivity

/**
 * Принимает точки собеседника и складывает их в базу: m.beacon, пачки трека и
 * разовые m.location. Работает в процессе независимо от экрана, поэтому точки,
 * пришедшие по push, пока приложение закрыто, тоже попадают в историю. Когда экран
 * не на виду, последняя точка и начало и конец трансляции показываются уведомлением.
 *
 * Synapse без фильтра отдаёт в синхронизации не больше 10 последних событий
 * комнаты, а matrix-rust-sdk не даёт ни задать фильтр, ни дочитать пропуск для
 * своих типов событий. Поэтому после обрыва связи наблюдатель сверяет id событий из
 * push с тем, что пришло синхронизацией, и недостающее просит у отправителя
 * командой send_track: тот повторяет трек с нужного времени пачками трека.
 *
 * Пока трансляция идёт, будильник проверяет, что точки не замолчали дольше
 * SILENCE_MS. Перед предупреждением наблюдатель сам синхронизируется: если не
 * работают его push, молчание собеседника было бы мнимым.
 */
class ObserverController(private val app: GeoApp) {
    private val prefs = app.getSharedPreferences("observer", Context.MODE_PRIVATE)

    private val gapLock = Any()
    private val seen = object : LinkedHashMap<String, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > SEEN_MAX
    }

    // id события из push -> (время самой новой точки до него, время push).
    private val expected = HashMap<String, Pair<Long, Long>>()
    private var pendingSince: Long? = null
    private var pendingCount = 0
    private var catchUpJob: Job? = null

    @Volatile
    private var lastCatchUpAt = 0L

    fun start() {
        createChannel()
        app.scope.launch {
            app.matrix.events.collect { e ->
                synchronized(gapLock) { seen[e.eventId] = Unit }
                try {
                    handle(e)
                } catch (ex: Exception) {
                    Log.w(TAG, "событие ${e.eventId} не разобрано", ex)
                }
            }
        }
        app.scope.launch {
            app.matrix.peerBeacon.collect { info ->
                if (info == null) return@collect
                // beacon_info тоже приходит по push (своё правило), но в поток событий
                // не попадает: без этой отметки он сошёл бы за пропущенную точку.
                info.eventId?.let { id -> synchronized(gapLock) { seen[id] = Unit } }
                onBeaconInfo(info)
            }
        }
    }

    private fun handle(e: RoomEvent) {
        val p = app.matrix.profile ?: return
        if (e.sender != p.peerUserId) return
        val parsed: Pair<String?, List<Fix>> = when (e.type) {
            Beacon.BEACON_TYPE -> Beacon.parseBeacon(e.contentJson)?.let { it.beaconInfoId to it.fixes }
            Beacon.TRACK_TYPE -> Beacon.parseTrack(e.contentJson)?.let { it.beaconInfoId to it.fixes }
            "m.room.message" -> parseStaticLocation(e.contentJson)?.let { null to listOf(it) }
            else -> null
        } ?: return
        val (beaconId, fixes) = parsed
        val now = System.currentTimeMillis()
        val points = fixes.mapIndexed { i, f ->
            TrackPoint(
                key = if (fixes.size == 1) e.eventId else "${e.eventId}#$i",
                sender = e.sender,
                senderDevice = e.senderDevice,
                beaconId = beaconId,
                fix = f,
                serverTs = e.serverTs,
                encrypted = e.encrypted,
                verified = e.verified,
                receivedAt = now,
            )
        }
        val added = app.db.addTrack(points)
        if (added == 0) return
        val latest = points.maxBy { it.fix.ts }
        if (!app.foreground.value) notifyPoint(latest, added)
        onPointsArrived()
        pruneHistoryIfDue()
    }

    private fun onPointsArrived() {
        if (prefs.getLong(KEY_SILENCE_FOR, 0L) != 0L) {
            prefs.edit().remove(KEY_SILENCE_FOR).apply()
            app.getSystemService(NotificationManager::class.java).cancel(SILENCE_ID)
        }
        armSilenceCheck()
    }

    /** Будильник на момент, когда молчание станет дольше SILENCE_MS; без трансляции снимается. */
    fun armSilenceCheck() {
        val p = app.matrix.profile ?: return
        val am = app.getSystemService(AlarmManager::class.java)
        val beacon = app.matrix.peerBeacon.value
        val now = System.currentTimeMillis()
        if (p.role != Role.OBSERVER || beacon == null || !beacon.isLiveAt(now)) {
            am.cancel(silenceIntent())
            return
        }
        val last = maxOf(app.db.latestTrackTs(p.peerUserId) ?: 0L, beacon.startTs)
        val at = maxOf(last + SILENCE_MS, now + SILENCE_RECHECK_MIN_MS)
        if (at >= beacon.expiresAt) {
            am.cancel(silenceIntent())
            return
        }
        // Неточный будильник: в Doze он может опоздать на несколько минут, для
        // предупреждения о пропаже связи этого хватает, а точный требует разрешения.
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, silenceIntent())
    }

    /** Срабатывание будильника молчания: синхронизация, проверка, предупреждение. */
    suspend fun checkSilence() {
        // Повторная проверка взводится до всего остального: если сессия не
        // поднимется или проверку прервёт срок приёмника, сторож не пропадёт до
        // следующей точки. armSilenceCheck в конце заменит этот будильник.
        app.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            System.currentTimeMillis() + SILENCE_RECHECK_MIN_MS,
            silenceIntent(),
        )
        when (app.matrix.awaitStarted(SILENCE_START_WAIT_MS)) {
            is MatrixSession.State.Ready -> Unit

            // Без сессии проверять нечего, и повторять проверку незачем.
            is MatrixSession.State.LoggedOut, is MatrixSession.State.Failed -> {
                app.getSystemService(AlarmManager::class.java).cancel(silenceIntent())
                return
            }

            else -> return
        }
        val p = app.matrix.profile ?: return
        if (p.role != Role.OBSERVER) {
            armSilenceCheck()
            return
        }
        val synced = withTimeoutOrNull(SILENCE_SYNC_TIMEOUT_MS) { app.matrix.syncOnce() } == true
        val now = System.currentTimeMillis()
        val beacon = app.matrix.peerBeacon.value
        if (beacon == null || !beacon.isLiveAt(now)) {
            armSilenceCheck()
            return
        }
        val latest = app.db.latestTrackTs(p.peerUserId)
        val since = maxOf(latest ?: 0L, beacon.startTs)
        if (now - since >= SILENCE_MS) {
            val last = latest?.let { "последняя в ${Fmt.time(it)}" } ?: "точек ещё не было"
            val battery = app.db.latestTrack(1).firstOrNull()?.fix?.battery?.let { ", заряд был $it %" } ?: ""
            val text = if (synced) {
                "Нет точек ${(now - since) / 60_000} мин, $last$battery"
            } else {
                "Нет связи с сервером, точки не проверить; $last$battery"
            }
            Log.i(TAG, "молчание: $text")
            val first = prefs.getLong(KEY_SILENCE_FOR, 0L) != since
            prefs.edit().putLong(KEY_SILENCE_FOR, since).apply()
            notify(SILENCE_ID, "${p.peerUserId}: трансляция молчит", text, alert = first)
        }
        armSilenceCheck()
    }

    private fun silenceIntent(): PendingIntent = PendingIntent.getBroadcast(
        app,
        SILENCE_ID,
        Intent(app, SilenceReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Срок хранения истории в днях, 0 - без срока. */
    var historyDays: Int
        get() = prefs.getInt(KEY_HISTORY_DAYS, DEFAULT_HISTORY_DAYS)
        set(value) {
            prefs.edit().putInt(KEY_HISTORY_DAYS, value).putLong(KEY_PRUNED_AT, 0L).apply()
            pruneHistoryIfDue()
        }

    private fun pruneHistoryIfDue() {
        val days = historyDays
        val now = System.currentTimeMillis()
        if (days <= 0 || now - prefs.getLong(KEY_PRUNED_AT, 0L) < PRUNE_INTERVAL_MS) return
        prefs.edit().putLong(KEY_PRUNED_AT, now).apply()
        val n = app.db.pruneTrack(now - days * 86_400_000L)
        if (n > 0) Log.i(TAG, "удалено точек старше $days сут: $n")
    }

    /** Вызывается на каждый push: событие должно прийти синхронизацией. */
    fun onPushed(eventId: String) {
        val p = app.matrix.profile ?: return
        if (p.role != Role.OBSERVER) return
        val now = System.currentTimeMillis()
        synchronized(gapLock) {
            if (seen.containsKey(eventId)) return
            expected[eventId] = (app.db.latestTrackTs(p.peerUserId) ?: 0L) to now
        }
        app.scope.launch {
            delay(GAP_CHECK_DELAY_MS)
            checkGaps()
        }
    }

    private fun checkGaps() {
        // Запас нужен для пачки push после восстановления связи: они приходят за
        // доли секунды, и первая проверка должна забрать их все.
        val dueBefore = System.currentTimeMillis() - GAP_CHECK_DELAY_MS + GAP_SLACK_MS
        synchronized(gapLock) {
            val due = expected.filterValues { it.second <= dueBefore }
            due.keys.forEach { expected.remove(it) }
            val missing = due.filterKeys { !seen.containsKey(it) }
            if (missing.isEmpty()) return
            val since = missing.values.minOf { it.first }
            pendingSince = pendingSince?.let { minOf(it, since) } ?: since
            pendingCount += missing.size
            if (catchUpJob?.isActive == true) return
            catchUpJob = app.scope.launch { requestTrack() }
        }
    }

    private suspend fun requestTrack() {
        val wait = lastCatchUpAt + CATCH_UP_INTERVAL_MS - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        val (since, count) = synchronized(gapLock) {
            (pendingSince to pendingCount).also {
                pendingSince = null
                pendingCount = 0
            }
        }
        if (since == null) return
        // Трек повторяет служба трансляции, после её конца отвечать некому.
        if (app.matrix.peerBeacon.value?.isLiveAt(System.currentTimeMillis()) != true) return
        lastCatchUpAt = System.currentTimeMillis()
        Log.i(TAG, "не пришло событий: $count, запрос трека новее ${Fmt.time(since)}")
        try {
            app.matrix.sendCommand(Beacon.CMD_SEND_TRACK, since)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "запрос трека не отправлен", e)
        }
    }

    private fun parseStaticLocation(json: String): Fix? {
        val c = JSONObject(json)
        if (c.optString("msgtype") != "m.location") return null
        val uri = c.optJSONObject("org.matrix.msc3488.location")?.optString("uri")?.takeIf { it.isNotEmpty() }
            ?: c.optString("geo_uri")
        val point = GeoUri.parse(uri) ?: return null
        val ts = c.optLong("org.matrix.msc3488.ts", 0L).takeIf { it > 0 } ?: return null
        return Fix(point, ts)
    }

    /**
     * Уведомляет о начале и конце трансляции один раз на каждое состояние
     * beacon_info: состояние комнаты перечитывается после каждой синхронизации, а
     * повторять уведомление незачем.
     */
    private fun onBeaconInfo(info: Beacon.Info) {
        val live = info.isLiveAt(System.currentTimeMillis())
        val key = "${info.eventId}|$live"
        armSilenceCheck()
        if (prefs.getString("last_info", null) == key) return
        prefs.edit().putString("last_info", key).apply()
        if (!live) app.getSystemService(NotificationManager::class.java).cancel(SILENCE_ID)
        if (app.foreground.value) return
        val text = if (live) {
            "${info.sender} начал трансляцию до ${Fmt.time(info.expiresAt)}"
        } else {
            "${info.sender} закончил трансляцию"
        }
        notify(INFO_ID, "Трансляция геолокации", text, alert = true)
    }

    private fun notifyPoint(p: TrackPoint, added: Int) {
        val acc = p.fix.point.accuracyM?.let { ", ±${it.toInt()} м" } ?: ""
        val enc = if (p.encrypted) "зашифрована" else "БЕЗ шифрования"
        val more = if (added > 1) ", пришло точек: $added" else ""
        val battery = p.fix.battery?.let { ", заряд $it %" } ?: ""
        notify(
            POINT_ID,
            "Точка ${p.sender}",
            "Снята в ${Fmt.time(p.fix.ts)}$acc$battery, $enc$more",
            alert = false,
        )
    }

    private fun notify(id: Int, title: String, text: String, alert: Boolean) {
        if (ContextCompat.checkSelfPermission(app, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val open = PendingIntent.getActivity(
            app,
            0,
            Intent(app, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val channel = when (id) {
            SILENCE_ID -> CHANNEL_SILENCE
            INFO_ID -> CHANNEL_INFO
            else -> CHANNEL_POINTS
        }
        val n = NotificationCompat.Builder(app, channel)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(!alert)
            .setAutoCancel(true)
            .build()
        app.getSystemService(NotificationManager::class.java).notify(id, n)
    }

    private fun createChannel() {
        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_POINTS, "Точки собеседника", NotificationManager.IMPORTANCE_LOW),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_INFO, "Начало и конец трансляции", NotificationManager.IMPORTANCE_DEFAULT),
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SILENCE, "Трансляция молчит", NotificationManager.IMPORTANCE_HIGH),
        )
    }

    companion object {
        private const val TAG = "Observer"
        private const val CHANNEL_POINTS = "observer_points"
        private const val CHANNEL_INFO = "observer_info"
        private const val CHANNEL_SILENCE = "observer_silence"
        private const val POINT_ID = 10
        private const val INFO_ID = 11
        private const val SILENCE_ID = 12

        // На стоянке контрольная точка идёт раз в 5 минут, в Doze будильник
        // отправителя растягивает интервал до 9. 15 минут без точек - уже не задержка.
        const val SILENCE_MS = 15 * 60_000L
        private const val SILENCE_RECHECK_MIN_MS = 60_000L
        private const val SILENCE_START_WAIT_MS = 10_000L
        private const val SILENCE_SYNC_TIMEOUT_MS = 12_000L
        private const val KEY_SILENCE_FOR = "silence_for"
        private const val KEY_HISTORY_DAYS = "history_days"
        private const val KEY_PRUNED_AT = "pruned_at"
        const val DEFAULT_HISTORY_DAYS = 30
        private const val PRUNE_INTERVAL_MS = 3600_000L
        private const val SEEN_MAX = 2_000
        private const val GAP_CHECK_DELAY_MS = 20_000L
        private const val GAP_SLACK_MS = 5_000L
        private const val CATCH_UP_INTERVAL_MS = 30_000L
    }
}
