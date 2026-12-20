package dtnsos.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        RescueTaskEntity::class,
        OfflineRouteEntity::class,
        OfflineRegionEntity::class,
        MqttOutboxEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class RescuerDatabase : RoomDatabase() {
    abstract fun rescueDao(): RescueDao

    companion object {
        @Volatile
        private var INSTANCE: RescuerDatabase? = null

        fun getInstance(context: Context): RescuerDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    RescuerDatabase::class.java,
                    "dtnsos_rescuer.db"
                ).fallbackToDestructiveMigration().build().also { INSTANCE = it }
            }
        }
    }
}

