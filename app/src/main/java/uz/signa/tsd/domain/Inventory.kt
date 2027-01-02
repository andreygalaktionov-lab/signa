package uz.signa.tsd.domain

import uz.signa.tsd.codes.CodeCheck
import uz.signa.tsd.codes.CodeKind

/** Строка инвентаризации (одна на товар); количества — в тысячных ([Qty]). plan — учётное количество, fact — посчитано на этом ТСД. */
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
    /**
     * Можно задать количество / обнулить: на службе у товара одна строка в базовых единицах (или строка добавлена на
     * ТСД). Товар со строками в упаковках (короб × 12 и т. п.) — нельзя: правка службы относится к одной строке.
     */
    val editable: Boolean = true,
    val unit: MeasureUnit = MeasureUnit.NONE,
) {
    val done: Boolean get() = fact == plan && plan > 0
    val over: Boolean get() = fact > plan
}

/** Событие, которое можно отменить (скан или правка строки): на сколько оно изменило факт. */
data class Undoable(val scanUuid: String, val itemId: Long, val qty: Long, val markKey: String?, val kind: String = EventKind.SCAN)

sealed interface InvDecision {
    val uuid: String
    val check: CodeCheck

    data class Count(override val uuid: String, override val check: CodeCheck, val item: CatalogItem, val qty: Long, val markKey: String?, val inTask: Boolean, val units: Long = Qty.ONE) : InvDecision
    data class DuplicateMark(override val uuid: String, override val check: CodeCheck, val item: CatalogItem) : InvDecision
    data class NotFound(override val uuid: String, override val check: CodeCheck) : InvDecision
    data class Rejected(override val uuid: String, override val check: CodeCheck) : InvDecision
    /** Товара нет в задании, а настройка «Товар не из задания» — запретить: скан не считается. */
    data class Foreign(override val uuid: String, override val check: CodeCheck, val item: CatalogItem) : InvDecision
    /** Стало бы больше плана, а «Перебор» запрещён: не считается целиком (и короб, который не помещается в остаток). */
    data class Over(override val uuid: String, override val check: CodeCheck, val item: CatalogItem, val qty: Long, val left: Long) : InvDecision
}

/**
 * Пересчёт на ТСД — чистая логика без Android и базы (только главный поток).
 * Порядок как в пробнике: [decide] (поиск в памяти, повтор кода маркировки решается ДО записи — быстрые повторы не
 * проскочат) → запись события в базу → [commit] (или [rollback], если запись не удалась) → экран.
 * Товар не из задания ([foreignAllowed], настройка панели): разрешён — строка добавляется с планом 0, ТСД
 * предупреждает; запрещён — скан не считается ([InvDecision.Foreign]).
 * Правка строки ([editDraft] → запись → [commitEdit]): «Задать количество» (set_qty, абсолютное значение) и «Обнулить
 * строку» (reset_line). Вклад в факт (lineDelta) = новое значение − прежний факт: отказ службы откатывает именно его.
 */
