package org.matrixgeo

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Форматирование времени и расстояний для экранов и уведомлений. */
object Fmt {
    /** Неразрывный пробел между числом и единицей: "12 м" не разрывается переносом. */
    const val NBSP = "\u00A0"

    fun time(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(ms))

    /** Часы и минуты, для другого дня с датой: "18:30", "18.12 09:30". */
    fun clock(ms: Long, now: Long = System.currentTimeMillis()): String {
        val day = SimpleDateFormat("yyyyMMdd", Locale.ROOT)
        val pattern = if (day.format(Date(ms)) == day.format(Date(now))) "HH:mm" else "dd.MM HH:mm"
        return SimpleDateFormat(pattern, Locale.ROOT).format(Date(ms))
    }

    /** "12 с назад", "5 мин назад", "2 ч 5 мин назад". */
    fun ago(ms: Long, now: Long = System.currentTimeMillis()): String {
        val s = ((now - ms) / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "$s${NBSP}с назад"
            s < 3600 -> "${s / 60}${NBSP}мин назад"
            else -> "${s / 3600}${NBSP}ч ${s % 3600 / 60}${NBSP}мин назад"
        }
    }

    fun coords(lat: Double, lon: Double): String = String.format(Locale.ROOT, "%.5f, %.5f", lat, lon)

    fun accuracy(m: Double): String = "±${m.toInt()}${NBSP}м"

    fun battery(percent: Int): String = "$percent$NBSP%"
}
