package org.matrixgeo

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.SessionStore

/**
 * Держит клиент Matrix на всё время жизни процесса: экраны и будущая фоновая служба
 * работают с одним и тем же клиентом и одним хранилищем ключей.
 */
class GeoApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var matrix: MatrixSession
        private set

    override fun onCreate() {
        super.onCreate()
        matrix = MatrixSession(this, SessionStore(this), scope)
        scope.launch { matrix.restore() }
    }
}
