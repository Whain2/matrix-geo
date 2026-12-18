package org.matrixgeo.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * Запуск и остановка трансляции из adb без экрана:
 *   am broadcast -n org.matrixgeo/.share.DebugShareReceiver -a org.matrixgeo.debug.START \
 *       --es strategy CONTINUOUS --el minutes 60
 *   am broadcast -n org.matrixgeo/.share.DebugShareReceiver -a org.matrixgeo.debug.STOP
 * С --ez endless true трансляция без срока, minutes задаёт длину отрезка: короткий
 * отрезок нужен, чтобы проверить продление, не дожидаясь суток.
 * Идущую трансляцию START не перезапускает: сначала STOP и пауза в несколько секунд,
 * иначе остановка службы отменит и новый запуск.
 */
class DebugShareReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "org.matrixgeo.debug.START" -> {
                val strategy = Strategy.fromName(intent.getStringExtra("strategy"))
                val minutes = intent.getLongExtra("minutes", 60)
                val endless = intent.getBooleanExtra("endless", false)
                Log.i(TAG, "запуск из adb: $strategy на $minutes мин" + if (endless) " с продлением" else "")
                ShareService.start(context, TimeUnit.MINUTES.toMillis(minutes), strategy, endless)
            }

            "org.matrixgeo.debug.STOP" -> {
                Log.i(TAG, "остановка из adb")
                ShareService.stop(context)
            }
        }
    }

    private companion object {
        // Тег службы: запуск из adb виден в журнале, отобранном по тегу ShareService,
        // рядом со строками самой службы.
        const val TAG = "ShareService"
    }
}
