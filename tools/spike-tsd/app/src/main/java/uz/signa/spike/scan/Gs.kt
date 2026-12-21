package uz.signa.spike.scan

/**
 * Разделитель GS (0x1D) в кодах маркировки. Порт normalizeGs из VTcloud (frontend/src/lib/gs1.ts):
 * текстовые заменители (⟨GS⟩, <GS>, {GS}, \x1d, \u001d, ~, |) → GS, префикс AIM (]d2, ]C1, ]Q3) — вон,
 * FNC1 как «è» (0xE8) в начале — вон, повторные GS — один.
 * Ctrl+] со «сканера-клавиатуры» превращается в GS ещё в KeyboardWedge.
 * Восстановление GS по шаблонам ЧЗ (без разделителя) в пробник не перенесено — это логика продукта.
 */
object Gs {
    const val GS = '\u001D'
    private const val GS_S = GS.toString()

    private val SUBSTITUTES = listOf("⟨GS⟩", "<GS>", "{GS}", "\\x1d", "\\x1D", "\\u001d", "\\u001D")

    fun normalize(raw: String): String {
        var s = raw
        for (t in SUBSTITUTES) s = s.replace(t, GS_S)
        s = s.replace('~', GS).replace('|', GS)
        if (s.length >= 3 && s[0] == ']' && s[1].isLetter() && s[2].isDigit()) s = s.substring(3)
        while (s.startsWith('è')) s = s.substring(1)
        while (s.contains(GS_S + GS_S)) s = s.replace(GS_S + GS_S, GS_S)
        return s
    }

    /** Знак GS в списках кодов камеры: U+241D (␝). */
    const val GS_MARK = "\u241D"

    /** Строка для показа человеку: управляющие символы видны (GS → ⟨GS⟩, \r, \n, прочие — \xNN). */
    fun visible(s: String, gsMark: String = "⟨GS⟩"): String {
        val b = StringBuilder(s.length + 8)
        for (c in s) {
            when {
                c == GS -> b.append(gsMark)
                c == '\r' -> b.append("\\r")
                c == '\n' -> b.append("\\n")
                c == '\t' -> b.append("\\t")
                c.code < 0x20 || c.code == 0x7F -> b.append(String.format(java.util.Locale.ROOT, "\\x%02X", c.code))
                else -> b.append(c)
            }
        }
        return b.toString()
    }
}
