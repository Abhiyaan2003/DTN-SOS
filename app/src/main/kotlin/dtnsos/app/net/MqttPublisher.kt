package dtnsos.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient
import com.hivemq.client.mqtt.mqtt5.Mqtt5Client
import dtnsos.app.data.MqttOutboxEntity
import dtnsos.app.data.RescueDao
import dtnsos.app.data.RescuerDatabase
import dtnsos.core.DecodeResult
import dtnsos.core.PacketCodec
import dtnsos.core.SosPacket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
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

    fun sessionCode(): String =
        prefs.getString("session_code", DEFAULT_SESSION_CODE)
            ?.trim()?.uppercase()?.ifBlank { DEFAULT_SESSION_CODE } ?: DEFAULT_SESSION_CODE

    fun brokerHost(): String =
        prefs.getString("broker_host", DEFAULT_BROKER_HOST)
            ?.trim()?.ifBlank { DEFAULT_BROKER_HOST } ?: DEFAULT_BROKER_HOST

    fun brokerPort(): Int = prefs.getInt("broker_port", DEFAULT_BROKER_PORT)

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
        val json = buildPacketJson(packet, gatewayIdHex, rssi, System.currentTimeMillis() / 1000L)
        dao.enqueueMqtt(MqttOutboxEntity(topic = topic, payloadJson = json))
        Log.i(TAG, "Enqueued SOS ${packet.packetIdHex()} for $topic")
        return flushOutbox() > 0
    }

    suspend fun publishRescueStatus(packetIdHex: String, status: String, rescuerIdHex: String): Boolean {
        val topic = "dtnsos/${sessionCode()}/status"
        val json = buildStatusJson(packetIdHex, status, rescuerIdHex, System.currentTimeMillis() / 1000L)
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
            val testClient = Mqtt5Client.builder()
                .identifier("dtnsos-test-${UUID.randomUUID().toString().take(8)}")
                .serverHost(host)
                .serverPort(port)
                .sslWithDefaultConfig()
                .buildBlocking()
            testClient.connect()
            testClient.disconnect()
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(t)
        }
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
            val c = Mqtt5Client.builder()
                .identifier(clientId)
                .serverHost(host)
                .serverPort(port)
                .sslWithDefaultConfig()
                .buildBlocking()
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

    fun disconnect() {
        try {
            client?.disconnect()
        } catch (_: Throwable) {
        }
        client = null
        connectedHost = null
        connectedPort = -1
    }

    private fun isOnline(): Boolean {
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

        fun buildPacketJson(packet: SosPacket, gatewayIdHex: String, rssi: Int, receivedAtSec: Long): String {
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
            }.toString()
        }

        fun buildStatusJson(packetIdHex: String, status: String, rescuerIdHex: String, tsSec: Long): String {
            return JSONObject().apply {
                put("id", packetIdHex)
                put("status", status)
                put("rescuerId", rescuerIdHex)
                put("ts", tsSec)
            }.toString()
        }
    }
}

