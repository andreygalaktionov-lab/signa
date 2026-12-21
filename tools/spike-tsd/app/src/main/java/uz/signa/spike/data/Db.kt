package uz.signa.spike.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "line", indices = [Index(value = ["barcode"], unique = true), Index(value = ["code128"], unique = true)])
data class LineEntity(
    @PrimaryKey val id: Int,
    val name: String,
    val article: String,
    val barcode: String,
    val code128: String,
    val plan: Int,
    val fact: Int,
)

/** Событие скана: пишется первым, до обновления экрана. uuid — идемпотентность, seq — монотонный счётчик. */
@Entity(
    tableName = "scan_event",
    indices = [Index(value = ["uuid"], unique = true), Index(value = ["seq"], unique = true)],
)
data class ScanEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val uuid: String,
    val seq: Long,
    /** SystemClock.elapsedRealtime() момента приёма скана. */
    val elapsedRealtimeMs: Long,
    val wallTimeMs: Long,
    val code: String,
    val lineId: Int?,
    val source: String,
    val ui: String,
    /** EAN13 | CODE128 | DATAMATRIX | UNKNOWN. */
    val codeType: String,
    /** (21) кода маркировки. */
    val serial: String?,
    /** Прибавил ли скан факт (повтор кода маркировки — нет). */
    val counted: Boolean,
)

@Dao
interface SpikeDao {
    @Query("SELECT * FROM line ORDER BY id")
    fun lines(): List<LineEntity>

    @Insert
    fun insertLines(lines: List<LineEntity>)

    @Insert
    fun insertEvent(e: ScanEventEntity): Long

    @Query("UPDATE line SET fact = fact + 1 WHERE id = :id")
    fun incFact(id: Int): Int

    @Query("SELECT code FROM scan_event WHERE codeType = 'DATAMATRIX' AND counted = 1")
    fun countedMarks(): List<String>

    @Query("SELECT COALESCE(MAX(seq), 0) FROM scan_event")
    fun maxSeq(): Long

    @Query("UPDATE line SET fact = 0")
    fun resetFacts()

    @Query("DELETE FROM scan_event")
    fun clearEvents()
}

@Database(entities = [LineEntity::class, ScanEventEntity::class], version = 2, exportSchema = false)
abstract class SpikeDb : RoomDatabase() {
    abstract fun dao(): SpikeDao

    companion object {
        fun open(ctx: Context): SpikeDb =
            Room.databaseBuilder(ctx, SpikeDb::class.java, "spike.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                // Пробник: база — демо-данные и замеры, при смене схемы пересоздаётся.
                .fallbackToDestructiveMigration(true)
                .addCallback(object : Callback() {
                    // Постулат 1: скан не теряется и при пропадании питания — fsync на каждой фиксации (WAL + FULL).
                    // execSQL идёт в соединение записи; замер покажет цену FULL против NORMAL.
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        db.execSQL("PRAGMA synchronous = FULL")
                    }
                })
                .build()
    }
}
