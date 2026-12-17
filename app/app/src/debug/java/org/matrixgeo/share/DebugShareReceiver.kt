package org.matrixgeo.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Запуск и остановка трансляции из adb без экрана:
 *   am broadcast -n org.matrixgeo/.share.DebugShareReceiver -a org.matrixgeo.debug.START \
 *       --es strategy CONTINUOUS --el minutes 60
 *   am broadcast -n org.matrixgeo/.share.DebugShareReceiver -a org.matrixgeo.debug.STOP
 * Идущую трансляцию START не перезапускает: сначала STOP и пауза в несколько секунд,
 * иначе остановка службы отменит и новый запуск.
 */
class DebugShareReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "org.matrixgeo.debug.START" -> {
                val strategy = runCatching { Strategy.valueOf(intent.getStringExtra("strategy") ?: "") }
                    .getOrDefault(Strategy.ADAPTIVE)
                val minutes = intent.getLongExtra("minutes", 60)
                Log.i("ShareService", "запуск из adb: $strategy на $minutes мин")
                ShareService.start(context, minutes * 60_000, strategy)
            }

            "org.matrixgeo.debug.STOP" -> {
                Log.i("ShareService", "остановка из adb")
                ShareService.stop(context)
            }
        }
    }
}
