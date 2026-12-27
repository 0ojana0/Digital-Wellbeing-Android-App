package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        AppLimitEntity::class,
        DailyLaunchStatEntity::class,
        FocusModeEntity::class,
        EnforcementStateEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class WellbeingDatabase : RoomDatabase() {
    abstract fun appLimitDao(): AppLimitDao
    abstract fun dailyLaunchStatDao(): DailyLaunchStatDao
    abstract fun focusModeDao(): FocusModeDao
    abstract fun enforcementStateDao(): EnforcementStateDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE enforcement_state ADD COLUMN holidayUnrestrictedEnabled INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE focus_modes ADD COLUMN isDefaultLocked INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE focus_modes SET isDefaultLocked = 0")
            }
        }

        @Volatile
        private var INSTANCE: WellbeingDatabase? = null

        fun getInstance(context: Context): WellbeingDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    WellbeingDatabase::class.java,
                    "wellbeing_lock_db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigration(dropAllTables = false)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
