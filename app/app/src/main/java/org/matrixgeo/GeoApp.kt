package org.matrixgeo

import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.matrix.rustcomponents.sdk.LogLevel
import org.matrix.rustcomponents.sdk.TracingConfiguration
import org.matrix.rustcomponents.sdk.initPlatform
import org.matrix.rustsdk.Android
import org.matrixgeo.data.GeoDb
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.matrix.SessionStore
import org.matrixgeo.observer.ObserverController
import org.matrixgeo.push.PushController
import org.matrixgeo.share.ShareStore

/**
 * Держит на всё время жизни процесса клиент Matrix, базу и обработчики push и точек
 * собеседника: экраны, служба трансляции и приёмник push работают с одними и теми
 * же объектами и одним хранилищем ключей.
 *
 * Пока экран приложения на виду, синхронизация с сервером постоянная; в фоне её
 * заменяют push и разовые синхронизации.
 */
class GeoApp : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var matrix: MatrixSession
        private set
    lateinit var db: GeoDb
        private set
    lateinit var shareStore: ShareStore
        private set
    lateinit var push: PushController
        private set
    lateinit var observer: ObserverController
        private set

    private val _foreground = MutableStateFlow(false)
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        // Сертификаты HTTPS SDK проверяет хранилищем Android, и до первого запроса
        // ему нужен Context. JNI-функцию init система ищет только в библиотеках,
        // загруженных System.loadLibrary, а SDK загружает свою через JNA.
        System.loadLibrary("matrix_sdk_ffi")
        Android.init(this)
        // Журнал SDK в logcat только в отладочной сборке: без него причина сетевой
        // ошибки или застрявшей сверки видна одной строкой исключения.
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            initPlatform(TracingConfiguration(LogLevel.INFO, emptyList(), emptyList(), true, null, null), false)
        }
        db = GeoDb(this)
        shareStore = ShareStore(this)
        matrix = MatrixSession(this, SessionStore(this), scope)
        push = PushController(this)
        observer = ObserverController(this)
        // Подписчики событий запускаются до восстановления сессии, чтобы не
        // пропустить события первой синхронизации.
        observer.start()
        push.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> setForeground(true)
                    Lifecycle.Event.ON_STOP -> setForeground(false)
                    else -> Unit
                }
            },
        )
        scope.launch { matrix.restore() }
    }

    private fun setForeground(on: Boolean) {
        _foreground.value = on
        matrix.holdSync("ui", on)
    }
}
