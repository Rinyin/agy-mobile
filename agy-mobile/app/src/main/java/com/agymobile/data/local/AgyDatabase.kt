package com.agymobile.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ServerEntity::class,
        ProjectEntity::class,
        SessionEntity::class,
        CachedEventEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class AgyDatabase : RoomDatabase() {
    abstract fun serverDao(): ServerDao
    abstract fun projectDao(): ProjectDao
    abstract fun sessionDao(): SessionDao
    abstract fun cachedEventDao(): CachedEventDao

    companion object {
        @Volatile
        private var instance: AgyDatabase? = null

        fun getInstance(context: Context): AgyDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AgyDatabase::class.java,
                    "agy_mobile.db"
                )
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
