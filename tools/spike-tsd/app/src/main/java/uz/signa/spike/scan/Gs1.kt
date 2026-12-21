package uz.signa.spike.scan

/**
 * Разбор кода GS1 (DataMatrix маркировки) на элементы AI для показа и поиска строки.
 * Вход — строка после [Gs.normalize]: разделитель GS (0x1D) между полями переменной длины, без AIM-префикса.
 * Поддержан и вид HRI «(01)…(21)…» (так отдаёт zxing-cpp в режиме HRI и пишут люди).
 *
 * Код без GS (сканер потерял разделители): поля переменной длины читаются по правилу кодов маркировки —
 * серийный номер (21) 13 знаков, если дальше идёт 91/93, и (91) 4 знака, если дальше идёт 92. Это эвристика
 * пробника; в продукте восстановление GS — по шаблонам товарных групп.
 */
object Gs1 {
    data class Element(val ai: String, val value: String)

    /** AI фиксированной длины → длина значения. */
    private val FIXED = mapOf(
        "00" to 18, "01" to 14, "02" to 14, "03" to 14,
        "11" to 6, "12" to 6, "13" to 6, "15" to 6, "16" to 6, "17" to 6, "20" to 2,
    )

    /** AI переменной длины → максимальная длина значения. */
    private val VARIABLE = mapOf("10" to 20, "21" to 20, "22" to 20, "240" to 30, "241" to 30) +
        (91..99).associate { it.toString() to 90 }

    fun parse(code: String): List<Element> {
        if (code.startsWith("(")) return parseHri(code)
        val s = code
        val noGs = s.indexOf(Gs.GS) < 0
        val out = ArrayList<Element>(6)
        var i = 0
        while (i < s.length) {
            if (s[i] == Gs.GS) { i++; continue }
            val ai = aiAt(s, i)
            if (ai == null) {
                out += Element("?", s.substring(i))
                break
            }
            i += ai.length
            val fixed = fixedLength(ai)
            if (fixed != null) {
                val end = minOf(s.length, i + fixed)
                out += Element(ai, s.substring(i, end))
                i = end
                continue
            }
            val max = VARIABLE[ai] ?: 90
            var end = s.indexOf(Gs.GS, i).let { if (it < 0) s.length else it }
            if (noGs) end = guessEnd(s, i, ai) ?: end
            end = minOf(end, i + max, s.length)
            out += Element(ai, s.substring(i, end))
            i = end
        }
        return out
    }

    fun value(elements: List<Element>, ai: String): String? = elements.firstOrNull { it.ai == ai }?.value

    /** Строка для показа: «01 04780000000017 · 21 abc… · 91 EE07 · 92 …». */
    fun describe(code: String, maxValue: Int = 16): String =
        parse(code).joinToString(" · ") { e ->
            val v = if (e.value.length > maxValue) e.value.take(maxValue) + "…" else e.value
            "${e.ai} ${Gs.visible(v)}"
        }

    private fun aiAt(s: String, i: Int): String? {
        if (i + 2 > s.length) return null
        val two = s.substring(i, i + 2)
        if (!two.all { it.isDigit() }) return null
        if (two in FIXED || two in VARIABLE) return two
        if (i + 3 <= s.length) {
            val three = s.substring(i, i + 3)
            if (three in VARIABLE) return three
        }
        if (i + 4 <= s.length) {
            val four = s.substring(i, i + 4)
            if (four.all { it.isDigit() } && fixedLength(four) != null) return four
        }
        return null
    }

    private fun fixedLength(ai: String): Int? {
        FIXED[ai]?.let { return it }
        // 31xx–36xx (меры с позицией запятой) и 8005 — 6 цифр.
        if (ai.length == 4 && (ai[0] == '3' && ai[1] in '1'..'6' || ai == "8005")) return 6
        return null
    }

    private fun guessEnd(s: String, start: Int, ai: String): Int? = when (ai) {
        "21" -> (start + 13).takeIf { it + 2 <= s.length && s.startsWith("9", it) && (s[it + 1] == '1' || s[it + 1] == '3') }
        "91" -> (start + 4).takeIf { it + 2 <= s.length && s.startsWith("92", it) }
        else -> null
    }

    private fun parseHri(s: String): List<Element> {
        val out = ArrayList<Element>(6)
        var i = 0
        while (i < s.length) {
            if (s[i] != '(') { out += Element("?", s.substring(i)); break }
            val close = s.indexOf(')', i)
            if (close < 0) { out += Element("?", s.substring(i)); break }
            val ai = s.substring(i + 1, close)
            val next = s.indexOf('(', close + 1).let { if (it < 0) s.length else it }
            out += Element(ai, s.substring(close + 1, next))
            i = next
        }
        return out
    }
}
