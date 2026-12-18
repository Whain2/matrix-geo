package org.matrixgeo.share

import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoPoint
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

enum class Mode {
    MOVING,
    STATIONARY,

    /** Точных точек давно нет, например в здании. Сигнал ищут короткие запросы службы. */
    NO_SIGNAL,
}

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
    ;

    companion object {
        /** Неизвестное или пустое имя (старая запись, опечатка в команде adb) даёт ADAPTIVE. */
        fun fromName(name: String?): Strategy = entries.firstOrNull { it.name == name } ?: ADAPTIVE
    }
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
 *
 * Без точных точек о движении судить не по чему, и в здании режим движения держал бы
 * GPS включённым без конца: microG там либо молчит, либо присылает место вышки с
 * погрешностью в километры. Поэтому о долгом отсутствии сигнала сообщает служба
 * (onNoSignal), и до первой точной точки активного запроса нет, как на стоянке.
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
        // Вне очереди (команда, контрольная точка) уходит первая точка не грубее
        // этого порога, а если такой нет, лучшая за forcedSettleMs после первой.
        // Первые точки после включения GPS самые грубые.
        val forcedGoodAccuracyM: Double = 30.0,
        val forcedSettleMs: Long = 10_000,
    )

    /** sendFix: какую точку отправить, она может быть из ранее пришедших. */
    data class Decision(val send: Boolean, val modeChanged: Boolean, val sendFix: Fix? = null)

    var mode: Mode = Mode.MOVING
        private set

    /** Через сколько после прошлой точки на стоянке нужна контрольная: по нему служба ставит будильник. */
    val heartbeatMs: Long get() = cfg.stationaryHeartbeatMs

    private var anchor: Fix? = null
    private var lastSent: Fix? = null
    private var lastGoodTs = 0L
    private var forced = false
    private var forcedBest: Fix? = null
    private var forcedFirstTs = 0L

    fun request(): LocationRequestSpec = when {
        strategy == Strategy.CONTINUOUS ->
            LocationRequestSpec(cfg.continuousIntervalMs, cfg.continuousIntervalMs, highAccuracy = true)

        mode == Mode.MOVING ->
            LocationRequestSpec(cfg.movingIntervalMs, cfg.movingMinIntervalMs, highAccuracy = true)

        else ->
            LocationRequestSpec(cfg.passiveIntervalMs, cfg.passiveIntervalMs, highAccuracy = false, passive = true)
    }

    /**
     * Источник долго не присылает точных точек (isGood). true, если режим сменился и
     * запрос надо обновить. CONTINUOUS режима не меняет: это база для сравнения в
     * замерах.
     */
    fun onNoSignal(): Boolean {
        if (strategy == Strategy.CONTINUOUS || mode != Mode.MOVING) return false
        mode = Mode.NO_SIGNAL
        return true
    }

    /** По такой точке можно судить о движении. */
    fun isGood(fix: Fix): Boolean = accuracyOf(fix) <= cfg.maxAccuracyM

    /** Ближайшая хорошая точка уйдёт без проверок: так отвечает команда "точку сейчас". */
    fun forceNext() {
        forced = true
        forcedBest = null
    }

    /**
     * Окно точного запроса закончилось. Если вне очереди ещё ничего не ушло,
     * возвращает лучшую точку окна, её надо отправить.
     */
    fun endForced(): Fix? {
        if (!forced) return null
        forced = false
        val best = forcedBest ?: return null
        forcedBest = null
        lastSent = best
        return best
    }

    fun onFix(fix: Fix): Decision {
        if (strategy == Strategy.CONTINUOUS) {
            lastSent = fix
            forced = false
            return Decision(send = true, modeChanged = false, sendFix = fix)
        }
        val modeChanged = updateMode(fix)
        if (isGood(fix)) lastGoodTs = maxOf(lastGoodTs, fix.ts)
        if (forced) return onForcedFix(fix, modeChanged)
        val send = modeChanged || shouldSend(fix)
        if (send) lastSent = fix
        return Decision(send, modeChanged, fix)
    }

    private fun onForcedFix(fix: Fix, modeChanged: Boolean): Decision {
        val prev = forcedBest
        if (prev == null) forcedFirstTs = fix.ts
        val best = if (prev == null || accuracyOf(fix) < accuracyOf(prev)) fix else prev
        forcedBest = best
        // Без сигнала грубая точка приходит раньше, чем GPS найдёт спутники. Окно она
        // не заканчивает, а уходит в конце, если лучше ничего не нашлось.
        val settled = modeChanged ||
            accuracyOf(fix) <= cfg.forcedGoodAccuracyM ||
            (mode != Mode.NO_SIGNAL && fix.ts - forcedFirstTs >= cfg.forcedSettleMs)
        if (!settled) return Decision(send = false, modeChanged = false)
        val out = if (modeChanged) fix else best
        forced = false
        forcedBest = null
        lastSent = out
        return Decision(send = true, modeChanged = modeChanged, sendFix = out)
    }

    // Точка без погрешности считается худшей: она не сдвигает опорную точку, не
    // переключает режим и не выигрывает у точки с известной погрешностью, а
    // уходит только по времени молчания.
    private fun accuracyOf(f: Fix) = f.point.accuracyM ?: Double.MAX_VALUE

    private fun updateMode(fix: Fix): Boolean {
        val acc = accuracyOf(fix)
        val a = anchor
        val moved = a != null && distanceM(a.point, fix.point) > cfg.stillRadiusM + acc
        if (mode == Mode.NO_SIGNAL) {
            // На новый запрос microG отвечает последней известной точкой. Она не новее
            // уже виденной и о сигнале не говорит.
            if (!isGood(fix) || fix.ts <= lastGoodTs) return false
            // Точка на прежнем месте значит, что телефон всё это время лежал, и
            // режим движения зря включил бы GPS ещё на две минуты.
            if (a != null && !moved && fix.ts - a.ts >= cfg.stillAfterMs) {
                mode = Mode.STATIONARY
            } else {
                mode = Mode.MOVING
                anchor = fix
            }
            return true
        }
        if (a == null) {
            if (acc <= cfg.maxAccuracyM) anchor = fix
            return false
        }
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

            Mode.NO_SIGNAL -> false
        }
    }

    private fun shouldSend(fix: Fix): Boolean {
        // Отправка закончила бы окно поиска, поэтому грубую точку отдаёт endForced.
        if (mode == Mode.NO_SIGNAL) return false
        val last = lastSent ?: return true
        val acc = accuracyOf(fix)
        val lastAcc = accuracyOf(last)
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

            Mode.NO_SIGNAL -> false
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
