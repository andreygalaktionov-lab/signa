package uz.signa.tsd.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import uz.signa.tsd.domain.Qty

// Количества и коэффициенты во всех таблицах — в тысячных (Qty): 1,5 кг = 1500.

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
    /** Единица товара («шт», «кг»); пусто — не указана. */
    @ColumnInfo(defaultValue = "") val unit: String = "",
    /** Мерная ли единица — признак из 1С; null — неизвестно, решает название (Units.measured). */
    val measured: Boolean? = null,
)

/**
 * Штрихкод → товар. value — канонический вид (как CodeCheck.value): EAN-13 из GTIN-14 и т. п. factor — единиц в упаковке
 * штрихкода (копия PackageEntity.factor, обновляется вместе с упаковкой), packageId — упаковка на службе.
 * Обычно у кода один товар; из 1С бывает и несколько — тогда спрашивает ТСД.
 */
@Entity(tableName = "barcode", primaryKeys = ["value", "itemId"], indices = [Index("itemId")])
data class BarcodeEntity(
    val value: String,
    val itemId: Long,
    val factor: Long = Qty.ONE,
    val packageId: Long? = null,
)

/** Упаковка товара (копия со службы): коэффициент — единиц товара в упаковке. */
@Entity(tableName = "package", indices = [Index("itemId")])
data class PackageEntity(
    @PrimaryKey val id: Long,
    val itemId: Long,
    val name: String,
    val factor: Long,
)

/** Задание: inventory (с сервера/Excel; в демо — DemoSeed), shipment (из 1С) или collect (сессия сбора ШК, создаётся на ТСД). */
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
    /** Версия задания на службе (для GET tasks/{uuid}?version=). */
    @ColumnInfo(defaultValue = "0") val version: Int = 0,
    /** 0 — «Сбор ШК», созданный на ТСД, ещё не создан на службе (POST /collections в очереди); 1 — служба знает. */
    @ColumnInfo(defaultValue = "1") val remote: Int = 1,
    /** Завершение: 0 — нет, 1 — ждёт отправки (после всех сканов), 2 — служба приняла, 3 — служба отказала (lastError). */
    @ColumnInfo(defaultValue = "0") val finishState: Int = 0,
    /** uuid запроса finish: повтор после обрыва — тот же uuid (идемпотентно на службе). */
    val finishUuid: String? = null,
    /** Строки загружены с ТСД (take) — задание можно открыть без сети. */
    @ColumnInfo(defaultValue = "0") val taken: Boolean = false,
    val date: String? = null,
    /** Кто создал «Сбор ШК» на ТСД (user в POST /collections). */
    val ownerUuid: String? = null,
    val lastError: String? = null,
    /** Подтверждённые в сводке строки расхождений (id строк службы через запятую) — confirmed_discrepancies в finish. */
    val finishConfirmed: String? = null,
    val counterparty: String? = null,
    /** Комментарий кладовщика при завершении. */
    val finishComment: String? = null,
    /** Версия на службе по последней синхронизации; больше [version] — строки на ТСД устарели. */
    @ColumnInfo(defaultValue = "0") val remoteVersion: Int = 0,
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
    /** Можно задать количество / обнулить (у товара на службе одна строка в базовых единицах или строка с ТСД). */
    @ColumnInfo(defaultValue = "1") val editable: Boolean = true,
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
    /** Обработано службой (принято или окончательно отклонено) — ушло из очереди. */
    val sentAtUtcMs: Long? = null,
    /** На сколько событие изменило факт строки itemId на ТСД (отказ службы откатывает именно столько). */
    @ColumnInfo(defaultValue = "0") val lineDelta: Long = 0,
    /** Символика для службы (code_type контракта: ean13, datamatrix, code128, …). */
    val wireType: String? = null,
    /** Отказ службы: код, ключ словаря, аргументы (JSON). */
    val rejectCode: String? = null,
    val rejectKey: String? = null,
    val rejectArgs: String? = null,
    /** Отказ показан кладовщику. */
    @ColumnInfo(defaultValue = "1") val rejectSeen: Boolean = true,
    /** set_qty / reset_line: строка службы (null — строка добавлена на ТСД, служба найдёт по товару). */
    val lineId: Long? = null,
    /** Скан: число единиц штрихкода — уходит на службу как qty (qty здесь — уже в штуках). */
    // defaultValue базы прежний (вставка всегда явная): иначе Room при обновлении пересоздал бы журнал сканов.
    @ColumnInfo(defaultValue = "1") val units: Long = Qty.ONE,
)

/** Служебные значения: device_seq (последний номер события), demo_seeded. */
@Entity(tableName = "meta")
data class MetaEntity(@PrimaryKey val key: String, val value: String)
