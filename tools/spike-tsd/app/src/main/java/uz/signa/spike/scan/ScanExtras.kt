package uz.signa.spike.scan

/** Extras рассылки, разложенные на строки и байтовые массивы (ничего не теряется). */
class SplitExtras(val strings: Map<String, String>, val bytes: Map<String, ByteArray>)

/** Код из рассылки: строка, запись пресета и ключ extra, из которого она взята. */
data class ParsedScan(val raw: String, val presetId: String, val key: String)

/**
 * Разбор extras рассылки сканера — чистые функции без Android (порт ScanExtras.java и parseIntent из VTcloud).
 * - CharSequence → строка как есть (GS 0x1D, перевод строки сохраняются);
 * - byte[] → байты (Urovo barcode, Honeywell dataBytes, Bluebird и т. п.);
 * - список (DataWedge decode_data — ArrayList<byte[]>) → первый непустой элемент: байты или строка;
 * - String[] → первый непустой элемент;
 * - числа и логические → строка (length, barcodelen — длина байтового кода);
 * - прочее (Parcelable, Bundle) — пропуск.
 */
object ScanExtras {
    fun split(extras: Map<String, Any?>): SplitExtras {
        val strings = LinkedHashMap<String, String>()
        val bytes = LinkedHashMap<String, ByteArray>()
        for ((key, v) in extras) {
            when (v) {
                null -> {}
                is CharSequence -> strings[key] = v.toString()
                is ByteArray -> bytes[key] = v
                is Number, is Boolean -> strings[key] = v.toString()
                is Array<*> -> v.firstOrNull { it is CharSequence && it.isNotEmpty() }?.let { strings[key] = it.toString() }
                is Collection<*> -> for (o in v) {
                    if (o is ByteArray && o.isNotEmpty()) { bytes[key] = o; break }
                    if (o is CharSequence && o.isNotEmpty()) { strings[key] = o.toString(); break }
                }
            }
        }
        return SplitExtras(strings, bytes)
    }

    /**
     * Строка кода из рассылки: записи с этим действием по порядку — их ключи, затем все известные ключи, затем
     * байтовые массивы записей и все известные (длина — extra length / barcodelen). Действие не из списка — null.
     */
    fun parse(action: String?, ex: SplitExtras, presets: List<Preset> = Presets.ALL): ParsedScan? {
        if (action == null) return null
        val matching = presets.filter { action in it.actions }
        val first = matching.firstOrNull() ?: return null
        fun str(k: String): String? = ex.strings[k]?.let(::trimEnd)?.takeIf { it.isNotEmpty() }

        for (p in matching) for (k in p.extras) str(k)?.let { return ParsedScan(it, p.id, k) }
        for (k in Presets.ANY_KEYS) str(k)?.let { return ParsedScan(it, first.id, k) }

        val len = (ex.strings["length"] ?: ex.strings["barcodelen"])?.toIntOrNull()
        val keys = (matching.flatMap { it.bytes } + Presets.ANY_BYTES).distinct()
        for (k in keys) {
            val b = ex.bytes[k] ?: continue
            if (b.isEmpty()) continue
            val raw = trimEnd(bytesText(b, len))
            if (raw.isNotEmpty()) return ParsedScan(raw, (matching.firstOrNull { k in it.bytes } ?: first).id, k)
        }
        return null
    }

    /** Байты кода → строка: коды маркировки — ASCII, GS сохраняется; хвостовые нули (буфер фиксированной длины) — вон. */
    fun bytesText(b: ByteArray, length: Int?): String {
        val n = if (length != null && length > 0 && length <= b.size) length else b.size
        val s = StringBuilder(n)
        for (i in 0 until n) s.append((b[i].toInt() and 0xFF).toChar())
        return s.toString().trimEnd('\u0000')
    }

    private fun trimEnd(s: String) = s.trimEnd('\r', '\n')

    /** Клавиша — курок сканера ТСД (KEYCODE_BUTTON_*, F1–F12, 280–293, коды производителей ≥ 300). */
    fun isTrigger(keyCode: Int): Boolean =
        keyCode in 96..110 || keyCode in 188..203 || keyCode in 131..142 || keyCode in 280..293 || keyCode >= 300
}
