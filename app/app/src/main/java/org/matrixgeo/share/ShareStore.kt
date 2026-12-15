package org.matrixgeo.share

import android.content.Context

/** Идущая трансляция: переживает убийство процесса и перезагрузку. */
data class ShareRecord(
    val roomId: String,
    val beaconId: String,
    val startTs: Long,
    val timeoutMs: Long,
    val strategy: Strategy,
) {
    val expiresAt: Long get() = startTs + timeoutMs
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
            strategy = runCatching { Strategy.valueOf(prefs.getString("strategy", null) ?: "") }
                .getOrDefault(Strategy.ADAPTIVE),
        )
    }

    fun save(r: ShareRecord) {
        prefs.edit()
            .putString("room_id", r.roomId)
            .putString("beacon_id", r.beaconId)
            .putLong("start_ts", r.startTs)
            .putLong("timeout_ms", r.timeoutMs)
            .putString("strategy", r.strategy.name)
            .commit()
    }

    fun clear() {
        prefs.edit().clear().commit()
    }
}
