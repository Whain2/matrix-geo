package org.matrixgeo.location

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.location.Location
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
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
 * вызывающий подключается заново.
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
 * обслуживает запросы, решает [pinTarget].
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
        private val SIG_GOOGLE =
            setOf("38918a453d07199354f8b19af05ec6562ced5788", "bd32424203e0fb25f36b57e5aa356f9bdd1da998")
        private const val SIG_REVANCED = "290c27c2d822646f027a403ed609f78673948e85"

        private class Candidate(val pkg: String, val systemOk: Boolean, val signatures: Set<String>)

        // Порядок как у библиотеки, форк последним: на прошивке с microG в системе
        // выбирается системный.
        private val CANDIDATES = listOf(
            Candidate("com.google.android.gms", systemOk = true, signatures = SIG_GOOGLE + SIG_MICROG),
            Candidate("org.microg.gms", systemOk = false, signatures = setOf(SIG_MICROG)),
            Candidate("app.revanced.android.gms", systemOk = false, signatures = setOf(SIG_REVANCED)),
        )

        val PACKAGES: Set<String> = CANDIDATES.map { it.pkg }.toSet()

        /** Пакет, который обслужит запросы библиотеки microG, или null, если такого нет. */
        fun detectTarget(context: Context): String? {
            val pm = context.packageManager
            return CANDIDATES.firstOrNull { c ->
                pm.resolveService(Intent(LOCATION_ACTION).setPackage(c.pkg), 0) != null && trusted(pm, c)
            }?.pkg
        }

        /**
         * То же, что [detectTarget], и запись найденного пакета в настройки библиотеки.
         * Пишет на диск синхронно, вызывается не из главного потока.
         *
         * Библиотека выбирает пакет один раз и запоминает его в своих настройках.
         * Если первый запуск прошёл без microG, она запомнит само приложение и после
         * установки microG к нему не подключится. Поэтому выбор делается здесь при
         * каждом запуске службы и записывается в её настройки до первого обращения
         * к ней в процессе. Подпись выбранного пакета библиотека проверяет перед
         * каждым подключением сама.
         */
        fun pinTarget(context: Context): String? {
            val found = detectTarget(context)
            val prefs = context.getSharedPreferences("org.microg.gms_connection", Context.MODE_PRIVATE)
            val cached = prefs.getString("target", null)
            if (cached != found) {
                Log.i(TAG, "пакет сервисов для библиотеки: был $cached, стал $found")
                prefs.edit(commit = true) {
                    if (found == null) remove("target") else putString("target", found)
                }
            }
            return found
        }

        private fun trusted(pm: PackageManager, c: Candidate): Boolean = try {
            val info = pm.getPackageInfo(c.pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            val system = ((info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            val signers = info.signingInfo?.apkContentsSigners.orEmpty().map { sha1(it.toByteArray()) }
            (c.systemOk && system) || signers.any { it in c.signatures }
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }

        private fun sha1(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
