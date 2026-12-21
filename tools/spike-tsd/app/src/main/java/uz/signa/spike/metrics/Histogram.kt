package uz.signa.spike.metrics

import java.util.Locale

/** Выборка длительностей (наносекунды) с перцентилями по ближайшему рангу. */
class Histogram {
    private var data = LongArray(256)
    var count = 0
        private set

    fun add(nanos: Long) {
        if (count == data.size) data = data.copyOf(count * 2)
        data[count++] = nanos
    }

    fun summary(): Summary? {
        if (count == 0) return null
        val sorted = data.copyOf(count).also { it.sort() }
        fun rank(p: Double): Long = sorted[(Math.ceil(p * count).toInt() - 1).coerceIn(0, count - 1)]
        return Summary(count, rank(0.50), rank(0.95), sorted[count - 1])
    }

    data class Summary(val count: Int, val p50: Long, val p95: Long, val max: Long) {
        fun ms(nanos: Long): String = String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0)
    }
}
