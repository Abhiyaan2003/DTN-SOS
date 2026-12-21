package dtnsos.app.service

import android.app.*
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import dtnsos.app.ble.BleAdvertiser
import dtnsos.app.ble.BleScanner
import dtnsos.app.location.LocationBuffer
import dtnsos.app.net.MqttPublisher
import dtnsos.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ServiceUiState(
    val role: NodeRole = NodeRole.MULE,
    val isRunning: Boolean = false,
    val heldPacketsCount: Int = 0,
    val heldPackets: List<BufferedPacket> = emptyList(),
    val lastEventMessage: String = "Idle",
    val advStatus: String = "Stopped",
    val scanStatus: String = "Stopped"
)

/**
 * Foreground Service running the BLE advertiser, scanner, and DTN Router.
 * Reference: ARCHITECTURE.md §3, §8.
 */
class BleForegroundService : Service() {

    companion object {
        private const val TAG = "BleService"
        private const val CHANNEL_ID = "dtnsos_ble_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "dtnsos.app.action.START"
        const val ACTION_STOP = "dtnsos.app.action.STOP"
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    @OptIn(ExperimentalCoroutinesApi::class)
    private val singleThreadContext = Dispatchers.Default.limitedParallelism(1)

    private val _uiState = MutableStateFlow(ServiceUiState())
    val uiState: StateFlow<ServiceUiState> = _uiState.asStateFlow()

    private var advertiser: BleAdvertiser? = null
    private var scanner: BleScanner? = null
    private var tickerJob: Job? = null
    private var mqttPublisher: MqttPublisher? = null
    private var locationBuffer: LocationBuffer? = null
    private val lastRssiById = HashMap<String, Int>()
    private val uploadedToMqttIds = HashSet<String>()
    private var gatewayHeartbeatTick = 0

    // Pure Router instance
    lateinit var router: Router
        private set

    val nodeId = ByteArray(4) { (0x10 + it).toByte() }

    inner class LocalBinder : Binder() {
        fun getService(): BleForegroundService = this@BleForegroundService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        mqttPublisher = MqttPublisher(applicationContext)
        locationBuffer = LocationBuffer(applicationContext)

        router = Router(
            role = NodeRole.MULE,
            nodeId = nodeId,
            clock = SystemClock,
            rng = SystemRng
        )

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter

        if (adapter != null) {
            advertiser = BleAdvertiser(adapter) { status ->
                _uiState.value = _uiState.value.copy(advStatus = status)
            }
            scanner = BleScanner(
                adapter = adapter,
                onPacketScanned = { raw, rssi ->
                    serviceScope.launch(singleThreadContext) {
                        handleScannedPacket(raw, rssi)
                    }
                },
                onStatusChanged = { status ->
                    _uiState.value = _uiState.value.copy(scanStatus = status)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopDtn()
            else -> startDtn()
        }
        return START_STICKY
    }

    fun setRole(newRole: NodeRole) {
        serviceScope.launch(singleThreadContext) {
            val prevRole = router.role
            router = Router(
                role = newRole,
                nodeId = nodeId,
                clock = SystemClock,
                rng = SystemRng,
                buffer = router.buffer,
                bloomFilter = router.bloomFilter,
                deliveredPolicy = router.deliveredPolicy
            )
            _uiState.value = _uiState.value.copy(role = newRole)
            if (newRole == NodeRole.GATEWAY) {
                publishGatewayHeartbeatAndSubscribe()
            } else if (prevRole == NodeRole.GATEWAY) {
                publishGatewayOffline()
            }
        }
    }

    fun setDeliveredPolicy(policy: DeliveredPolicy) {
        serviceScope.launch(singleThreadContext) {
            router = Router(
                role = router.role,
                nodeId = nodeId,
                clock = SystemClock,
                rng = SystemRng,
                buffer = router.buffer,
                bloomFilter = router.bloomFilter,
                deliveredPolicy = policy
            )
        }
    }

    fun refreshGatewayMqtt() {
        mqttPublisher?.disconnect()
        if (router.role == NodeRole.GATEWAY) {
            publishGatewayHeartbeatAndSubscribe()
        }
    }

    fun notifyRescueAccepted(packetId: ByteArray) {
        serviceScope.launch(singleThreadContext) {
            val actions = router.process(RouterEvent.RescueAccepted(packetId))
            handleRouterActions(actions)
        }
    }

    fun notifyRescueCompleted(packetId: ByteArray) {
        serviceScope.launch(singleThreadContext) {
            val actions = router.process(RouterEvent.RescueCompleted(packetId))
            handleRouterActions(actions)
        }
    }

    fun createSos(triage: TriageLevel, headCount: UByte, freeText: String, lat: Double, lon: Double) {
        if (!_uiState.value.isRunning) {
            startDtn()
        }
        serviceScope.launch(singleThreadContext) {
            val nowMs = System.currentTimeMillis()
            val actions = router.process(
                RouterEvent.UserCreatedSos(
                    triage = triage,
                    headCount = headCount,
                    freeText = freeText,
                    latitude = lat,
                    longitude = lon,
                    nowMs = nowMs
                )
            )
            handleRouterActions(actions)
        }
    }

    fun clearBuffer() {
        serviceScope.launch(singleThreadContext) {
            uploadedToMqttIds.clear()
            val actions = router.process(RouterEvent.ClearBuffer)
            handleRouterActions(actions)
            advertiser?.updateQueue(emptyList())
        }
    }

    private fun startDtn() {
        startForegroundNotification()
        scanner?.start()
        advertiser?.start()

        tickerJob?.cancel()
        tickerJob = serviceScope.launch(singleThreadContext) {
            while (isActive) {
                delay(Config.ROTATION_MS)
                val actions = router.process(RouterEvent.Tick(System.currentTimeMillis()))
                handleRouterActions(actions)
                uploadHeldPacketsIfOnline()
                advertiser?.rotate()
                serviceScope.launch(Dispatchers.IO) {
                    mqttPublisher?.flushOutbox()
                    if (router.role == NodeRole.GATEWAY && (++gatewayHeartbeatTick % 6 == 1)) {
                        publishGatewayHeartbeatAndSubscribe()
                    }
                }
            }
        }

        _uiState.value = _uiState.value.copy(isRunning = true)
    }

    private fun publishGatewayHeartbeatAndSubscribe() {
        val publisher = mqttPublisher ?: return
        val gwIdHex = nodeId.joinToString("") { "%02x".format(it) }
        val loc = locationBuffer?.getLastKnownLocation()
        val lat = loc?.latitude ?: LocationBuffer.DEFAULT_LAT
        val lon = loc?.longitude ?: LocationBuffer.DEFAULT_LON

        serviceScope.launch(Dispatchers.IO) {
            publisher.publishGatewayPresence(gwIdHex, lat, lon)
            publisher.ensureDispatchSubscribed(gwIdHex) { assignedPacket ->
                serviceScope.launch(singleThreadContext) {
                    router.buffer.add(assignedPacket, System.currentTimeMillis())
                    _uiState.value = _uiState.value.copy(
                        heldPacketsCount = router.buffer.getHeldPackets().size,
                        heldPackets = router.buffer.getHeldPackets(),
                        lastEventMessage = "[DISPATCH] Assigned SOS ${assignedPacket.packetIdHex()}"
                    )
                }
            }
        }
    }

    private fun publishGatewayOffline() {
        val publisher = mqttPublisher ?: return
        val gwIdHex = nodeId.joinToString("") { "%02x".format(it) }
        serviceScope.launch(Dispatchers.IO) {
            publisher.publishGatewayOffline(gwIdHex)
        }
    }

    private fun stopDtn() {
        if (router.role == NodeRole.GATEWAY) {
            publishGatewayOffline()
        }
        tickerJob?.cancel()
        advertiser?.stop()
        scanner?.stop()
        _uiState.value = _uiState.value.copy(isRunning = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun handleScannedPacket(raw: ByteArray, rssi: Int) {
        val nowMs = System.currentTimeMillis()
        if (raw.size == SosPacket.SIZE_BYTES) {
            val idHex = raw.copyOfRange(SosPacket.OFFSET_PACKET_ID, SosPacket.OFFSET_PACKET_ID + 8)
                .joinToString("") { "%02x".format(it) }
            lastRssiById[idHex] = rssi
        }
        val actions = router.process(RouterEvent.Scanned(raw, rssi, nowMs))
        handleRouterActions(actions)
    }

    private fun handleRouterActions(actions: List<RouterAction>) {
        for (action in actions) {
            when (action) {
                is RouterAction.SetAdvertiseQueue -> {
                    advertiser?.updateQueue(action.items)
                }
                is RouterAction.EmitAckBeacon -> {
                    val encoded = BeaconCodec.encodeAck(action.beacon)
                    advertiser?.updateQueue(listOf(encoded))
                }
                is RouterAction.EmitGatewayBeacon -> {
                    val encoded = BeaconCodec.encodeGateway(action.beacon)
                    advertiser?.updateQueue(listOf(encoded))
                }
                is RouterAction.UiEvent -> {
                    _uiState.value = _uiState.value.copy(
                        lastEventMessage = "[${action.kind}] ${action.message}"
                    )
                }
                is RouterAction.Store -> {
                    Log.i(TAG, "Stored SOS packet: ${action.packet.packetIdHex()}")
                    uploadHeldPacketsIfOnline()
                }
                is RouterAction.PublishToMqtt -> {
                    val idHex = action.packet.packetIdHex()
                    uploadedToMqttIds.add(idHex)
                    val rssi = lastRssiById[idHex] ?: -70
                    val gwIdHex = nodeId.joinToString("") { "%02x".format(it) }
                    Log.i(TAG, "Gateway delivered SOS: $idHex")
                    serviceScope.launch(Dispatchers.IO) {
                        mqttPublisher?.publishPacket(action.packet, gwIdHex, rssi)
                    }
                }
                is RouterAction.PublishRescueStatus -> {
                    val idHex = action.packetId.joinToString("") { "%02x".format(it) }
                    val gwIdHex = nodeId.joinToString("") { "%02x".format(it) }
                    Log.i(TAG, "Gateway rescue status ${action.status}: $idHex")
                    serviceScope.launch(Dispatchers.IO) {
                        mqttPublisher?.publishRescueStatus(idHex, action.status.name, gwIdHex)
                    }
                }
                is RouterAction.Drop -> {
                    Log.d(TAG, "Dropped packet: ${action.reason}")
                }
            }
        }
        _uiState.value = _uiState.value.copy(
            heldPacketsCount = router.buffer.getHeldPackets().size,
            heldPackets = router.buffer.getHeldPackets()
        )
    }

    private fun uploadHeldPacketsIfOnline() {
        val publisher = mqttPublisher ?: return
        if (!publisher.isOnline()) return
        val reporterIdHex = nodeId.joinToString("") { "%02x".format(it) }
        for (item in router.buffer.getHeldPackets()) {
            val idHex = item.packet.packetIdHex()
            if (uploadedToMqttIds.add(idHex)) {
                val rssi = lastRssiById[idHex] ?: -70
                val pkt = item.packet
                Log.i(TAG, "Device is online (${router.role}); uploading SOS $idHex to dashboard")
                serviceScope.launch(Dispatchers.IO) {
                    publisher.publishPacket(pkt, reporterIdHex, rssi)
                }
            }
        }
    }

    private fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DTN-SOS Active")
            .setContentText("Connectionless BLE SOS relay is running")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "DTN-SOS BLE Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps connectionless BLE scanner and advertiser running in foreground"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        advertiser?.stop()
        scanner?.stop()
    }
}
