package uz.signa.tsd.metrics

import android.os.SystemClock
import java.util.Locale

/**
 * Замеры в памяти процесса (как в пробнике): «скан → экран» — от приёма скана (onReceive рассылки / последнее нажатие
 * клавиатуры) до кадра, в котором нарисован результат; «запись» — транзакция Room (WAL, synchronous=FULL).
 * Ключ — экран/режим/тип кода (manual — живые сканы, burst — тест-пачка). Только главный поток.
 */
object Metrics {
    const val MODE_MANUAL = "manual"
    const val MODE_BURST = "burst"
    const val TYPE_ALL = "ALL"
    const val BUDGET_MS = 100

    private val latency = LinkedHashMap<String, Histogram>()
    private val persist = LinkedHashMap<String, Histogram>()
    var persistErrors = 0
    var rejected = 0
    var markDuplicates = 0
    var notFound = 0
    var dbInfo: String? = null

    fun latency(screen: String, mode: String, type: String): Histogram = latency.getOrPut("$screen/$mode/$type") { Histogram() }
    fun persist(screen: String, mode: String, type: String): Histogram = persist.getOrPut("$screen/$mode/$type") { Histogram() }

    fun reset() {
        latency.clear(); persist.clear()
        persistErrors = 0; rejected = 0; markDuplicates = 0; notFound = 0
    }

    fun report(header: String): String {
        val b = StringBuilder()
        b.append(header).append('\n')
        b.append("db: ").append(dbInfo ?: "?").append('\n')
        b.append("\n== scan -> screen (budget p95 <= ").append(BUDGET_MS).append(" ms) ==\n")
        section(b, latency, check = true)
        b.append("\n== DB write (transaction) ==\n")
        section(b, persist, check = false)
        b.append("\nrejected=").append(rejected).append(" notFound=").append(notFound)
            .append(" markDuplicates=").append(markDuplicates).append(" persistErrors=").append(persistErrors).append('\n')
        return b.toString()
    }

    private fun section(b: StringBuilder, map: Map<String, Histogram>, check: Boolean) {
        if (map.isEmpty()) { b.append("(no data)\n"); return }
        for ((k, h) in map) {
            val s = h.summary() ?: continue
            b.append(String.format(Locale.ROOT, "%-28s n=%-5d p50=%6s p95=%6s max=%7s ms", k, s.count, s.ms(s.p50), s.ms(s.p95), s.ms(s.max)))
            if (check && s.p95 > BUDGET_MS * 1_000_000L) b.append("  OVER BUDGET")
            b.append('\n')
        }
    }
}

/** Скан, ждущий кадра: по нему меряется «скан → экран». */
data class PendingFrame(val seq: Long, val t0Nanos: Long, val mode: String, val type: String)

/**
 * Замер «скан → экран»: экран сообщает, какой seq он нарисовал (в момент отрисовки, ViewTreeObserver.OnDrawListener),
 * — все ждущие сканы с seq не больше нарисованного закрываются этим кадром.
 */
class DrawProbe(private val screen: String) {
    private val pending = ArrayDeque<PendingFrame>()

    fun add(p: PendingFrame) {
        pending.addLast(p)
    }

    fun onDrawn(seq: Long) {
        if (pending.isEmpty()) return
        val now = SystemClock.elapsedRealtimeNanos()
        while (pending.isNotEmpty() && pending.first().seq <= seq) {
            val p = pending.removeFirst()
            Metrics.latency(screen, p.mode, p.type).add(now - p.t0Nanos)
            Metrics.latency(screen, p.mode, Metrics.TYPE_ALL).add(now - p.t0Nanos)
        }
    }
}
