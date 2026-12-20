package dtnsos.app.ui.screens.rescuer

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dtnsos.app.data.OfflineRegionEntity
import dtnsos.app.data.OfflineRouteEntity
import dtnsos.app.data.RescueDao
import dtnsos.app.data.RescueTaskEntity
import dtnsos.app.data.RescuerDatabase
import dtnsos.app.rescue.providers.OpenRouteServiceRoutingProvider
import dtnsos.app.rescue.providers.PackDownloadState
import dtnsos.app.rescue.providers.PmTilesPackProvider
import dtnsos.app.rescue.providers.RouteProfile
import dtnsos.app.rescue.providers.RoutingProvider
import dtnsos.app.rescue.providers.TileProvider
import dtnsos.core.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

data class RescuerUiState(
    val stationMode: Boolean = false,
    val deliveredPolicy: DeliveredPolicy = DeliveredPolicy.ON_ACCEPT,
    val rescuerPos: LatLon = LatLon(22.5726, 88.3639),
    val hasGpsFix: Boolean = false,
    val radiusKm: Double = Config.DEFAULT_RESCUE_RADIUS_KM,
    val sortMode: RescuerSortMode = RescuerSortMode.PRIORITY_THEN_DISTANCE,
    val queue: List<RescuerQueueItem> = emptyList(),
    val history: List<RescuerQueueItem> = emptyList(),
    val regions: List<OfflineRegionEntity> = emptyList(),
    val catalog: List<PmTilesPackSpec> = emptyList(),
    val activePackUri: String? = null,
    val selectedPacketIdHex: String? = null,
    val activeNavItem: RescuerQueueItem? = null,
    val activeNavRoute: CachedRoute? = null,
    val directMode: Boolean = false,
    val downloadProgressPct: Int? = null,
    val downloadError: String? = null,
    val offlineReadyForSelected: Boolean = false,
    val isOnline: Boolean = false
)

