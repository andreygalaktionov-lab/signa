package uz.signa.spike.data

import java.util.Locale
import kotlin.random.Random

/**
 * Демо-данные отбора: 300 строк. Штрихкод строки детерминирован (по номеру): 478 (префикс GS1 Узбекистана) +
 * 0000 + номер строки (5 знаков) + контрольная цифра. Те же коды рисует test-barcodes.html — их можно сканировать
 * с экрана компьютера. Названия — данные (как придут из 1С/Excel), не тексты интерфейса.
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
                plan = 1 + rnd.nextInt(10),
                fact = 0,
            )
        }
    }
}
