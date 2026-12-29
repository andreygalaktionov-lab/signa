package uz.signa.tsd.domain

import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

object EventKind {
    const val SCAN = "scan"
    const val UNDO = "undo"
    const val SET_QTY = "set_qty"
    const val RESET_LINE = "reset_line"
    const val FINISH = "finish"
}

/**
 * Событие для журнала сканов (он же исходящая очередь — outbox). uuid задаётся при решении (главный поток) — по нему
 * служба принимает событие идемпотентно; seq назначает единственный писатель базы ([SeqAllocator]) в той же
 * транзакции. Время — UTC (мс от эпохи): часовой пояс устройства может быть неверным, а «t» в контракте — ISO UTC.
 * Количества — в тысячных (Qty). lineDelta — на сколько меняется факт строки товара itemId (0 — не меняется).
 */
data class EventDraft(
    val uuid: String,
    val kind: String,
    val raw: String,
    val codeType: String? = null,
    val value: String? = null,
    val itemId: Long? = null,
    val qty: Long = 0,
    val lineDelta: Long = 0,
    val marking: String? = null,
    val markKey: String? = null,
    val serial: String? = null,
    val reason: String? = null,
    val undoOf: String? = null,
    /** Скан изменил факт (повтор кода маркировки, неизвестный и отклонённый — нет). */
    val counted: Boolean = false,
    /** Уходит на службу. Отклонённые фильтром коды остаются только в журнале устройства. */
    val syncable: Boolean = true,
    val deviceTimeUtcMs: Long,
    val elapsedMs: Long,
    val source: String,
    /** code_type для службы (CodeInput.wireType). */
    val wireType: String? = null,
    /** Строка службы (task_line.id) для set_qty / reset_line; null — строка добавлена на ТСД, служба найдёт её по товару. */
    val lineId: Long? = null,
    /** Скан: сколько единиц этого штрихкода (короб — 1, а не 12 штук) — «Вводить количество после скана». */
    val units: Long = Qty.ONE,
)

object Ids {
    fun uuid(): String = UUID.randomUUID().toString()
}

/**
 * Номер события устройства: монотонно растёт, без повторов и после перезапуска (старт — максимум из базы).
 * Только поток записи базы. [mark]/[rollbackTo] — откат номеров при неудачной транзакции (без дыр).
 */
class SeqAllocator(start: Long) {
    var current: Long = start
        private set

    fun next(): Long = ++current

    fun mark(): Long = current

    fun rollbackTo(mark: Long) {
        require(mark <= current) { "rollback forward: $mark > $current" }
        current = mark
    }
}

object Utc {
    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    /** Время события для контракта: ISO 8601 UTC с миллисекундами, независимо от часового пояса устройства. */
    fun iso(epochMs: Long): String = ISO.format(java.time.Instant.ofEpochMilli(epochMs))
}
