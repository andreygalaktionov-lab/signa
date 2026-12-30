package uz.signa.tsd.domain

import uz.signa.tsd.codes.BarcodeValidator
import uz.signa.tsd.codes.CodeCheck
import uz.signa.tsd.codes.CodeKind
import uz.signa.tsd.codes.Symbology
import uz.signa.tsd.scan.ScanCode

/** Товар справочника (данные из Excel/1С — названия не переводятся). */
data class CatalogItem(val id: Long, val code: String, val article: String, val name: String, val usesMarking: Boolean, val barcode: String,
    /** Единица товара («шт», «кг»); пусто — не указана. */
    val unit: MeasureUnit = MeasureUnit.NONE)

/** Один из товаров общего штрихкода: factor — сколько единиц этого товара даёт код, в тысячных. */
data class BarcodeOwner(val itemId: Long, val factor: Long = Qty.ONE)

/**
 * Справочник в памяти: штрихкод (barcode.value, канонический вид — как CodeCheck.value) → товар. Поиск скана — одно
 * обращение к HashMap на главном потоке, без базы. [shared] — коды, которые подходят нескольким товарам (редкость): в
 * barcodes у них первый владелец, остальные здесь.
 */
class Catalog(
    items: Collection<CatalogItem>, barcodes: Map<String, Long>, factors: Map<String, Long> = emptyMap(),
    private val shared: Map<String, List<BarcodeOwner>> = emptyMap(),
) {
    private val byId = HashMap<Long, CatalogItem>(items.size * 2).apply { for (i in items) put(i.id, i) }
    private val byValue = HashMap(barcodes)
    /** Сколько единиц товара в упаковке штрихкода, в тысячных (нет в карте — одна). */
    private val factorByValue = HashMap(factors)

    fun item(id: Long): CatalogItem? = byId[id]
    fun find(value: String): CatalogItem? = byValue[value]?.let { byId[it] }
    fun factor(value: String): Long = factorByValue[value] ?: Qty.ONE
    fun factor(value: String, itemId: Long): Long = shared[value]?.firstOrNull { it.itemId == itemId }?.factor ?: factor(value)

    /** Товары, из которых надо выбрать; пусто — код ведёт к одному товару (или неизвестен). */
    fun choices(value: String): List<CatalogItem> =
        shared[value]?.mapNotNull { byId[it.itemId] }?.takeIf { it.size > 1 }.orEmpty()

    /** Мерный товар по штрихкоду самого товара: количество надо спросить. Мешок 25 кг — упаковка, он прибавляет 25 сразу. */
    fun needsQty(value: String): Boolean = factor(value) == Qty.ONE && find(value)?.unit?.measured == true
    fun needsQty(value: String, item: CatalogItem): Boolean = factor(value, item.id) == Qty.ONE && item.unit.measured
    val size: Int get() = byId.size

    /** Поиск по названию, артикулу, коду или штрихкоду (без учёта регистра; для «Найти товар»). */
    fun search(query: String, limit: Int = 50): List<CatalogItem> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        choices(query.trim()).takeIf { it.isNotEmpty() }?.let { return it }
        find(query.trim())?.let { return listOf(it) }
        return byId.values.asSequence()
            .filter { it.name.lowercase().contains(q) || it.article.lowercase().contains(q) || it.code.lowercase().contains(q) || it.barcode.contains(q) }
            .sortedBy { it.name }
            .take(limit)
            .toList()
    }
}

/** Код со сканера/камеры → проверка фильтром (тот же, что на службе). Символика — из AIM или формата камеры. */
object CodeInput {
    fun check(code: ScanCode): CodeCheck {
        var sym = symbology(code.format)
        var gs1 = code.gs1
        val aim = code.aim
        if (aim != null && aim.length == 2) {
            val r = BarcodeValidator.fromAim(aim[0], aim[1], sym, gs1)
            sym = r.first; gs1 = r.second
        }
        return BarcodeValidator.check(code.text, sym, gs1)
    }

    /** Формат ML Kit (имена — как в CameraActivity) → символика фильтра. */
    fun symbology(format: String?): Symbology = when (format) {
        null -> Symbology.Unknown
        "DATA_MATRIX" -> Symbology.DataMatrix
        "EAN_13" -> Symbology.Ean13
        "EAN_8" -> Symbology.Ean8
        "UPC_A" -> Symbology.UpcA
        "UPC_E" -> Symbology.UpcE
        "ITF" -> Symbology.Itf
        "CODE_128" -> Symbology.Code128
        "QR_CODE" -> Symbology.Qr
        else -> Symbology.Other
    }

    /**
     * Ключ уникальности кода маркировки: GTIN + серийный номер. Один и тот же код с GS и без (разные сканеры) даёт
     * один ключ — повтор пачки не проскочит. null — не код маркировки.
     */
    fun markKey(c: CodeCheck): String? =
        if (c.ok && c.kind == CodeKind.Marking && c.gtin != null && c.serial != null) c.gtin + '\u001D' + c.serial else null

    /**
     * Символика для службы (code_type контракта): по AIM сканера или формату камеры; служба проверяет код тем же
     * фильтром с этой символикой. null — неизвестно (служба определит по содержимому).
     */
    fun wireType(code: ScanCode): String? {
        var sym = symbology(code.format)
        var gs1 = code.gs1
        val aim = code.aim
        if (aim != null && aim.length == 2) {
            val r = BarcodeValidator.fromAim(aim[0], aim[1], sym, gs1)
            sym = r.first; gs1 = r.second
        }
        return when (sym) {
            Symbology.Ean13 -> "ean13"
            Symbology.Ean8 -> "ean8"
            Symbology.UpcA -> "upca"
            Symbology.UpcE -> "upce"
            Symbology.Itf -> "itf"
            Symbology.Code128 -> if (gs1) "gs1_128" else "code128"
            Symbology.Gs1_128 -> "gs1_128"
            Symbology.DataMatrix -> "datamatrix"
            Symbology.Qr -> "qr"
            Symbology.Unknown -> null
            else -> "other"
        }
    }

    /** Подпись вида кода для списка («чип»). */
    fun typeLabel(type: String?): String = when (type) {
        "ean13" -> "EAN-13"
        "ean8" -> "EAN-8"
        "upca" -> "UPC-A"
        "upce" -> "UPC-E"
        "gtin14" -> "ITF-14"
        "gs1" -> "GS1"
        "marking" -> "DataMatrix"
        "internal" -> "Code128"
        else -> "?"
    }
}
