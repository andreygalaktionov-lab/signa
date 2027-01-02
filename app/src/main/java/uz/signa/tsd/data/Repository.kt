package uz.signa.tsd.data

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.WorkerThread
import org.json.JSONObject
import uz.signa.tsd.domain.BarcodeOwner
import uz.signa.tsd.domain.Catalog
import uz.signa.tsd.domain.CatalogItem
import uz.signa.tsd.domain.CollectEntry
import uz.signa.tsd.domain.EventDraft
import uz.signa.tsd.domain.EventKind
import uz.signa.tsd.domain.Ids
import uz.signa.tsd.domain.InvLine
import uz.signa.tsd.domain.MeasureUnit
import uz.signa.tsd.domain.OpPolicy
import uz.signa.tsd.domain.Qty
import uz.signa.tsd.domain.SeqAllocator
import uz.signa.tsd.domain.Undoable
import uz.signa.tsd.net.ApiError
import uz.signa.tsd.sync.FullTask
import uz.signa.tsd.sync.OutEvent
import uz.signa.tsd.sync.OutboxStore
import uz.signa.tsd.sync.PendingCollection
import uz.signa.tsd.sync.PendingFinish
import uz.signa.tsd.sync.Rejection
import uz.signa.tsd.sync.STask
import uz.signa.tsd.sync.SyncPage
import uz.signa.tsd.sync.SyncStore
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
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
    /** Настройки операции из панели (sync base). */
    val policy: OpPolicy = OpPolicy(),
)

data class CollectData(val task: TaskEntity, val catalog: Catalog, val entries: List<CollectEntry>)

sealed interface PinMatch {
    data object None : PinMatch
    data object Ambiguous : PinMatch
    data class One(val user: UserEntity) : PinMatch
}

/**
 * Доступ к базе. Все обращения — на одном потоке [executor] «signa-db» (единственный писатель: seq без гонок, порядок
 * сканов сохраняется). Экран получает результат на главном потоке через [run]. Сетевой поток пишет через [onDb] —
 * короткими транзакциями (синхронизация — частями по [CHUNK] строк), чтобы скан ждал в очереди не дольше одной части.
 */
class Repository(private val db: SignaDb) : SyncStore, OutboxStore {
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

    /** С сетевого потока: работа на потоке базы, дождаться результата. */
    fun <T> onDb(work: () -> T): T = try {
        executor.submit(Callable { work() }).get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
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
                warehouse = DemoSeed.WAREHOUSE, status = STATUS_IN_PROGRESS, showPlan = true, createdAtUtcMs = now, taken = true),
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

    /**
     * Перед подключением к службе и после отключения: демо-данные и копия справочников удаляются. Номер события
     * устройства (seq) сохраняется — он монотонен всё время жизни приложения.
     */
    @WorkerThread
    fun wipe() {
        val keep = seqAllocator().current
        db.clearAllTables()
        dao.putMeta(MetaEntity(META_SEQ, keep.toString()))
        catalogCache = null
    }

    @WorkerThread
    fun users(): List<UserEntity> = dao.users()

    @WorkerThread
    fun userCount(): Int = dao.userCount()

    @WorkerThread
    fun user(uuid: String): UserEntity? = dao.user(uuid)

    /**
     * Вход по PIN: PBKDF2 у каждого пользователя (их единицы) — без сети. Подошли двое (одинаковый PIN у двух
     * действующих) — никого: войти под чужим именем хуже, чем не войти (PIN меняют в панели).
     */
    @WorkerThread
    fun userByPin(pin: String): PinMatch {
        val found = dao.users().filter { it.pinHash.isNotEmpty() && Pin.verify(pin, it.pinHash) }
        return when (found.size) {
            0 -> PinMatch.None
            1 -> PinMatch.One(found[0])
            else -> PinMatch.Ambiguous
        }
    }

    @WorkerThread
    fun userByBadge(code: String): UserEntity? = dao.userByBadge(Pin.badgeHash(code))

