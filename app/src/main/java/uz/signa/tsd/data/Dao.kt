package uz.signa.tsd.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** Строка инвентаризации с товаром — один запрос на экран (число запросов не зависит от числа строк). */
data class LineRow(
    val itemId: Long,
    val lineNo: Int,
    val plan: Long,
    val fact: Long,
    val extLineId: Long?,
    val foreign: Boolean,
    val editable: Boolean,
    val name: String,
    val article: String,
    val unit: String,
    val measured: Boolean?,
    val barcode: String?,
)

data class CatalogRow(val id: Long, val code: String, val article: String, val name: String, val usesMarking: Boolean, val unit: String, val measured: Boolean?, val barcode: String?)

data class CollectRow(val value: String, val codeType: String?, val itemId: Long?, val n: Long)

/** Событие очереди с uuid задания (для POST /scans). */
data class OutRow(
    val uuid: String, val seq: Long, val kind: String, val task: String, val user: String?, val raw: String,
    val codeType: String?, val undoOf: String?, val timeUtcMs: Long, val lineId: Long?, val itemId: Long?, val qty: Long, val units: Long,
)

data class FinishRow(val task: String, val finishUuid: String, val user: String?, val confirmed: String?, val comment: String?)

data class CollectionRow(val uuid: String, val number: String, val user: String?)

data class DeltaRow(val itemId: Long, val delta: Long)

/** Отказ службы, ещё не показанный кладовщику. */
data class RejectRow(val uuid: String, val taskId: Long, val raw: String, val value: String?, val itemId: Long?, val rejectCode: String, val rejectKey: String?, val rejectArgs: String?)

@Dao
interface SignaDao {
    // --- пользователи
    @Query("SELECT * FROM app_user ORDER BY name")
    fun users(): List<UserEntity>

    @Query("SELECT * FROM app_user WHERE uuid = :uuid")
    fun user(uuid: String): UserEntity?

    @Query("SELECT * FROM app_user WHERE badgeHash = :hash LIMIT 1")
    fun userByBadge(hash: String): UserEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertUsers(users: List<UserEntity>)

