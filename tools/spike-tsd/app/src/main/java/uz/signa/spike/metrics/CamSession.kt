package uz.signa.spike.metrics

import java.util.Locale

/**
 * Итог сессии камеры для отчёта. Времена — мс от начала сессии (групповой: нажатие «Старт»; одиночный: открытие
 * камеры). decode — время распознавания кадра движком; perFrame — кодов в кадре (значения — штуки, не время).
 */
data class CamSession(
    val mode: String,
    val engine: String,
    val resolution: String,
    val options: String,
    val target: Int?,
    val unique: Int,
    val frames: Int,
    val totalMs: Long,
    val firstCodeMs: Long?,
    val targetMs: Long?,
    val lastNewMs: Long?,
    val decode: Histogram.Summary?,
    val perFrame: Histogram.Summary?,
    val duplicates: Int,
    /** Распознанных DataMatrix (всего, с повторами) и сколько из них с GS / с признаком GS1 от движка. */
    val dmTotal: Int,
    val dmWithGs: Int,
    val dmGs1Flag: Int,
    /** Найдено, но не прочитано (только zxing-cpp, returnErrors), сумма по кадрам. */
    val unread: Int,
    /** Одиночный: открытие камеры → первый кадр анализа и → первый распознанный код. */
    val openToFirstFrameMs: Long?,
    val openToFirstCodeMs: Long?,
    /** Одиночный: «Ещё» → следующий код. */
    val rearm: Histogram.Summary?,
) {
    fun describe(): String {
        fun ms(v: Long?) = v?.let { "$it ms" } ?: "-"
        val fps = if (totalMs > 0) String.format(Locale.ROOT, "%.1f", frames * 1000.0 / totalMs) else "-"
        val b = StringBuilder()
        b.append("$mode $engine $resolution [$options]\n")
        if (mode == "single") {
            b.append("  open→frame ${ms(openToFirstFrameMs)}, open→code ${ms(openToFirstCodeMs)}, codes=$unique\n")
            rearm?.let { b.append("  rearm→code n=${it.count} p50=${it.ms(it.p50)} p95=${it.ms(it.p95)} max=${it.ms(it.max)} ms\n") }
        } else {
            b.append("  unique=$unique${target?.let { " / target $it" } ?: ""} total ${ms(totalMs)}, first code ${ms(firstCodeMs)}, ")
                .append("target ${ms(targetMs)}, last new ${ms(lastNewMs)}\n")
            b.append("  duplicates suppressed=$duplicates, unread(zxing)=$unread\n")
        }
        b.append("  frames=$frames ($fps fps)")
        decode?.let { b.append(", decode p50=${it.ms(it.p50)} p95=${it.ms(it.p95)} max=${it.ms(it.max)} ms") }
        perFrame?.let { b.append(", codes/frame p50=${it.p50} max=${it.max}") }
        b.append("\n  DataMatrix reads=$dmTotal withGS=$dmWithGs gs1Flag=$dmGs1Flag")
        return b.toString()
    }
}