class InventoryCounter(
    lines: Collection<InvLine>,
    val catalog: Catalog,
    countedMarks: Collection<String> = emptyList(),
    undo: List<Undoable> = emptyList(),
    unknown: Collection<String> = emptyList(),
    var foreignAllowed: Boolean = true,
    var overAllowed: Boolean = true,
) {
    private val byItem = LinkedHashMap<Long, InvLine>().apply { for (l in lines) put(l.itemId, l) }
    private val marks = HashSet(countedMarks)
    private val undoStack = ArrayDeque(undo)
    private val unknownValues = LinkedHashSet(unknown)
    /** Решено «засчитать», но ещё не записано: быстрые сканы и пачка камеры вместе не должны превысить план. */
    private val reserved = HashMap<Long, Long>()

    private fun release(d: InvDecision.Count) {
        reserved[d.item.id] = (reserved[d.item.id] ?: 0) - d.qty
    }

    /** Новое количество строки больше плана при запрещённом переборе (уменьшить лишнее можно). */
    fun overLimit(itemId: Long, qty: Long): Boolean = byItem[itemId]?.let { limited(it) && qty > it.plan && qty > it.fact } ?: false

    /** Строку держит предел плана. Товар не из документа разрешает другая настройка: у него плана нет. */
    private fun limited(l: InvLine) = !overAllowed && !(l.foreign && foreignAllowed)

    /** Лишнее, о котором надо предупредить: больше плана, а не просто разрешённый товар не из документа. */
    fun extra(l: InvLine): Boolean = l.over && !(l.foreign && foreignAllowed)

    val lines: Collection<InvLine> get() = byItem.values
    fun line(itemId: Long): InvLine? = byItem[itemId]

    /**
     * Код подходит нескольким товарам — список для выбора, товары задания сверху. Пусто — спрашивать не надо: товар один
     * или это повтор уже посчитанного кода маркировки.
     */
    fun choices(check: CodeCheck): List<CatalogItem> {
        if (!check.ok) return emptyList()
        val all = catalog.choices(check.value!!)
        if (all.isEmpty() || CodeInput.markKey(check)?.let { it in marks } == true) return emptyList()
        return all.sortedBy { !byItem.containsKey(it.id) }
    }

    /**
     * [units] — количество, введённое после скана (единиц этого штрихкода); у кода маркировки всегда 1.
     * [chosen] — товар, выбранный кладовщиком из [choices].
     */
    fun decide(check: CodeCheck, uuid: String, units: Long = Qty.ONE, chosen: CatalogItem? = null): InvDecision {
        if (!check.ok) return InvDecision.Rejected(uuid, check)
        val item = chosen ?: catalog.find(check.value!!) ?: return InvDecision.NotFound(uuid, check)
        val inTask = byItem.containsKey(item.id)
        if (!inTask && !foreignAllowed) return InvDecision.Foreign(uuid, check, item)
        var key: String? = null
        if (check.kind == CodeKind.Marking) {
            key = CodeInput.markKey(check)
            if (key != null && key in marks) return InvDecision.DuplicateMark(uuid, check, item)
        }
        // Упаковка (короб × 12) прибавляет к строке товара штуки; код маркировки — всегда 1.
        val n = if (key != null) Qty.ONE else units
        val qty = if (key != null) Qty.ONE else Qty.times(catalog.factor(check.value!!, item.id), n)
        byItem[item.id]?.takeIf(::limited)?.let { l ->
            val left = l.plan - l.fact - (reserved[item.id] ?: 0)
            if (qty > left) return InvDecision.Over(uuid, check, item, qty, left.coerceAtLeast(0))
        }
        key?.let { marks.add(it) }
        reserved[item.id] = (reserved[item.id] ?: 0) + qty
        return InvDecision.Count(uuid, check, item, qty, key, inTask, n)
    }

    /** Событие журнала для решения. */
    fun draft(d: InvDecision, raw: String, source: String, nowUtcMs: Long, elapsedMs: Long, wireType: String? = null): EventDraft {
        val c = d.check
        return when (d) {
            is InvDecision.Count -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id,
                qty = d.qty, lineDelta = d.qty, marking = c.markingCode, markKey = d.markKey, serial = c.serial,
                counted = true, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source, wireType = wireType,
                units = d.units,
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
            // Остаётся в журнале ТСД; на службу не уходит (там тот же запрет дал бы отказ).
            is InvDecision.Foreign -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id,
                reason = REASON_FOREIGN, syncable = false, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
            )
            is InvDecision.Over -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id,
                reason = REASON_OVER, syncable = false, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
            )
        }
    }

    /** Запись удалась: применить решение. Возвращает изменённую строку (для Count). */
    fun commit(d: InvDecision): InvLine? {
        when (d) {
            is InvDecision.Count -> {
                release(d)
                val old = byItem[d.item.id]
                val line = old ?: InvLine(
                    itemId = d.item.id, name = d.item.name, article = d.item.article, barcode = d.item.barcode,
                    lineNo = (byItem.values.maxOfOrNull { it.lineNo } ?: 0) + 1, plan = 0, fact = 0, foreign = true, unit = d.item.unit,
                )
                val updated = line.copy(fact = line.fact + d.qty)
                byItem[d.item.id] = updated
                undoStack.addLast(Undoable(d.uuid, d.item.id, d.qty, d.markKey))
                return updated
            }
            is InvDecision.NotFound -> unknownValues.add(d.check.value!!)
            is InvDecision.DuplicateMark, is InvDecision.Rejected, is InvDecision.Foreign, is InvDecision.Over -> {}
        }
        return null
    }

    /** Запись не удалась: освободить зарезервированный код маркировки (скан можно повторить). */
    fun rollback(d: InvDecision) {
        if (d !is InvDecision.Count) return
        release(d)
        d.markKey?.let { marks.remove(it) }
    }

    /**
     * Событие правки строки товара: [qty] = null — «Обнулить строку» (reset_line), иначе «Задать количество» (set_qty).
     * null — строки нет, она не редактируется или значение то же.
     */
    fun editDraft(itemId: Long, qty: Long?, uuid: String, nowUtcMs: Long, elapsedMs: Long): EventDraft? {
        val l = byItem[itemId] ?: return null
        if (!l.editable) return null
        val target = qty ?: 0L
        require(target >= 0) { "qty < 0" }
        if (target == l.fact && qty != null) return null
        return EventDraft(
            uuid = uuid, kind = if (qty == null) EventKind.RESET_LINE else EventKind.SET_QTY, raw = "", itemId = itemId,
            qty = target, lineDelta = target - l.fact, lineId = l.extLineId, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs,
            source = "edit",
        )
    }

    /**
     * Правка записана: факт строки = новое значение. Сканы товара до правки больше не отменяются (на службе факт = правка
     * + сканы после неё — отмена прежнего скана факт бы не изменила); сама правка отменяется.
     */
    fun commitEdit(d: EventDraft): InvLine? {
        val itemId = d.itemId ?: return null
        val line = byItem[itemId] ?: return null
        val updated = line.copy(fact = line.fact + d.lineDelta)
        byItem[itemId] = updated
        undoStack.removeAll { it.itemId == itemId && it.kind == EventKind.SCAN }
        undoStack.addLast(Undoable(d.uuid, itemId, d.lineDelta, null, d.kind))
        return updated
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

    companion object {
        const val REASON_FOREIGN = "foreign_forbidden"
        const val REASON_OVER = "over_forbidden"
    }
}
