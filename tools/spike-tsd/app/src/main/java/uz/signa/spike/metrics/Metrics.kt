package uz.signa.spike.metrics

import android.os.Debug
import android.os.Handler
import android.os.Looper

/**
 * Замеры за время жизни процесса. Всё читается и пишется на главном потоке.
 * Ключи выборок — "<ui>/<mode>": ui = compose | views, mode = manual (живой скан) | burst (программный тест).
 */
object Metrics {
    const val UI_COMPOSE = "compose"
    const val UI_VIEWS = "views"
    const val MODE_MANUAL = "manual"
    const val MODE_BURST = "burst"

    /** Холодный старт: от старта процесса до первого кадра стартового экрана, мс. */
    var coldStartMs: Long? = null
    /** API 33+: от запроса запуска процесса (включает fork zygote), мс. */
    var coldStartRequestedMs: Long? = null
    /** Открытие экрана отбора: от нажатия кнопки до первого кадра с 300 строками, мс (по каждому открытию). */
    val screenOpenMs = linkedMapOf<String, MutableList<Long>>()
    val memory = linkedMapOf<String, MemSnap>()
    val latency = linkedMapOf<String, Histogram>()
    val persist = linkedMapOf<String, Histogram>()
    var unknown = 0
    var duplicates = 0
    var persistErrors = 0
    /** PRAGMA journal_mode / synchronous соединения записи. */
    var dbInfo: String? = null

    fun latency(ui: String, mode: String) = latency.getOrPut("$ui/$mode") { Histogram() }
    fun persist(ui: String, mode: String) = persist.getOrPut("$ui/$mode") { Histogram() }

    fun resetScans() {
        screenOpenMs.clear()
        memory.clear()
        latency.clear()
        persist.clear()
        unknown = 0
        duplicates = 0
        persistErrors = 0
    }

    /** PSS и Java heap; Debug.getMemoryInfo — десятки мс, поэтому в фоне. */
    fun snapshotMemory(ui: String) {
        Thread({
            val mi = Debug.MemoryInfo()
            Debug.getMemoryInfo(mi)
            val rt = Runtime.getRuntime()
            val snap = MemSnap(
                totalPssKb = mi.totalPss,
                javaHeapUsedKb = (rt.totalMemory() - rt.freeMemory()) / 1024,
                javaHeapPssKb = mi.getMemoryStat("summary.java-heap"),
                nativeHeapPssKb = mi.getMemoryStat("summary.native-heap"),
            )
            Handler(Looper.getMainLooper()).post { memory[ui] = snap }
        }, "mem-snapshot").start()
    }
}

data class MemSnap(val totalPssKb: Int, val javaHeapUsedKb: Long, val javaHeapPssKb: String?, val nativeHeapPssKb: String?)
