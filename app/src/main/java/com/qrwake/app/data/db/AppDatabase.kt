package com.qrwake.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        UserEntity::class,
        AlarmEntity::class,
        RingingLockEntity::class,
        SessionEntity::class,
        LocationCheckStateEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userDao(): UserDao
    abstract fun alarmDao(): AlarmDao
    abstract fun ringingLockDao(): RingingLockDao
    abstract fun sessionDao(): SessionDao
    abstract fun locationCheckStateDao(): LocationCheckStateDao

    companion object {
        private const val DATABASE_NAME = "qrwake.db"

        /**
         * Non-destructive upgrade from schema v1 to v2: adds encrypted home-location columns,
         * single-day skip / normal-fallback alarm columns, the normal-fallback ringing flag and
         * the singleton location check state table. Existing accounts, alarms and QR material
         * are preserved.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `users` ADD COLUMN `encryptedLocIv` TEXT")
                db.execSQL("ALTER TABLE `users` ADD COLUMN `encryptedLocCiphertext` TEXT")
                db.execSQL(
                    "ALTER TABLE `users` ADD COLUMN `qrLocationRadiusMeters` INTEGER NOT NULL DEFAULT 25"
                )
                db.execSQL("ALTER TABLE `users` ADD COLUMN `qrLocationUpdatedAt` INTEGER")

                db.execSQL("ALTER TABLE `alarms` ADD COLUMN `skipDateKey` TEXT")
                db.execSQL("ALTER TABLE `alarms` ADD COLUMN `normalFallbackDateKey` TEXT")

                db.execSQL(
                    "ALTER TABLE `ringing_lock` ADD COLUMN `isNormalFallback` INTEGER NOT NULL DEFAULT 0"
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `location_check_state` (
                        `singletonId` INTEGER NOT NULL,
                        `lastCheckDateKey` TEXT,
                        `checksUsedToday` INTEGER NOT NULL,
                        `lastMidnightCheckDateKey` TEXT,
                        `lastPreAlarmCheckDateKey` TEXT,
                        `pendingMidnightCheckup` INTEGER NOT NULL,
                        `pendingUserId` TEXT,
                        `pendingDateKey` TEXT,
                        `pendingAlarmId` INTEGER,
                        `pendingAlarmLabel` TEXT,
                        `pendingAlarmTimeText` TEXT,
                        `pendingCreatedAt` INTEGER,
                        PRIMARY KEY(`singletonId`)
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DATABASE_NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
    }
}
