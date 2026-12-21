package uz.signa.tsd.scan

/**
 * Разделитель GS (0x1D) в кодах маркировки: нормализация и восстановление. Порт пробника (uz.signa.spike.scan.Gs),
 * согласованный со службой (service/src/Signa.Exchange/Codes/BarcodeValidator.cs), чтобы фильтр кодов на ТСД и на
 * службе давал один и тот же итог:
 *  - префикс AIM (]d2, ]C1, ]Q3 …) отрезается и возвращается отдельно — по нему фильтр узнаёт символику;
 *  - текстовые заменители (⟨GS⟩, <GS>, {GS}, \x1d, \u001d) → GS; ~ и | → GS только в строке вида GS1
 *    («01» + 14 цифр в начале) — иначе это знаки внутреннего кода (так же на службе);
 *  - ведущий GS (так отдаёт ML Kit) и FNC1 как «è» (старые сканеры) отрезаются, признак GS1 — в [Normalized.gs1];
 *  - повторные GS — один;
 *  - код маркировки без единого GS (сканер потерял разделители) восстанавливается по шаблонам — [restore].
 * Ctrl+] со «сканера-клавиатуры» превращается в GS ещё в [KeyboardWedge].
 * iData K3S (проверено): рассылка SCANRESULT, ключ value; DataMatrix приходит с GS между полями, без ведущего GS.
 */
object Gs {
    const val GS = '\u001D'
    private const val GS_S = GS.toString()

    /** Код после нормализации. aim — идентификатор символики без «]» (например «d2»), если сканер его прислал. */
    data class Normalized(val text: String, val aim: String?, val gs1: Boolean)

    fun normalize(raw: String, restoreGs: Boolean = true): Normalized {
        var s = raw.trim(' ', '\t', '\r', '\n')
        var aim: String? = null
        if (s.length >= 3 && s[0] == ']' && isAsciiLetter(s[1]) && s[2] in '0'..'9') {
            aim = s.substring(1, 3)
            s = s.substring(3)
        }
        if (s.indexOf('<') >= 0 || s.indexOf('{') >= 0 || s.indexOf('⟨') >= 0 || s.indexOf('\\') >= 0) {
            s = s.replace("<GS>", GS_S, ignoreCase = true)
                .replace("{GS}", GS_S, ignoreCase = true)
                .replace("⟨GS⟩", GS_S)
                .replace("\\x1d", GS_S, ignoreCase = true)
                .replace("\\u001d", GS_S, ignoreCase = true)
        }
        if ((s.indexOf('~') >= 0 || s.indexOf('|') >= 0) && startsWithGtin(s.trimStart(GS))) {
            s = s.replace('~', GS).replace('|', GS)
        }
        while (s.contains(GS_S + GS_S)) s = s.replace(GS_S + GS_S, GS_S)
        var gs1 = false
        if (s.isNotEmpty() && s[0] == GS) gs1 = true
        else if (s.length > 1 && s[0] == 'è' && s[1] in '0'..'9') { gs1 = true; s = s.substring(1) }
        s = s.trimStart(GS)
        if (restoreGs) s = restore(s)
        return Normalized(s, aim, gs1)
    }

    /**
     * Восстановление GS в коде маркировки, где сканер его потерял (нет ни одного GS). Только точные шаблоны —
     * серийный номер (21) 13 знаков (эвристика пробника), длина строки задана целиком, так что обычный код не задет:
     *  - 01 + GTIN-14 + 21 + 13 + 91 + 4 + 92 + 44 (83 знака; ASL Belgisi / ЧЗ, табак, вода, молоко с крипто-хвостом);
     *  - 01 + GTIN-14 + 21 + 13 + 93 + 4 (37 знаков; короткий крипто-хвост).
     * Иначе строка не меняется (служба тогда читает серийный номер до конца строки).
     */
    fun restore(s: String): String {
        if (s.indexOf(GS) >= 0 || !startsWithGtin(s) || s.length < 18 || s[16] != '2' || s[17] != '1') return s
        val serialEnd = 18 + 13
        return when {
            s.length == 83 && s.startsWith("91", serialEnd) && s.startsWith("92", serialEnd + 6) ->
                s.substring(0, serialEnd) + GS + s.substring(serialEnd, serialEnd + 6) + GS + s.substring(serialEnd + 6)
            s.length == 37 && s.startsWith("93", serialEnd) ->
                s.substring(0, serialEnd) + GS + s.substring(serialEnd)
            else -> s
        }
    }

    /** «01» + 14 цифр в начале строки. */
    fun startsWithGtin(s: String): Boolean {
        if (s.length < 16 || s[0] != '0' || s[1] != '1') return false
        for (i in 2 until 16) if (s[i] !in '0'..'9') return false
        return true
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    /** Знак GS в списках кодов: U+241D (␝). */
    const val GS_MARK = "␝"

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
