package org.matrixgeo.observer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.matrixgeo.GeoApp

/**
 * Будильник наблюдателя: точек собеседника давно не было. Процесс к этому моменту
 * мог быть убит, поэтому проверка ждёт восстановления сессии внутри goAsync.
 */
class SilenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as GeoApp
        val done = goAsync()
        app.scope.launch {
            try {
                // Срок приёмника после goAsync зависит от очереди рассылки, на
                // него рассчитаны ожидания внутри проверки. Повторную проверку
                // checkSilence взводит первой, поэтому обрыв по сроку не теряет сторожа.
                withTimeoutOrNull(TIMEOUT_MS) { app.observer.checkSilence() }
            } finally {
                done.finish()
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 25_000L
    }
}
