package uz.signa.tsd.data

import java.util.Locale
import kotlin.random.Random

/**
 * Демо-данные (режим без сервера): справочник 300 товаров, одна инвентаризация на 24 строки, два пользователя.
 * Коды товаров — по схеме пробника (tools/spike-tsd DemoData), поэтому для проверки на ТСД годится его страница
 * test-barcodes.html (строки 1–300):
 *  - EAN-13: 478 (префикс GS1 Узбекистана) + 0000 + номер (5 знаков) + контрольная цифра;
 *  - Code128: «SG» + 8 цифр номера (внутренний код);
 *  - код маркировки DataMatrix: (01) «0» + EAN-13, (21) 13 знаков, (91), (92) — находит товар по GTIN.
 * Названия, склад, номер задания — данные (как придут из Excel/1С), не тексты интерфейса.
 */
object DemoSeed {
    const val ITEMS = 300
    const val TASK_LINES = 24
    const val DEMO_PIN = "1234"
    const val DEMO_BADGE = "SGU00001"
    const val WAREHOUSE = "Склад Чиланзар"
    const val TASK_NUMBER = "ИНВ-000045"

    private val products = listOf(
        "Молоко 3,2% 1 л", "Кефир 2,5% 900 мл", "Сметана 20% 400 г", "Творог 9% 200 г",
        "Масло сливочное 82,5% 180 г", "Сыр российский 45% весовой", "Йогурт питьевой клубника 290 г",
        "Ряженка 4% 500 мл", "Чай чёрный байховый 100 пак.", "Кофе растворимый сублимированный 95 г",
        "Сахар-песок 1 кг", "Мука пшеничная высший сорт 2 кг", "Рис девзира 1 кг", "Масло подсолнечное рафинированное 1 л",
        "Макароны спагетти 400 г", "Гречка ядрица 900 г", "Соль поваренная йодированная 1 кг",
        "Вода питьевая негазированная 1,5 л", "Сок яблочный осветлённый 1 л", "Печенье затяжное 300 г",
    )
    private val brands = listOf("Nestle", "Musaffo", "Lactel", "Bonus", "Oila", "Toza", "Sut", "Asl", "Yangi", "Baraka", "Nur", "Sharq", "Vodiy", "Dala", "Bahor")

    fun ean13(n: Int): String = ean13Body("4780000" + String.format(Locale.ROOT, "%05d", n))
    fun code128(n: Int): String = "SG" + String.format(Locale.ROOT, "%08d", n)

    fun ean13Body(body12: String): String {
        require(body12.length == 12 && body12.all { it.isDigit() })
        val sum = body12.mapIndexed { i, c -> (c - '0') * if (i % 2 == 0) 1 else 3 }.sum()
        return body12 + ((10 - sum % 10) % 10)
    }

    fun items(): List<ItemEntity> = (1..ITEMS).map { i ->
        ItemEntity(
            id = i.toLong(),
            code = String.format(Locale.ROOT, "00-%05d", i),
            article = String.format(Locale.ROOT, "ART-%05d", i),
            name = "${products[(i - 1) % products.size]} «${brands[((i - 1) / products.size) % brands.size]}»",
            usesMarking = i % 2 == 1,
        )
    }

    fun barcodes(): List<BarcodeEntity> = (1..ITEMS).flatMap { i ->
        listOf(BarcodeEntity(ean13(i), i.toLong()), BarcodeEntity(code128(i), i.toLong()))
    }

    fun plans(): List<Long> {
        val rnd = Random(42)
        return (1..TASK_LINES).map { (1L + rnd.nextInt(24)) * uz.signa.tsd.domain.Qty.ONE }
    }

    fun users(): List<UserEntity> = listOf(
        UserEntity("7b0e2a52-6d0f-4a8e-9a51-3f7d2c1b0a01", "Алишер Каримов", "picker", Pin.hash(DEMO_PIN), Pin.badgeHash(DEMO_BADGE), "ru"),
        UserEntity("7b0e2a52-6d0f-4a8e-9a51-3f7d2c1b0a02", "Дилноза Юсупова", "picker", Pin.hash("5678"), null, "uz"),
    )
}
