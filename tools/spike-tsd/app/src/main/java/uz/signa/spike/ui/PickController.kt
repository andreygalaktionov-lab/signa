package uz.signa.spike.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import uz.signa.spike.App
import uz.signa.spike.metrics.Metrics
import uz.signa.spike.scan.CodeType
import uz.signa.spike.scan.LineIndex

data class LineUi(val id: Int, val name: String, val article: String, val barcode: String, val code128: String, val plan: Int, val fact: Int) {
    val done: Boolean get() = fact >= plan
}

/** Последний скан для шапки экрана. line == null — штрихкод не найден. dup — повтор кода маркировки (факт не прибавлен). */
data class LastScan(val code: String, val line: LineUi?, val error: Boolean, val dup: Boolean = false)

/** Состояние экрана отбора. seq — номер последнего применённого скана (из базы). */
data class PickState(val lines: List<LineUi>, val seq: Long, val last: LastScan?, val done: Int) {
    val loaded: Boolean get() = lines.isNotEmpty()

    companion object {
        val EMPTY = PickState(emptyList(), 0, null, 0)
    }
}

/** Что изменилось в списке: строка ушла с oldIndex на newIndex (oldIndex == newIndex — изменилась на месте). */
data class Change(val oldIndex: Int, val newIndex: Int)

/** Скан, ждущий кадра: по нему меряется «скан → экран». */
data class PendingFrame(val seq: Long, val t0Nanos: Long, val mode: String, val type: String)

/**
 * Логика экрана отбора, общая для Compose и View. Скан: поиск строки (в памяти; EAN-13, Code128 или код маркировки
 * по GTIN — [LineIndex]) → запись события в
 * базу (поток signa-db) → на главном потоке новое состояние → [Listener.onScanApplied] (экран, затем звук).
 * Порядок строк: незавершённые сверху по номеру, завершённые (факт ≥ план) — внизу по номеру.
 */
class PickController(private val ui: String, private val listener: Listener) {
    interface Listener {
        fun onLoaded(state: PickState)
        fun onScanApplied(state: PickState, change: Change?, pending: PendingFrame)
        fun onPersistError(e: Throwable)
    }

    private val repo = App.instance.repo
    private val main = Handler(Looper.getMainLooper())
    private var index = LineIndex(emptyList())
    /** Коды маркировки, уже прибавившие факт: один код — одна пачка, повтор — дубль. Только главный поток. */
    private val countedMarks = HashSet<String>()
    private var destroyed = false

    var state: PickState = PickState.EMPTY
        private set

    fun load() {
        repo.executor.execute {
            val lines = repo.load().map { LineUi(it.id, it.name, it.article, it.barcode, it.code128, it.plan, it.fact) }
            val marks = repo.countedMarks()
            val info = if (Metrics.dbInfo == null) repo.pragmas() else null
            main.post {
                if (info != null) Metrics.dbInfo = info
                if (destroyed) return@post
                index = LineIndex(lines.map { LineIndex.Entry(it.id, it.barcode, it.code128) })
                countedMarks.clear()
                countedMarks.addAll(marks)
                val sorted = lines.filter { !it.done } + lines.filter { it.done }
                state = PickState(sorted, 0, null, sorted.count { it.done })
                listener.onLoaded(state)
            }
        }
    }

    fun onScan(code: String, source: String, t0Nanos: Long) {
        val r = index.resolve(code)
        val lineId = r.lineId
        // Повтор кода маркировки решается здесь, на главном потоке, — до записи: быстрые повторы не проскочат.
        val dup = r.type == CodeType.DATAMATRIX && lineId != null && !countedMarks.add(code)
        if (dup) Metrics.markDuplicates++
        val count = lineId != null && !dup
        val type = r.type.name
        val mode = if (source == SOURCE_BURST) Metrics.MODE_BURST else Metrics.MODE_MANUAL
        val receivedMs = t0Nanos / 1_000_000
        repo.executor.execute {
            val p = repo.persist(code, lineId, source, ui, receivedMs, type, r.serial, count)
            main.post {
                if (destroyed) return@post
                if (p.error != null) {
                    if (count && r.type == CodeType.DATAMATRIX) countedMarks.remove(code)
                    Metrics.persistErrors++
                    listener.onPersistError(p.error)
                    return@post
                }
                Metrics.persist(ui, mode, type).add(p.nanos)
                Metrics.persist(ui, mode, Metrics.TYPE_ALL).add(p.nanos)
                apply(code, lineId, dup, PendingFrame(p.seq, t0Nanos, mode, type))
            }
        }
    }

    private fun apply(code: String, lineId: Int?, dup: Boolean, pending: PendingFrame) {
        val old = state.lines
        val oldIndex = if (lineId == null) -1 else old.indexOfFirst { it.id == lineId }
        if (oldIndex < 0) {
            Metrics.unknown++
            state = state.copy(seq = pending.seq, last = LastScan(code, null, true))
            listener.onScanApplied(state, null, pending)
            return
        }
        val before = old[oldIndex]
        if (dup) {
            state = state.copy(seq = pending.seq, last = LastScan(code, before, false, dup = true))
            listener.onScanApplied(state, null, pending)
            return
        }
        val after = before.copy(fact = before.fact + 1)
        val list = old.toMutableList()
        list.removeAt(oldIndex)
        val newIndex = if (after.done && !before.done) {
            // Только что завершена: в блок завершённых, по номеру строки.
            list.indexOfFirst { it.done && it.id > after.id }.let { if (it < 0) list.size else it }
        } else oldIndex
        list.add(newIndex, after)
        state = PickState(list, pending.seq, LastScan(code, after, false), state.done + if (after.done && !before.done) 1 else 0)
        listener.onScanApplied(state, Change(oldIndex, newIndex), pending)
    }

    fun destroy() {
        destroyed = true
    }

    companion object {
        const val SOURCE_BURST = "burst"
    }
}

/**
 * Замер «скан → экран»: экран сообщает, какой seq он нарисовал (в момент отрисовки), — все ждущие сканы с seq не
 * больше нарисованного закрываются этим кадром.
 */
class DrawProbe(private val ui: String) {
    private val pending = ArrayDeque<PendingFrame>()

    fun add(p: PendingFrame) {
        pending.addLast(p)
    }

    fun onDrawn(seq: Long) {
        if (pending.isEmpty()) return
        val now = SystemClock.elapsedRealtimeNanos()
        while (pending.isNotEmpty() && pending.first().seq <= seq) {
            val p = pending.removeFirst()
            Metrics.latency(ui, p.mode, p.type).add(now - p.t0Nanos)
            Metrics.latency(ui, p.mode, Metrics.TYPE_ALL).add(now - p.t0Nanos)
        }
    }
}
