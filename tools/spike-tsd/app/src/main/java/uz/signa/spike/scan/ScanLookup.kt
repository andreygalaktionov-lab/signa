package uz.signa.spike.scan

/** Тип кода скана — по содержимому (рассылки сканеров символику передают не всегда). */
enum class CodeType { EAN13, CODE128, DATAMATRIX, UNKNOWN }

/** Итог поиска: тип кода, строка (null — не найдена), GTIN и серийный номер (для кода маркировки). */
data class Resolved(val type: CodeType, val lineId: Int?, val gtin: String? = null, val serial: String? = null)

/**
 * Поиск строки отбора по скану, три пути для одной строки:
 *  - EAN-13 строки;
 *  - Code128 строки (свой код, например «SG00000001»);
 *  - код маркировки GS1 DataMatrix: (01) GTIN-14 = «0» + EAN-13 строки, (21) серийный номер.
 * Вход — код после [Gs.normalize] (AIM ]d2 отрезан, заменители GS → 0x1D). Код маркировки без GS тоже находится:
 * GTIN — всегда первые 16 знаков «01» + 14 цифр.
 */
class LineIndex(lines: List<Entry>) {
    data class Entry(val id: Int, val ean13: String, val code128: String)

    private val byEan = HashMap<String, Int>(lines.size * 2)
    private val byCode128 = HashMap<String, Int>(lines.size * 2)

    init {
        for (l in lines) {
            byEan[l.ean13] = l.id
            byCode128[l.code128] = l.id
        }
    }

    fun resolve(code: String): Resolved {
        if (isEan13(code)) return Resolved(CodeType.EAN13, byEan[code])
        if (isMarking(code)) {
            val gtin = code.substring(2, 16)
            val ean = if (gtin[0] == '0') gtin.substring(1) else null
            val serial = Gs1.value(Gs1.parse(code), "21")
            return Resolved(CodeType.DATAMATRIX, ean?.let { byEan[it] }, gtin, serial)
        }
        val id = byCode128[code]
        return Resolved(if (id != null) CodeType.CODE128 else CodeType.UNKNOWN, id)
    }

    companion object {
        fun isEan13(code: String): Boolean = code.length == 13 && code.all { it in '0'..'9' }

        /** «01» + 14 цифр и что-то дальше (21…): код маркировки, а не голый GTIN. */
        fun isMarking(code: String): Boolean =
            code.length > 16 && code.startsWith("01") && (2 until 16).all { code[it] in '0'..'9' }
    }
}
