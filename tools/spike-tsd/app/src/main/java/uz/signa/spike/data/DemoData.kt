package uz.signa.spike.data

import java.util.Locale
import kotlin.random.Random

/**
 * Демо-данные отбора: 300 строк. Коды строки детерминированы (по номеру) — те же рисует test-barcodes.html:
 *  - EAN-13: 478 (префикс GS1 Узбекистана) + 0000 + номер строки (5 знаков) + контрольная цифра;
 *  - Code128: «SG» + 8 цифр (номер строки);
 *  - код маркировки GS1 DataMatrix: (01) «0» + EAN-13, (21) серийный номер 13 знаков, GS, (91) 4 знака, GS, (92) 44 знака.
 * Названия — данные (как придут из 1С/Excel), не тексты интерфейса.
 */
object DemoData {
    const val LINES = 300

    private val products = listOf(
        "Молоко 3,2% 1 л", "Кефир 2,5% 900 мл", "Сметана 20% 400 г", "Творог 9% 200 г",
        "Масло сливочное 82,5% 180 г", "Сыр российский 45% весовой", "Йогурт питьевой клубника 290 г",
        "Ряженка 4% 500 мл", "Чай чёрный байховый 100 пак.", "Кофе растворимый сублимированный 95 г",
        "Сахар-песок 1 кг", "Мука пшеничная высший сорт 2 кг", "Рис девзира 1 кг", "Масло подсолнечное рафинированное 1 л",
        "Макароны спагетти 400 г", "Гречка ядрица 900 г", "Соль поваренная йодированная 1 кг",
        "Вода питьевая негазированная 1,5 л", "Сок яблочный осветлённый 1 л", "Печенье затяжное 300 г",
    )
    private val brands = listOf("Nestle", "Musaffo", "Lactel", "Bonus", "Oila", "Toza", "Sut", "Asl", "Yangi", "Baraka", "Nur", "Sharq", "Vodiy", "Dala", "Bahor")

    fun barcode(lineNo: Int): String = ean13("4780000" + String.format(Locale.ROOT, "%05d", lineNo))

    fun code128(lineNo: Int): String = "SG" + String.format(Locale.ROOT, "%08d", lineNo)

    /** GTIN-14 строки: «0» + EAN-13. */
    fun gtin14(lineNo: Int): String = "0" + barcode(lineNo)

    private const val SERIAL_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val CRYPTO_CHARS = SERIAL_CHARS + "+/="

    /**
     * Код маркировки строки с серийным номером [serial] (13 знаков) — как его присылает сканер: GS = 0x1D, без
     * ведущего FNC1. Хвост (91)/(92) детерминирован по серийному номеру.
     */
    fun marking(lineNo: Int, serial: String): String {
        require(serial.length == 13)
        var x = serial.fold(lineNo.toLong()) { h, c -> h * 31 + c.code } and 0x7FFF_FFFF
        fun next(alphabet: String): Char {
            x = (x * 1103515245 + 12345) and 0x7FFF_FFFF
            return alphabet[((x shr 8) % alphabet.length).toInt()]
        }
        val k91 = String(CharArray(4) { next(SERIAL_CHARS) })
        val k92 = String(CharArray(44) { next(CRYPTO_CHARS) })
        return "01" + gtin14(lineNo) + "21" + serial + '\u001D' + "91" + k91 + '\u001D' + "92" + k92
    }

    /** Серийный номер 13 знаков из числа (для тест-пачки: run — номер запуска, i — номер скана). */
    fun serial(run: Long, i: Int): String {
        var v = run * 1_000_003L + i
        val b = CharArray(13)
        for (k in 12 downTo 0) {
            b[k] = SERIAL_CHARS[(v % SERIAL_CHARS.length).toInt()]
            v /= SERIAL_CHARS.length
        }
        return String(b)
    }

    /** 12 цифр → EAN-13 с контрольной цифрой. */
    fun ean13(body12: String): String {
        require(body12.length == 12 && body12.all { it.isDigit() })
        val sum = body12.mapIndexed { i, c -> (c - '0') * if (i % 2 == 0) 1 else 3 }.sum()
        return body12 + ((10 - sum % 10) % 10)
    }

    fun generate(n: Int = LINES): List<LineEntity> {
        val rnd = Random(42)
        return (1..n).map { i ->
            LineEntity(
                id = i,
                name = "${products[(i - 1) % products.size]} «${brands[((i - 1) / products.size) % brands.size]}»",
                article = String.format(Locale.ROOT, "ART-%05d", i),
                barcode = barcode(i),
                code128 = code128(i),
                plan = 1 + rnd.nextInt(10),
                fact = 0,
            )
        }
    }
}
