package uz.signa.tsd.codes

/**
 * Фильтр мусорных кодов (docs/spec/lite-scope.md) — построчный порт службы
 * service/src/Signa.Exchange/Codes/BarcodeValidator.cs. Поведение обязано совпадать: ТСД проверяет код сразу после
 * скана (без сети), служба — повторно при приёме. Тесты — те же случаи и тот же корпус VTcloud, что у службы
 * (BarcodeValidatorTest). Меняется правило — меняются оба файла и оба теста.
 */
enum class Symbology { Unknown, Ean13, Ean8, UpcA, UpcE, Itf, Code128, Gs1_128, DataMatrix, Qr, Other }

/** Что за код: штрихкод товара (GTIN), внутренний код (Code128 и т. п.) или код маркировки (GS1 с серийным номером). */
enum class CodeKind { Gtin, Internal, Marking }

/** Правила фильтра (профиль «Сбор ШК — строгий» по умолчанию). */
data class BarcodeRules(
    val allowQr: Boolean = false,
    val allowNonGs1DataMatrix: Boolean = false,
    val minLength: Int = 4,
    val maxLength: Int = 48,
) {
    companion object {
        val STRICT = BarcodeRules()
    }
}

/**
 * Результат проверки. ok — код принят: value — что хранить и искать в barcode.value (GTIN в каноническом виде или
 * внутренний код как есть). reason — ключ причины отказа, warning — ключ предупреждения (ключи — как на службе).
 */
data class CodeCheck(
    val ok: Boolean,
    val reason: String? = null,
    val warning: String? = null,
    val kind: CodeKind = CodeKind.Gtin,
    val value: String? = null,
    val gtin: String? = null,
    val serial: String? = null,
    /** Код маркировки без ведущего FNC1/GS и префикса символики, разделители — GS (0x1D). */
    val markingCode: String? = null,
    /** Распознанный вид: ean13, ean8, upca, upce, gtin14, gs1, marking, internal. */
    val type: String? = null,
) {
    companion object {
        internal fun reject(reason: String) = CodeCheck(ok = false, reason = reason)
    }
}

object BarcodeValidator {
    const val GS = '\u001D'

    object Reasons {
        const val EMPTY = "code.empty"
        const val QR = "code.qr"
        const val URL = "code.url"
        const val TEXT = "code.text"
        const val CHECK_DIGIT = "code.check_digit"
        const val LENGTH = "code.length"
        const val NOT_GS1 = "code.not_gs1"
        const val SSCC = "code.sscc"
        const val TYPE_NOT_ALLOWED = "code.type"
        const val INTERNAL_STORE = "code.internal_store" // предупреждение
    }

    fun check(raw: String?, symbology: Symbology = Symbology.Unknown, gs1Flag: Boolean = false, rules: BarcodeRules = BarcodeRules.STRICT): CodeCheck {
        var sym = symbology
        var gs1 = gs1Flag
        var s = (raw ?: "").trim(' ', '\t', '\r', '\n')
        if (s.isEmpty()) return CodeCheck.reject(Reasons.EMPTY)

        // Префикс символики AIM (]d2, ]C1, ]Q3, ]E0 …) — его добавляют сканеры, если включено.
        if (s.length >= 3 && s[0] == ']' && isAsciiLetter(s[1]) && isAsciiDigit(s[2])) {
            val r = fromAim(s[1], s[2], sym, gs1)
            sym = r.first; gs1 = r.second
            s = s.substring(3)
        }

        if (sym == Symbology.Qr && !rules.allowQr) return CodeCheck.reject(Reasons.QR)
        if (looksLikeUrl(s)) return CodeCheck.reject(Reasons.URL)

        // Ведущий FNC1: ML Kit отдаёт GS первым символом, zxing-cpp — флаг gs1 без символа; старые сканеры — «è».
        s = normalizeGsTokens(s)
        if (s.isNotEmpty() && s[0] == GS) gs1 = true
        else if (s.length > 1 && s[0] == 'è' && isAsciiDigit(s[1])) { gs1 = true; s = s.substring(1) }
        if (s.isNotEmpty() && s[0] == '(') { val b = fromBracketed(s); if (b != null) { s = b; gs1 = true } }
        s = s.trimStart(GS)
        if (s.isEmpty()) return CodeCheck.reject(Reasons.EMPTY)

        if (!isPrintableAscii(s, allowGs = true)) return CodeCheck.reject(Reasons.TEXT)

        var gs1Like = gs1 || s.indexOf(GS) >= 0 ||
            ((sym == Symbology.DataMatrix || sym == Symbology.Gs1_128) && startsWithGtin(s)) ||
            (sym == Symbology.Unknown && startsWithGtin(s))
        if (sym == Symbology.Unknown && !gs1Like && s.length == 20 && s.startsWith("00") && isDigits(s))
            gs1Like = true // SSCC с AI 00 — отклоняется ниже как логистический код
        if (gs1Like) {
            val g = checkGs1(s)
            // Ведущий GS перед обычным EAN (так шлют некоторые сканеры): не GS1, а цифры — проверяем как EAN/UPC.
            if (g.reason == Reasons.NOT_GS1 && sym != Symbology.DataMatrix && s.indexOf(GS) < 0 && isDigits(s))
                return checkDigits(s, sym, rules)
            return g
        }

        if (sym == Symbology.DataMatrix && !rules.allowNonGs1DataMatrix) return CodeCheck.reject(Reasons.NOT_GS1)
        if (sym == Symbology.Other) return CodeCheck.reject(Reasons.TYPE_NOT_ALLOWED)

        if (isDigits(s)) return checkDigits(s, sym, rules)
        if (sym == Symbology.Ean13 || sym == Symbology.Ean8 || sym == Symbology.UpcA || sym == Symbology.UpcE || sym == Symbology.Itf)
            return CodeCheck.reject(Reasons.LENGTH)
        return checkInternal(s, rules)
    }

