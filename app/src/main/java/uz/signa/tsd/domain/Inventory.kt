package uz.signa.tsd.domain

import uz.signa.tsd.codes.CodeCheck
import uz.signa.tsd.codes.CodeKind

/** Строка инвентаризации (одна на товар). plan — учётное количество, fact — посчитано на этом ТСД. */
data class InvLine(
    val itemId: Long,
    val name: String,
    val article: String,
    val barcode: String,
    val lineNo: Int,
    val plan: Long,
    val fact: Long,
    val foreign: Boolean,
    val extLineId: Long? = null,
) {
    val done: Boolean get() = fact == plan && plan > 0
    val over: Boolean get() = fact > plan
}

/** Скан, который можно отменить: что он прибавил. */
data class Undoable(val scanUuid: String, val itemId: Long, val qty: Long, val markKey: String?)

sealed interface InvDecision {
    val uuid: String
    val check: CodeCheck

    data class Count(override val uuid: String, override val check: CodeCheck, val item: CatalogItem, val qty: Long, val markKey: String?, val inTask: Boolean) : InvDecision
    data class DuplicateMark(override val uuid: String, override val check: CodeCheck, val item: CatalogItem) : InvDecision
    data class NotFound(override val uuid: String, override val check: CodeCheck) : InvDecision
    data class Rejected(override val uuid: String, override val check: CodeCheck) : InvDecision
}

/**
 * Пересчёт на ТСД — чистая логика без Android и базы (только главный поток).
 * Порядок как в пробнике: [decide] (поиск в памяти, повтор кода маркировки решается ДО записи — быстрые повторы не
 * проскочат) → запись события в базу → [commit] (или [rollback], если запись не удалась) → экран.
 * Товар не из задания разрешён (спецификация, инвентаризация): строка добавляется с планом 0.
 */
class InventoryCounter(
    lines: Collection<InvLine>,
    val catalog: Catalog,
    countedMarks: Collection<String> = emptyList(),
    undo: List<Undoable> = emptyList(),
    unknown: Collection<String> = emptyList(),
) {
    private val byItem = LinkedHashMap<Long, InvLine>().apply { for (l in lines) put(l.itemId, l) }
    private val marks = HashSet(countedMarks)
    private val undoStack = ArrayDeque(undo)
    private val unknownValues = LinkedHashSet(unknown)

    val lines: Collection<InvLine> get() = byItem.values
    fun line(itemId: Long): InvLine? = byItem[itemId]

    fun decide(check: CodeCheck, uuid: String): InvDecision {
        if (!check.ok) return InvDecision.Rejected(uuid, check)
        val item = catalog.find(check.value!!) ?: return InvDecision.NotFound(uuid, check)
        var key: String? = null
        if (check.kind == CodeKind.Marking) {
            key = CodeInput.markKey(check)
            if (key != null && !marks.add(key)) return InvDecision.DuplicateMark(uuid, check, item)
        }
        // Упаковка (короб × 12) прибавляет к строке товара штуки; код маркировки — всегда 1.
        val qty = if (key != null) 1L else catalog.factor(check.value!!)
        return InvDecision.Count(uuid, check, item, qty, key, byItem.containsKey(item.id))
    }

    /** Событие журнала для решения. */
    fun draft(d: InvDecision, raw: String, source: String, nowUtcMs: Long, elapsedMs: Long, wireType: String? = null): EventDraft {
        val c = d.check
        return when (d) {
            is InvDecision.Count -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id,
                qty = d.qty, lineDelta = d.qty, marking = c.markingCode, markKey = d.markKey, serial = c.serial,
                counted = true, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source, wireType = wireType,
            )
            is InvDecision.DuplicateMark -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id,
                marking = c.markingCode, markKey = CodeInput.markKey(c), serial = c.serial, reason = "marking_repeat",
                // Повтор марки на этом ТСД кладовщик уже увидел; на службу не уходит (там был бы второй отказ).
                syncable = false, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
            )
            is InvDecision.NotFound -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, marking = c.markingCode,
                serial = c.serial, reason = "not_found", deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
                wireType = wireType,
            )
            is InvDecision.Rejected -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, reason = c.reason, syncable = false,
                deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
            )
        }
    }

    /** Запись удалась: применить решение. Возвращает изменённую строку (для Count). */
    fun commit(d: InvDecision): InvLine? {
        when (d) {
            is InvDecision.Count -> {
                val old = byItem[d.item.id]
                val line = old ?: InvLine(
                    itemId = d.item.id, name = d.item.name, article = d.item.article, barcode = d.item.barcode,
                    lineNo = (byItem.values.maxOfOrNull { it.lineNo } ?: 0) + 1, plan = 0, fact = 0, foreign = true,
                )
                val updated = line.copy(fact = line.fact + d.qty)
                byItem[d.item.id] = updated
                undoStack.addLast(Undoable(d.uuid, d.item.id, d.qty, d.markKey))
                return updated
            }
            is InvDecision.NotFound -> unknownValues.add(d.check.value!!)
            is InvDecision.DuplicateMark, is InvDecision.Rejected -> {}
        }
        return null
    }

    /** Запись не удалась: освободить зарезервированный код маркировки (скан можно повторить). */
    fun rollback(d: InvDecision) {
        if (d is InvDecision.Count && d.markKey != null) marks.remove(d.markKey)
    }

    fun peekUndo(): Undoable? = undoStack.lastOrNull()

    fun undoDraft(u: Undoable, uuid: String, nowUtcMs: Long, elapsedMs: Long): EventDraft = EventDraft(
        uuid = uuid, kind = EventKind.UNDO, raw = "", itemId = u.itemId, qty = -u.qty, lineDelta = -u.qty,
        markKey = u.markKey, undoOf = u.scanUuid, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = "undo",
    )

    /** Отмена записана: факт назад, код маркировки снова можно сканировать. */
    fun commitUndo(u: Undoable): InvLine? {
        if (undoStack.lastOrNull() == u) undoStack.removeLast() else undoStack.remove(u)
        u.markKey?.let { marks.remove(it) }
        val line = byItem[u.itemId] ?: return null
        val updated = line.copy(fact = line.fact - u.qty)
        byItem[u.itemId] = updated
        return updated
    }

    val positionsTotal: Int get() = byItem.size
    val positionsCounted: Int get() = byItem.values.count { it.fact > 0 }
    val pieces: Long get() = byItem.values.sumOf { it.fact }
    val unknownCount: Int get() = unknownValues.size
    val discrepancies: Int get() = byItem.values.count { it.fact != it.plan }
}
