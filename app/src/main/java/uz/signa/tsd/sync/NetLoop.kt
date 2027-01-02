package uz.signa.tsd.sync

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import uz.signa.tsd.BuildConfig
import uz.signa.tsd.data.Repository
import uz.signa.tsd.net.ApiClient
import uz.signa.tsd.net.ApiError
import uz.signa.tsd.net.KeystoreKey
import uz.signa.tsd.net.OfflineException
import uz.signa.tsd.net.ServiceFinder
import uz.signa.tsd.scan.ScannerInput
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Состояние связи для подписи внизу экрана: «Всё отправлено / N не отправлено / нет связи». */
data class NetState(val paired: Boolean, val online: Boolean?, val unsent: Int, val needsPairing: Boolean, val lastError: String?)

/**
 * Обмен со службой — только на своём потоке «signa-net», никогда на пути скана (постулат 2: скан → экран ≤ 100 мс без
 * сети). Пока приложение на экране — цикл каждые [TICK_MS] и сразу после скана ([kick], с задержкой [KICK_DELAY_MS],
 * чтобы сканы шли пачками); в фоне — WorkManager (SyncWorker, раз в 15 минут). Цикл: очередь (сборы ШК, сканы,
 * завершения) → sync base и catalog → heartbeat и журнал устройства. Ошибка — пауза по [Backoff].
 */
object NetLoop {
    private const val TAG = "signa-net"
    /** Настройка панели «Внешний адрес»: «адрес:порт», пусто — убрали. */
    private const val EXTERNAL_ADDRESS = "external_address"
    private const val TICK_MS = 5_000L
    private const val KICK_DELAY_MS = 1_500L
    private const val SYNC_EVERY_MS = 30_000L
    private const val HEARTBEAT_EVERY_MS = 60_000L
    /** Поиск службы в сети: после второго обрыва подряд, затем всё реже — выключенный компьютер не должен сажать батарею. */
    private const val FIND_AFTER_FAILURES = 2
    private const val FIND_MIN_MS = 60_000L
    private const val FIND_MAX_MS = 15 * 60_000L

