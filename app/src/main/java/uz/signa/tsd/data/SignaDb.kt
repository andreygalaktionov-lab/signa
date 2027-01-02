package uz.signa.tsd.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        UserEntity::class, ItemEntity::class, BarcodeEntity::class, PackageEntity::class, TaskEntity::class, TaskLineEntity::class,
        ScanEventEntity::class, MetaEntity::class,
    ],
    version = 8,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2, spec = Migration1To2::class), AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5, spec = Migration4To5::class), AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8)],
)
abstract class SignaDb : RoomDatabase() {
    abstract fun dao(): SignaDao

    companion object {
        /**
         * WAL + synchronous=FULL: скан не теряется и при пропадании питания (fsync на каждой фиксации). Цена FULL
         * измерена пробником (запись скана — единицы мс) и видна на экране «Замеры».
         * При изменении схемы — миграции Room (не пересоздание: в базе неотправленные сканы); схемы — в app/schemas.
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
