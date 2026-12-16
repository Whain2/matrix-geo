package org.matrixgeo.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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
import java.security.MessageDigest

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
 * телефоне с сервисами Google та же библиотека подключается к ним. На некоторых
 * прошивках официальные сборки microG не ставятся из-за конфликта разрешений с
 * системными компонентами. Сборка ReVanced объявляет разрешения под своим именем
 * пакета и ставится. Библиотека её не принимает, поэтому её проверка подписи
 * заменена своей (org.microg.gms.common.MultiConnectionKeeper). Какой пакет
 * обслуживает запросы, решает [findTarget].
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

        // SHA-1 сертификатов те же, что в MultiConnectionKeeper: выбор здесь и
        // проверка там должны сходиться, иначе выбранный пакет библиотека отвергнет.
        private const val SIG_MICROG = "10321bd893f69af97f7573aafe9de1dc0901f3a1"
        private val SIG_GOOGLE = setOf("38918a453d07199354f8b19af05ec6562ced5788", "bd32424203e0fb25f36b57e5aa356f9bdd1da998")
        private const val SIG_REVANCED = "290c27c2d822646f027a403ed609f78673948e85"

        private class Candidate(val pkg: String, val systemOk: Boolean, val signatures: Set<String>)

        // Порядок как у библиотеки, форк последним: на прошивке с microG в системе
        // выбирается системный.
        private val CANDIDATES = listOf(
            Candidate("com.google.android.gms", systemOk = true, signatures = SIG_GOOGLE + SIG_MICROG),
            Candidate("org.microg.gms", systemOk = false, signatures = setOf(SIG_MICROG)),
            Candidate("app.revanced.android.gms", systemOk = false, signatures = setOf(SIG_REVANCED)),
        )

        /**
         * Пакет, который обслужит запросы библиотеки microG, или null, если такого нет.
         *
         * Библиотека выбирает пакет один раз и запоминает его в своих настройках.
         * Если первый запуск прошёл без microG, она запомнит само приложение и после
         * установки microG к нему не подключится. Поэтому выбор делается здесь при
         * каждом запуске службы и записывается в её настройки до первого обращения
         * к ней в процессе. Подпись выбранного пакета библиотека проверяет перед
         * каждым подключением сама.
         */
        fun findTarget(context: Context): String? {
            val pm = context.packageManager
            val found = CANDIDATES.firstOrNull { c ->
                pm.resolveService(Intent(LOCATION_ACTION).setPackage(c.pkg), 0) != null && trusted(pm, c)
            }?.pkg
            val prefs = context.getSharedPreferences("org.microg.gms_connection", Context.MODE_PRIVATE)
            val cached = prefs.getString("target", null)
            if (cached != found) {
                Log.i(TAG, "пакет сервисов для библиотеки: был $cached, стал $found")
                prefs.edit().apply { if (found == null) remove("target") else putString("target", found) }.commit()
            }
            return found
        }

        private fun trusted(pm: PackageManager, c: Candidate): Boolean = try {
            val info = pm.getPackageInfo(c.pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val system = (info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM != 0
            val signers = info.signingInfo?.apkContentsSigners.orEmpty().map { sha1(it.toByteArray()) }
            (c.systemOk && system) || signers.any { it in c.signatures }
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

        private fun sha1(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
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
