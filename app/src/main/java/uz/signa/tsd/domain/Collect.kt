package uz.signa.tsd.domain

import uz.signa.tsd.codes.CodeCheck
import uz.signa.tsd.codes.CodeKind

/** Собранный код: value — что уйдёт в справочник (для кода маркировки — GTIN), count — сколько собрано, в тысячных (Qty). */
data class CollectEntry(val value: String, val type: String, val itemId: Long?, val itemName: String?, val count: Long, val unit: MeasureUnit = MeasureUnit.NONE)

sealed interface CollectDecision {
    val uuid: String
    val check: CodeCheck
    /** Количество: 1 или введённое после скана. */
    val units: Long get() = Qty.ONE

    /** Код уже привязан к товару справочника. */
    data class Known(override val uuid: String, override val check: CodeCheck, val item: CatalogItem, override val units: Long = Qty.ONE) : CollectDecision
    /** Код прошёл фильтр, товара нет — в список «Без товара» (свободного ввода названия нет, lite-scope.md). */
    data class Unbound(override val uuid: String, override val check: CodeCheck, override val units: Long = Qty.ONE) : CollectDecision
    data class Rejected(override val uuid: String, override val check: CodeCheck) : CollectDecision
}

/** Сбор штрихкодов — чистая логика (главный поток). Порядок записей — порядок первого скана. */
class CollectSession(val catalog: Catalog, entries: Collection<CollectEntry> = emptyList()) {
    private val byValue = LinkedHashMap<String, CollectEntry>().apply { for (e in entries) put(e.value, e) }

    /** Последний скан этого сеанса экрана — его можно отменить (один шаг за раз). */
    private val undoStack = ArrayDeque<CollectDecision>()

    val entries: Collection<CollectEntry> get() = byValue.values
    val withItem: List<CollectEntry> get() = byValue.values.filter { it.itemId != null }
    val unbound: List<CollectEntry> get() = byValue.values.filter { it.itemId == null }

    fun decide(check: CodeCheck, uuid: String, units: Long = Qty.ONE): CollectDecision {
        if (!check.ok) return CollectDecision.Rejected(uuid, check)
        val item = catalog.find(check.value!!)
        val n = if (check.kind == CodeKind.Marking) Qty.ONE else units // код маркировки — одна пачка
        return if (item != null) CollectDecision.Known(uuid, check, item, n) else CollectDecision.Unbound(uuid, check, n)
    }

    fun draft(d: CollectDecision, raw: String, source: String, nowUtcMs: Long, elapsedMs: Long, wireType: String? = null): EventDraft {
        val c = d.check
        return when (d) {
            is CollectDecision.Known -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id, qty = d.units, units = d.units,
                marking = c.markingCode, serial = c.serial, counted = true, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
                wireType = wireType,
            )
            is CollectDecision.Unbound -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, qty = d.units, units = d.units,
                marking = c.markingCode, serial = c.serial, counted = true, reason = "no_item",
                deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source, wireType = wireType,
            )
            is CollectDecision.Rejected -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, reason = c.reason, syncable = false,
                deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
            )
        }
    }

    fun commit(d: CollectDecision): CollectEntry? {
        val value = d.check.value ?: return null
        val item = (d as? CollectDecision.Known)?.item
        if (d is CollectDecision.Rejected) return null
        val old = byValue[value]
        val e = old?.copy(count = old.count + d.units)
            ?: CollectEntry(value, d.check.type ?: "", item?.id, item?.name, d.units, item?.unit ?: MeasureUnit.NONE)
        byValue[value] = e
        undoStack.addLast(d)
        return e
    }

    fun peekUndo(): CollectDecision? = undoStack.lastOrNull()

    fun undoDraft(d: CollectDecision, uuid: String, nowUtcMs: Long, elapsedMs: Long): EventDraft = EventDraft(
        uuid = uuid, kind = EventKind.UNDO, raw = "", undoOf = d.uuid, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = "undo",
    )

    /** Отмена записана: количество назад; кода больше нет — строка убирается. */
    fun commitUndo(d: CollectDecision) {
        if (!undoStack.remove(d)) return
        val value = d.check.value ?: return
        val old = byValue[value] ?: return
        val left = old.count - d.units
        if (left > 0) byValue[value] = old.copy(count = left) else byValue.remove(value)
    }

    val codes: Int get() = byValue.size
    val withItemCount: Int get() = byValue.values.count { it.itemId != null }
    val unboundCount: Int get() = byValue.values.count { it.itemId == null }
}
