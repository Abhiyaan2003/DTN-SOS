package dtnsos.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import dtnsos.core.RescueStatus
import dtnsos.core.RescueTask

@Entity(tableName = "rescue_tasks")
data class RescueTaskEntity(
    @PrimaryKey val packetIdHex: String,
    val status: String,
    val acceptedAtMs: Long? = null,
    val rescuedAtMs: Long? = null,
    val lastRssi: Int = 0,
    val routeId: String? = null,
    val regionId: String? = null,
    val locationManual: Boolean = false
) {
    fun toCore(): RescueTask = RescueTask(
        packetIdHex = packetIdHex,
        status = runCatching { RescueStatus.valueOf(status) }.getOrDefault(RescueStatus.NEW),
        acceptedAtMs = acceptedAtMs,
        rescuedAtMs = rescuedAtMs,
        lastRssi = lastRssi
    )

    companion object {
        fun fromCore(task: RescueTask, routeId: String? = null, regionId: String? = null, locationManual: Boolean = false) =
            RescueTaskEntity(
                packetIdHex = task.packetIdHex,
                status = task.status.name,
                acceptedAtMs = task.acceptedAtMs,
                rescuedAtMs = task.rescuedAtMs,
                lastRssi = task.lastRssi,
                routeId = routeId,
                regionId = regionId,
                locationManual = locationManual
            )
    }
}

@Entity(tableName = "offline_routes")
data class OfflineRouteEntity(
    @PrimaryKey val routeId: String,
    val originLat: Double,
    val originLon: Double,
    val destLat: Double,
    val destLon: Double,
    val distanceMeters: Double,
    val durationSec: Double,
    val routeJson: String,
    val downloadedAtMs: Long,
    val sizeBytes: Long
)

@Entity(tableName = "offline_regions")
data class OfflineRegionEntity(
    @PrimaryKey val regionId: String,
    val name: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double,
    val minZoom: Int,
    val maxZoom: Int,
    val status: String, // DOWNLOADING | READY | FAILED
    val progressPct: Int,
    val sizeBytes: Long,
    val localFilePath: String,
    val createdAtMs: Long
)

@Entity(tableName = "mqtt_outbox")
data class MqttOutboxEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val topic: String,
    val payloadJson: String,
    val attempts: Int = 0,
    val nextRetryMs: Long = 0L,
    val createdAtMs: Long = System.currentTimeMillis()
)

