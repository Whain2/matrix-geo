package org.matrixgeo.share

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.location.Location
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.matrixgeo.Fmt
import org.matrixgeo.GeoApp
import org.matrixgeo.R
import org.matrixgeo.location.MicrogLocationSource
import org.matrixgeo.matrix.Beacon
import org.matrixgeo.matrix.Fix
import org.matrixgeo.matrix.GeoPoint
import org.matrixgeo.matrix.MatrixSession
import org.matrixgeo.ui.MainActivity

data class ShareStatus(
    val active: Boolean = false,
    val starting: Boolean = false,
    val mode: Mode? = null,
    val strategy: Strategy = Strategy.ADAPTIVE,
    val source: String? = null,
    val lastFix: Fix? = null,
    val lastSentAt: Long? = null,
    val sentPoints: Int = 0,
    val queued: Int = 0,
    val lastError: String? = null,
    val expiresAt: Long? = null,
    val lastCommandAt: Long? = null,
)

/**
 * Трансляция геолокации: foreground service с типом location. Держит запросы к
 * источнику геолокации, решает по MotionPolicy, какие точки отправлять, и
 * отправляет их через очередь в базе.
 *
 * Флаг трансляции и её beacon_info лежат в ShareStore, поэтому служба продолжает
 * работу после убийства процесса (START_STICKY) и после перезагрузки (BootReceiver).
 * Без исключения из оптимизации батареи Android 12+ может не дать службе снова
 * стать foreground из фона, тогда остаётся уведомление с просьбой открыть приложение.
 *
 * Синхронизация с сервером Matrix постоянная, только пока нет push: с push служба
 * синхронизируется разово по уведомлению (команды наблюдателя) и перед отправкой,
 * если с прошлой синхронизации прошло больше SYNC_REFRESH_MS. Свежая синхронизация
 * перед отправкой нужна, чтобы SDK знал о новых устройствах наблюдателя и выдал
 * ключ и им.
 *
 * Корутины службы выполняются по одной (limitedParallelism(1)), и состояние службы
 * меняется только в них. Обратные вызовы системы (команды, датчик движения)
 * передают работу туда через scope.launch, поэтому полям не нужны блокировки.
 * Обращения к базе короткие и идут прямо в этих корутинах.
 */
class ShareService : Service() {
    private lateinit var app: GeoApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    // Начало, продолжение и конец трансляции ждут сеть посреди работы, и корутины
    // по одной не мешают другой команде вклиниться в эту паузу. Mutex
    // упорядочивает их целиком.
    private val control = Mutex()
    private var runJob: Job? = null
    private val trigger = Channel<Unit>(Channel.CONFLATED)
    private val spec = MutableStateFlow<LocationRequestSpec?>(null)

