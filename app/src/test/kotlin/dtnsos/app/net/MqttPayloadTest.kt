package dtnsos.app.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MqttPayloadTest {

    @Test
    fun `parseHostPort parses host and port with TLS 8883 default`() {
        assertEquals("broker.hivemq.com" to 8883, MqttPublisher.parseHostPort(""))
        assertEquals("broker.hivemq.com" to 8883, MqttPublisher.parseHostPort("ssl://broker.hivemq.com:8883"))
        assertEquals("test.mosquitto.org" to 8883, MqttPublisher.parseHostPort("test.mosquitto.org"))
        assertEquals("example.org" to 1883, MqttPublisher.parseHostPort("tcp://example.org:1883"))
    }

    @Test
    fun `backoffMs grows exponentially and caps at 60s`() {
        assertEquals(2_000L, MqttPublisher.backoffMs(1))
        assertEquals(4_000L, MqttPublisher.backoffMs(2))
        assertEquals(8_000L, MqttPublisher.backoffMs(3))
        assertEquals(16_000L, MqttPublisher.backoffMs(4))
        assertEquals(32_000L, MqttPublisher.backoffMs(5))
        assertEquals(60_000L, MqttPublisher.backoffMs(6))
        assertEquals(60_000L, MqttPublisher.backoffMs(10))
    }
}

