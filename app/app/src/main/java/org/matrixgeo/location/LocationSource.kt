package org.matrixgeo.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.location.LocationListenerCompat
import androidx.core.location.LocationManagerCompat
import androidx.core.location.LocationRequestCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import org.matrixgeo.share.LocationRequestSpec

/**
 * Поток определений местоположения. Сбор потока включает обновления, отмена сбора
 * выключает их. Ошибка подключения к источнику закрывает поток исключением, и
 * вызывающий переходит на запасной источник.
 *
 * Разрешение на геолокацию проверяет вызывающий до сбора потока.
 */
interface LocationSource {
    val name: String

    fun updates(spec: LocationRequestSpec): Flow<Location>
}

/**
 * Fused-провайдер microG через его клиентскую библиотеку. На прошивке с microG
 * запросы обслуживает microG (спутники плюс собственная сетевая геолокация), на
 * телефоне с сервисами Google та же библиотека подключается к ним.
 */
class MicrogLocationSource(private val context: Context, private val target: String) : LocationSource {
    override val name = "microG ($target)"

    @SuppressLint("MissingPermission")
    override fun updates(spec: LocationRequestSpec): Flow<Location> = callbackFlow {
        val client = LocationServices.getFusedLocationProviderClient(context)
        val priority = when {
            spec.passive -> Priority.PRIORITY_PASSIVE
            spec.highAccuracy -> Priority.PRIORITY_HIGH_ACCURACY
            else -> Priority.PRIORITY_BALANCED_POWER_ACCURACY
        }
        val request = LocationRequest.Builder(priority, spec.intervalMs)
            .setMinUpdateIntervalMillis(spec.minIntervalMs)
            .build()
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                result.locations.forEach { trySend(it) }
            }
        }
        client.requestLocationUpdates(request, ContextCompat.getMainExecutor(context), callback)
            .addOnFailureListener { e -> close(e) }
        awaitClose { client.removeLocationUpdates(callback) }
    }

    companion object {
        private const val TAG = "MicrogLocation"
        private const val LOCATION_ACTION = "com.google.android.location.internal.GoogleLocationManagerService.START"

        // Порядок тот же, что у MultiConnectionKeeper в клиентской библиотеке.
        private val CANDIDATES = listOf("com.google.android.gms", "org.microg.gms")

        /**
         * Пакет, который обслужит запросы библиотеки microG, или null, если такого нет.
         *
         * Библиотека запоминает выбранный пакет в своих настройках навсегда. Если
         * приложение один раз запустилось без microG, она так и будет подключаться к
         * самому приложению и после установки microG. Поэтому запомненный выбор
         * сбрасывается, когда он расходится с найденным пакетом; это должно
         * случиться до первого обращения к библиотеке в процессе.
         */
        fun findTarget(context: Context): String? {
            val pm = context.packageManager
            val found = CANDIDATES.firstOrNull { pkg ->
                pm.resolveService(Intent(LOCATION_ACTION).setPackage(pkg), 0) != null
            }
            val prefs = context.getSharedPreferences("org.microg.gms_connection", Context.MODE_PRIVATE)
            val cached = prefs.getString("target", null)
            if (cached != null && cached != found) {
                Log.i(TAG, "сброшен запомненный библиотекой пакет $cached, найден $found")
                prefs.edit().remove("target").commit()
            }
            return found
        }
    }
}

/**
 * Системный LocationManager. Запасной вариант для телефона без microG и без
 * сервисов Google; системный провайдер fused работает без них.
 */
class PlatformLocationSource(private val context: Context) : LocationSource {
    private val lm = context.getSystemService(LocationManager::class.java)

    override val name: String get() = "LocationManager (${provider(highAccuracy = true) ?: "нет"})"

    @SuppressLint("MissingPermission")
    override fun updates(spec: LocationRequestSpec): Flow<Location> = callbackFlow {
        val provider = if (spec.passive) {
            LocationManager.PASSIVE_PROVIDER
        } else {
            provider(spec.highAccuracy) ?: throw IllegalStateException("на телефоне выключена геолокация")
        }
        val quality = when {
            spec.passive -> LocationRequestCompat.QUALITY_LOW_POWER
            spec.highAccuracy -> LocationRequestCompat.QUALITY_HIGH_ACCURACY
            else -> LocationRequestCompat.QUALITY_BALANCED_POWER_ACCURACY
        }
        val request = LocationRequestCompat.Builder(spec.intervalMs)
            .setQuality(quality)
            .setMinUpdateIntervalMillis(spec.minIntervalMs)
            .build()
        val listener = LocationListenerCompat { trySend(it) }
        LocationManagerCompat.requestLocationUpdates(
            lm,
            provider,
            request,
            ContextCompat.getMainExecutor(context),
            listener,
        )
        awaitClose { LocationManagerCompat.removeUpdates(lm, listener) }
    }

    private fun provider(highAccuracy: Boolean): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            lm.hasProvider(LocationManager.FUSED_PROVIDER) &&
            lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        ) {
            return LocationManager.FUSED_PROVIDER
        }
        val order = if (highAccuracy) {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        } else {
            listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
        }
        return order.firstOrNull { lm.isProviderEnabled(it) }
    }
}
