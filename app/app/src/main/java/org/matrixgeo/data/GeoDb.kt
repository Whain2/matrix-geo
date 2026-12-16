package org.matrixgeo.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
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
 * процесса, уходит позже со своим временем снятия. Отправленные точки отправитель
 * хранит сутки в sent: по ним он повторяет трек наблюдателю, который пропустил
 * события, пока был без сети.
 */
class GeoDb(context: Context) : SQLiteOpenHelper(context, "geo.db", null, 3) {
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
        createV2(db)
        createV3(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("DELETE FROM track WHERE rowid NOT IN (SELECT min(rowid) FROM track GROUP BY sender, ts)")
            createV2(db)
        }
        if (oldVersion < 3) createV3(db)
    }

    private fun createV2(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE sent(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                beacon_id TEXT NOT NULL,
                lat REAL NOT NULL, lon REAL NOT NULL, acc REAL,
                ts INTEGER NOT NULL)""",
        )
        db.execSQL("CREATE INDEX sent_beacon_ts ON sent(beacon_id, ts)")
        // Повтор трека по запросу приходит новым событием с новыми ключами точек:
        // уже принятые точки отсекаются по отправителю и времени снятия.
        db.execSQL("CREATE UNIQUE INDEX track_sender_ts ON track(sender, ts)")
    }

    private fun createV3(db: SQLiteDatabase) {
        for (t in listOf("outbox", "sent", "track")) db.execSQL("ALTER TABLE $t ADD COLUMN battery INTEGER")
    }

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
                put("battery", fix.battery)
            },
        )
        if (outboxCount() > OUTBOX_LIMIT) thinOutbox()
        bump()
    }

    /**
     * Без сети несколько суток очередь не должна съесть память, но и терять старый
     * путь целиком незачем. В старшей половине очереди остаётся по точке на минуту,
     * когда и этого много, на 10 минут и на час; свежая половина не трогается.
     * Сначала теряется подробность старого пути, удаление самых старых точек только
     * после прореживания до точки в час.
     */
    private fun thinOutbox() {
        val db = writableDatabase
        for (bucket in THIN_BUCKETS_MS) {
            val count = outboxCount()
            if (count <= OUTBOX_LIMIT) return
            val mid = db.rawQuery("SELECT id FROM outbox ORDER BY id LIMIT 1 OFFSET ?", arrayOf((count / 2).toString()))
                .use { c -> if (c.moveToFirst()) c.getLong(0) else return }
            db.execSQL(
                "DELETE FROM outbox WHERE id < ? AND id NOT IN " +
                    "(SELECT min(id) FROM outbox WHERE id < ? GROUP BY room_id, beacon_id, ts / $bucket)",
                arrayOf(mid, mid),
            )
        }
        db.execSQL("DELETE FROM outbox WHERE id NOT IN (SELECT id FROM outbox ORDER BY id DESC LIMIT $OUTBOX_LIMIT)")
    }

    fun peekOutbox(limit: Int): List<OutboxRow> =
        readableDatabase.rawQuery(
            "SELECT id, room_id, beacon_id, lat, lon, acc, ts, battery, attempts FROM outbox ORDER BY id LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        OutboxRow(
                            id = c.getLong(0),
                            roomId = c.getString(1),
                            beaconId = c.getString(2),
                            fix = c.fix(3),
                            attempts = c.getInt(8),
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

    fun recordSent(beaconId: String, fixes: List<Fix>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (f in fixes) {
                db.insert(
                    "sent",
                    null,
                    ContentValues().apply {
                        put("beacon_id", beaconId)
                        put("lat", f.point.lat)
                        put("lon", f.point.lon)
                        put("acc", f.point.accuracyM)
                        put("ts", f.ts)
                        put("battery", f.battery)
                    },
                )
            }
            db.delete("sent", "ts < ?", arrayOf((System.currentTimeMillis() - SENT_KEEP_MS).toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Отправленные точки трансляции новее since, старые первыми, не больше limit самых новых. */
    fun sentSince(beaconId: String, since: Long, limit: Int): List<Fix> =
        readableDatabase.rawQuery(
            "SELECT lat, lon, acc, ts, battery FROM (SELECT lat, lon, acc, ts, battery FROM sent " +
                "WHERE beacon_id = ? AND ts > ? ORDER BY ts DESC LIMIT ?) ORDER BY ts",
            arrayOf(beaconId, since.toString(), limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(c.fix(0))
                }
            }
        }

    /** Время снятия самой новой принятой точки собеседника, null если точек нет. */
    fun latestTrackTs(sender: String): Long? =
        readableDatabase.rawQuery("SELECT max(ts) FROM track WHERE sender = ?", arrayOf(sender)).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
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
                        put("battery", p.fix.battery)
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
        queryTrack("ORDER BY ts DESC LIMIT ?", arrayOf(limit.toString()))

    /** Точки, снятые в [from, to), старые первыми. */
    fun trackBetween(from: Long, to: Long): List<TrackPoint> =
        queryTrack("WHERE ts >= ? AND ts < ? ORDER BY ts", arrayOf(from.toString(), to.toString()))

    /** Даты ГГГГ-ММ-ДД по часовому поясу телефона, в которые есть точки, новые первыми. */
    fun trackDays(): List<String> =
        readableDatabase.rawQuery(
            "SELECT DISTINCT date(ts / 1000, 'unixepoch', 'localtime') AS d FROM track ORDER BY d DESC",
            null,
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /** Удаляет точки, снятые раньше before; возвращает число удалённых. */
    fun pruneTrack(before: Long): Int {
        val n = writableDatabase.delete("track", "ts < ?", arrayOf(before.toString()))
        if (n > 0) bump()
        return n
    }

    private fun queryTrack(tail: String, args: Array<String>): List<TrackPoint> =
        readableDatabase.rawQuery(
            "SELECT key, sender, device, beacon_id, lat, lon, acc, ts, battery, server_ts, encrypted, verified, " +
                "received_at FROM track $tail",
            args,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TrackPoint(
                            key = c.getString(0),
                            sender = c.getString(1),
                            senderDevice = c.getString(2),
                            beaconId = c.getString(3),
                            fix = c.fix(4),
                            serverTs = c.getLong(9),
                            encrypted = c.getInt(10) != 0,
                            verified = c.getInt(11) != 0,
                            receivedAt = c.getLong(12),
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
        writableDatabase.delete("sent", null, null)
        bump()
    }

    // Колонки lat, lon, acc, ts, battery подряд, начиная с from.
    private fun Cursor.fix(from: Int) = Fix(
        GeoPoint(getDouble(from), getDouble(from + 1), if (isNull(from + 2)) null else getDouble(from + 2)),
        getLong(from + 3),
        if (isNull(from + 4)) null else getInt(from + 4),
    )

    private companion object {
        // При точке раз в 10 с около двух суток движения без сети.
        const val OUTBOX_LIMIT = 20_000
        val THIN_BUCKETS_MS = longArrayOf(60_000, 600_000, 3_600_000)
        const val SENT_KEEP_MS = 24 * 3600_000L
    }
}
