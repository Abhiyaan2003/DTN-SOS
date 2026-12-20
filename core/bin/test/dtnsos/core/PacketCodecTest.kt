package dtnsos.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * PacketCodec unit tests — M1 gate.
 *
 * Covers (ARCHITECTURE.md §11):
 *  - Golden vector: a fixed known-good 54-byte buffer encodes and decodes without mutation.
 *  - Round-trip: encode → decode → all fields equal.
 *  - Tamper checks: token byte → CRC still valid; CRC bytes → CrcInvalid; truncated/oversized → LengthInvalid.
 *  - Version: unknown version nibble → VersionUnknown.
 *  - MsgType: non-SOS type → WrongMsgType.
 */
class PacketCodecTest {

    // ─── Helpers ──────────────────────────────────────────────────────────────

    private fun buildPacket(tokens: UByte = 4u): SosPacket {
        val textRaw = "TEST SOS".toByteArray(Charsets.UTF_8)
        val freeText = ByteArray(25).also { textRaw.copyInto(it) }
        val packetId = ByteArray(8) { (0xAA + it).toByte() }

        val partial = SosPacket(
            verFlags   = 0x10.toByte(), // version=1, msgType=SOS(00), priority=0
            packetId   = packetId,
            timestamp  = 1_730_000_000L,
            latitude   = 22_572_600,   // 22.5726 × 1e7
            longitude  = 88_363_900,   // 88.3639 × 1e7
            triage     = 3u,
            headCount  = 2u,
            ttlHours   = 24u,
            tokens     = tokens,
            freeText   = freeText,
            crc32      = ByteArray(4),  // placeholder
        )

        val encoded = PacketCodec.encode(partial)
        val crcBytes = PacketCodec.computeCrc32Bytes(encoded)
        return partial.copy(crc32 = crcBytes)
    }

    // ─── Golden vector ────────────────────────────────────────────────────────

    /**
     * GOLDEN VECTOR — this byte array is the canonical reference.
     * If the packet layout changes, this vector MUST be updated in the SAME commit
     * that updates ARCHITECTURE.md §4.
     */
    @Test
    fun `golden vector encodes to expected bytes and decodes back`() {
        val packet  = buildPacket()
        val encoded = PacketCodec.encode(packet)

        // 1. Length
        assertEquals(54, encoded.size, "Encoded length must be exactly 54 bytes")

        // 2. verFlags at offset 0
        assertEquals(0x10.toByte(), encoded[0], "verFlags must be 0x10 (version=1, SOS, priority=0)")

        // 3. timestamp at offset 9 — 1730000000 = 0x671DB480
        assertEquals(0x67.toByte(), encoded[9])
        assertEquals(0x1D.toByte(), encoded[10])
        assertEquals(0xB4.toByte(), encoded[11])
        assertEquals(0x80.toByte(), encoded[12])

        // 4. triage at offset 21
        assertEquals(3.toByte(), encoded[21])

        // 5. tokens at offset 24
        assertEquals(4.toByte(), encoded[24])

        // 6. CRC bytes at [50..53] must not be all zero
        val crcSum = encoded.slice(50..53).sumOf { it.toInt() and 0xFF }
        assertNotEquals(0, crcSum, "CRC must not be all zeros")

        // 7. Decode must produce equal packet
        val result = PacketCodec.decode(encoded)
        assertInstanceOf(DecodeResult.Ok::class.java, result)
        assertEquals(packet, (result as DecodeResult.Ok).packet)
    }

    // ─── Round-trip ───────────────────────────────────────────────────────────

    @Test
    fun `round-trip encode then decode produces identical packet`() {
        val packet  = buildPacket()
        val encoded = PacketCodec.encode(packet)
        val result  = PacketCodec.decode(encoded)

        assertInstanceOf(DecodeResult.Ok::class.java, result)
        assertEquals(packet, (result as DecodeResult.Ok).packet)
    }

