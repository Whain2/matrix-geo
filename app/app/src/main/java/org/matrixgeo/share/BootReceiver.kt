package org.matrixgeo.share

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Продолжает трансляцию после перезагрузки и после обновления приложения. Запуск
 * foreground service из BOOT_COMPLETED и MY_PACKAGE_REPLACED система разрешает и в
 * Android 12+; для доступа к геолокации из такой службы нужно разрешение
 * "разрешить всегда".
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in RESUME_ACTIONS) return
        if (ShareStore(context).load() == null) return
        Log.i(TAG, "продолжение трансляции после ${intent.action}")
        try {
            ShareService.resume(context)
        } catch (e: Exception) {
            Log.e(TAG, "служба не запустилась", e)
        }
    }

    private companion object {
        const val TAG = "BootReceiver"
        val RESUME_ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
