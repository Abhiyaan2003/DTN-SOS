package dtnsos.core

enum class RescueStatus {
    NEW,
    ACCEPTED,
    RESCUED,
    STALE
}

enum class DeliveredPolicy {
    ON_RECEIVE,
    ON_ACCEPT
}

enum class RescuerSortMode {
    PRIORITY_THEN_DISTANCE,
    DISTANCE_ONLY
}

data class RescueTask(
    val packetIdHex: String,
    val status: RescueStatus = RescueStatus.NEW,
    val acceptedAtMs: Long? = null,
    val rescuedAtMs: Long? = null,
    val lastRssi: Int = 0
)

/**
 * Pure state machine for rescuer task transitions (FR-17, FR-18, FR-21).
 */
object RescueTaskStateMachine {

    fun onPacketReceived(existing: RescueTask?, packetIdHex: String, rssi: Int): RescueTask {
        return existing?.copy(lastRssi = rssi)
            ?: RescueTask(packetIdHex = packetIdHex, status = RescueStatus.NEW, lastRssi = rssi)
    }

    fun accept(task: RescueTask, nowMs: Long): RescueTask {
        if (task.status == RescueStatus.RESCUED || task.status == RescueStatus.STALE) return task
        return task.copy(status = RescueStatus.ACCEPTED, acceptedAtMs = task.acceptedAtMs ?: nowMs)
    }

    fun markRescued(task: RescueTask, nowMs: Long): RescueTask {
        return task.copy(status = RescueStatus.RESCUED, rescuedAtMs = nowMs)
    }

    fun evaluateExpiry(task: RescueTask, expiresAtMs: Long, nowMs: Long): RescueTask {
        if (task.status == RescueStatus.RESCUED) return task
        return if (nowMs >= expiresAtMs) task.copy(status = RescueStatus.STALE) else task
    }
}

data class RescuerQueueItem(
    val packet: SosPacket,
    val task: RescueTask,
    val straightLineMeters: Double,
    val bearingDegrees: Double
)

/**
 * Pure sorting and radius-filtering for the Rescuer SOS queue (FR-17).
 */
object RescuerQueue {

    fun buildQueue(
        packets: List<SosPacket>,
        tasksById: Map<String, RescueTask>,
        rescuerPos: LatLon,
        radiusKm: Double = Config.DEFAULT_RESCUE_RADIUS_KM,
        sortMode: RescuerSortMode = RescuerSortMode.PRIORITY_THEN_DISTANCE,
        nowMs: Long,
        includeRescued: Boolean = false
    ): List<RescuerQueueItem> {
        val maxMeters = radiusKm * 1000.0
        val items = mutableListOf<RescuerQueueItem>()

        for (pkt in packets) {
            val idHex = pkt.packetIdHex()
            val rawTask = tasksById[idHex] ?: RescueTask(packetIdHex = idHex)
            val expiresAtMs = (pkt.timestamp * 1000L) + (pkt.ttlHours.toLong() * 3600L * 1000L)
            val task = RescueTaskStateMachine.evaluateExpiry(rawTask, expiresAtMs, nowMs)

            if (!includeRescued && task.status == RescueStatus.RESCUED) continue

            val victimPos = LatLon(pkt.latitudeDegrees, pkt.longitudeDegrees)
            val distMeters = GeoMath.haversineMeters(rescuerPos, victimPos)
            if (distMeters > maxMeters) continue

            val bearing = GeoMath.bearingDegrees(rescuerPos, victimPos)
            items.add(
                RescuerQueueItem(
                    packet = pkt,
                    task = task,
                    straightLineMeters = distMeters,
                    bearingDegrees = bearing
                )
            )
        }

        val comparator = when (sortMode) {
            RescuerSortMode.PRIORITY_THEN_DISTANCE -> compareByDescending<RescuerQueueItem> { it.packet.triage.toInt() }
                .thenByDescending { it.packet.priority }
                .thenBy { it.straightLineMeters }
            RescuerSortMode.DISTANCE_ONLY -> compareBy<RescuerQueueItem> { it.straightLineMeters }
                .thenByDescending { it.packet.triage.toInt() }
        }

        return items.sortedWith(comparator)
    }
}