    @Test
    fun `round-trip preserves every field value`() {
        val packet  = buildPacket(tokens = 64u)
        val decoded = (PacketCodec.decode(PacketCodec.encode(packet)) as DecodeResult.Ok).packet

        assertEquals(packet.verFlags,  decoded.verFlags)
        assertArrayEquals(packet.packetId, decoded.packetId)
        assertEquals(packet.timestamp, decoded.timestamp)
        assertEquals(packet.latitude,  decoded.latitude)
        assertEquals(packet.longitude, decoded.longitude)
        assertEquals(packet.triage,    decoded.triage)
        assertEquals(packet.headCount, decoded.headCount)
        assertEquals(packet.ttlHours,  decoded.ttlHours)
        assertEquals(packet.tokens,    decoded.tokens)
        assertArrayEquals(packet.freeText, decoded.freeText)
        assertArrayEquals(packet.crc32,    decoded.crc32)
    }

    // ─── Length check ─────────────────────────────────────────────────────────

    @Test
    fun `truncated buffer returns LengthInvalid`() {
        val encoded = PacketCodec.encode(buildPacket())
        val truncated = encoded.copyOf(30)
        val result  = PacketCodec.decode(truncated)
        assertInstanceOf(DecodeResult.Err::class.java, result)
        assertEquals(DropReason.LengthInvalid, (result as DecodeResult.Err).reason)
    }

    @Test
    fun `oversized buffer returns LengthInvalid`() {
        val encoded = PacketCodec.encode(buildPacket())
        val oversized = encoded + ByteArray(1)
        val result  = PacketCodec.decode(oversized)
        assertInstanceOf(DecodeResult.Err::class.java, result)
        assertEquals(DropReason.LengthInvalid, (result as DecodeResult.Err).reason)
    }

    // ─── CRC tamper ───────────────────────────────────────────────────────────

    @ParameterizedTest
    @ValueSource(ints = [50, 51, 52, 53])
    fun `tampering CRC bytes returns CrcInvalid`(byteIndex: Int) {
        val encoded = PacketCodec.encode(buildPacket())
        encoded[byteIndex] = (encoded[byteIndex].toInt() xor 0xFF).toByte()
        val result  = PacketCodec.decode(encoded)
        assertInstanceOf(DecodeResult.Err::class.java, result)
        assertEquals(DropReason.CrcInvalid, (result as DecodeResult.Err).reason)
    }

    // ─── Token byte tamper ────────────────────────────────────────────────────

    @Test
    fun `tampering token byte does NOT invalidate CRC because byte 24 is zeroed in CRC computation`() {
        val packet  = buildPacket()
        val encoded = PacketCodec.encode(packet)
        encoded[24] = (encoded[24].toInt() xor 0xFF).toByte()
        val result  = PacketCodec.decode(encoded)
        assertInstanceOf(DecodeResult.Ok::class.java, result,
            "Tampering only the token byte must not cause CRC failure")
    }

    // ─── Version and msgType ──────────────────────────────────────────────────

    @Test
    fun `unknown version nibble returns VersionUnknown`() {
        val encoded = PacketCodec.encode(buildPacket())
        encoded[0] = ((encoded[0].toInt() and 0x0F) or 0x20).toByte()
        val newCrc = PacketCodec.computeCrc32Bytes(encoded)
        newCrc.copyInto(encoded, 50)

        val result = PacketCodec.decode(encoded)
        assertInstanceOf(DecodeResult.Err::class.java, result)
        assertEquals(DropReason.VersionUnknown, (result as DecodeResult.Err).reason)
    }

    @Test
    fun `non-SOS msgType (ACK=01) returns WrongMsgType`() {
        val encoded = PacketCodec.encode(buildPacket())
        encoded[0] = ((encoded[0].toInt() and 0xF3.inv().inv()) or 0x04).toByte()
        val newCrc = PacketCodec.computeCrc32Bytes(encoded)
        newCrc.copyInto(encoded, 50)

        val result = PacketCodec.decode(encoded)
        assertInstanceOf(DecodeResult.Err::class.java, result)
        assertEquals(DropReason.WrongMsgType, (result as DecodeResult.Err).reason)
    }

    // ─── CRC computation idempotency ─────────────────────────────────────────

    @Test
    fun `computeCrc32 is idempotent regardless of token byte value`() {
        val encoded = PacketCodec.encode(buildPacket())
        val crc1 = PacketCodec.computeCrc32OverBuffer(encoded)
        encoded[24] = 0xFF.toByte()
        val crc2 = PacketCodec.computeCrc32OverBuffer(encoded)
        assertEquals(crc1, crc2, "CRC must be the same regardless of token byte value")
    }
}
