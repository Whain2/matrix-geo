package org.matrixgeo.observer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.matrixgeo.Fmt
import org.matrixgeo.GeoApp
import org.matrixgeo.R
import org.matrixgeo.data.TrackPoint
import org.matrixgeo.matrix.Beacon
import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoUri
import org.matrixgeo.matrix.RoomEvent
import org.matrixgeo.ui.MainActivity

/**
 * Принимает точки собеседника и складывает их в базу: m.beacon, пачки трека и
 * разовые m.location. Работает в процессе независимо от экрана, поэтому точки,
 * пришедшие по push, пока приложение закрыто, тоже попадают в историю. Когда экран
 * не на виду, последняя точка и начало и конец трансляции показываются уведомлением.
 */
class ObserverController(private val app: GeoApp) {
    private val prefs = app.getSharedPreferences("observer", Context.MODE_PRIVATE)

    fun start() {
        createChannel()
        app.scope.launch {
            app.matrix.events.collect { e ->
                try {
                    handle(e)
                } catch (ex: Exception) {
                    Log.w(TAG, "событие ${e.eventId} не разобрано", ex)
                }
            }
        }
        app.scope.launch {
            app.matrix.peerBeacon.collect { info -> if (info != null) onBeaconInfo(info) }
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
        if (added > 0 && !app.foreground.value) {
            notifyPoint(points.maxBy { it.fix.ts }, added)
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
        if (prefs.getString("last_info", null) == key) return
        prefs.edit().putString("last_info", key).apply()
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
        notify(
            POINT_ID,
            "Точка ${p.sender}",
            "Снята в ${Fmt.time(p.fix.ts)}$acc, $enc$more",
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
        val n = NotificationCompat.Builder(app, if (alert) CHANNEL_INFO else CHANNEL_POINTS)
            .setSmallIcon(R.drawable.ic_share)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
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
    }

    private companion object {
        const val TAG = "Observer"
        const val CHANNEL_POINTS = "observer_points"
        const val CHANNEL_INFO = "observer_info"
        const val POINT_ID = 10
        const val INFO_ID = 11
    }
}
