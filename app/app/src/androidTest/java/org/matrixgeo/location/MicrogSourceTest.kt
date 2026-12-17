package org.matrixgeo.location

import android.Manifest
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.matrixgeo.share.LocationRequestSpec

/**
 * Точка через клиентскую библиотеку microG от того пакета сервисов, который стоит
 * на устройстве. На эмуляторе координаты в это время подаёт emulator/play-gpx.py.
 * Тест ставится и запускается без gradle connectedAndroidTest: тот после прогона
 * удаляет приложение вместе с входом в Matrix.
 *
 *   adb shell am instrument -w -e expectTarget app.revanced.android.gms \
 *       org.matrixgeo.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Аргумент expectTarget необязателен, с ним сверяется выбранный пакет.
 */
@RunWith(AndroidJUnit4::class)
class MicrogSourceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun fixComesFromInstalledMicrog(): Unit = runBlocking {
        instrumentation.uiAutomation.grantRuntimePermission(
            context.packageName,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        val target = MicrogLocationSource.findTarget(context)
        assertNotNull("сервисы microG не найдены", target)
        InstrumentationRegistry.getArguments().getString("expectTarget")?.let { assertEquals(it, target) }

        val spec = LocationRequestSpec(intervalMs = 1_000, minIntervalMs = 1_000, highAccuracy = true)
        val fix = try {
            withTimeoutOrNull(FIX_TIMEOUT_MS) { MicrogLocationSource(context, target!!).updates(spec).first() }
        } catch (e: Exception) {
            throw AssertionError("запрос к $target отклонён: $e", e)
        }
        assertNotNull("за ${FIX_TIMEOUT_MS / 1000} с от $target не пришло ни одной точки", fix)
        Log.i(TAG, "точка от $target: провайдер ${fix!!.provider}, точность ${fix.accuracy} м")
    }

    companion object {
        private const val TAG = "MicrogSourceTest"
        private const val FIX_TIMEOUT_MS = 60_000L
    }
}