    // --- справочник
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertItems(items: List<ItemEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertBarcodes(barcodes: List<BarcodeEntity>)

    /** Товары с основным штрихкодом (наименьший цифровой — EAN раньше внутреннего кода). */
    @Query(
        "SELECT i.id, i.code, i.article, i.name, i.usesMarking, i.unit, i.measured, " +
            "(SELECT b.value FROM barcode b WHERE b.itemId = i.id ORDER BY b.value LIMIT 1) AS barcode FROM item i",
    )
    fun catalog(): List<CatalogRow>

    @Query("SELECT * FROM barcode ORDER BY value, itemId")
    fun barcodes(): List<BarcodeEntity>

    // --- задания
    @Insert
    fun insertTask(t: TaskEntity): Long

    @Query("SELECT * FROM task WHERE id = :id")
    fun task(id: Long): TaskEntity?

    @Query("SELECT * FROM task WHERE kind = :kind ORDER BY id DESC LIMIT 1")
    fun lastTask(kind: String): TaskEntity?

    @Query("SELECT * FROM task WHERE kind = :kind AND status = 'in_progress' ORDER BY id DESC LIMIT 1")
    fun openTask(kind: String): TaskEntity?

    @Query("UPDATE task SET status = :status, finishedAtUtcMs = :at WHERE id = :id")
    fun setTaskStatus(id: Long, status: String, at: Long?)

    @Insert
    fun insertLines(lines: List<TaskLineEntity>)

    @Query(
        "SELECT l.itemId, l.lineNo, l.plan, l.fact, l.extLineId, l.`foreign`, l.editable, i.name, i.article, i.unit, i.measured, " +
            "(SELECT b.value FROM barcode b WHERE b.itemId = i.id ORDER BY b.value LIMIT 1) AS barcode " +
            "FROM task_line l JOIN item i ON i.id = l.itemId WHERE l.taskId = :taskId ORDER BY l.lineNo",
    )
    fun lines(taskId: Long): List<LineRow>

    @Query("UPDATE task_line SET fact = fact + :delta WHERE taskId = :taskId AND itemId = :itemId")
    fun addFact(taskId: Long, itemId: Long, delta: Long): Int

    @Query("SELECT COALESCE(MAX(lineNo), 0) FROM task_line WHERE taskId = :taskId")
    fun maxLineNo(taskId: Long): Int

    // --- журнал сканов (outbox)
    @Insert
    fun insertEvent(e: ScanEventEntity): Long

    @Query("SELECT COALESCE(MAX(seq), 0) FROM scan_event")
    fun maxSeq(): Long

    /** Коды маркировки, прибавившие факт и не отменённые. */
    @Query(
        "SELECT e.markKey FROM scan_event e WHERE e.taskId = :taskId AND e.kind = 'scan' AND e.counted = 1 " +
            "AND e.markKey IS NOT NULL AND NOT EXISTS (SELECT 1 FROM scan_event u WHERE u.kind = 'undo' AND u.undoOf = e.uuid)",
    )
    fun countedMarks(taskId: Long): List<String>

    /**
     * Последние события, которые можно отменить (новые первыми): сканы, прибавившие факт, и правки строк, не отклонённые
     * службой. Скан, после которого строку товара правили, не отменяется (на службе его вклад уже перекрыт правкой).
     */
    @Query(
        "SELECT * FROM scan_event e WHERE e.taskId = :taskId AND e.itemId IS NOT NULL AND e.rejectCode IS NULL " +
            "AND ((e.kind = 'scan' AND e.counted = 1) OR e.kind IN ('set_qty', 'reset_line')) " +
            "AND NOT EXISTS (SELECT 1 FROM scan_event u WHERE u.kind = 'undo' AND u.undoOf = e.uuid) " +
            "AND (e.kind <> 'scan' OR NOT EXISTS (SELECT 1 FROM scan_event s WHERE s.taskId = e.taskId AND s.itemId = e.itemId " +
            "AND s.kind IN ('set_qty', 'reset_line') AND s.seq > e.seq AND s.rejectCode IS NULL " +
            "AND NOT EXISTS (SELECT 1 FROM scan_event v WHERE v.kind = 'undo' AND v.undoOf = s.uuid))) " +
            "ORDER BY e.seq DESC LIMIT :limit",
    )
    fun undoable(taskId: Long, limit: Int): List<ScanEventEntity>

    @Query("SELECT DISTINCT value FROM scan_event WHERE taskId = :taskId AND kind = 'scan' AND reason = 'not_found' AND value IS NOT NULL")
    fun unknownValues(taskId: Long): List<String>

    @Query(
        "SELECT value, MIN(codeType) AS codeType, MIN(itemId) AS itemId, SUM(units) AS n FROM scan_event e " +
            "WHERE taskId = :taskId AND kind = 'scan' AND counted = 1 AND value IS NOT NULL " +
            "AND NOT EXISTS (SELECT 1 FROM scan_event u WHERE u.kind = 'undo' AND u.undoOf = e.uuid) GROUP BY value ORDER BY MIN(seq)",
    )
    fun collected(taskId: Long): List<CollectRow>

    @Query("SELECT COUNT(*) FROM scan_event WHERE syncable = 1 AND sentAtUtcMs IS NULL")
    fun pendingCount(): Int

    @Query("DELETE FROM app_user WHERE uuid IN (:uuids)")
    fun deleteUsers(uuids: List<String>)

    @Query("SELECT COUNT(*) FROM app_user")
    fun userCount(): Int

    @Query("DELETE FROM item WHERE id IN (:ids)")
    fun deleteItems(ids: List<Long>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertPackages(p: List<PackageEntity>)

    @Query("DELETE FROM package WHERE id IN (:ids)")
    fun deletePackages(ids: List<Long>)

    @Query("SELECT * FROM package WHERE id IN (:ids)")
    fun packages(ids: List<Long>): List<PackageEntity>

    @Query("UPDATE barcode SET factor = :factor WHERE packageId = :packageId")
    fun setBarcodeFactor(packageId: Long, factor: Long)

    /** По паре «код — товар». */
    @Delete
    fun deleteBarcodes(barcodes: List<BarcodeEntity>)

    @Query("SELECT COUNT(*) FROM item")
    fun itemCount(): Int

    // --- задания со службы
    @Query("SELECT * FROM task WHERE uuid = :uuid")
    fun taskByUuid(uuid: String): TaskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertTask(t: TaskEntity): Long

    @Query("UPDATE task SET number = :number, warehouse = :warehouse, status = :status, remoteVersion = :version, date = :date, counterparty = :counterparty WHERE id = :id")
    fun updateTaskHeader(id: Long, number: String, warehouse: String, status: String, version: Int, date: String?, counterparty: String?)

    @Query("SELECT * FROM task WHERE taken = 1 AND finishState = 0 AND status IN ('new', 'in_progress', 'paused') AND remoteVersion > version")
    fun staleTasks(): List<TaskEntity>

    @Query("SELECT * FROM task WHERE kind = :kind AND status IN ('new', 'in_progress', 'paused') AND finishState = 0 ORDER BY date DESC, id DESC")
    fun openTasks(kind: String): List<TaskEntity>

    @Query("DELETE FROM task_line WHERE taskId = :taskId")
    fun deleteLines(taskId: Long)

    @Query("UPDATE task SET finishState = 1, finishUuid = :finishUuid, status = 'finished', finishedAtUtcMs = :at, finishConfirmed = :confirmed, finishComment = :comment WHERE id = :id")
    fun queueFinish(id: Long, finishUuid: String, at: Long, confirmed: String?, comment: String?)

    /**
     * Служба отказала в завершении, а задание у неё открыто (например, «Недобор: запретить»): снова открыть на ТСД —
     * кладовщик досчитает и завершит заново (новый uuid завершения).
     */
    @Query("UPDATE task SET finishState = 0, finishUuid = NULL, status = 'in_progress', finishedAtUtcMs = NULL, finishConfirmed = NULL, lastError = :error WHERE uuid = :uuid")
    fun reopenAfterFinishRejected(uuid: String, error: String?)

    /** Отказ в завершении — на событие «завершить» журнала ТСД: кладовщик увидит его в диалоге отказов. */
    @Query(
        "UPDATE scan_event SET rejectCode = :code, rejectKey = :key, rejectArgs = :args, rejectSeen = 0, value = :label " +
            "WHERE id = (SELECT e.id FROM scan_event e JOIN task t ON t.id = e.taskId WHERE t.uuid = :task AND e.kind = 'finish' ORDER BY e.seq DESC LIMIT 1)",
    )
    fun rejectFinishEvent(task: String, code: String, key: String?, args: String?, label: String)

    @Query("UPDATE task SET finishState = :state, status = COALESCE(:status, status), lastError = :error WHERE uuid = :uuid")
    fun finishDone(uuid: String, state: Int, status: String?, error: String?)

    @Query("UPDATE task SET taken = 0 WHERE id = :id")
    fun untake(id: Long)

    // --- очередь на службу
    @Query(
        "SELECT e.uuid, e.seq, e.kind, t.uuid AS task, e.userUuid AS user, e.raw, e.wireType AS codeType, e.undoOf, e.deviceTimeUtcMs AS timeUtcMs, " +
            "e.lineId, e.itemId, e.qty, e.units " +
            "FROM scan_event e JOIN task t ON t.id = e.taskId WHERE e.syncable = 1 AND e.sentAtUtcMs IS NULL ORDER BY e.seq LIMIT :limit",
    )
    fun pendingEvents(limit: Int): List<OutRow>

    @Query("UPDATE scan_event SET sentAtUtcMs = :now WHERE syncable = 1 AND sentAtUtcMs IS NULL AND seq BETWEEN :from AND :to")
    fun markSent(from: Long, to: Long, now: Long): Int

    @Query("SELECT * FROM scan_event WHERE uuid = :uuid")
    fun event(uuid: String): ScanEventEntity?

    @Query("UPDATE scan_event SET rejectCode = :code, rejectKey = :key, rejectArgs = :args, rejectSeen = 0, counted = 0, lineDelta = 0 WHERE uuid = :uuid")
    fun reject(uuid: String, code: String, key: String?, args: String?)

    @Query(
        "SELECT e.uuid, e.taskId, e.raw, e.value, e.itemId, e.rejectCode, e.rejectKey, e.rejectArgs FROM scan_event e " +
            "WHERE e.rejectSeen = 0 AND e.rejectCode IS NOT NULL ORDER BY e.seq",
    )
    fun unseenRejections(): List<RejectRow>

    @Query("UPDATE scan_event SET rejectSeen = 1 WHERE rejectSeen = 0")
    fun markRejectionsSeen()

    @Query(
        "SELECT itemId, SUM(lineDelta) AS delta FROM scan_event WHERE taskId = :taskId AND syncable = 1 AND sentAtUtcMs IS NULL " +
            "AND itemId IS NOT NULL GROUP BY itemId",
    )
    fun pendingDeltas(taskId: Long): List<DeltaRow>

    @Query(
        "SELECT t.uuid AS task, t.finishUuid, (SELECT e.userUuid FROM scan_event e WHERE e.taskId = t.id AND e.kind = 'finish' ORDER BY e.seq DESC LIMIT 1) AS user, " +
            "t.finishConfirmed AS confirmed, t.finishComment AS comment " +
            "FROM task t WHERE t.finishState = 1 AND t.finishUuid IS NOT NULL AND t.remote = 1 " +
            "AND NOT EXISTS (SELECT 1 FROM scan_event e WHERE e.taskId = t.id AND e.syncable = 1 AND e.sentAtUtcMs IS NULL)",
    )
    fun pendingFinishes(): List<FinishRow>

    @Query("SELECT uuid, number, ownerUuid AS user FROM task WHERE kind = 'collect' AND remote = 0 ORDER BY id")
    fun pendingCollections(): List<CollectionRow>

    @Query("UPDATE task SET remote = 1 WHERE uuid = :uuid")
    fun collectionCreated(uuid: String)

    @Query("SELECT COUNT(*) FROM task WHERE finishState = 1")
    fun pendingFinishCount(): Int

    // --- служебное
    @Query("SELECT value FROM meta WHERE `key` = :key")
    fun meta(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putMeta(m: MetaEntity)

    @Query("DELETE FROM task_line")
    fun clearLines()

    @Query("DELETE FROM task")
    fun clearTasks()
}
