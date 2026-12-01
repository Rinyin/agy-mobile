package com.agymobile.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ServerEntity::class,
        ProjectEntity::class,
        SessionEntity::class,
        CachedEventEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class AgyDatabase : RoomDatabase() {
    abstract fun serverDao(): ServerDao
    abstract fun projectDao(): ProjectDao
    abstract fun sessionDao(): SessionDao
    abstract fun cachedEventDao(): CachedEventDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN context_usage_json TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        @Volatile
        private var instance: AgyDatabase? = null

        fun getInstance(context: Context): AgyDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AgyDatabase::class.java,
                    "agy_mobile.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
