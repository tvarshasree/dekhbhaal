package com.dekhbhaal.app.data.db

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.room.migration.Migration
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Local database. Never backed up or transferred (see data_extraction_rules.xml): it holds
 * unsent events that belong to this phone only. Schema JSON is exported to app/schemas.
 */
@Database(
    entities = [
        ShedIncidentEntity::class,
        EventEntity::class,
        MonitorStateEntity::class,
        SeenAttemptEntity::class,
        CaretakerIncidentEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class DekhBhaalDatabase : RoomDatabase() {
    abstract fun shedDao(): ShedDao
    abstract fun caretakerAlertDao(): CaretakerAlertDao

    companion object {
        const val NAME = "dekhbhaal.db"

        fun create(context: Context): DekhBhaalDatabase =
            Room.databaseBuilder(context.applicationContext, DekhBhaalDatabase::class.java, NAME)
                .addMigrations(MIGRATION_1_2)
                .build()

        /** Adds the caretaker alert tables. The shed's queued events are not touched. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `seen_attempts` " +
                        "(`attempt_id` TEXT NOT NULL, `received_at_ms` INTEGER NOT NULL, PRIMARY KEY(`attempt_id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `caretaker_incidents` (`incident_id` TEXT NOT NULL, " +
                        "`shed_name` TEXT NOT NULL, `opened_at_ms` INTEGER NOT NULL, " +
                        "`last_attempt_number` INTEGER NOT NULL, `local_ack_state` TEXT NOT NULL, " +
                        "`ack_at_ms` INTEGER, `resolved_at_ms` INTEGER, PRIMARY KEY(`incident_id`))",
                )
            }
        }
    }
}