    /** Символика по идентификатору AIM (буква и модификатор) — как FromAim службы. */
    fun fromAim(c: Char, m: Char, current: Symbology, gs1: Boolean): Pair<Symbology, Boolean> = when {
        c == 'd' && (m == '2' || m == '5') -> Symbology.DataMatrix to true
        c == 'd' -> Symbology.DataMatrix to gs1
        c == 'C' && m == '1' -> Symbology.Gs1_128 to true
        c == 'C' -> (if (current == Symbology.Unknown) Symbology.Code128 else current) to gs1
        c == 'Q' && (m == '3' || m == '4') -> Symbology.Qr to true
        c == 'Q' -> Symbology.Qr to gs1
        c == 'E' && m == '4' -> Symbology.Ean8 to gs1
        c == 'E' -> (if (current == Symbology.Unknown) Symbology.Ean13 else current) to gs1
        c == 'I' -> Symbology.Itf to gs1
        c == 'e' -> current to true // GS1 DataBar
        else -> current to gs1
    }

    private fun checkGs1(s: String): CodeCheck {
        val ais = Gs1.tryParse(s) ?: return CodeCheck.reject(Reasons.NOT_GS1)
        if (ais.isNotEmpty() && ais[0].ai == "00") return CodeCheck.reject(Reasons.SSCC)
        // Код товара или маркировки: AI 01 + GTIN-14 в начале.
        if (ais.isEmpty() || ais[0].ai != "01") return CodeCheck.reject(Reasons.NOT_GS1)
        val gtin = ais[0].value
        if (!Gs1.checkDigitOk(gtin)) return CodeCheck.reject(Reasons.CHECK_DIGIT)
        val serial = ais.firstOrNull { it.ai == "21" }?.value
        val value = Gs1.canonical(gtin)
        if (serial != null) {
            return CodeCheck(
                ok = true, kind = CodeKind.Marking, type = "marking", value = value, gtin = gtin, serial = serial,
                markingCode = s.trimEnd(GS),
            )
        }
        return CodeCheck(ok = true, kind = CodeKind.Gtin, type = "gs1", value = value, gtin = gtin, warning = internalWarning(value))
    }

    private fun checkDigits(s: String, sym: Symbology, rules: BarcodeRules): CodeCheck {
        when (sym) {
            Symbology.Ean13 -> return gtin(s, 13, "ean13")
            Symbology.Ean8 -> return gtin(s, 8, "ean8")
            Symbology.UpcA -> return gtin(s, 12, "upca")
            Symbology.Itf -> return gtin(s, 14, "gtin14")
            Symbology.UpcE -> return upcE(s)
            Symbology.Code128, Symbology.Gs1_128 -> return checkInternal(s, rules)
            else -> {}
        }
        // Символика неизвестна: длины EAN/UPC/GTIN обязаны пройти контрольную цифру, остальные — внутренний код.
        return when (s.length) {
            8 -> if (Gs1.checkDigitOk(s)) gtin(s, 8, "ean8") else upcE(s)
            12 -> gtin(s, 12, "upca")
            13 -> gtin(s, 13, "ean13")
            14 -> gtin(s, 14, "gtin14")
            else -> checkInternal(s, rules)
        }
    }

    private fun gtin(s: String, length: Int, type: String): CodeCheck {
        if (s.length != length) return CodeCheck.reject(Reasons.LENGTH)
        if (!Gs1.checkDigitOk(s)) return CodeCheck.reject(Reasons.CHECK_DIGIT)
        val value = Gs1.canonical(s)
        return CodeCheck(ok = true, kind = CodeKind.Gtin, type = type, value = value, gtin = value.padStart(14, '0'), warning = internalWarning(value))
    }

