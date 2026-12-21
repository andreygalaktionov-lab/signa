package uz.signa.tsd.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Пользователь (копия со службы; в демо — из DemoSeed). pinHash — «pbkdf2$<итераций>$<соль>$<хеш>», вход без сети. */
@Entity(tableName = "app_user")
data class UserEntity(
    @PrimaryKey val uuid: String,
    val name: String,
    val role: String,
    val pinHash: String,
    /** SHA-256 (hex) кода бейджа. */
    val badgeHash: String?,
    val lang: String,
)

@Entity(tableName = "item")
data class ItemEntity(
    @PrimaryKey val id: Long,
    val code: String,
    val article: String,
    val name: String,
    val usesMarking: Boolean,
)

/** Штрихкод → товар. value — канонический вид (как CodeCheck.value): EAN-13 из GTIN-14 и т. п. */
@Entity(tableName = "barcode", indices = [Index("itemId")])
data class BarcodeEntity(
    @PrimaryKey val value: String,
    val itemId: Long,
    val factor: Long = 1,
)

/** Задание: inventory (с сервера/Excel; в демо — DemoSeed) или collect (сессия сбора ШК, создаётся на ТСД). */
@Entity(tableName = "task", indices = [Index(value = ["uuid"], unique = true), Index(value = ["kind", "status"])])
data class TaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val kind: String,
    val source: String,
    val number: String,
    val warehouse: String,
    val status: String,
    val showPlan: Boolean,
    val createdAtUtcMs: Long,
    val finishedAtUtcMs: Long? = null,
)

@Entity(tableName = "task_line", indices = [Index(value = ["taskId", "itemId"], unique = true)])
data class TaskLineEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: Long,
    val itemId: Long,
    val lineNo: Int,
    val plan: Long,
    val fact: Long,
    /** id строки на службе (task_line.id); null — строка добавлена на ТСД (товар не из задания). */
    val extLineId: Long?,
    val foreign: Boolean,
)

/**
 * Журнал сканов устройства — он же исходящая очередь (outbox): событие пишется ДО ответа экрану, в одной транзакции с
 * фактом строки. uuid — идемпотентность на службе, seq — монотонный номер устройства (unique), время — UTC мс.
 * sentAtUtcMs = null и syncable — ещё не отправлено.
 */
@Entity(
    tableName = "scan_event",
    indices = [
        Index(value = ["uuid"], unique = true),
        Index(value = ["seq"], unique = true),
        Index(value = ["taskId", "kind"]),
        Index(value = ["syncable", "sentAtUtcMs"]),
    ],
)
data class ScanEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val seq: Long,
    val taskId: Long,
    val userUuid: String,
    val kind: String,
    val raw: String,
    val codeType: String?,
    val value: String?,
    val itemId: Long?,
    val qty: Long,
    val marking: String?,
    val markKey: String?,
    val serial: String?,
    val reason: String?,
    val undoOf: String?,
    val counted: Boolean,
    val syncable: Boolean,
    val deviceTimeUtcMs: Long,
    val elapsedMs: Long,
    val source: String,
    val sentAtUtcMs: Long? = null,
)

/** Служебные значения: device_seq (последний номер события), demo_seeded. */
@Entity(tableName = "meta")
data class MetaEntity(@PrimaryKey val key: String, val value: String)
