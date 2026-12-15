package org.matrixgeo.share

import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoPoint
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class Mode { MOVING, STATIONARY }

/**
 * Что просить у источника геолокации в текущем режиме. Пассивный запрос сам ничего
 * не включает: приходят только точки, которые запросили другие приложения.
 */
data class LocationRequestSpec(
    val intervalMs: Long,
    val minIntervalMs: Long,
    val highAccuracy: Boolean,
    val passive: Boolean = false,
)

enum class Strategy {
    /** Частый опрос в движении, редкий на стоянке. */
    ADAPTIVE,

    /** Опрос раз в 5 с с высокой точностью и отправка каждой точки: база для сравнения в замерах. */
    CONTINUOUS,
}

/**
 * Решает, в каком режиме опрашивать геолокацию и какие точки отправлять. Чистая
 * логика без Android, время берётся из самих точек, поэтому всё проверяется
 * юнит-тестами.
 *
 * Стоянка определяется по смещению: если за stillAfterMs телефон не ушёл дальше
 * stillRadiusM от точки, где началось окно, активный запрос снимается и остаётся
 * пассивный. Даже редкий экономный запрос на телефоне без сетевой геолокации держит
 * GPS включённым почти всё время. Контрольную точку раз в
 * stationaryHeartbeatMs и проверку начала движения делает служба короткими точными
 * запросами (будильник, датчик значительного движения), а политика решает по
 * точкам, которые они дают.
 * Порог смещения увеличивается на погрешность точки: на стоянке источник выдаёт
 * точки по сети с погрешностью 30-100 м, и без этой поправки разброс таких точек
 * выглядел бы как движение.
 */
class MotionPolicy(
    private val strategy: Strategy = Strategy.ADAPTIVE,
    private val cfg: Config = Config(),
) {
    data class Config(
        val movingIntervalMs: Long = 10_000,
        val movingMinIntervalMs: Long = 5_000,
        val passiveIntervalMs: Long = 60_000,
        val continuousIntervalMs: Long = 5_000,
        val stillRadiusM: Double = 30.0,
        val stillAfterMs: Long = 120_000,
        val moveSendDistanceM: Double = 15.0,
        val moveMaxSilenceMs: Long = 60_000,
        val stationaryHeartbeatMs: Long = 300_000,
        // Точка грубее этого порога не сдвигает окно стоянки и не отправляется, если
        // недавно ушла точка лучше.
        val maxAccuracyM: Double = 150.0,
    )

    data class Decision(val send: Boolean, val modeChanged: Boolean)

    var mode: Mode = Mode.MOVING
        private set

    private var anchor: Fix? = null
    private var lastSent: Fix? = null
    private var forceNext = false

    fun request(): LocationRequestSpec = when {
        strategy == Strategy.CONTINUOUS ->
            LocationRequestSpec(cfg.continuousIntervalMs, cfg.continuousIntervalMs, highAccuracy = true)
        mode == Mode.MOVING ->
            LocationRequestSpec(cfg.movingIntervalMs, cfg.movingMinIntervalMs, highAccuracy = true)
        else ->
            LocationRequestSpec(cfg.passiveIntervalMs, cfg.passiveIntervalMs, highAccuracy = false, passive = true)
    }

    /** Следующая точка уйдёт без проверок: так отвечает команда "точку сейчас". */
    fun forceNext() {
        forceNext = true
    }

    /** Отправка, сделанная мимо onFix (например, после перезапуска службы). */
    fun markSent(fix: Fix) {
        lastSent = fix
    }

    fun onFix(fix: Fix): Decision {
        if (strategy == Strategy.CONTINUOUS) {
            lastSent = fix
            forceNext = false
            return Decision(send = true, modeChanged = false)
        }
        val modeChanged = updateMode(fix)
        val send = forceNext || modeChanged || shouldSend(fix)
        if (send) {
            lastSent = fix
            forceNext = false
        }
        return Decision(send, modeChanged)
    }

    private fun updateMode(fix: Fix): Boolean {
        val acc = fix.point.accuracyM ?: 0.0
        val a = anchor
        if (a == null) {
            if (acc <= cfg.maxAccuracyM) anchor = fix
            return false
        }
        val moved = distanceM(a.point, fix.point) > cfg.stillRadiusM + acc
        return when (mode) {
            Mode.MOVING -> {
                if (moved && acc <= cfg.maxAccuracyM) {
                    anchor = fix
                    false
                } else if (fix.ts - a.ts >= cfg.stillAfterMs) {
                    mode = Mode.STATIONARY
                    true
                } else {
                    false
                }
            }
            Mode.STATIONARY -> {
                if (moved) {
                    mode = Mode.MOVING
                    anchor = fix
                    true
                } else {
                    false
                }
            }
        }
    }

    private fun shouldSend(fix: Fix): Boolean {
        val last = lastSent ?: return true
        val acc = fix.point.accuracyM ?: 0.0
        val lastAcc = last.point.accuracyM ?: 0.0
        val silence = fix.ts - last.ts
        return when (mode) {
            Mode.MOVING -> {
                if (acc > cfg.maxAccuracyM && lastAcc <= acc && silence < cfg.moveMaxSilenceMs) {
                    false
                } else {
                    // Сдвиг меньше погрешности точки от шума не отличить: в помещении
                    // GPS с погрешностью 60 м иначе отправлял бы каждую точку.
                    silence >= cfg.moveMaxSilenceMs ||
                        distanceM(last.point, fix.point) >= max(cfg.moveSendDistanceM, acc)
                }
            }
            Mode.STATIONARY -> silence >= cfg.stationaryHeartbeatMs
        }
    }

    companion object {
        private const val EARTH_RADIUS_M = 6_371_008.8

        /** Расстояние по большому кругу (гаверсинус): на расстояниях до сотен километров ошибка меньше 0,5 %. */
        fun distanceM(a: GeoPoint, b: GeoPoint): Double {
            val dLat = Math.toRadians(b.lat - a.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val h = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * EARTH_RADIUS_M * asin(sqrt(max(0.0, h).coerceAtMost(1.0)))
        }
    }
}
