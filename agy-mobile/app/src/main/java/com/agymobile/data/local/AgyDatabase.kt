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
    version = 6,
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

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN agent_activity_json TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN subagent_count INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN running_subagent_count INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN has_swarm INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN swarm_working_count INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN swarm_member_count INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN metrics_json TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN auto_approve_all INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN parent_session_id TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN branch_from_seq INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE sessions ADD COLUMN branch_label TEXT NOT NULL DEFAULT ''"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE servers ADD COLUMN last_connected_at INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val existingColumns = HashSet<String>()
                db.query("PRAGMA table_info(sessions)").use { cursor ->
                    val nameIdx = cursor.getColumnIndex("name")
                    while (cursor.moveToNext()) {
                        val colName = when {
                            nameIdx >= 0 -> cursor.getString(nameIdx)
                            cursor.columnCount > 1 -> cursor.getString(1)
                            else -> null
                        }
                        if (!colName.isNullOrBlank()) {
                            existingColumns.add(colName.lowercase())
                        }
                    }
                }
                if ("pinned" !in existingColumns) {
                    db.execSQL(
                        "ALTER TABLE sessions ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0"
                    )
                }
                if ("pinned_at" !in existingColumns) {
                    db.execSQL(
                        "ALTER TABLE sessions ADD COLUMN pinned_at TEXT NOT NULL DEFAULT ''"
                    )
                }
                if ("archived" !in existingColumns) {
                    db.execSQL(
                        "ALTER TABLE sessions ADD COLUMN archived INTEGER NOT NULL DEFAULT 0"
                    )
                }
                if ("archived_at" !in existingColumns) {
                    db.execSQL(
                        "ALTER TABLE sessions ADD COLUMN archived_at TEXT NOT NULL DEFAULT ''"
                    )
                }
            }
        }

        val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6
        )

        @Volatile
        private var instance: AgyDatabase? = null

        fun getInstance(context: Context): AgyDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AgyDatabase::class.java,
                    "agy_mobile.db"
                )
                    .addMigrations(*ALL_MIGRATIONS)
                    .build()
                    .also { instance = it }
            }
    }
}