    @WorkerThread
    fun catalog(): Catalog {
        catalogCache?.let { return it }
        val items = dao.catalog().map { CatalogItem(it.id, it.code, it.article, it.name, it.usesMarking, it.barcode.orEmpty(), MeasureUnit.of(it.unit, it.measured)) }
        val codes = HashMap<String, Long>()
        val factors = HashMap<String, Long>()
        val known = items.mapTo(HashSet(items.size * 2)) { it.id }
        val shared = HashMap<String, MutableList<BarcodeOwner>>()
        for (b in dao.barcodes()) {
            if (b.itemId !in known) continue
            val first = codes[b.value]
            if (first != null) {
                shared.getOrPut(b.value) { mutableListOf(BarcodeOwner(first, factors[b.value] ?: Qty.ONE)) } += BarcodeOwner(b.itemId, b.factor)
                continue
            }
            codes[b.value] = b.itemId
            if (b.factor != Qty.ONE) factors[b.value] = b.factor
        }
        return Catalog(items, codes, factors, shared).also { catalogCache = it }
    }

    @WorkerThread
    fun inventoryTask(): TaskEntity? = dao.lastTask(KIND_INVENTORY)

    @WorkerThread
    fun task(id: Long): TaskEntity? = dao.task(id)

    /** Задания со службы, известные ТСД (заголовки из sync и взятые): список без сети. */
    @WorkerThread
    fun openTasks(kind: String): List<TaskEntity> = dao.openTasks(kind)

    @WorkerThread
    fun taskByUuid(uuid: String): TaskEntity? = dao.taskByUuid(uuid)

    @WorkerThread
    fun loadInventory(taskId: Long): InventoryData {
        val task = dao.task(taskId) ?: error("task $taskId")
        val lines = dao.lines(taskId).map {
            InvLine(it.itemId, it.name, it.article, it.barcode.orEmpty(), it.lineNo, it.plan, it.fact, it.foreign, it.extLineId, it.editable, MeasureUnit.of(it.unit, it.measured))
        }
        val undo = dao.undoable(taskId, UNDO_DEPTH).reversed().map { Undoable(it.uuid, it.itemId!!, it.lineDelta, it.markKey, it.kind) }
        return InventoryData(task, lines, catalog(), dao.countedMarks(taskId), undo, dao.unknownValues(taskId), opPolicy(task.kind))
    }

    /** Настройки операции (панель «Настройки»), как пришли в sync base; строки нет — по умолчанию. */
    @WorkerThread
    fun opPolicy(kind: String): OpPolicy = OpPolicy.of(
        setting(OpPolicy.metaKey(kind, "manual_qty")), setting(OpPolicy.metaKey(kind, "shortage")), setting(OpPolicy.metaKey(kind, "foreign")),
        setting(OpPolicy.metaKey(kind, "over")), setting(OpPolicy.metaKey(kind, "comment")), OpPolicy.defaults(kind),
    )

    /**
     * Задание, взятое на службе (take): товары, упаковки и штрихкоды задания — в справочник ТСД; строки — по товару в
     * базовых единицах, факт = факт службы + ещё не отправленные изменения этого ТСД. Одной транзакцией.
     */
    @WorkerThread
    fun applyTake(t: FullTask): Long {
        var id = 0L
        db.runInTransaction {
            dao.insertItems(t.items.map { ItemEntity(it.id, it.code, it.article, it.name, it.usesMarking, it.unit, it.measured) })
            dao.insertPackages(t.packages.map { PackageEntity(it.id, it.item, it.name, it.factor) })
            val factor = t.packages.associate { it.id to it.factor }
            dao.insertBarcodes(t.barcodes.map { BarcodeEntity(it.value, it.item, it.pkg?.let { p -> factor[p] } ?: Qty.ONE, it.pkg) })
            val old = dao.taskByUuid(t.uuid)
            val row = (old ?: TaskEntity(uuid = t.uuid, kind = t.kind, source = "service", number = t.number, warehouse = t.warehouse.orEmpty(),
                status = t.status, showPlan = t.showPlan, createdAtUtcMs = System.currentTimeMillis()))
                .copy(number = t.number, warehouse = t.warehouse.orEmpty(), status = t.status, showPlan = t.showPlan, version = t.version,
                    date = t.date, taken = true, counterparty = t.counterparty, remoteVersion = t.version)
            id = if (old == null) dao.insertTask(row) else { dao.upsertTask(row.copy(id = old.id)); old.id }
            val pending = dao.pendingDeltas(id).associate { it.itemId to it.delta }
            val lines = t.itemLines()
            dao.deleteLines(id)
            val known = lines.map { it.item }.toHashSet()
            var no = lines.size
            val rows = lines.map { l ->
                TaskLineEntity(taskId = id, itemId = l.item, lineNo = l.lineNo, plan = l.plan, fact = l.fact + (pending[l.item] ?: 0),
                    extLineId = l.lineId, foreign = l.added, editable = l.editable)
            } + pending.filterKeys { it !in known }.map { (item, d) ->
                TaskLineEntity(taskId = id, itemId = item, lineNo = ++no, plan = 0, fact = d, extLineId = null, foreign = true)
            }
            dao.insertLines(rows)
        }
        catalogCache = null
        return id
    }

