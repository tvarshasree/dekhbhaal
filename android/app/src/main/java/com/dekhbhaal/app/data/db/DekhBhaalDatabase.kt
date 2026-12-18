package com.dekhbhaal.app.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

/**
 * Local database. Never backed up or transferred (see data_extraction_rules.xml): it holds
 * unsent events that belong to this phone only. Schema JSON is exported to app/schemas.
 */
@Database(
    entities = [ShedIncidentEntity::class, EventEntity::class, MonitorStateEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class DekhBhaalDatabase : RoomDatabase() {
    abstract fun shedDao(): ShedDao

    companion object {
        const val NAME = "dekhbhaal.db"

        fun create(context: Context): DekhBhaalDatabase =
            Room.databaseBuilder(context.applicationContext, DekhBhaalDatabase::class.java, NAME).build()
    }
}