    private lateinit var app: Context
    private lateinit var repo: Repository
    private val exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, TAG) }
    private val main = Handler(Looper.getMainLooper())
    private val lock = ReentrantLock()
    private val listeners = LinkedHashSet<(NetState) -> Unit>()
    private val rejectListeners = LinkedHashSet<() -> Unit>()
    private val taskListeners = LinkedHashSet<() -> Unit>()
    private val backoff = Backoff()

    @Volatile private var client: Pair<ConnInfo, ApiClient>? = null
    @Volatile private var ticking: ScheduledFuture<*>? = null
    @Volatile private var kicked: ScheduledFuture<*>? = null
    @Volatile private var nextTryAt = 0L
    @Volatile private var lastSync = 0L
    @Volatile private var lastHeartbeat = 0L
    @Volatile private var nextFindAt = 0L
    @Volatile private var findPauseMs = FIND_MIN_MS
    @Volatile var state = NetState(false, null, 0, false, null)
        private set

    private val diag = ArrayDeque<DiagEntry>()

    fun init(ctx: Context, repository: Repository) {
        app = ctx.applicationContext
        repo = repository
        state = state.copy(paired = Conn.paired(app))
    }

    /** Клиент API для текущего подключения (null — не подключено). */
    fun api(): ApiClient? {
        val info = Conn.info(app) ?: return null
        client?.let { (i, c) -> if (i == info) return c }
        val key = KeystoreKey.load() ?: return null
        val c = ApiClient(info.hosts, info.fingerprint, info.deviceUuid, key, Conn.seqSource(app))
        client = info to c
        return c
    }

    fun reset() {
        client = null
        lastSync = 0
        lastHeartbeat = 0
        backoff.reset()
        nextTryAt = 0
        publish(NetState(Conn.paired(app), null, 0, false, null))
    }

    fun addListener(l: (NetState) -> Unit) {
        listeners += l
        l(state)
    }

    fun removeListener(l: (NetState) -> Unit) {
        listeners -= l
    }

    /** Служба отклонила события: экран перечитывает факт и показывает причины (Repository.unseenRejections). */
    fun addRejectListener(l: () -> Unit) {
        rejectListeners += l
    }

    /** Со службы пришли изменения (base): открытый экран задания проверяет свою версию и статус. */
    fun addTaskListener(l: () -> Unit) {
        taskListeners += l
    }

    fun removeTaskListener(l: () -> Unit) {
        taskListeners -= l
    }

    fun removeRejectListener(l: () -> Unit) {
        rejectListeners -= l
    }

    /** Приложение на экране: цикл каждые 5 с. */
    fun foreground(on: Boolean) {
        if (on && ticking == null) ticking = exec.scheduleWithFixedDelay({ cycle(force = false) }, 0, TICK_MS, TimeUnit.MILLISECONDS)
        if (!on) {
            ticking?.cancel(false)
            ticking = null
        }
    }

    /** После скана или действия: отправить скоро (несколько сканов подряд уйдут одной пачкой). */
    fun kick(delayMs: Long = KICK_DELAY_MS) {
        if (kicked?.isDone == false) return
        kicked = exec.schedule({ cycle(force = false) }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** Синхронизировать сейчас (после подключения, по кнопке). */
    fun syncNow() {
        lastSync = 0
        exec.execute { cycle(force = true) }
    }

    /** Работа с сетью для экрана (список заданий, take): на сетевом потоке, итог — на главном. */
    fun <T> call(work: (ApiClient) -> T, done: (Result<T>) -> Unit) {
        exec.execute {
            val c = api()
            val r = if (c == null) Result.failure(OfflineException("not paired")) else runCatching { lock.withLock { work(c) } }
            // Отказ по делу (задание занято и т. п.) — не ошибка связи: паузы и «последней ошибки» нет.
            r.exceptionOrNull()?.let { if (it is OfflineException) onError(it) } ?: run { if (c != null) markOnline() }
            main.post { done(r) }
        }
    }

    /** Для WorkManager: один цикл на вызывающем потоке. */
    fun runOnce(): Boolean {
        cycle(force = true)
        return state.online == true
    }

    fun diag(kind: String, data: JSONObject) {
        synchronized(diag) {
            diag.addLast(DiagEntry(System.currentTimeMillis(), kind, data))
            while (diag.size > 100) diag.removeFirst()
        }
    }

    private fun cycle(force: Boolean) {
        if (!::app.isInitialized) return
        val c = api()
        if (c == null) {
            publish(state.copy(paired = Conn.paired(app), unsent = runCatching { repo.pendingCountBlocking() }.getOrDefault(0)))
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now < nextTryAt) {
            // Пауза после ошибки: в сеть не идём, но счётчик «не отправлено» на экране обновляется.
            publish(state.copy(unsent = runCatching { repo.pendingCountBlocking() }.getOrDefault(state.unsent)))
            return
        }
        if (!lock.tryLock()) return
        try {
            val r = OutboxSender(c, repo).flush()
            if (r.rejected.isNotEmpty()) {
                diag("rejected", JSONObject().put("count", r.rejected.size).put("codes", r.rejected.map { it.code }.distinct().joinToString(",")))
                main.post { rejectListeners.toList().forEach { it() } }
            }
            if (now - lastSync >= SYNC_EVERY_MS) {
                val changed = SyncEngine(c, repo).run("base") > 0
                refreshTaken(c)
                if (changed) main.post { taskListeners.toList().forEach { it() } }
                repo.setting(EXTERNAL_ADDRESS)?.let { Conn.setExternal(app, it.trim('"')) }
                SyncEngine(c, repo).run("catalog")
                lastSync = now
            }
            if (now - lastHeartbeat >= HEARTBEAT_EVERY_MS) {
                heartbeat(c)
                lastHeartbeat = now
            }
            Conn.rememberHost(app, c.activeHost)
            backoff.reset()
            nextTryAt = 0
            nextFindAt = 0
            findPauseMs = FIND_MIN_MS
            markOnline()
        } catch (e: Throwable) {
            onError(e)
            if (e is OfflineException && ticking != null) findService()
        } finally {
            lock.unlock()
        }
    }

    /** Взятое задание изменили в 1С или панели: перечитать строки. Отсканированное остаётся (Repository.applyTake). */
    private fun refreshTaken(c: ApiClient) {
        for (t in repo.staleTasks()) {
            try {
                TaskService(c).get(t.uuid, t.version)?.let { full -> repo.onDb { repo.applyTake(full) } }
            } catch (e: ApiError) {
                if (e.retryable || e.needsPairing) throw e
            }
        }
    }

    /** Адреса не отвечают: возможно, роутер дал компьютеру новый. Нашли свою службу — запомнить адрес и сразу продолжить обмен. */
    private fun findService() {
        val now = System.currentTimeMillis()
        if (backoff.failures < FIND_AFTER_FAILURES || now < nextFindAt) return
        val info = Conn.info(app) ?: return
        val port = info.hosts.firstOrNull { it != info.external }.orEmpty().substringAfterLast(':').toIntOrNull() ?: ServiceFinder.DEFAULT_PORT
        val found = ServiceFinder.find(port, info.fingerprint).firstOrNull()
        nextFindAt = System.currentTimeMillis() + findPauseMs
        findPauseMs = minOf(findPauseMs * 2, FIND_MAX_MS)
        if (found == null || found.host in info.hosts) return
        Log.i(TAG, "service found at a new address")
        Conn.rememberHost(app, found.host)
        client = null
        backoff.reset()
        nextTryAt = 0
        diag("service_moved", JSONObject().put("host", found.host))
        exec.execute { cycle(force = true) }
    }

    private fun heartbeat(c: ApiClient) {
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val status = DeviceStatus(repo.pendingCountBlocking(), BuildConfig.VERSION_NAME, ScannerInput.lastSource, battery,
            "${Build.MANUFACTURER} ${Build.MODEL}".trim(), Build.VERSION.RELEASE.orEmpty(), state.lastError)
        DeviceReporter(c).heartbeat(status, System.currentTimeMillis())
        val entries = synchronized(diag) { diag.toList().also { diag.clear() } }
        try {
            DeviceReporter(c).diagnostics(entries)
        } catch (e: Exception) {
            synchronized(diag) { entries.asReversed().forEach { diag.addFirst(it) } }
            throw e
        }
    }

    private fun markOnline() {
        publish(state.copy(paired = true, online = true, needsPairing = false, unsent = runCatching { repo.pendingCountBlocking() }.getOrDefault(state.unsent)))
    }

    private fun onError(e: Throwable) {
        val unsent = runCatching { repo.pendingCountBlocking() }.getOrDefault(state.unsent)
        when (e) {
            is OfflineException -> publish(state.copy(online = false, unsent = unsent))
            is ApiError -> {
                val msg = e.messageKey ?: e.code
                if (!e.retryable) diag("error", JSONObject().put("code", e.code).put("http", e.http))
                publish(state.copy(online = true, unsent = unsent, needsPairing = e.needsPairing, lastError = msg))
            }
            else -> {
                Log.e(TAG, "cycle", e)
                diag("error", JSONObject().put("exception", e.javaClass.simpleName).put("message", e.message.orEmpty().take(300)))
                publish(state.copy(unsent = unsent, lastError = e.javaClass.simpleName + ": " + e.message.orEmpty().take(200)))
            }
        }
        nextTryAt = System.currentTimeMillis() + backoff.fail()
    }

    private fun publish(s: NetState) {
        state = s
        main.post { listeners.toList().forEach { it(s) } }
    }
}
