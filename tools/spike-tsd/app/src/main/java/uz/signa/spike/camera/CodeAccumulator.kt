package uz.signa.spike.camera

import uz.signa.spike.metrics.Histogram

/**
 * Групповое считывание: уникальные коды копятся по кадрам (всё в одном кадре читать не нужно).
 * Времена — нс от начала сессии. Без Android: проверяется JVM-тестами. Один поток (поток анализа камеры).
 */
class CodeAccumulator(val target: Int?) {
    private val firstSeen = LinkedHashMap<String, Long>()
    var frames = 0
        private set
    /** Повторные чтения уже учтённых кодов (в следующих кадрах и в том же кадре). */
    var duplicates = 0
        private set
    var firstCodeNs: Long? = null
        private set
    var targetNs: Long? = null
        private set
    var lastNewNs: Long? = null
        private set
    /** Кодов в кадре (штуки). */
    val perFrame = Histogram()

    val size: Int get() = firstSeen.size
    val codes: List<String> get() = firstSeen.keys.toList()
    val reached: Boolean get() = target != null && target > 0 && size >= target

    fun contains(code: String) = firstSeen.containsKey(code)

    data class FrameResult(val newCodes: List<String>, val reachedNow: Boolean)

    fun addFrame(codes: List<String>, tNs: Long): FrameResult {
        frames++
        perFrame.add(codes.size.toLong())
        val wasReached = reached
        var fresh: MutableList<String>? = null
        for (c in codes) {
            if (c.isEmpty()) continue
            if (firstSeen.containsKey(c)) { duplicates++; continue }
            firstSeen[c] = tNs
            if (fresh == null) fresh = ArrayList(4)
            fresh.add(c)
        }
        if (fresh != null) {
            if (firstCodeNs == null) firstCodeNs = tNs
            lastNewNs = tNs
        }
        val reachedNow = !wasReached && reached
        if (reachedNow) targetNs = tNs
        return FrameResult(fresh ?: emptyList(), reachedNow)
    }
}
