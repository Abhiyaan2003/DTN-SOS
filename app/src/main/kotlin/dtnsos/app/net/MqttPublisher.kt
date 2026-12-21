package dtnsos.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.hivemq.client.mqtt.MqttClientTransportConfig
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client
import dtnsos.app.data.MqttOutboxEntity
import dtnsos.app.data.RescueDao
import dtnsos.app.data.RescuerDatabase
import dtnsos.core.DecodeResult
import dtnsos.core.MsgType
import dtnsos.core.PacketCodec
import dtnsos.core.SosPacket
import dtnsos.core.TriageLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.UUID
import kotlin.math.min

/**
 * HiveMQ MQTT publisher over TLS (port 8883) with Room outbox & exponential backoff.
 *
 * Verified against HiveMQ Java client docs (com.hivemq:hivemq-mqtt-client:1.3.12):
 *   Mqtt5Client.builder().identifier(...).serverHost("broker.hivemq.com").serverPort(8883)
 *     .sslWithDefaultConfig().buildBlocking()
 */
class MqttPublisher(
    private val context: Context,
    private val dao: RescueDao = RescuerDatabase.getInstance(context).rescueDao()
) {
    private val prefs = context.getSharedPreferences("dtnsos_prefs", Context.MODE_PRIVATE)
    private val clientId: String by lazy {
        val existing = prefs.getString("mqtt_client_id", null)
        if (!existing.isNullOrBlank()) existing
        else "dtnsos-${UUID.randomUUID().toString().take(12)}".also {
            prefs.edit().putString("mqtt_client_id", it).apply()
        }
    }

    private var client: Mqtt5BlockingClient? = null
    private var connectedHost: String? = null
    private var connectedPort: Int = -1
    private var subscribedDispatchTopic: String? = null

    fun sessionCode(): String =
        prefs.getString("session_code", DEFAULT_SESSION_CODE)
            ?.trim()?.uppercase()?.ifBlank { DEFAULT_SESSION_CODE } ?: DEFAULT_SESSION_CODE

    fun brokerHost(): String =
        prefs.getString("broker_host", DEFAULT_BROKER_HOST)
            ?.trim()?.ifBlank { DEFAULT_BROKER_HOST } ?: DEFAULT_BROKER_HOST

    fun brokerPort(): Int = prefs.getInt("broker_port", DEFAULT_BROKER_PORT)

    fun sessionToken(): String =
        prefs.getString("mqtt_access_token", "")?.trim().orEmpty()

    fun saveSettings(sessionCode: String, brokerAddress: String, accessToken: String) {
        val (host, port) = parseHostPort(brokerAddress)
        prefs.edit()
            .putString("session_code", sessionCode.trim().uppercase().ifBlank { DEFAULT_SESSION_CODE })
            .putString("broker_host", host)
            .putInt("broker_port", port)
            .putString("mqtt_access_token", accessToken.trim())
            .apply()
        disconnect()
    }

    suspend fun publishPacket(packet: SosPacket, gatewayIdHex: String, rssi: Int): Boolean {
        // Guard: publish only valid, verified packets
        val encoded = PacketCodec.encode(packet)
        if (PacketCodec.decode(encoded) !is DecodeResult.Ok) {
            Log.w(TAG, "Refusing to publish invalid packet ${packet.packetIdHex()}")
            return false
        }

        val topic = "dtnsos/${sessionCode()}/packets"
        val json = buildPacketJson(packet, gatewayIdHex, rssi, System.currentTimeMillis() / 1000L, sessionToken())
        dao.enqueueMqtt(MqttOutboxEntity(topic = topic, payloadJson = json))
        Log.i(TAG, "Enqueued SOS ${packet.packetIdHex()} for $topic")
        return flushOutbox() > 0
    }

    suspend fun publishRescueStatus(packetIdHex: String, status: String, rescuerIdHex: String): Boolean {
        val topic = "dtnsos/${sessionCode()}/status"
        val json = buildStatusJson(packetIdHex, status, rescuerIdHex, System.currentTimeMillis() / 1000L, sessionToken())
        dao.enqueueMqtt(MqttOutboxEntity(topic = topic, payloadJson = json))
        Log.i(TAG, "Enqueued status $status for $packetIdHex on $topic")
        return flushOutbox() > 0
    }

    suspend fun flushOutbox(): Int = withContext(Dispatchers.IO) {
        if (!isOnline()) return@withContext 0
        val nowMs = System.currentTimeMillis()
        val due = dao.getDueMqttMessages(nowMs)
        if (due.isEmpty()) return@withContext 0

        var sentCount = 0
        val mqtt = ensureConnected()
        if (mqtt == null) {
            for (item in due) {
                val nextAttempts = item.attempts + 1
                dao.updateMqttRetry(item.id, nextAttempts, nowMs + backoffMs(nextAttempts))
            }
            return@withContext 0
        }

        for (item in due) {
            try {
                mqtt.publishWith()
                    .topic(item.topic)
                    .qos(MqttQos.AT_LEAST_ONCE)
                    .retain(false)
                    .payload(item.payloadJson.toByteArray(Charsets.UTF_8))
                    .send()
                dao.deleteMqttMessage(item.id)
                sentCount++
            } catch (t: Throwable) {
                Log.w(TAG, "MQTT publish failed for outbox#${item.id}: ${t.message}")
                val nextAttempts = item.attempts + 1
                dao.updateMqttRetry(item.id, nextAttempts, nowMs + backoffMs(nextAttempts))
                disconnect()
                break
            }
        }
        sentCount
    }

    suspend fun testConnection(brokerAddress: String): Result<Unit> = withContext(Dispatchers.IO) {
        val (host, port) = parseHostPort(brokerAddress)
        try {
            val testClient = buildMqttClient("dtnsos-test-${UUID.randomUUID().toString().take(8)}", host, port)
            testClient.connect()
            testClient.disconnect()
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun buildMqttClient(id: String, host: String, port: Int): Mqtt5BlockingClient {
        System.setProperty("java.net.preferIPv4Stack", "true")
        System.setProperty("java.net.preferIPv6Addresses", "false")
        val ipv4Addr = runCatching {
            InetAddress.getAllByName(host)
                .firstOrNull { it is Inet4Address }
                ?.let { InetAddress.getByAddress(host, it.address) }
        }.getOrNull()

        val transport = if (ipv4Addr != null) {
            MqttClientTransportConfig.builder()
                .serverAddress(InetSocketAddress(ipv4Addr, port))
                .sslWithDefaultConfig()
                .build()
        } else {
            MqttClientTransportConfig.builder()
                .serverHost(host)
                .serverPort(port)
                .sslWithDefaultConfig()
                .build()
        }

        return Mqtt5Client.builder()
            .identifier(id)
            .transportConfig(transport)
            .buildBlocking()
    }

    private fun ensureConnected(): Mqtt5BlockingClient? {
        val host = brokerHost()
        val port = brokerPort()
        val current = client
        if (current != null && current.state.isConnected && connectedHost == host && connectedPort == port) {
            return current
        }
        return try {
            disconnect()
            val c = buildMqttClient(clientId, host, port)
            c.connect()
            client = c
            connectedHost = host
            connectedPort = port
            c
        } catch (t: Throwable) {
            Log.w(TAG, "MQTT connect failed: ${t.message}")
            null
        }
    }

    suspend fun publishGatewayPresence(
        gatewayIdHex: String,
        lat: Double,
        lon: Double,
        status: String = "ONLINE"
    ) = withContext(Dispatchers.IO) {
        if (!isOnline()) return@withContext
        val mqtt = ensureConnected() ?: return@withContext
        val topic = "dtnsos/${sessionCode()}/gateways"
        val json = buildGatewayPresenceJson(gatewayIdHex, lat, lon, System.currentTimeMillis() / 1000L, sessionToken(), status)
        try {
            mqtt.publishWith()
                .topic(topic)
                .qos(MqttQos.AT_MOST_ONCE)
                .retain(false)
                .payload(json.toByteArray(Charsets.UTF_8))
                .send()
        } catch (t: Throwable) {
            Log.w(TAG, "Gateway presence ($status) publish failed: ${t.message}")
        }
    }

    suspend fun publishGatewayOffline(gatewayIdHex: String) =
        publishGatewayPresence(gatewayIdHex, 0.0, 0.0, status = "OFFLINE")

    suspend fun ensureDispatchSubscribed(gatewayIdHex: String, onAssigned: (SosPacket) -> Unit) = withContext(Dispatchers.IO) {
        if (!isOnline()) return@withContext
        val mqtt = ensureConnected() ?: return@withContext
        val topic = "dtnsos/${sessionCode()}/dispatch/$gatewayIdHex"
        if (subscribedDispatchTopic == topic) return@withContext

        try {
            mqtt.toAsync().subscribeWith()
                .topicFilter(topic)
                .qos(MqttQos.AT_LEAST_ONCE)
                .callback { publish ->
                    val raw = String(publish.payloadAsBytes, Charsets.UTF_8)
                    val pkt = parseDispatchPacket(raw, expectedToken = sessionToken())
                    if (pkt != null) {
                        Log.i(TAG, "Received dispatch assignment ${pkt.packetIdHex()}")
                        onAssigned(pkt)
                    }
                }
                .send()
            subscribedDispatchTopic = topic
            Log.i(TAG, "Subscribed to dispatch topic $topic")
        } catch (t: Throwable) {
            Log.w(TAG, "Dispatch subscribe failed: ${t.message}")
        }
    }

    fun disconnect() {
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }
        client = null
        connectedHost = null
        connectedPort = -1
        subscribedDispatchTopic = null
    }

    fun isOnline(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val TAG = "MqttPublisher"
        const val DEFAULT_BROKER_HOST = "broker.hivemq.com"
        const val DEFAULT_BROKER_PORT = 8883
        const val DEFAULT_SESSION_CODE = "ABC123"

        fun parseHostPort(raw: String): Pair<String, Int> {
            val cleaned = raw.trim()
                .removePrefix("ssl://")
                .removePrefix("tcp://")
                .removePrefix("wss://")
            if (cleaned.isBlank()) return DEFAULT_BROKER_HOST to DEFAULT_BROKER_PORT
            val parts = cleaned.split(":")
            val host = parts[0].ifBlank { DEFAULT_BROKER_HOST }
            val port = parts.getOrNull(1)?.toIntOrNull() ?: DEFAULT_BROKER_PORT
            return host to port
        }

        fun backoffMs(attempts: Int): Long {
            val shift = (attempts - 1).coerceIn(0, 5)
            return min(60_000L, 2_000L * (1L shl shift))
        }

        fun buildPacketJson(
            packet: SosPacket,
            gatewayIdHex: String,
            rssi: Int,
            receivedAtSec: Long,
            sessionToken: String = ""
        ): String {
            return JSONObject().apply {
                put("id", packet.packetIdHex())
                put("ts", packet.timestamp)
                put("lat", packet.latitudeDegrees)
                put("lon", packet.longitudeDegrees)
                put("triage", packet.triage.toInt())
                put("headCount", packet.headCount.toInt())
                put("text", packet.messageText())
                put("gatewayId", gatewayIdHex)
                put("rssi", rssi)
                put("tokens", packet.tokens.toInt())
                put("receivedAt", receivedAtSec)
                if (sessionToken.isNotBlank()) put("token", sessionToken)
            }.toString()
        }

        fun buildStatusJson(
            packetIdHex: String,
            status: String,
            rescuerIdHex: String,
            tsSec: Long,
            sessionToken: String = ""
        ): String {
            return JSONObject().apply {
                put("id", packetIdHex)
                put("status", status)
                put("rescuerId", rescuerIdHex)
                put("ts", tsSec)
                if (sessionToken.isNotBlank()) put("token", sessionToken)
            }.toString()
        }

        fun buildGatewayPresenceJson(
            gatewayIdHex: String,
            lat: Double,
            lon: Double,
            tsSec: Long,
            sessionToken: String = "",
            status: String = "ONLINE"
        ): String {
            return JSONObject().apply {
                put("gatewayId", gatewayIdHex)
                put("lat", lat)
                put("lon", lon)
                put("status", status)
                put("ts", tsSec)
                if (sessionToken.isNotBlank()) put("token", sessionToken)
            }.toString()
        }

        fun parseDispatchPacket(jsonStr: String, expectedToken: String = ""): SosPacket? {
            return try {
                val obj = JSONObject(jsonStr)
                if (expectedToken.isNotBlank()) {
                    val incomingToken = obj.optString("token", "")
                    if (incomingToken != expectedToken) return null
                }
                val idHex = obj.getString("id")
                val idBytes = idHex.chunked(2).mapNotNull { it.toIntOrNull(16)?.toByte() }.toByteArray()
                if (idBytes.size != 8) return null
                val ts = obj.optLong("ts", System.currentTimeMillis() / 1000L)
                val lat = obj.getDouble("lat")
                val lon = obj.getDouble("lon")
                val triage = TriageLevel.fromCode(obj.optInt("triage", 3).coerceIn(1, 4).toUByte())
                val headCount = obj.optInt("headCount", 1).coerceIn(1, 255).toUByte()
                val text = obj.optString("text", "")
                val ttlHours = obj.optInt("ttlHours", 24).coerceIn(1, 48).toUByte()

                val freeBytes = ByteArray(25)
                val rawText = text.toByteArray(Charsets.UTF_8)
                rawText.copyInto(freeBytes, 0, 0, minOf(rawText.size, 25))

                val verFlags = ((1 shl 4) or (MsgType.SOS.bits shl 2)).toByte()
                val partial = SosPacket(
                    verFlags = verFlags,
                    packetId = idBytes,
                    timestamp = ts,
                    latitude = (lat * 1e7).toInt(),
                    longitude = (lon * 1e7).toInt(),
                    triage = triage.code,
                    headCount = headCount,
                    ttlHours = ttlHours,
                    tokens = 1u,
                    freeText = freeBytes,
                    crc32 = ByteArray(4)
                )
                val crc = PacketCodec.computeCrc32Bytes(PacketCodec.encode(partial))
                partial.copy(crc32 = crc)
            } catch (_: Throwable) {
                null
            }
        }
    }
}