    @WorkerThread
    fun untake(taskId: Long) = dao.untake(taskId)

    /** Взятые задания, строки которых на ТСД старее, чем на службе. */
    fun staleTasks(): List<TaskEntity> = onDb { dao.staleTasks() }

    /** Открытая сессия сбора ШК — или новая. С службой: создаётся на службе из очереди (POST /collections). */
    @WorkerThread
    fun openCollect(owner: String?, paired: Boolean): CollectData {
        val task = dao.openTask(KIND_COLLECT) ?: run {
            val now = System.currentTimeMillis()
            val t = TaskEntity(uuid = Ids.uuid(), kind = KIND_COLLECT, source = "tsd", number = "", warehouse = if (paired) "" else DemoSeed.WAREHOUSE,
                status = STATUS_IN_PROGRESS, showPlan = false, createdAtUtcMs = now, remote = if (paired) 0 else 1, taken = true, ownerUuid = owner)
            t.copy(id = dao.insertTask(t))
        }
        val catalog = catalog()
        val entries = dao.collected(task.id).map { r ->
            val item = r.itemId?.let { catalog.item(it) }
            CollectEntry(r.value, r.codeType.orEmpty(), item?.id, item?.name, r.n, item?.unit ?: MeasureUnit.NONE)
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

    /**
     * Завершить задание: событие finish в журнал (только журнал ТСД) и статус — одной транзакцией. С службой —
     * завершение встаёт в очередь: запрос finish уйдёт, когда служба примет все сканы задания.
     */
    @WorkerThread
    fun finish(taskId: Long, userUuid: String, paired: Boolean, confirmed: List<Long> = emptyList(), comment: String? = null): Persisted {
        val now = System.currentTimeMillis()
        return persist(taskId, userUuid, listOf(EventDraft(uuid = Ids.uuid(), kind = EventKind.FINISH, raw = "", deviceTimeUtcMs = now,
            elapsedMs = SystemClock.elapsedRealtime(), source = "finish", syncable = false))) {
            if (paired) dao.queueFinish(taskId, Ids.uuid(), now, confirmed.takeIf { it.isNotEmpty() }?.joinToString(","), comment)
            else dao.setTaskStatus(taskId, STATUS_FINISHED, now)
        }
    }

    /** Неотправленные события и завершения (для подписи «N не отправлено»). */
    @WorkerThread
    override fun pendingCount(): Int = dao.pendingCount() + dao.pendingFinishCount()

    /** Отказы службы, ещё не показанные кладовщику (после чтения считаются показанными). */
    @WorkerThread
    fun unseenRejections(): List<RejectRow> = dao.unseenRejections().also { if (it.isNotEmpty()) dao.markRejectionsSeen() }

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

    /** Значение настройки службы из sync (JSON), null — значение по умолчанию. */
    @WorkerThread
    fun setting(key: String): String? = dao.meta(META_SETTING + key)

    @WorkerThread
    fun itemCount(): Int = dao.itemCount()

    private fun seqAllocator(): SeqAllocator {
        seq?.let { return it }
        val fromMeta = dao.meta(META_SEQ)?.toLongOrNull() ?: 0L
        return SeqAllocator(maxOf(fromMeta, dao.maxSeq())).also { seq = it }
    }

    private fun EventDraft.toEntity(s: Long, taskId: Long, userUuid: String) = ScanEventEntity(
        uuid = uuid, seq = s, taskId = taskId, userUuid = userUuid, kind = kind, raw = raw, codeType = codeType, value = value,
        itemId = itemId, qty = qty, marking = marking, markKey = markKey, serial = serial, reason = reason, undoOf = undoOf,
        counted = counted, syncable = syncable, deviceTimeUtcMs = deviceTimeUtcMs, elapsedMs = elapsedMs, source = source,
        lineDelta = if (itemId != null) lineDelta else 0, wireType = wireType, lineId = lineId, units = units,
    )

    // ------------------------------------------------------------------ SyncStore (сетевой поток)

    override fun cursor(scope: String): String = onDb { dao.meta(META_CURSOR + scope) } ?: "0"

    /** Порция sync: частями по [CHUNK] строк, каждая — своя транзакция на потоке базы; курсор — с последней частью. */
    override fun apply(page: SyncPage) {
        val parts = ArrayList<() -> Unit>()
        if (page.warehouses.isNotEmpty() || page.settings.isNotEmpty()) parts += {
            for (w in page.warehouses) dao.putMeta(MetaEntity(META_WAREHOUSE + w.id, w.name))
            // Общие — «setting:<key>», настройки операции — «setting:op:<вид>/<key>» (OpPolicy.metaKey).
            for (s in page.settings) dao.putMeta(MetaEntity(META_SETTING + if (s.scope == "global") s.key else "${s.scope}/${s.key}", s.valueJson))
        }
        for (c in page.users.chunked(CHUNK)) parts += {
            dao.insertUsers(c.filter { !it.deleted }.map { UserEntity(it.uuid, it.name, it.role, it.pinHash.orEmpty(), it.badgeHash, it.lang) })
            c.filter { it.deleted }.map { it.uuid }.takeIf { it.isNotEmpty() }?.let { dao.deleteUsers(it) }
        }
        for (c in page.tasks.chunked(CHUNK)) parts += { for (t in c) applyTaskHeader(t) }
        for (c in page.items.chunked(CHUNK)) parts += {
            dao.insertItems(c.filter { !it.deleted }.map { ItemEntity(it.id, it.code, it.article, it.name, it.usesMarking, it.unit, it.measured) })
            c.filter { it.deleted }.map { it.id }.takeIf { it.isNotEmpty() }?.let { dao.deleteItems(it) }
        }
        for (c in page.packages.chunked(CHUNK)) parts += {
            dao.insertPackages(c.filter { !it.deleted }.map { PackageEntity(it.id, it.item, it.name, it.factor) })
            for (p in c) dao.setBarcodeFactor(p.id, if (p.deleted) Qty.ONE else p.factor)
            c.filter { it.deleted }.map { it.id }.takeIf { it.isNotEmpty() }?.let { dao.deletePackages(it) }
        }
        for (c in page.barcodes.chunked(CHUNK)) parts += {
            val pk = c.mapNotNull { it.pkg }.distinct().takeIf { it.isNotEmpty() }?.let { ids -> dao.packages(ids).associate { it.id to it.factor } }.orEmpty()
            c.filter { it.deleted }.map { BarcodeEntity(it.value, it.item) }.takeIf { it.isNotEmpty() }?.let { dao.deleteBarcodes(it) }
            dao.insertBarcodes(c.filter { !it.deleted }.map { BarcodeEntity(it.value, it.item, it.pkg?.let { p -> pk[p] } ?: Qty.ONE, it.pkg) })
        }
        val saveCursor = { dao.putMeta(MetaEntity(META_CURSOR + page.scope, page.cursor)) }
        if (parts.isEmpty()) {
            onDb { saveCursor() }
            return
        }
        parts.forEachIndexed { i, part ->
            onDb {
                db.runInTransaction {
                    part()
                    if (i == parts.lastIndex) saveCursor()
                }
            }
        }
        if (page.items.isNotEmpty() || page.barcodes.isNotEmpty() || page.packages.isNotEmpty()) catalogCache = null
    }

    /** Заголовок задания из sync: новое — в список; известное — номер, статус (строки и их версия — только из take). */
    private fun applyTaskHeader(t: STask) {
        if (t.kind != KIND_INVENTORY && t.kind != KIND_SHIPMENT && t.kind != KIND_RECEIPT) return
        val wh = t.warehouse?.let { dao.meta(META_WAREHOUSE + it) }.orEmpty()
        val old = dao.taskByUuid(t.uuid)
        if (old == null) {
            dao.insertTask(TaskEntity(uuid = t.uuid, kind = t.kind, source = "service", number = t.number, warehouse = wh, status = t.status,
                showPlan = false, createdAtUtcMs = System.currentTimeMillis(), version = 0, date = t.date, counterparty = t.counterparty, remoteVersion = t.version))
        } else if (old.finishState == 0) {
            dao.updateTaskHeader(old.id, t.number, wh.ifEmpty { old.warehouse }, t.status, t.version, t.date, t.counterparty)
        }
    }

    // ------------------------------------------------------------------ OutboxStore (сетевой поток)

    override fun pendingCollections(): List<PendingCollection> =
        onDb { dao.pendingCollections() }.map { PendingCollection(it.uuid, it.number.ifEmpty { null }, it.user) }

    override fun collectionCreated(uuid: String) = onDb { dao.collectionCreated(uuid) }

    override fun pendingEvents(limit: Int): List<OutEvent> =
        onDb { dao.pendingEvents(limit) }.map {
            OutEvent(it.uuid, it.seq, it.kind, it.task, it.user, it.raw, it.codeType, it.undoOf, it.timeUtcMs, it.lineId, it.itemId, it.qty, it.units)
        }

    /** Ответ на пачку — одной транзакцией: отказы (факт откатывается на lineDelta события) и отметка «обработано». */
    override fun applyBatch(sent: List<OutEvent>, acceptedToSeq: Long, rejected: List<Rejection>) = onDb {
        db.runInTransaction {
            for (r in rejected) {
                val e = dao.event(r.uuid) ?: continue
                if (e.lineDelta != 0L && e.itemId != null) dao.addFact(e.taskId, e.itemId, -e.lineDelta)
                if (r.code == "task_taken") dao.untake(e.taskId) // задание уже у другого ТСД
                dao.reject(r.uuid, r.code, r.messageKey, if (r.args.isEmpty()) null else JSONObject(r.args as Map<*, *>).toString())
            }
            val from = sent.minOf { it.seq }
            val to = minOf(acceptedToSeq, sent.maxOf { it.seq })
            if (to >= from) dao.markSent(from, to, System.currentTimeMillis())
        }
    }

    override fun pendingFinishes(): List<PendingFinish> = onDb { dao.pendingFinishes() }.map {
        PendingFinish(it.task, it.finishUuid, it.user, it.confirmed.orEmpty().split(',').mapNotNull { x -> x.trim().toLongOrNull() }, it.comment)
    }

    /**
     * Ответ на завершение. Отказ — в диалог отказов (на событии «завершить»); если задание на службе осталось открытым
     * ([reopensTask]: «Недобор: запретить»), оно снова открывается на ТСД — досчитать и завершить заново.
     */
    override fun finishDone(task: String, status: String?, error: ApiError?) = onDb {
        db.runInTransaction {
            if (error == null) {
                dao.finishDone(task, 2, status, null)
                return@runInTransaction
            }
            val msg = error.messageKey ?: error.code
            if (reopensTask(error.code)) dao.reopenAfterFinishRejected(task, msg) else dao.finishDone(task, 3, null, msg)
            val label = dao.taskByUuid(task)?.number.orEmpty()
            dao.rejectFinishEvent(task, error.code, error.messageKey, if (error.args.isEmpty()) null else JSONObject(error.args as Map<*, *>).toString(), label)
        }
    }

    fun pendingCountBlocking(): Int = onDb { pendingCount() }

    /** Отказ в завершении, после которого задание на службе открыто: ТСД снова открывает его у себя. */
    fun reopensTask(code: String): Boolean = code == "shortage_forbidden" || code == "over_forbidden"

    companion object {
        private const val TAG = "signa-db"
        const val KIND_INVENTORY = "inventory"
        const val KIND_COLLECT = "collect"
        const val KIND_SHIPMENT = "shipment"
        const val KIND_RECEIPT = "receipt"
        private val OPEN = setOf("new", "in_progress", "paused")

        /** Задание ещё можно выполнять на этом ТСД. */
        fun isOpen(t: TaskEntity): Boolean = t.status in OPEN && t.finishState == 0 && (t.taken || t.remote == 0)
        const val STATUS_IN_PROGRESS = "in_progress"
        const val STATUS_FINISHED = "finished"
        private const val META_SEQ = "device_seq"
        private const val META_SEEDED = "demo_seeded"
        private const val META_CURSOR = "cursor:"
        const val META_WAREHOUSE = "wh:"
        const val META_SETTING = "setting:"
        private const val UNDO_DEPTH = 100
        /** Строк синхронизации в одной транзакции: скан ждёт в очереди потока базы не дольше одной части. */
        const val CHUNK = 300
    }
}
