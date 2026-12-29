package uz.signa.tsd.data

import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Схема 1 (приложение 0.1.0, демо) → 2 (0.2.0, работа со службой). Столбцы и таблицу упаковок Room добавляет сам
 * (AutoMigration по схемам в app/schemas); здесь — данные: сколько событие прибавило к факту (lineDelta) для уже
 * записанных сканов и отмен, и событие «завершить» — только журнал (на службу завершение уходит запросом finish).
 */
class Migration1To2 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "UPDATE scan_event SET lineDelta = CASE WHEN kind = 'scan' AND counted = 1 THEN qty WHEN kind = 'undo' THEN qty ELSE 0 END",
        )
        db.execSQL("UPDATE scan_event SET syncable = 0 WHERE kind = 'finish'")
    }
}

/**
 * Схема 4 → 5 (0.5.0): количества — в тысячных (мерные товары), у товара — единица. Неотправленные сканы пересчитываются
 * вместе со всеми. Курсор справочника сбрасывается: единиц на ТСД не было, а коэффициенты прежде округлялись до целых.
 */
class Migration4To5 : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE scan_event SET qty = qty * 1000, lineDelta = lineDelta * 1000, units = units * 1000")
        db.execSQL("UPDATE task_line SET plan = plan * 1000, fact = fact * 1000")
        db.execSQL("UPDATE barcode SET factor = factor * 1000")
        db.execSQL("UPDATE package SET factor = factor * 1000")
        db.execSQL("DELETE FROM meta WHERE `key` = 'cursor:catalog'")
    }
}
