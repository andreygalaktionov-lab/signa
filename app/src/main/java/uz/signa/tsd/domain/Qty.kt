package uz.signa.tsd.domain

import java.math.BigDecimal
import java.math.RoundingMode

/**
 * Количество на ТСД — целое число тысячных (1,5 кг = 1500): точно, как numeric(15,3) на службе, без double. Так хранятся
 * план, факт, вклад события, коэффициент упаковки и единицы скана — в базе, в памяти и в очереди. Перевод в вид «1.5» —
 * только на экране и в JSON.
 */
object Qty {
    /** Одна единица. */
    const val ONE = 1000L

    fun of(d: BigDecimal): Long = d.movePointRight(3).setScale(0, RoundingMode.HALF_UP).toLong()

    /** «12», «1.5» — и для экрана, и для службы. */
    fun text(q: Long): String = if (q % ONE == 0L) (q / ONE).toString() else BigDecimal.valueOf(q, 3).stripTrailingZeros().toPlainString()

    /** Для экрана: у мерного товара — с единицей («1.5 кг»); у штучного единица ничего не добавляет. */
    fun show(q: Long, unit: MeasureUnit): String = if (unit.measured) text(q) + " " + unit.name else text(q)

    /** Произведение двух количеств (коэффициент × число упаковок). */
    fun times(a: Long, b: Long): Long =
        if (a % ONE == 0L && b == ONE) a else BigDecimal.valueOf(a, 3).multiply(BigDecimal.valueOf(b, 3)).let(::of)
}

/** Единица товара. [measured] — признак из 1С; без него (товары из Excel) решает название. */
data class MeasureUnit(val name: String, val measured: Boolean = Units.measured(name)) {
    companion object {
        val NONE = MeasureUnit("")
        fun of(name: String, measured: Boolean?) = MeasureUnit(name, measured ?: Units.measured(name))
    }
}

/**
 * Единица товара — из Excel или из 1С; только она решает, бывает ли количество дробным (решение владельца 29.12.2026).
 * Тот же список мерных единиц — у службы (CellParse.BaseUnits).
 */
object Units {
    private val MEASURED = setOf(
        "кг", "килограмм", "kg", "kilogramm", "г", "гр", "грамм", "g", "gr", "gramm", "т", "тонна", "tonna",
        "м", "метр", "m", "metr", "пм", "погм", "м2", "м3", "m2", "m3", "л", "литр", "l", "litr",
    )

    private fun norm(u: String) = u.lowercase().filter { it.isLetterOrDigit() }

    /** Взвешивают или отмеряют: можно «1.5», а «скан = +1» неверен — количество спрашиваем всегда. Остальное — только целые. */
    fun measured(unit: String) = norm(unit) in MEASURED
}
