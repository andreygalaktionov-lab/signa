package uz.signa.tsd.data

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.WorkerThread
import uz.signa.tsd.domain.Catalog
import uz.signa.tsd.domain.CatalogItem
import uz.signa.tsd.domain.CollectEntry
import uz.signa.tsd.domain.EventDraft
import uz.signa.tsd.domain.EventKind
import uz.signa.tsd.domain.Ids
import uz.signa.tsd.domain.InvLine
import uz.signa.tsd.domain.SeqAllocator
import uz.signa.tsd.domain.Undoable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Итог записи пачки событий: номера seq и длительность транзакции (нс). */
data class Persisted(val seqs: List<Long>, val nanos: Long)

data class InventoryData(
    val task: TaskEntity,
    val lines: List<InvLine>,
    val catalog: Catalog,
    val marks: List<String>,
    val undo: List<Undoable>,
    val unknown: List<String>,
)

data class CollectData(val task: TaskEntity, val catalog: Catalog, val entries: List<CollectEntry>)

/**
 * Доступ к базе. Все обращения — на одном потоке [executor] «signa-db» (единственный писатель: seq без гонок, порядок
 * сканов сохраняется). Экран получает результат на главном потоке через [run].
 */
class Repository(private val db: SignaDb) {
    private val dao = db.dao()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "signa-db") }
    private val main = Handler(Looper.getMainLooper())
    private var seq: SeqAllocator? = null
    @Volatile private var catalogCache: Catalog? = null

    /** Работа на потоке базы, итог — на главном потоке. */
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        executor.execute {
            val r = runCatching(work)
            r.exceptionOrNull()?.let { Log.e(TAG, "db", it) }
            main.post { done(r) }
        }
    }

    @WorkerThread
    fun ensureSeeded() {
        if (dao.meta(META_SEEDED) != null) return
        db.runInTransaction {
            dao.insertUsers(DemoSeed.users())
            dao.insertItems(DemoSeed.items())
            dao.insertBarcodes(DemoSeed.barcodes())
            createDemoInventory()
            dao.putMeta(MetaEntity(META_SEEDED, "1"))
        }
        catalogCache = null
    }

    private fun createDemoInventory() {
        val now = System.currentTimeMillis()
        val taskId = dao.insertTask(
            TaskEntity(uuid = Ids.uuid(), kind = KIND_INVENTORY, source = "demo", number = DemoSeed.TASK_NUMBER,
                warehouse = DemoSeed.WAREHOUSE, status = STATUS_IN_PROGRESS, showPlan = true, createdAtUtcMs = now),
        )
        dao.insertLines(DemoSeed.plans().mapIndexed { i, plan ->
            TaskLineEntity(taskId = taskId, itemId = (i + 1).toLong(), lineNo = i + 1, plan = plan, fact = 0, extLineId = (i + 1).toLong(), foreign = false)
        })
    }

    /** Новая демо-инвентаризация (старые задания и строки удаляются; журнал сканов остаётся — это outbox). */
    @WorkerThread
    fun resetDemo() {
        db.runInTransaction {
            dao.clearLines()
            dao.clearTasks()
            createDemoInventory()
        }
    }

    @WorkerThread
    fun users(): List<UserEntity> = dao.users()

    @WorkerThread
    fun user(uuid: String): UserEntity? = dao.user(uuid)

    /** Вход по PIN: PBKDF2 у каждого пользователя (их единицы) — без сети. */
    @WorkerThread
    fun userByPin(pin: String): UserEntity? = dao.users().firstOrNull { Pin.verify(pin, it.pinHash) }

    @WorkerThread
    fun userByBadge(code: String): UserEntity? = dao.userByBadge(Pin.badgeHash(code))

    @WorkerThread
    fun catalog(): Catalog {
        catalogCache?.let { return it }
        val items = dao.catalog().map { CatalogItem(it.id, it.code, it.article, it.name, it.usesMarking, it.barcode.orEmpty()) }
        val codes = HashMap<String, Long>()
        for (b in dao.barcodes()) codes[b.value] = b.itemId
        return Catalog(items, codes).also { catalogCache = it }
    }

    @WorkerThread
    fun inventoryTask(): TaskEntity? = dao.lastTask(KIND_INVENTORY)

    @WorkerThread
    fun loadInventory(taskId: Long): InventoryData {
        val task = dao.task(taskId) ?: error("task $taskId")
        val lines = dao.lines(taskId).map {
            InvLine(it.itemId, it.name, it.article, it.barcode.orEmpty(), it.lineNo, it.plan, it.fact, it.foreign, it.extLineId)
        }
        val undo = dao.undoable(taskId, UNDO_DEPTH).reversed().map { Undoable(it.uuid, it.itemId!!, it.qty, it.markKey) }
        return InventoryData(task, lines, catalog(), dao.countedMarks(taskId), undo, dao.unknownValues(taskId))
    }

    /** Открытая сессия сбора ШК пользователя — или новая. */
    @WorkerThread
    fun openCollect(): CollectData {
        val task = dao.openTask(KIND_COLLECT) ?: run {
            val now = System.currentTimeMillis()
            val t = TaskEntity(uuid = Ids.uuid(), kind = KIND_COLLECT, source = "tsd", number = "", warehouse = DemoSeed.WAREHOUSE,
                status = STATUS_IN_PROGRESS, showPlan = false, createdAtUtcMs = now)
            t.copy(id = dao.insertTask(t))
        }
        val catalog = catalog()
        val entries = dao.collected(task.id).map { r ->
            val item = r.itemId?.let { catalog.item(it) }
            CollectEntry(r.value, r.codeType.orEmpty(), item?.id, item?.name, r.n)
        }
        return CollectData(task, catalog, entries)
    }

    /**
     * Пачка событий — одной транзакцией: события журнала (seq по порядку) + факт строк. Экран узнаёт о скане только
     * после фиксации (постулат 1). Неудача — номера seq откатываются, исключение уходит экрану.
     */
    @WorkerThread
    fun persist(taskId: Long, userUuid: String, drafts: List<EventDraft>, inTx: () -> Unit = {}): Persisted {
        val start = SystemClock.elapsedRealtimeNanos()
        val alloc = seqAllocator()
        val mark = alloc.mark()
        val seqs = ArrayList<Long>(drafts.size)
        try {
            db.runInTransaction {
                for (d in drafts) {
                    val s = alloc.next()
                    dao.insertEvent(d.toEntity(s, taskId, userUuid))
                    if (d.lineDelta != 0L && d.itemId != null) addFact(taskId, d.itemId, d.lineDelta)
                    seqs += s
                }
                dao.putMeta(MetaEntity(META_SEQ, alloc.current.toString()))
                inTx()
            }
        } catch (e: Exception) {
            alloc.rollbackTo(mark)
            throw e
        }
        return Persisted(seqs, SystemClock.elapsedRealtimeNanos() - start)
    }

    private fun addFact(taskId: Long, itemId: Long, delta: Long) {
        if (dao.addFact(taskId, itemId, delta) == 0) {
            dao.insertLines(listOf(TaskLineEntity(taskId = taskId, itemId = itemId, lineNo = dao.maxLineNo(taskId) + 1, plan = 0, fact = delta, extLineId = null, foreign = true)))
        }
    }

    /** Завершить задание: событие finish в журнал и статус — одной транзакцией. */
    @WorkerThread
    fun finish(taskId: Long, userUuid: String): Persisted {
        val now = System.currentTimeMillis()
        val p = persist(taskId, userUuid, listOf(EventDraft(uuid = Ids.uuid(), kind = EventKind.FINISH, raw = "", deviceTimeUtcMs = now,
            elapsedMs = SystemClock.elapsedRealtime(), source = "finish"))) { dao.setTaskStatus(taskId, STATUS_FINISHED, now) }
        return p
    }

    @WorkerThread
    fun pendingCount(): Int = dao.pendingCount()

    /** journal_mode и synchronous соединения записи (внутри транзакции запросы идут в него). */
    @WorkerThread
    fun pragmas(): String {
        var out = ""
        db.runInTransaction {
            val w = db.openHelper.writableDatabase
            val jm = w.query("PRAGMA journal_mode").use { if (it.moveToFirst()) it.getString(0) else "?" }
            val sync = w.query("PRAGMA synchronous").use { if (it.moveToFirst()) it.getInt(0) else -1 }
            val name = when (sync) { 0 -> "OFF"; 1 -> "NORMAL"; 2 -> "FULL"; 3 -> "EXTRA"; else -> "?" }
            out = "journal_mode=$jm synchronous=$sync($name) device_seq=${seqAllocator().current}"
        }
        return out
    }

    private fun seqAllocator(): SeqAllocator {
        seq?.let { return it }
        val fromMeta = dao.meta(META_SEQ)?.toLongOrNull() ?: 0L
        return SeqAllocator(maxOf(fromMeta, dao.maxSeq())).also { seq = it }
    }

    private fun EventDraft.toEntity(s: Long, taskId: Long, userUuid: String) = ScanEventEntity(
        uuid = uuid, seq = s, taskId = taskId, userUuid = userUuid, kind = kind, raw = raw, codeType = codeType, value = value,
        itemId = itemId, qty = qty, marking = marking, markKey = markKey, serial = serial, reason = reason, undoOf = undoOf,
        counted = counted, syncable = syncable, deviceTimeUtcMs = deviceTimeUtcMs, elapsedMs = elapsedMs, source = source,
    )

    companion object {
        private const val TAG = "signa-db"
        const val KIND_INVENTORY = "inventory"
        const val KIND_COLLECT = "collect"
        const val STATUS_IN_PROGRESS = "in_progress"
        const val STATUS_FINISHED = "finished"
        private const val META_SEQ = "device_seq"
        private const val META_SEEDED = "demo_seeded"
        private const val UNDO_DEPTH = 100
    }
}
