package org.matrixgeo

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Форматирование времени и расстояний для экранов и уведомлений. */
object Fmt {
    fun time(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(ms))

    fun dateTime(ms: Long): String = SimpleDateFormat("dd.MM HH:mm:ss", Locale.ROOT).format(Date(ms))

    /** "12 с назад", "5 мин назад", "2 ч 5 мин назад". */
    fun ago(ms: Long, now: Long = System.currentTimeMillis()): String {
        val s = ((now - ms) / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "$s с назад"
            s < 3600 -> "${s / 60} мин назад"
            else -> "${s / 3600} ч ${s % 3600 / 60} мин назад"
        }
    }

    fun coords(lat: Double, lon: Double): String = String.format(Locale.ROOT, "%.5f, %.5f", lat, lon)
}
