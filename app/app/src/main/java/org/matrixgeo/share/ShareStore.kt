package org.matrixgeo.share

import android.content.Context
import androidx.core.content.edit

/**
 * Идущая трансляция: переживает убийство процесса и перезагрузку. У трансляции без
 * срока timeoutMs это длина отрезка, beaconId и startTs меняются при каждом
 * продлении, а previousBeaconId нужен, чтобы повтор трека захватил и точки
 * прошлого отрезка.
 */
data class ShareRecord(
    val roomId: String,
    val beaconId: String,
    val startTs: Long,
    val timeoutMs: Long,
    val strategy: Strategy,
    val endless: Boolean = false,
    val previousBeaconId: String? = null,
) {
    val expiresAt: Long get() = startTs + timeoutMs

    // Будильник службы приходит раз в 5-13 мин, а таймер в корутине на спящем
    // процессоре стоит: продление начинается с запасом на два пропущенных будильника.
    val renewAt: Long get() = expiresAt - minOf(RENEW_AHEAD_MS, timeoutMs / 3)

    companion object {
        const val RENEW_AHEAD_MS = 30 * 60_000L
    }
}

/**
 * Флаг "трансляция включена" и её beacon_info. Секретов здесь нет (id комнаты и
 * события видны серверу), поэтому хватает обычных SharedPreferences. Запись через
 * commit: флаг должен лечь на диск до того, как процесс могут убить.
 */
class ShareStore(context: Context) {
    private val prefs = context.getSharedPreferences("share", Context.MODE_PRIVATE)

    fun load(): ShareRecord? {
        val room = prefs.getString("room_id", null) ?: return null
        val beacon = prefs.getString("beacon_id", null) ?: return null
        return ShareRecord(
            roomId = room,
            beaconId = beacon,
            startTs = prefs.getLong("start_ts", 0),
            timeoutMs = prefs.getLong("timeout_ms", 0),
            strategy = Strategy.fromName(prefs.getString("strategy", null)),
            endless = prefs.getBoolean("endless", false),
            previousBeaconId = prefs.getString("previous_beacon_id", null),
        )
    }

    fun save(r: ShareRecord) {
        prefs.edit(commit = true) {
            putString("room_id", r.roomId)
            putString("beacon_id", r.beaconId)
            putLong("start_ts", r.startTs)
            putLong("timeout_ms", r.timeoutMs)
            putString("strategy", r.strategy.name)
            putBoolean("endless", r.endless)
            putString("previous_beacon_id", r.previousBeaconId)
        }
    }

    fun clear() {
        prefs.edit(commit = true) { clear() }
    }
}
