package org.matrixgeo.location

import android.Manifest
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresPermission
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Разовое определение местоположения через системный LocationManager. Нужен каркасу
 * для отправки одной точки; постоянная трансляция пойдёт через отдельный источник
 * с выбором между microG и системой.
 */
object OneShotLocation {
    @RequiresPermission(anyOf = [Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION])
    suspend fun current(context: Context, timeoutMs: Long = 30_000): Location? {
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        val provider = pickProvider(lm) ?: return null
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cancel = CancellationSignal()
                cont.invokeOnCancellation { cancel.cancel() }
                LocationManagerCompat.getCurrentLocation(
                    lm,
                    provider,
                    cancel,
                    ContextCompat.getMainExecutor(context),
                ) { location -> cont.resume(location) }
            }
        }
    }

    /**
     * fused в Android 12+ сам сочетает спутники и сеть без сервисов Google.
     */
    private fun pickProvider(lm: LocationManager): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            lm.hasProvider(LocationManager.FUSED_PROVIDER) &&
            lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
        ) {
            return LocationManager.FUSED_PROVIDER
        }
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .firstOrNull { lm.isProviderEnabled(it) }
    }
}
