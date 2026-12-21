package uz.signa.spike.data

import android.os.SystemClock
import android.util.Log
import androidx.annotation.WorkerThread
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Результат записи скана: seq события и длительность транзакции (нс). error != null — запись не удалась. */
data class Persisted(val seq: Long, val nanos: Long, val error: Throwable? = null)

/**
 * Доступ к базе. Все методы — на одном потоке [executor] (единственный писатель: seq без гонок, порядок сканов
 * сохраняется).
 */
class PickRepository(private val db: SpikeDb) {
    private val dao = db.dao()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "signa-db") }
    private var seq = 0L

    @WorkerThread
    fun load(): List<LineEntity> {
        var lines = dao.lines()
        if (lines.isEmpty()) {
            db.runInTransaction { dao.insertLines(DemoData.generate()) }
            lines = dao.lines()
        }
        seq = dao.maxSeq()
        return lines
    }

    /** Коды маркировки, уже прибавившие факт (повтор такого кода — дубль). */
    @WorkerThread
    fun countedMarks(): List<String> = dao.countedMarks()

    /** Событие скана и прирост факта (если [count]) — одной транзакцией. */
    @WorkerThread
    fun persist(
        code: String, lineId: Int?, source: String, ui: String, receivedElapsedMs: Long,
        codeType: String, serial: String?, count: Boolean,
    ): Persisted {
        val start = SystemClock.elapsedRealtimeNanos()
        val s = ++seq
        return try {
            db.runInTransaction {
                dao.insertEvent(
                    ScanEventEntity(
                        uuid = UUID.randomUUID().toString(), seq = s, elapsedRealtimeMs = receivedElapsedMs,
                        wallTimeMs = System.currentTimeMillis(), code = code, lineId = lineId, source = source, ui = ui,
                        codeType = codeType, serial = serial, counted = count,
                    )
                )
                if (lineId != null && count) dao.incFact(lineId)
            }
            Persisted(s, SystemClock.elapsedRealtimeNanos() - start)
        } catch (e: Exception) {
            Log.e("signa-db", "persist failed", e)
            Persisted(s, SystemClock.elapsedRealtimeNanos() - start, e)
        }
    }

    @WorkerThread
    fun resetFacts() {
        db.runInTransaction {
            dao.clearEvents()
            dao.resetFacts()
        }
    }

    /** journal_mode и synchronous соединения записи (внутри транзакции запросы идут в него). */
    @WorkerThread
    fun pragmas(): String {
        var out = ""
        db.runInTransaction {
            val w = db.openHelper.writableDatabase
            val jm = w.query("PRAGMA journal_mode").use { if (it.moveToFirst()) it.getString(0) else "?" }
            val sync = w.query("PRAGMA synchronous").use { if (it.moveToFirst()) it.getInt(0) else -1 }
            val syncName = when (sync) { 0 -> "OFF"; 1 -> "NORMAL"; 2 -> "FULL"; 3 -> "EXTRA"; else -> "?" }
            out = "journal_mode=$jm synchronous=$sync($syncName)"
        }
        return out
    }
}
