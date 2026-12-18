package org.matrixgeo.matrix

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Форматы событий live location (MSC3488, MSC3489, MSC3672) и собственных событий
 * приложения. Типы с префиксом org.matrix.msc3672 те же, что шлют Element и ruma:
 * стабильные m.beacon и m.beacon_info клиенты пока не понимают.
 *
 * beacon_info - событие состояния и уходит на сервер открытым: сервер видит, что
 * трансляция идёт и сколько продлится, но не координаты. Координаты идут только в
 * m.beacon и в пачках трека, оба шифруются Megolm.
 */
object Beacon {
    const val INFO_TYPE = "org.matrix.msc3672.beacon_info"
    const val BEACON_TYPE = "org.matrix.msc3672.beacon"

    // Разовую точку другие клиенты Matrix шлют сообщением с msgtype m.location.
    const val MESSAGE_TYPE = "m.room.message"

    // Пачка точек, накопленных без сети: одно событие вместо сотен, иначе очередь
    // упирается в ограничение частоты сообщений Synapse (rc_message).
    const val TRACK_TYPE = "org.matrixgeo.track"
    const val COMMAND_TYPE = "org.matrixgeo.command"

    const val CMD_LOCATE_NOW = "locate_now"

    // Повторить отправленный трек новее since: наблюдатель пропустил события.
    const val CMD_SEND_TRACK = "send_track"

    // Предел размера события в Matrix 64 КиБ, точка в пачке занимает около 90 байт.
    const val TRACK_MAX_POINTS = 300

    // Заряд батареи отправителя в процентах. Своё поле рядом со стандартными:
    // клиенты, которые его не знают, точку всё равно показывают.
    const val BATTERY_KEY = "org.matrixgeo.battery"

    // Трансляция без срока. MSC3489 требует timeout, поэтому она идёт отрезками, и
    // отправитель до конца отрезка шлёт новый beacon_info. По этому полю наблюдатель
    // не объявляет каждое продление новой трансляцией. Клиент, который поля не
    // знает, видит трансляцию на один отрезок.
    const val ENDLESS_KEY = "org.matrixgeo.endless"

    private const val TS_KEY = "org.matrix.msc3488.ts"
    private const val LOCATION_KEY = "org.matrix.msc3488.location"

    fun infoContent(
        live: Boolean,
        startTs: Long,
        timeoutMs: Long,
        description: String,
        endless: Boolean = false,
    ): JSONObject =
        JSONObject()
            .put("description", description)
            .put("live", live)
            .put(TS_KEY, startTs)
            .put("timeout", timeoutMs)
            .put("org.matrix.msc3488.asset", JSONObject().put("type", "m.self"))
            .apply { if (endless) put(ENDLESS_KEY, true) }

    fun beaconContent(beaconInfoId: String, fix: Fix): JSONObject =
        JSONObject()
            .put("m.relates_to", reference(beaconInfoId))
            .put(LOCATION_KEY, JSONObject().put("uri", GeoUri.format(fix.point)))
            .put(TS_KEY, fix.ts)
            .apply { fix.battery?.let { put(BATTERY_KEY, it) } }

    fun trackContent(beaconInfoId: String, fixes: List<Fix>): JSONObject {
        val points = JSONArray()
        fixes.forEach { f ->
            points.put(
                JSONObject().put("uri", GeoUri.format(f.point)).put("ts", f.ts)
                    .apply { f.battery?.let { put("battery", it) } },
            )
        }
        return JSONObject()
            .put("m.relates_to", reference(beaconInfoId))
            .put("points", points)
    }

    fun commandContent(action: String, requestId: String, since: Long? = null): JSONObject =
        JSONObject().put("action", action).put("request_id", requestId).apply { if (since != null) put("since", since) }

