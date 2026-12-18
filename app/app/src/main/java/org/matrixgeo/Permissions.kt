package org.matrixgeo

import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Выдано ли разрешение. ContextCompat, а не Context: до Android 13 разрешения
 * POST_NOTIFICATIONS нет, и ContextCompat отвечает по тому, включены ли уведомления.
 */
fun Context.hasPermission(permission: String): Boolean =
    ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