class RescuerController(
    private val context: Context,
    private val dao: RescueDao = RescuerDatabase.getInstance(context).rescueDao(),
    private val tileProvider: TileProvider = PmTilesPackProvider(context, dao),
    private val routingProvider: RoutingProvider = OpenRouteServiceRoutingProvider(
        apiKeyProvider = {
            context.getSharedPreferences("dtnsos_prefs", Context.MODE_PRIVATE)
                .getString("ors_api_key", "") ?: ""
        }
    ),
    private val onRescueAccepted: (ByteArray) -> Unit = {},
    private val onRescueCompleted: (ByteArray) -> Unit = {},
    private val onDeliveredPolicyChanged: (DeliveredPolicy) -> Unit = {},
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
) {
    private val _state = MutableStateFlow(
        RescuerUiState(
            catalog = tileProvider.catalog(),
            isOnline = checkOnline()
        )
    )
    val state: StateFlow<RescuerUiState> = _state.asStateFlow()

    private var latestPackets: List<SosPacket> = emptyList()
    private var latestTasks: Map<String, RescueTask> = emptyMap()

    init {
        scope.launch {
            dao.observeAllTasks().collect { entities ->
                latestTasks = entities.associate { it.packetIdHex to it.toCore() }
                rebuildQueue()
            }
        }
        scope.launch {
            tileProvider.listLocalPacks().collect { regions ->
                val readyUri = regions.firstOrNull { it.status == "READY" }
                    ?.let { tileProvider.pmtilesUriFor(it) }
                _state.update { it.copy(regions = regions, activePackUri = readyUri) }
            }
        }
    }

    fun updatePackets(packets: List<SosPacket>, rssiById: Map<String, Int> = emptyMap()) {
        latestPackets = packets
        scope.launch(Dispatchers.IO) {
            for (pkt in packets) {
                val idHex = pkt.packetIdHex()
                val existing = dao.getTask(idHex)?.toCore()
                val updated = RescueTaskStateMachine.onPacketReceived(
                    existing = existing,
                    packetIdHex = idHex,
                    rssi = rssiById[idHex] ?: existing?.lastRssi ?: -72
                )
                if (existing == null || existing != updated) {
                    dao.upsertTask(RescueTaskEntity.fromCore(updated))
                }
            }
        }
        rebuildQueue()
    }

    fun updateRescuerLocation(lat: Double, lon: Double, hasFix: Boolean) {
        _state.update {
            it.copy(
                rescuerPos = LatLon(lat, lon),
                hasGpsFix = hasFix,
                isOnline = checkOnline()
            )
        }
        rebuildQueue()
    }

    fun setStationMode(station: Boolean) {
        _state.update { it.copy(stationMode = station) }
    }

    fun setDeliveredPolicy(policy: DeliveredPolicy) {
        _state.update { it.copy(deliveredPolicy = policy) }
        onDeliveredPolicyChanged(policy)
    }

    fun setRadiusKm(km: Double) {
        _state.update { it.copy(radiusKm = km) }
        rebuildQueue()
    }

    fun setSortMode(mode: RescuerSortMode) {
        _state.update { it.copy(sortMode = mode) }
        rebuildQueue()
    }

    fun selectPacket(packetIdHex: String?) {
        _state.update {
            it.copy(
                selectedPacketIdHex = packetIdHex,
                downloadProgressPct = null,
                downloadError = null,
                offlineReadyForSelected = false
            )
        }
        if (packetIdHex != null) {
            scope.launch(Dispatchers.IO) {
                val entity = dao.getTask(packetIdHex)
                val hasRoute = entity?.routeId != null && dao.getRoute(entity.routeId) != null
                val hasPack = _state.value.activePackUri != null
                _state.update { it.copy(offlineReadyForSelected = hasRoute || hasPack) }
            }
        }
    }

    fun startRescue(item: RescuerQueueItem) {
        val idHex = item.packet.packetIdHex()
        val nowMs = System.currentTimeMillis()
        val accepted = RescueTaskStateMachine.accept(item.task, nowMs)

        // Notify Router if ON_ACCEPT is active
        onRescueAccepted(item.packet.packetId)

        scope.launch {
            dao.upsertTask(RescueTaskEntity.fromCore(accepted))

            val origin = _state.value.rescuerPos
            val dest = LatLon(item.packet.latitudeDegrees, item.packet.longitudeDegrees)
            val bounds = GeoMath.boundingBoxWithBuffer(listOf(origin, dest), Config.DEFAULT_BBOX_BUFFER_KM)
            val matchingPacks = tileProvider.findPacksCovering(bounds)

            // 1. Download matching .pmtiles pack if not already READY
            var downloadedRegionId: String? = null
            val targetPack = matchingPacks.firstOrNull() ?: tileProvider.catalog().firstOrNull()
            if (targetPack != null) {
                val existing = dao.getRegion(targetPack.id)
                if (existing?.status == "READY" && tileProvider.pmtilesUriFor(existing) != null) {
                    downloadedRegionId = existing.regionId
                } else {
                    tileProvider.downloadPack(targetPack).collect { dl ->
                        when (dl) {
                            is PackDownloadState.Progress -> _state.update {
                                it.copy(downloadProgressPct = dl.percent, downloadError = null)
                            }
                            is PackDownloadState.Ready -> {
                                downloadedRegionId = dl.region.regionId
                                _state.update { it.copy(downloadProgressPct = 100) }
                            }
                            is PackDownloadState.Error -> _state.update {
                                it.copy(downloadError = dl.message, downloadProgressPct = null)
                            }
                        }
                    }
                }
            }

            // 2. Fetch and cache route from OpenRouteService v2
            var savedRouteId: String? = null
            val routeRes = routingProvider.fetchRoute(origin, dest, RouteProfile.FOOT_WALKING)
            routeRes.onSuccess { route ->
                savedRouteId = route.routeId
                val json = route.toJson()
                dao.upsertRoute(
                    OfflineRouteEntity(
                        routeId = route.routeId,
                        originLat = origin.lat,
                        originLon = origin.lon,
                        destLat = dest.lat,
                        destLon = dest.lon,
                        distanceMeters = route.distanceMeters,
                        durationSec = route.durationSec,
                        routeJson = json,
                        downloadedAtMs = route.downloadedAtMs,
                        sizeBytes = json.toByteArray(Charsets.UTF_8).size.toLong()
                    )
                )
                _state.update { it.copy(activeNavRoute = route) }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        downloadError = it.downloadError ?: (err.message ?: "Route download failed (Direct mode available)")
                    )
                }
            }

            dao.upsertTask(
                RescueTaskEntity.fromCore(
                    accepted,
                    routeId = savedRouteId,
                    regionId = downloadedRegionId
                )
            )
            _state.update {
                it.copy(
                    offlineReadyForSelected = (savedRouteId != null || downloadedRegionId != null),
                    downloadProgressPct = null
                )
            }
        }
    }

    fun openNavigation(item: RescuerQueueItem) {
        scope.launch {
            val taskEntity = dao.getTask(item.packet.packetIdHex())
            val cachedRoute = taskEntity?.routeId?.let { dao.getRoute(it) }?.let {
                runCatching { CachedRoute.fromJson(it.routeJson) }.getOrNull()
            }
            _state.update {
                it.copy(
                    selectedPacketIdHex = null,
                    activeNavItem = item,
                    activeNavRoute = cachedRoute,
                    directMode = (cachedRoute == null && it.activePackUri == null)
                )
            }
        }
    }

    fun closeNavigation() {
        _state.update { it.copy(activeNavItem = null) }
    }

    fun setDirectMode(direct: Boolean) {
        _state.update { it.copy(directMode = direct) }
    }

    fun markRescued(item: RescuerQueueItem) {
        val nowMs = System.currentTimeMillis()
        val rescued = RescueTaskStateMachine.markRescued(item.task, nowMs)
        onRescueCompleted(item.packet.packetId)
        scope.launch {
            dao.upsertTask(RescueTaskEntity.fromCore(rescued))
            _state.update {
                it.copy(
                    selectedPacketIdHex = null,
                    activeNavItem = null
                )
            }
        }
    }

    fun downloadPack(pack: PmTilesPackSpec) {
        scope.launch {
            tileProvider.downloadPack(pack).collect { dl ->
                when (dl) {
                    is PackDownloadState.Progress -> _state.update {
                        it.copy(downloadProgressPct = dl.percent, downloadError = null)
                    }
                    is PackDownloadState.Ready -> _state.update {
                        it.copy(downloadProgressPct = null, downloadError = null)
                    }
                    is PackDownloadState.Error -> _state.update {
                        it.copy(downloadProgressPct = null, downloadError = dl.message)
                    }
                }
            }
        }
    }

    fun deletePack(regionId: String) {
        scope.launch { tileProvider.deletePack(regionId) }
    }

    private fun rebuildQueue() {
        val s = _state.value
        val nowMs = System.currentTimeMillis()
        val active = RescuerQueue.buildQueue(
            packets = latestPackets,
            tasksById = latestTasks,
            rescuerPos = s.rescuerPos,
            radiusKm = s.radiusKm,
            sortMode = s.sortMode,
            nowMs = nowMs,
            includeRescued = false
        )
        val allWithRescued = RescuerQueue.buildQueue(
            packets = latestPackets,
            tasksById = latestTasks,
            rescuerPos = s.rescuerPos,
            radiusKm = 10_000.0,
            sortMode = s.sortMode,
            nowMs = nowMs,
            includeRescued = true
        )
        val history = allWithRescued.filter { it.task.status == RescueStatus.RESCUED }
        _state.update {
            it.copy(
                queue = active,
                history = history,
                isOnline = checkOnline()
            )
        }
    }

    private fun checkOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}