    data class Info(
        val eventId: String?,
        val sender: String,
        val live: Boolean,
        val startTs: Long,
        val timeoutMs: Long,
        val description: String?,
        val endless: Boolean = false,
    ) {
        val expiresAt: Long get() = startTs + timeoutMs

        fun isLiveAt(now: Long): Boolean = live && now < expiresAt

        /** Сколько трансляция молчит к now: от последней точки, а если после начала точек не было, от начала. */
        fun silenceMs(latestTs: Long?, now: Long): Long = now - maxOf(latestTs ?: 0L, startTs)
    }

    fun parseInfo(eventId: String?, sender: String, json: String): Info? {
        val c = jsonOrNull(json) ?: return null
        if (!c.has("live")) return null
        return Info(
            eventId = eventId,
            sender = sender,
            live = c.optBoolean("live"),
            startTs = c.optLong(TS_KEY),
            timeoutMs = c.optLong("timeout"),
            description = c.optString("description").takeIf { it.isNotEmpty() },
            endless = c.optBoolean(ENDLESS_KEY),
        )
    }

    /** Точки из m.beacon (одна) или из пачки трека (несколько). */
    data class Parsed(val beaconInfoId: String?, val fixes: List<Fix>)

    fun parseBeacon(json: String): Parsed? {
        val c = jsonOrNull(json) ?: return null
        val fix = locationFix(c, locationUri(c)) ?: return null
        return Parsed(relatesTo(c), listOf(fix.copy(battery = battery(c, BATTERY_KEY))))
    }

    /** Разовая точка из сообщения m.location, без привязки к трансляции. */
    fun parseLocationMessage(json: String): Parsed? {
        val c = jsonOrNull(json) ?: return null
        if (c.optString("msgtype") != "m.location") return null
        // geo_uri - поле m.location из спецификации, клиент без MSC3488 шлёт только его.
        val fix = locationFix(c, locationUri(c) ?: c.optString("geo_uri")) ?: return null
        return Parsed(null, listOf(fix))
    }

    fun parseTrack(json: String): Parsed? {
        val c = jsonOrNull(json) ?: return null
        val arr = c.optJSONArray("points") ?: return null
        val fixes = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val p = GeoUri.parse(o.optString("uri")) ?: return@mapNotNull null
            val ts = o.optLong("ts", 0L).takeIf { it > 0 } ?: return@mapNotNull null
            Fix(p, ts, battery(o, "battery"))
        }
        if (fixes.isEmpty()) return null
        return Parsed(relatesTo(c), fixes)
    }

    data class Command(val action: String, val requestId: String, val since: Long? = null)

    fun parseCommand(json: String): Command? {
        val c = jsonOrNull(json) ?: return null
        val action = c.optString("action").takeIf { it.isNotEmpty() } ?: return null
        return Command(action, c.optString("request_id"), c.optLong("since", -1).takeIf { it >= 0 })
    }

    private fun battery(o: JSONObject, key: String): Int? =
        o.optInt(key, -1).takeIf { it in 0..100 }

    private fun locationUri(c: JSONObject): String? =
        c.optJSONObject(LOCATION_KEY)?.optString("uri")?.takeIf { it.isNotEmpty() }

    private fun locationFix(c: JSONObject, uri: String?): Fix? {
        val point = uri?.let(GeoUri::parse) ?: return null
        val ts = c.optLong(TS_KEY, 0L).takeIf { it > 0 } ?: return null
        return Fix(point, ts)
    }

    private fun reference(eventId: String): JSONObject =
        JSONObject().put("rel_type", "m.reference").put("event_id", eventId)

    private fun relatesTo(c: JSONObject): String? =
        c.optJSONObject("m.relates_to")?.optString("event_id")?.takeIf { it.isNotEmpty() }
}

/** Определение местоположения: точка, время снятия по часам телефона и заряд батареи в процентах. */
data class Fix(val point: GeoPoint, val ts: Long, val battery: Int? = null)

/** Разбор JSON из события комнаты: чужой или испорченный текст даёт null. */
internal fun jsonOrNull(json: String): JSONObject? = try {
    JSONObject(json)
} catch (e: JSONException) {
    null
}
