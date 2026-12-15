package org.matrixgeo.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoPoint

/** Точка в очереди на отправку. */
data class OutboxRow(val id: Long, val roomId: String, val beaconId: String, val fix: Fix, val attempts: Int)

/** Точка, принятая наблюдателем и расшифрованная. */
data class TrackPoint(
    // id события, для пачки трека с номером точки через '#'.
    val key: String,
    val sender: String,
    val senderDevice: String?,
    val beaconId: String?,
    val fix: Fix,
    val serverTs: Long,
    val encrypted: Boolean,
    // Оценка SDK: устройство отправителя проверено сверкой или подписью его ключа.
    val verified: Boolean,
    val receivedAt: Long,
)

/**
 * База приложения: очередь точек отправителя и история точек наблюдателя. Лежит в
 * личном каталоге приложения рядом с хранилищем SDK; координаты здесь открытым
 * текстом, их защищает шифрование файловой системы Android, как и любые данные
 * приложения.
 *
 * Очередь пишется до попытки отправки: точка, снятая без сети или перед убийством
 * процесса, уходит позже со своим временем снятия.
 */
class GeoDb(context: Context) : SQLiteOpenHelper(context, "geo.db", null, 1) {
    private val _changes = MutableStateFlow(0L)

    /** Счётчик изменений: экраны перечитывают данные, когда он растёт. */
    val changes: StateFlow<Long> = _changes.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE outbox(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                room_id TEXT NOT NULL,
                beacon_id TEXT NOT NULL,
                lat REAL NOT NULL, lon REAL NOT NULL, acc REAL,
                ts INTEGER NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0)""",
        )
        db.execSQL(
            """CREATE TABLE track(
                key TEXT PRIMARY KEY,
                sender TEXT NOT NULL,
                device TEXT,
                beacon_id TEXT,
                lat REAL NOT NULL, lon REAL NOT NULL, acc REAL,
                ts INTEGER NOT NULL,
                server_ts INTEGER NOT NULL,
                encrypted INTEGER NOT NULL,
                verified INTEGER NOT NULL,
                received_at INTEGER NOT NULL)""",
        )
        db.execSQL("CREATE INDEX track_ts ON track(ts)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun bump() = _changes.update { it + 1 }

    fun enqueue(roomId: String, beaconId: String, fix: Fix) {
        writableDatabase.insert(
            "outbox",
            null,
            ContentValues().apply {
                put("room_id", roomId)
                put("beacon_id", beaconId)
                put("lat", fix.point.lat)
                put("lon", fix.point.lon)
                put("acc", fix.point.accuracyM)
                put("ts", fix.ts)
            },
        )
        // Без сети несколько суток очередь не должна съесть память: старые точки
        // уступают место новым.
        writableDatabase.execSQL(
            "DELETE FROM outbox WHERE id NOT IN (SELECT id FROM outbox ORDER BY id DESC LIMIT $OUTBOX_LIMIT)",
        )
        bump()
    }

    fun peekOutbox(limit: Int): List<OutboxRow> =
        readableDatabase.rawQuery(
            "SELECT id, room_id, beacon_id, lat, lon, acc, ts, attempts FROM outbox ORDER BY id LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        OutboxRow(
                            id = c.getLong(0),
                            roomId = c.getString(1),
                            beaconId = c.getString(2),
                            fix = Fix(
                                GeoPoint(c.getDouble(3), c.getDouble(4), if (c.isNull(5)) null else c.getDouble(5)),
                                c.getLong(6),
                            ),
                            attempts = c.getInt(7),
                        ),
                    )
                }
            }
        }

    fun removeFromOutbox(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("DELETE FROM outbox WHERE id IN (${ids.joinToString(",")})")
        bump()
    }

    fun markAttempt(ids: Collection<Long>) {
        if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE outbox SET attempts = attempts + 1 WHERE id IN (${ids.joinToString(",")})")
    }

    fun outboxCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM outbox", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    /** Точки другой трансляции или другой комнаты после смены beacon_info не отправляются. */
    fun dropOutboxExcept(roomId: String, beaconId: String) {
        writableDatabase.delete("outbox", "room_id != ? OR beacon_id != ?", arrayOf(roomId, beaconId))
        bump()
    }

    fun clearOutbox() {
        writableDatabase.delete("outbox", null, null)
        bump()
    }

    /** Возвращает число новых точек: повторная доставка того же события ничего не добавляет. */
    fun addTrack(points: List<TrackPoint>): Int {
        var added = 0
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (p in points) {
                val id = db.insertWithOnConflict(
                    "track",
                    null,
                    ContentValues().apply {
                        put("key", p.key)
                        put("sender", p.sender)
                        put("device", p.senderDevice)
                        put("beacon_id", p.beaconId)
                        put("lat", p.fix.point.lat)
                        put("lon", p.fix.point.lon)
                        put("acc", p.fix.point.accuracyM)
                        put("ts", p.fix.ts)
                        put("server_ts", p.serverTs)
                        put("encrypted", if (p.encrypted) 1 else 0)
                        put("verified", if (p.verified) 1 else 0)
                        put("received_at", p.receivedAt)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (id != -1L) added++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (added > 0) bump()
        return added
    }

    /** Последние точки по времени снятия, новые первыми. */
    fun latestTrack(limit: Int): List<TrackPoint> =
        readableDatabase.rawQuery(
            "SELECT key, sender, device, beacon_id, lat, lon, acc, ts, server_ts, encrypted, verified, received_at " +
                "FROM track ORDER BY ts DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TrackPoint(
                            key = c.getString(0),
                            sender = c.getString(1),
                            senderDevice = c.getString(2),
                            beaconId = c.getString(3),
                            fix = Fix(
                                GeoPoint(c.getDouble(4), c.getDouble(5), if (c.isNull(6)) null else c.getDouble(6)),
                                c.getLong(7),
                            ),
                            serverTs = c.getLong(8),
                            encrypted = c.getInt(9) != 0,
                            verified = c.getInt(10) != 0,
                            receivedAt = c.getLong(11),
                        ),
                    )
                }
            }
        }

    fun clearTrack() {
        writableDatabase.delete("track", null, null)
        bump()
    }

    fun clearAll() {
        writableDatabase.delete("outbox", null, null)
        writableDatabase.delete("track", null, null)
        bump()
    }

    private companion object {
        const val OUTBOX_LIMIT = 20_000
    }
}
