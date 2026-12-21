package uz.signa.tsd.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [UserEntity::class, ItemEntity::class, BarcodeEntity::class, TaskEntity::class, TaskLineEntity::class, ScanEventEntity::class, MetaEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class SignaDb : RoomDatabase() {
    abstract fun dao(): SignaDao

    companion object {
        /**
         * WAL + synchronous=FULL: скан не теряется и при пропадании питания (fsync на каждой фиксации). Цена FULL
         * измерена пробником (запись скана — единицы мс) и видна на экране «Замеры».
         * Схема v1; при её изменении — миграции Room (не пересоздание: в базе неотправленные сканы).
         */
        fun open(ctx: Context): SignaDb =
            Room.databaseBuilder(ctx, SignaDb::class.java, "signa.db")
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        db.execSQL("PRAGMA synchronous = FULL")
                    }
                })
                .build()
    }
}