    private fun upcE(s: String): CodeCheck {
        if (s.length != 8) return CodeCheck.reject(Reasons.LENGTH)
        val upcA = Gs1.expandUpcE(s)
        if (upcA == null || !Gs1.checkDigitOk(upcA)) return CodeCheck.reject(Reasons.CHECK_DIGIT)
        // Храним как напечатано (8 цифр), GTIN — развёрнутый UPC-A.
        return CodeCheck(ok = true, kind = CodeKind.Gtin, type = "upce", value = s, gtin = upcA.padStart(14, '0'))
    }

    private fun checkInternal(s: String, rules: BarcodeRules): CodeCheck {
        if (!isPrintableAscii(s, allowGs = false)) return CodeCheck.reject(Reasons.TEXT)
        if (s.none { isAsciiDigit(it) }) return CodeCheck.reject(Reasons.TEXT) // слово без единой цифры — текст, а не код (ADR-0009)
        if (s.length < rules.minLength || s.length > rules.maxLength) return CodeCheck.reject(Reasons.LENGTH)
        return CodeCheck(ok = true, kind = CodeKind.Internal, type = "internal", value = s)
    }

    /** EAN-13 с префиксом 20–29 — внутренний (весовой) код магазина: не уникален между магазинами. */
    private fun internalWarning(value: String): String? =
        if (value.length == 13 && value[0] == '2') Reasons.INTERNAL_STORE else null

    private fun startsWithGtin(s: String): Boolean {
        if (s.length < 16 || s[0] != '0' || s[1] != '1') return false
        for (i in 2 until 16) if (!isAsciiDigit(s[i])) return false
        return true
    }

    internal fun isDigits(s: CharSequence): Boolean {
        for (ch in s) if (!isAsciiDigit(ch)) return false
        return true
    }

    /** Только печатные ASCII без пробела: пробелы, кириллица, эмодзи — признак текста, а не кода. */
    private fun isPrintableAscii(s: String, allowGs: Boolean): Boolean {
        for (ch in s) {
            if (ch == GS && allowGs) continue
            if (ch <= ' ' || ch > '~') return false
        }
        return true
    }

    private fun looksLikeUrl(s: String): Boolean =
        s.contains("://") ||
            s.startsWith("www.", ignoreCase = true) ||
            s.contains("t.me/", ignoreCase = true) ||
            s.indexOf('@') >= 0 ||
            s.startsWith("http", ignoreCase = true) && s.indexOf(':') >= 0

    /** Текстовые заменители GS: «<GS>», «{GS}», «⟨GS⟩», «\x1d»; ~ и | — только в строке вида GS1. */
    private fun normalizeGsTokens(input: String): String {
        var s = input
        if (s.indexOf('<') >= 0 || s.indexOf('{') >= 0 || s.indexOf('⟨') >= 0 || s.indexOf('\\') >= 0) {
            s = s.replace("<GS>", "\u001D", ignoreCase = true)
                .replace("{GS}", "\u001D", ignoreCase = true)
                .replace("⟨GS⟩", "\u001D")
                .replace("\\x1d", "\u001D", ignoreCase = true)
                .replace("\\u001d", "\u001D", ignoreCase = true)
        }
        if ((s.indexOf('~') >= 0 || s.indexOf('|') >= 0) && startsWithGtin(s.trimStart(GS)))
            s = s.replace('~', GS).replace('|', GS)
        while (s.contains("\u001D\u001D")) s = s.replace("\u001D\u001D", "\u001D")
        return s
    }

    /** «(01)046…(21)ABC(93)xyz» → строка GS1 с разделителями GS. null — не скобочная запись. */
    private fun fromBracketed(s: String): String? {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] != '(') return null
            val close = s.indexOf(')', i)
            if (close < 0) return null
            val ai = s.substring(i + 1, close)
            if (ai.length < 2 || ai.length > 4 || !isDigits(ai)) return null
            val next = s.indexOf('(', close)
            val value = (if (next < 0) s.substring(close + 1) else s.substring(close + 1, next)).replace(" ", "").replace("\u001D", "")
            sb.append(ai).append(value)
            if (next >= 0 && !Gs1.isFixedLength(ai)) sb.append(GS)
            i = if (next < 0) s.length else next
        }
        return if (sb.isNotEmpty()) sb.toString() else null
    }

    private fun isAsciiLetter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'
    private fun isAsciiDigit(c: Char) = c in '0'..'9'
}

