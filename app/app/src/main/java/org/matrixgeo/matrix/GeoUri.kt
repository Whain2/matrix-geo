package org.matrixgeo.matrix

import java.util.Locale

/** Точка в формате geo URI (RFC 5870), как её ждут m.location и m.beacon. */
data class GeoPoint(val lat: Double, val lon: Double, val accuracyM: Double?)

object GeoUri {
    fun format(p: GeoPoint): String {
        val base = "geo:" + coords(p)
        return if (p.accuracyM != null) {
            base + String.format(Locale.ROOT, ";u=%.0f", p.accuracyM)
        } else {
            base
        }
    }

    /**
     * Широта и долгота через запятую, как в geo URI. Шесть знаков после запятой
     * дают около 0,1 м, точнее спутник всё равно не мерит. Locale.ROOT обязателен:
     * в русской локали String.format ставит десятичную запятую, и получается
     * "55,755800,37,617300", который никто не разберёт.
     */
    fun coords(p: GeoPoint): String = String.format(Locale.ROOT, "%.6f,%.6f", p.lat, p.lon)

    /** Возвращает null, если строка не geo URI или координаты вне допустимых границ. */
    fun parse(uri: String): GeoPoint? {
        if (!uri.startsWith("geo:", ignoreCase = true)) return null
        val parts = uri.substring(4).split(';')
        val coords = parts[0].split(',')
        if (coords.size < 2) return null
        val lat = coords[0].trim().toDoubleOrNull() ?: return null
        val lon = coords[1].trim().toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        val u = parts.drop(1)
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0].trim().equals("u", ignoreCase = true) }
            ?.get(1)?.trim()?.toDoubleOrNull()
        return GeoPoint(lat, lon, u)
    }
}
