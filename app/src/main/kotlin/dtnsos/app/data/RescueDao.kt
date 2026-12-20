package dtnsos.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RescueDao {
    @Query("SELECT * FROM rescue_tasks")
    fun observeAllTasks(): Flow<List<RescueTaskEntity>>

    @Query("SELECT * FROM rescue_tasks WHERE packetIdHex = :packetIdHex LIMIT 1")
    suspend fun getTask(packetIdHex: String): RescueTaskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTask(entity: RescueTaskEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRoute(entity: OfflineRouteEntity)

    @Query("SELECT * FROM offline_routes WHERE routeId = :routeId LIMIT 1")
    suspend fun getRoute(routeId: String): OfflineRouteEntity?

    @Query("SELECT * FROM offline_regions ORDER BY createdAtMs DESC")
    fun observeRegions(): Flow<List<OfflineRegionEntity>>

    @Query("SELECT * FROM offline_regions WHERE regionId = :regionId LIMIT 1")
    suspend fun getRegion(regionId: String): OfflineRegionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertRegion(entity: OfflineRegionEntity)

    @Query("DELETE FROM offline_regions WHERE regionId = :regionId")
    suspend fun deleteRegion(regionId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueueMqtt(entity: MqttOutboxEntity): Long

    @Query("SELECT * FROM mqtt_outbox WHERE nextRetryMs <= :nowMs ORDER BY createdAtMs ASC")
    suspend fun getDueMqttMessages(nowMs: Long): List<MqttOutboxEntity>

    @Query("DELETE FROM mqtt_outbox WHERE id = :id")
    suspend fun deleteMqttMessage(id: Long)

    @Query("UPDATE mqtt_outbox SET attempts = :attempts, nextRetryMs = :nextRetryMs WHERE id = :id")
    suspend fun updateMqttRetry(id: Long, attempts: Int, nextRetryMs: Long)
}