/** Разбор строки элементов GS1 и контрольные цифры — порт Gs1 службы. */
object Gs1 {
    data class Element(val ai: String, val value: String)

    /** Контрольная цифра GS1 (EAN, UPC, ITF-14, GTIN, SSCC): веса 3, 1, 3 … справа. */
    fun checkDigitOk(digits: CharSequence): Boolean {
        if (digits.length < 2) return false
        var sum = 0
        var w = 3
        for (i in digits.length - 2 downTo 0) {
            val d = digits[i] - '0'
            if (d < 0 || d > 9) return false
            sum += d * w
            w = 4 - w
        }
        val check = digits[digits.length - 1] - '0'
        return check in 0..9 && (10 - sum % 10) % 10 == check
    }

    /**
     * Канонический вид GTIN для поиска в barcode.value: GTIN-14 «0» + EAN-13 → EAN-13, «000000» + EAN-8 → EAN-8,
     * UPC-A → EAN-13 с ведущим нулём. Так EAN-13 с пачки и GTIN из кода маркировки находят один товар.
     */
    fun canonical(gtin: String): String {
        val g = gtin.padStart(14, '0')
        if (g.startsWith("000000")) return g.substring(6)
        return if (g[0] == '0') g.substring(1) else g
    }

    /** UPC-E (8 цифр с системной и контрольной) → UPC-A (12 цифр). null — не UPC-E. */
    fun expandUpcE(e: String): String? {
        if (e.length != 8 || (e[0] != '0' && e[0] != '1')) return null
        val d = e.substring(1, 7)
        val mfr = when (d[5]) {
            '0', '1', '2' -> "${d[0]}${d[1]}${d[5]}0000${d[2]}${d[3]}${d[4]}"
            '3' -> "${d[0]}${d[1]}${d[2]}00000${d[3]}${d[4]}"
            '4' -> "${d[0]}${d[1]}${d[2]}${d[3]}00000${d[4]}"
            else -> "${d[0]}${d[1]}${d[2]}${d[3]}${d[4]}0000${d[5]}"
        }
        return "${e[0]}$mfr${e[7]}"
    }

    /** Длина значения для AI с предопределённой длиной (GS1 General Specifications 7.8.4); иначе 0. */
    private fun fixedValueLength(ai: String): Int = when (ai.substring(0, 2)) {
        "00" -> 18
        "01", "02", "03" -> 14
        "04" -> 16
        "11", "12", "13", "14", "15", "16", "17", "18", "19" -> 6
        "20" -> 2
        "31", "32", "33", "34", "35", "36" -> 6
        "41" -> 13
        else -> 0
    }

    internal fun isFixedLength(ai: String): Boolean = ai.length >= 2 && fixedValueLength(ai) > 0

    /** Длина самого AI: 2, 3 или 4 цифры по первым двум. */
    private fun aiLength(s: String, i: Int): Int {
        val p0 = s[i]
        val p1 = s[i + 1]
        val p = "$p0$p1"
        if (p == "23" || p == "24" || p == "25" || p == "40" || p == "41" || p == "42" || p == "43") return 3
        if (p0 == '3' && p1 in '1'..'6' || p0 == '3' && p1 == '9') return 4
        if (p == "70" || p == "71" || p == "72" || p == "80" || p == "81" || p == "82") return 4
        return 2
    }

    private val NUMERIC_FIXED = setOf("00", "01", "02", "03", "04", "11", "12", "13", "15", "16", "17", "20", "41")

    /** Элементы строки GS1; null — строка не разбирается (как TryParse службы = false). */
    fun tryParse(s: String): List<Element>? {
        val elements = ArrayList<Element>(4)
        var i = 0
        while (i < s.length) {
            if (s[i] == BarcodeValidator.GS) { i++; continue }
            if (i + 2 > s.length || s[i] !in '0'..'9' || s[i + 1] !in '0'..'9') return null
            val aiLen = aiLength(s, i)
            if (i + aiLen > s.length) return null
            val ai = s.substring(i, i + aiLen)
            for (ch in ai) if (ch !in '0'..'9') return null
            i += aiLen
            val fixedLen = fixedValueLength(ai)
            val value: String
            if (fixedLen > 0) {
                if (i + fixedLen > s.length) return null
                value = s.substring(i, i + fixedLen)
                i += fixedLen
                if (ai.substring(0, 2) in NUMERIC_FIXED || ai[0] == '3') {
                    for (ch in value) if (ch !in '0'..'9') return null
                }
            } else {
                var end = s.indexOf(BarcodeValidator.GS, i)
                if (end < 0) end = s.length
                value = s.substring(i, end)
                i = end
            }
            elements += Element(ai, value)
        }
        return if (elements.isNotEmpty()) elements else null
    }
}