    // Счётчик изменений пакетов microG: каждое изменение перезапускает запрос точек.
    private val microgChanges = MutableStateFlow(0)
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pkg = intent.data?.schemeSpecificPart ?: return
            if (pkg !in MicrogLocationSource.PACKAGES) return
            Log.i(TAG, "пакет $pkg: ${intent.action}")
            microgChanges.update { it + 1 }
        }
    }
    private var policy = MotionPolicy()
    private var burstJob: Job? = null
    private lateinit var wakeLock: PowerManager.WakeLock

    // Отдельный от отправки: wake lock без счёта ссылок, и отправка, закончив, сняла
    // бы его посреди окна точного запроса.
    private lateinit var burstLock: PowerManager.WakeLock

    // Номер последнего окна точного запроса. Отменённое окно доходит до finally
    // позже, чем следующее возьмёт wake lock, и отпускать его вправе только
    // последнее окно.
    private var burstSeq = 0

    private var lastQueuedAt = 0L
    private var activeRec: ShareRecord? = null

    // С какого времени от microG нет точек; null, пока точки идут.
    private var silentSince: Long? = null

    private val motionSensor by lazy {
        getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    }

    private var motionArmed = false
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNotified: NotificationKey? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        app = application as GeoApp
        createChannel(this)
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "matrixgeo:share")
            .apply { setReferenceCounted(false) }
        burstLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "matrixgeo:burst")
            .apply { setReferenceCounted(false) }
        scope.launch {
            status.collect { s -> updateNotification(s) }
        }
        val packages = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, packageReceiver, packages, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START -> {
                val duration = intent.getLongExtra(EXTRA_DURATION, DEFAULT_DURATION_MS)
                val strategy = Strategy.fromName(intent.getStringExtra(EXTRA_STRATEGY))
                scope.launch { begin(duration, strategy) }
            }

            ACTION_STOP -> scope.launch { end(sendStop = true) }

            ACTION_HEARTBEAT -> scope.launch { heartbeat() }

            // ACTION_RESUME, а также null при перезапуске после убийства процесса
            // (START_STICKY).
            else -> scope.launch { resume() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        netCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        netCallback = null
        app.matrix.holdSync(SYNC_HOLDER, false)
        if (wakeLock.isHeld) wakeLock.release()
        if (burstLock.isHeld) burstLock.release()
        unregisterReceiver(packageReceiver)
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun begin(durationMs: Long, strategy: Strategy) = control.withLock {
        if (runJob?.isActive == true) return@withLock
        _status.value = ShareStatus(starting = true, strategy = strategy)
        val problem = when {
            app.matrix.awaitStarted() !is MatrixSession.State.Ready -> "Нет входа в Matrix"
            MicrogLocationSource.pinTarget(this) == null -> NO_MICROG
            else -> null
        }
        if (problem != null) {
            Log.w(TAG, "трансляция не началась: $problem")
            _status.value = ShareStatus(lastError = problem)
            shutdown()
            return@withLock
        }
        try {
            val (roomId, info) = app.matrix.startShare(durationMs)
            val beaconId = checkNotNull(info.eventId) { "сервер не вернул id beacon_info" }
            val rec = ShareRecord(roomId, beaconId, info.startTs, info.timeoutMs, strategy)
            app.shareStore.save(rec)
            app.db.dropOutboxExcept(rec.roomId, rec.beaconId)
            run(rec)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "трансляция не началась", e)
            _status.value = ShareStatus(lastError = "Трансляция не началась")
            shutdown()
        }
    }

    private suspend fun resume() = control.withLock {
        if (runJob?.isActive == true) return@withLock
        val rec = app.shareStore.load()
        if (rec == null) {
            shutdown()
            return@withLock
        }
        if (app.matrix.awaitStarted() !is MatrixSession.State.Ready) {
            Log.w(TAG, "сессии нет, трансляция снята")
            app.shareStore.clear()
            shutdown()
            return@withLock
        }
        if (System.currentTimeMillis() >= rec.expiresAt) {
            finish(rec, sendStop = true)
            return@withLock
        }
        Log.i(TAG, "трансляция продолжена после перезапуска")
        run(rec)
    }

    private suspend fun end(sendStop: Boolean) = control.withLock {
        runJob?.cancelAndJoin()
        runJob = null
        val rec = app.shareStore.load()
        if (rec == null) {
            shutdown()
            return@withLock
        }
        finish(rec, sendStop)
    }

    private suspend fun finish(rec: ShareRecord, sendStop: Boolean) {
        // Последняя попытка отправить хвост очереди; что не ушло, пропадает вместе
        // с трансляцией.
        withTimeoutOrNull(FINAL_FLUSH_MS) { drain() }
        if (sendStop) {
            try {
                app.matrix.stopShare(rec.roomId, rec.startTs, rec.timeoutMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Без сети наблюдатель увидит конец трансляции по истечении timeout
                // из beacon_info.
                Log.w(TAG, "beacon_info с live=false не отправлен", e)
            }
        }
        app.shareStore.clear()
        app.db.clearOutbox()
        _status.value = ShareStatus()
        shutdown()
    }

    private fun shutdown() {
        getSystemService(AlarmManager::class.java).cancel(heartbeatIntent())
        motionSensor?.let { getSystemService(SensorManager::class.java).cancelTriggerSensor(motionListener, it) }
        motionArmed = false
        app.matrix.holdSync(SYNC_HOLDER, false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun run(rec: ShareRecord) {
        activeRec = rec
        silentSince = null
        policy = MotionPolicy(rec.strategy)
        spec.value = policy.request()
        _status.value = ShareStatus(
            active = true,
            mode = policy.mode,
            strategy = rec.strategy,
            expiresAt = rec.expiresAt,
            queued = app.db.outboxCount(),
        )
        watchNetwork()
        runJob = scope.launch {
            launch { locationLoop(rec) }
            launch { outboxLoop() }
            launch { commandLoop() }
            scheduleHeartbeat()
            launch {
                app.push.registered.collect { registered -> app.matrix.holdSync(SYNC_HOLDER, !registered) }
            }
            launch {
                delay(rec.expiresAt - System.currentTimeMillis())
                requestEnd()
            }
            trigger.trySend(Unit)
        }
    }

    // end() отменяет runJob и ждёт его завершения, поэтому изнутри runJob он
    // запускается отдельной корутиной: прямой вызов отменил бы сам себя на join
    // и не дошёл бы до finish().
    private fun requestEnd() {
        scope.launch { end(sendStop = true) }
    }

    /**
     * Источник только microG: его требует задание, а тихий переход на системный
     * LocationManager скрыл бы, что microG нет или он не работает. При отказе
     * пакет ищется заново (его могли удалить или поставить другой) и запрос
     * повторяется; на экране видно, с какого времени точек нет. Выключение,
     * удаление, установка и обновление пакетов microG перезапускают запрос
     * сразу, не дожидаясь сторожа.
     */
    private suspend fun locationLoop(rec: ShareRecord) {
        combine(spec.filterNotNull(), microgChanges) { s, _ -> s }.collectLatest { s ->
            while (!collectFromMicrog(rec, s)) delay(SOURCE_RETRY_MS)
        }
    }

    /** false, если microG нет или он отказал: причина уже записана в статус. */
    private suspend fun collectFromMicrog(rec: ShareRecord, s: LocationRequestSpec): Boolean {
        val target = MicrogLocationSource.pinTarget(this)
        if (target == null) {
            Log.w(TAG, "$NO_MICROG: нужен системный microG, org.microg.gms или app.revanced.android.gms")
            markSilent()
            _status.update { it.copy(source = null, lastError = NO_MICROG) }
            return false
        }
        val src = MicrogLocationSource(this, target)
        _status.update { it.copy(source = src.name) }
        try {
            collectWithWatchdog(src, s) { loc, first ->
                if (first) {
                    val after = silentSince?.let { ", молчал с ${Fmt.time(it)}" }.orEmpty()
                    Log.i(TAG, "${src.name} прислал точку$after")
                }
                if (silentSince != null) {
                    silentSince = null
                    _status.update { it.copy(lastError = null) }
                }
                onLocation(rec, loc)
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "microG отказал", e)
            val since = markSilent()
            _status.update { it.copy(lastError = "Нет точек от microG с ${Fmt.clock(since)}") }
            return false
        }
    }

    /** Начало молчания источника: первое после последней точки время отказа. */
    private fun markSilent(): Long {
        val since = silentSince ?: System.currentTimeMillis()
        silentSince = since
        return since
    }

    /**
     * Сбор точек со сторожем молчания. Библиотека microG при потере сервиса
     * может не сообщить об ошибке и просто перестать присылать точки, поэтому
     * на непассивном запросе молчание дольше [SILENCE_TIMEOUT_MS] считается
     * отказом. На пассивном запросе точек может не быть часами, там сторожа нет.
     */
    private suspend fun collectWithWatchdog(
        src: MicrogLocationSource,
        spec: LocationRequestSpec,
        onFix: (Location, first: Boolean) -> Unit,
    ) = coroutineScope {
        var lastFixAt = SystemClock.elapsedRealtime()
        val watchdog = if (spec.passive) {
            null
        } else {
            launch {
                while (true) {
                    val left = SILENCE_TIMEOUT_MS - (SystemClock.elapsedRealtime() - lastFixAt)
                    if (left <= 0) error("нет ни одной точки за ${SILENCE_TIMEOUT_MS / 1000} с")
                    delay(left)
                }
            }
        }
        var first = true
        src.updates(spec).collect {
            lastFixAt = SystemClock.elapsedRealtime()
            onFix(it, first)
            first = false
        }
        watchdog?.cancel()
    }

    private fun onLocation(rec: ShareRecord, loc: Location) {
        val now = System.currentTimeMillis()
        val fix = Fix(
            GeoPoint(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy.toDouble() else null),
            if (loc.time > 0) loc.time else now,
            batteryLevel(),
        )
        if (now >= rec.expiresAt) {
            requestEnd()
            return
        }
        val decision = policy.onFix(fix)
        if (decision.modeChanged || (decision.send && burstJob?.isActive == true)) {
            burstJob?.cancel()
            spec.value = policy.request()
            updateMotionTrigger()
        }
        _status.update { it.copy(lastFix = fix, mode = policy.mode) }
        if (decision.send) enqueue(rec, decision.sendFix ?: fix)
    }

    // Система держит уровень заряда готовым: чтение не будит ни датчики, ни радио.
    private fun batteryLevel(): Int? =
        getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            .takeIf { it in 0..100 }

    private fun enqueue(rec: ShareRecord, fix: Fix) {
        lastQueuedAt = System.currentTimeMillis()
        app.db.enqueue(rec.roomId, rec.beaconId, fix)
        _status.update { it.copy(queued = app.db.outboxCount()) }
        trigger.trySend(Unit)
    }

    /** Команда "точку сейчас": одна точка с высокой точностью вне очереди политики. */
    private fun locateNow() {
        _status.update { it.copy(lastCommandAt = System.currentTimeMillis()) }
        burst(BURST_TIMEOUT_MS, force = true)
    }

    /**
     * Короткий запрос с высокой точностью. С force первая точка уходит без проверок,
     * без него решает политика: так проверяется, не начал ли телефон двигаться.
     * Запрос заканчивается на первой отправленной точке (onLocation) или по концу
     * окна. Окно держится под wake lock: без него задержка на спящем процессоре
     * растягивается, и GPS остаётся включённым дольше окна.
     */
    private fun burst(windowMs: Long, force: Boolean) {
        if (force) policy.forceNext()
        val seq = ++burstSeq
        burstLock.acquire(windowMs + 5_000)
        spec.value = BURST
        burstJob?.cancel()
        burstJob = scope.launch {
            try {
                delay(windowMs)
                val left = policy.endForced()
                val rec = activeRec
                if (left != null && rec != null) enqueue(rec, left)
                spec.value = policy.request()
                updateMotionTrigger()
            } finally {
                if (burstSeq == seq && burstLock.isHeld) burstLock.release()
            }
        }
    }

    /**
     * Проверка по будильнику. Контрольная точка на стоянке уходит из onLocation, но
     * только если источник вообще присылает точки: без сетевой геолокации экономный
     * запрос обслуживает GPS, а в помещении он может молчать часами. Будильник
     * срабатывает и в Doze и, если давно ничего не уходило, включает короткий
     * точный запрос. Здесь же проверяется конец трансляции: задержка в корутине на
     * спящем процессоре не идёт.
     */
    private suspend fun heartbeat() {
        // Будильник, поставленный до конца трансляции, приходит уже после него, а
        // onStartCommand успел вывести службу на передний план.
        val rec = app.shareStore.load()
        if (rec == null) {
            shutdown()
            return
        }
        if (runJob?.isActive != true) {
            // Процесс перезапущен будильником, а служба ещё не продолжила трансляцию.
            resume()
            return
        }
        val now = System.currentTimeMillis()
        if (now >= rec.expiresAt) {
            end(sendStop = true)
            return
        }
        scheduleHeartbeat()
        // Отсчёт от постановки точки в очередь, а не от удачной отправки: без сети
        // точки копятся с правильным временем, и лишний GPS им не нужен. Запас на
        // окно запроса нужен, иначе будильник, пришедший чуть раньше пяти минут от
        // прошлой контрольной точки, пропустил бы её и интервал вырос бы до десяти.
        if (now - lastQueuedAt >= HEARTBEAT_MS - HEARTBEAT_BURST_MS && burstJob?.isActive != true) {
            Log.i(TAG, "давно не было точки, короткий точный запрос")
            burst(HEARTBEAT_BURST_MS, force = true)
        }
    }

    private val motionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            scope.launch { onMotion() }
        }
    }

    private fun onMotion() {
        motionArmed = false
        if (runJob?.isActive != true || policy.mode != Mode.STATIONARY) return
        Log.i(TAG, "датчик значительного движения, проверка точным запросом")
        burst(MOTION_PROBE_MS, force = false)
    }

    /**
     * Датчик значительного движения взводится только на стоянке. Он срабатывает один
     * раз, после срабатывания его взводит снова конец проверочного запроса или
     * следующий переход в стоянку. Если датчика нет, начало движения заметит
     * контрольная точка по будильнику, то есть с задержкой до 5 минут.
     */
    private fun updateMotionTrigger() {
        val sensor = motionSensor ?: return
        val sm = getSystemService(SensorManager::class.java)
        val want = runJob?.isActive == true && policy.mode == Mode.STATIONARY
        if (want && !motionArmed) {
            motionArmed = sm.requestTriggerSensor(motionListener, sensor)
        } else if (!want && motionArmed) {
            sm.cancelTriggerSensor(motionListener, sensor)
            motionArmed = false
        }
    }

    private fun heartbeatIntent(): PendingIntent = PendingIntent.getForegroundService(
        this,
        2,
        Intent(this, ShareService::class.java).setAction(ACTION_HEARTBEAT),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun scheduleHeartbeat() {
        // Неточный будильник: точное время здесь не нужно, а точные требуют
        // отдельного разрешения начиная с Android 12.
        getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + HEARTBEAT_MS,
            heartbeatIntent(),
        )
    }

    // MatrixSession подписан только на комнату собеседников, поэтому комната
    // события здесь не проверяется.
    private suspend fun commandLoop() {
        val peer = app.matrix.profile?.peerUserId ?: return
        app.matrix.events.collect { e ->
            if (e.type != Beacon.COMMAND_TYPE || e.sender != peer) return@collect
            // Старые команды из истории комнаты при первой синхронизации не выполняются.
            if (System.currentTimeMillis() - e.serverTs > COMMAND_MAX_AGE_MS) return@collect
            val cmd = Beacon.parseCommand(e.contentJson) ?: return@collect
            Log.i(TAG, "команда ${cmd.action} от $peer")
            when (cmd.action) {
                Beacon.CMD_LOCATE_NOW -> locateNow()
                Beacon.CMD_SEND_TRACK -> scope.launch { resendTrack(cmd.since ?: 0) }
            }
        }
    }

    private suspend fun resendTrack(since: Long) {
        val rec = app.shareStore.load() ?: return
        val fixes = app.db.sentSince(rec.beaconId, since, RESEND_MAX_POINTS)
        if (fixes.isEmpty()) return
        try {
            app.matrix.sendTrack(rec.roomId, rec.beaconId, fixes)
            Log.i(TAG, "повторено точек: ${fixes.size}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "трек не повторён", e)
        }
    }

    private suspend fun outboxLoop() {
        var backoff = 0L
        while (currentCoroutineContext().isActive) {
            if (backoff > 0) {
                withTimeoutOrNull(backoff) { trigger.receive() }
            } else {
                trigger.receive()
            }
            if (!networkAvailable()) {
                backoff = 0
                continue
            }
            backoff = when {
                drain() -> 0
                backoff == 0L -> MIN_BACKOFF_MS
                else -> (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }
        }
    }

    /** true, если очередь опустела; false при ошибке отправки. */
    private suspend fun drain(): Boolean {
        wakeLock.acquire(WAKELOCK_MS)
        try {
            val sync = app.matrix.sync.value
            if (!sync.continuous && System.currentTimeMillis() - (sync.lastOkAt ?: 0) > SYNC_REFRESH_MS) {
                app.matrix.syncOnce()
            }
            while (true) {
                val rows = app.db.peekOutbox(Beacon.TRACK_MAX_POINTS + 1)
                if (rows.isEmpty()) return true
                val first = rows.first()
                val group = rows.takeWhile { it.roomId == first.roomId && it.beaconId == first.beaconId }
                val ids = group.map { it.id }
                try {
                    app.matrix.sendFixes(first.roomId, first.beaconId, group.map { it.fix })
                    app.db.recordSent(first.beaconId, group.map { it.fix })
                    app.db.removeFromOutbox(ids)
                    _status.update {
                        it.copy(
                            lastSentAt = System.currentTimeMillis(),
                            sentPoints = it.sentPoints + group.size,
                            queued = app.db.outboxCount(),
                            lastError = null,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "отправка ${group.size} точек не удалась", e)
                    app.db.markAttempt(ids)
                    _status.update { it.copy(lastError = "Точки не отправлены", queued = app.db.outboxCount()) }
                    return false
                }
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun networkAvailable(): Boolean =
        getSystemService(ConnectivityManager::class.java).activeNetwork != null

    private fun watchNetwork() {
        if (netCallback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trigger.trySend(Unit)
            }
        }
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb)
        netCallback = cb
    }

    private fun goForeground(): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(this, status.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
        )
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException при запуске из фона без
        // исключения из оптимизации батареи, SecurityException без разрешения
        // на геолокацию.
        Log.e(TAG, "служба не стала foreground", e)
        notifyProblem(this, "Трансляция остановлена системой: ${e.javaClass.simpleName}. Откройте приложение.")
        false
    }

    // Поля статуса, которые видны в уведомлении. lastFix меняется на каждой точке,
    // а в тексте его нет: перерисовка на каждую точку была бы лишней.
    private data class NotificationKey(
        val active: Boolean,
        val starting: Boolean,
        val mode: Mode?,
        val queued: Int,
        val lastSentAt: Long?,
        val lastError: String?,
    )

    private fun updateNotification(s: ShareStatus) {
        val key = NotificationKey(s.active, s.starting, s.mode, s.queued, s.lastSentAt, s.lastError)
        if (key == lastNotified) return
        lastNotified = key
        if (!s.active && !s.starting) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(this, s))
    }

    companion object {
        private const val TAG = "ShareService"
        private const val CHANNEL = "share"
        private const val PROBLEM_CHANNEL = "share_problem"
        private const val NOTIFICATION_ID = 1
        private const val PROBLEM_NOTIFICATION_ID = 2
        private const val ACTION_START = "org.matrixgeo.share.START"
        private const val ACTION_STOP = "org.matrixgeo.share.STOP"
        private const val ACTION_RESUME = "org.matrixgeo.share.RESUME"
        private const val ACTION_HEARTBEAT = "org.matrixgeo.share.HEARTBEAT"
        private const val EXTRA_DURATION = "duration"
        private const val EXTRA_STRATEGY = "strategy"
        private const val SYNC_HOLDER = "share"
        const val DEFAULT_DURATION_MS = 60 * 60_000L
        private const val SYNC_REFRESH_MS = 10 * 60_000L
        private const val MIN_BACKOFF_MS = 2_000L
        private const val MAX_BACKOFF_MS = 5 * 60_000L
        private const val SOURCE_RETRY_MS = 30_000L
        private const val NO_MICROG = "microG не найден"
        private const val SILENCE_TIMEOUT_MS = 120_000L
        private const val BURST_TIMEOUT_MS = 60_000L
        private const val HEARTBEAT_MS = 5 * 60_000L
        private const val HEARTBEAT_BURST_MS = 30_000L
        private const val MOTION_PROBE_MS = 60_000L

        private const val RESEND_MAX_POINTS = 10 * Beacon.TRACK_MAX_POINTS
        private const val FINAL_FLUSH_MS = 15_000L
        private const val WAKELOCK_MS = 60_000L
        private const val COMMAND_MAX_AGE_MS = 5 * 60_000L
        private val BURST = LocationRequestSpec(intervalMs = 1_000, minIntervalMs = 0, highAccuracy = true)

        private val _status = MutableStateFlow(ShareStatus())
        val status: StateFlow<ShareStatus> = _status.asStateFlow()

        fun start(context: Context, durationMs: Long, strategy: Strategy) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ShareService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_DURATION, durationMs)
                    .putExtra(EXTRA_STRATEGY, strategy.name),
            )
        }

        fun stop(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ShareService::class.java).setAction(ACTION_STOP),
            )
        }

        fun resume(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ShareService::class.java).setAction(ACTION_RESUME),
            )
        }

        fun createChannel(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Трансляция геолокации", NotificationManager.IMPORTANCE_LOW),
            )
            nm.createNotificationChannel(
                NotificationChannel(PROBLEM_CHANNEL, "Сбои трансляции", NotificationManager.IMPORTANCE_HIGH),
            )
        }

        private fun buildNotification(context: Context, s: ShareStatus): Notification {
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val stop = PendingIntent.getService(
                context,
                1,
                Intent(context, ShareService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val mode = when (s.mode) {
                Mode.MOVING -> "движение"
                Mode.STATIONARY -> "стоянка"
                null -> "запуск"
            }
            val sent = s.lastSentAt?.let { "отправлено ${Fmt.time(it)}" } ?: "точек ещё нет"
            val text = buildString {
                append("Режим: $mode, $sent")
                if (s.queued > 0) append(", в очереди ${s.queued}")
                s.lastError?.let { append("\n$it") }
            }
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_share)
                .setContentTitle("Идёт трансляция геолокации")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(0, "Остановить", stop)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build()
        }

        private fun notifyProblem(context: Context, text: String) {
            createChannel(context)
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(context, PROBLEM_CHANNEL)
                .setSmallIcon(R.drawable.ic_share)
                .setContentTitle("Трансляция геолокации")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(PROBLEM_NOTIFICATION_ID, n)
        }
    }
}
