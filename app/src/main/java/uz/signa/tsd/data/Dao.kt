package uz.signa.tsd.data

import androidx.room.Dao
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
    val name: String,
    val article: String,
    val barcode: String?,
)

data class CatalogRow(val id: Long, val code: String, val article: String, val name: String, val usesMarking: Boolean, val barcode: String?)

data class CollectRow(val value: String, val codeType: String?, val itemId: Long?, val n: Int)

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
        "SELECT i.id, i.code, i.article, i.name, i.usesMarking, " +
            "(SELECT b.value FROM barcode b WHERE b.itemId = i.id ORDER BY b.value LIMIT 1) AS barcode FROM item i",
    )
    fun catalog(): List<CatalogRow>

    @Query("SELECT * FROM barcode")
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
        "SELECT l.itemId, l.lineNo, l.plan, l.fact, l.extLineId, l.`foreign`, i.name, i.article, " +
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

    /** Последние сканы, которые можно отменить (новые первыми). */
    @Query(
        "SELECT * FROM scan_event e WHERE e.taskId = :taskId AND e.kind = 'scan' AND e.counted = 1 AND e.itemId IS NOT NULL " +
            "AND NOT EXISTS (SELECT 1 FROM scan_event u WHERE u.kind = 'undo' AND u.undoOf = e.uuid) ORDER BY e.seq DESC LIMIT :limit",
    )
    fun undoable(taskId: Long, limit: Int): List<ScanEventEntity>

    @Query("SELECT DISTINCT value FROM scan_event WHERE taskId = :taskId AND kind = 'scan' AND reason = 'not_found' AND value IS NOT NULL")
    fun unknownValues(taskId: Long): List<String>

    @Query(
        "SELECT value, MIN(codeType) AS codeType, MIN(itemId) AS itemId, COUNT(*) AS n FROM scan_event " +
            "WHERE taskId = :taskId AND kind = 'scan' AND counted = 1 AND value IS NOT NULL GROUP BY value ORDER BY MIN(seq)",
    )
    fun collected(taskId: Long): List<CollectRow>

    @Query("SELECT COUNT(*) FROM scan_event WHERE syncable = 1 AND sentAtUtcMs IS NULL")
    fun pendingCount(): Int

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
