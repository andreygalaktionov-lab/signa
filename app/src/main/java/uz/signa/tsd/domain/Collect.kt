package uz.signa.tsd.domain

import uz.signa.tsd.codes.CodeCheck

/** Собранный код: value — что уйдёт в справочник (для кода маркировки — GTIN), count — сколько раз отсканирован. */
data class CollectEntry(val value: String, val type: String, val itemId: Long?, val itemName: String?, val count: Int)

sealed interface CollectDecision {
    val uuid: String
    val check: CodeCheck

    /** Код уже привязан к товару справочника. */
    data class Known(override val uuid: String, override val check: CodeCheck, val item: CatalogItem) : CollectDecision
    /** Код прошёл фильтр, товара нет — в список «Без товара» (свободного ввода названия нет, lite-scope.md). */
    data class Unbound(override val uuid: String, override val check: CodeCheck) : CollectDecision
    data class Rejected(override val uuid: String, override val check: CodeCheck) : CollectDecision
}

/** Сбор штрихкодов — чистая логика (главный поток). Порядок записей — порядок первого скана. */
class CollectSession(val catalog: Catalog, entries: Collection<CollectEntry> = emptyList()) {
    private val byValue = LinkedHashMap<String, CollectEntry>().apply { for (e in entries) put(e.value, e) }

    val entries: Collection<CollectEntry> get() = byValue.values
    val withItem: List<CollectEntry> get() = byValue.values.filter { it.itemId != null }
    val unbound: List<CollectEntry> get() = byValue.values.filter { it.itemId == null }

    fun decide(check: CodeCheck, uuid: String): CollectDecision {
        if (!check.ok) return CollectDecision.Rejected(uuid, check)
        val item = catalog.find(check.value!!)
        return if (item != null) CollectDecision.Known(uuid, check, item) else CollectDecision.Unbound(uuid, check)
    }

    fun draft(d: CollectDecision, raw: String, source: String, nowUtcMs: Long, elapsedMs: Long, wireType: String? = null): EventDraft {
        val c = d.check
        return when (d) {
            is CollectDecision.Known -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, itemId = d.item.id, qty = 1,
                marking = c.markingCode, serial = c.serial, counted = true, deviceTimeUtcMs = nowUtcMs, elapsedMs = elapsedMs, source = source,
                wireType = wireType,
            )
            is CollectDecision.Unbound -> EventDraft(
                uuid = d.uuid, kind = EventKind.SCAN, raw = raw, codeType = c.type, value = c.value, qty = 1,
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
        val e = old?.copy(count = old.count + 1)
            ?: CollectEntry(value, d.check.type ?: "", item?.id, item?.name, 1)
        byValue[value] = e
        return e
    }

    val codes: Int get() = byValue.size
    val withItemCount: Int get() = byValue.values.count { it.itemId != null }
    val unboundCount: Int get() = byValue.values.count { it.itemId == null }
}
