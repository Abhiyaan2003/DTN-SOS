package dtnsos.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RescuerCoreTest {

    @Test
    fun `haversineMeters and bearingDegrees compute expected values`() {
        val origin = LatLon(22.5726, 88.3639)
        assertEquals(0.0, GeoMath.haversineMeters(origin, origin), 0.001)

        // ~1 degree north is ~111.19 km, bearing 0 deg (N)
        val north = LatLon(23.5726, 88.3639)
        val distNorth = GeoMath.haversineMeters(origin, north)
        assertTrue(distNorth in 110_000.0..112_000.0, "1 deg lat should be ~111.2 km, was $distNorth")
        assertEquals(0.0, GeoMath.bearingDegrees(origin, north), 0.5)
        assertEquals("N", GeoMath.compassLabel(0.0))

        // East
        val east = LatLon(22.5726, 89.3639)
        val brngEast = GeoMath.bearingDegrees(origin, east)
        assertEquals(90.0, brngEast, 1.0)
        assertEquals("E", GeoMath.compassLabel(brngEast))
    }

    @Test
    fun `boundingBoxWithBuffer encloses points and matches PMTiles packs`() {
        val p1 = LatLon(22.57, 88.36)
        val p2 = LatLon(22.60, 88.40)
        val bounds = GeoMath.boundingBoxWithBuffer(listOf(p1, p2), bufferKm = 2.0)

        assertTrue(bounds.contains(p1))
        assertTrue(bounds.contains(p2))
        assertTrue(bounds.minLat < p1.lat)
        assertTrue(bounds.maxLat > p2.lat)

        val catalog = listOf(
            PmTilesPackSpec("kolkata", "Kolkata", GeoBounds(22.35, 88.20, 22.75, 88.55), 8, 15, 24_000_000L, "https://example.com/k.pmtiles"),
            PmTilesPackSpec("other", "Other", GeoBounds(26.00, 89.00, 26.50, 89.50), 8, 15, 18_000_000L, "https://example.com/o.pmtiles")
        )
        val matches = GeoMath.findMatchingPacks(bounds, catalog)
        assertEquals(1, matches.size)
        assertEquals("kolkata", matches.first().id)
    }

    @Test
    fun `rescue task state machine transitions NEW to ACCEPTED to RESCUED and STALE on expiry`() {
        val initial = RescueTaskStateMachine.onPacketReceived(null, "aabbccdd11223344", rssi = -68)
        assertEquals(RescueStatus.NEW, initial.status)
        assertEquals(-68, initial.lastRssi)

        val accepted = RescueTaskStateMachine.accept(initial, nowMs = 1_000L)
        assertEquals(RescueStatus.ACCEPTED, accepted.status)
        assertEquals(1_000L, accepted.acceptedAtMs)

        // Expiry before rescued -> STALE
        val stale = RescueTaskStateMachine.evaluateExpiry(accepted, expiresAtMs = 5_000L, nowMs = 6_000L)
        assertEquals(RescueStatus.STALE, stale.status)

        // Rescued stays RESCUED even past expiry
        val rescued = RescueTaskStateMachine.markRescued(accepted, nowMs = 2_000L)
        assertEquals(RescueStatus.RESCUED, rescued.status)
        assertEquals(RescueStatus.RESCUED, RescueTaskStateMachine.evaluateExpiry(rescued, expiresAtMs = 5_000L, nowMs = 9_000L).status)
    }

    @Test
    fun `rescuer queue sorts by priority then distance and filters by radius`() {
        val rescuer = LatLon(22.5726, 88.3639)
        val nowSec = 1_730_000_000L
        val nowMs = nowSec * 1000L

        val pSuppliesNear = SosPacket.create(
            nodeId = byteArrayOf(1, 1, 1, 1),
            triage = TriageLevel.SUPPLIES,
            headCount = 1u,
            freeText = "Water",
            latitude = 22.5736, // ~111 m
            longitude = 88.3639,
            seq = 1L,
            timestamp = nowSec
        )
        val pCriticalMed = SosPacket.create(
            nodeId = byteArrayOf(2, 2, 2, 2),
            triage = TriageLevel.CRITICAL,
            headCount = 2u,
            freeText = "Critical",
            latitude = 22.5900, // ~1.9 km
            longitude = 88.3639,
            seq = 2L,
            timestamp = nowSec
        )
        val pTooFar = SosPacket.create(
            nodeId = byteArrayOf(3, 3, 3, 3),
            triage = TriageLevel.CRITICAL,
            headCount = 1u,
            freeText = "Far",
            latitude = 22.7500, // ~19.7 km (> 5 km)
            longitude = 88.3639,
            seq = 3L,
            timestamp = nowSec
        )

        val packets = listOf(pSuppliesNear, pCriticalMed, pTooFar)

        val prioQueue = RescuerQueue.buildQueue(
            packets = packets,
            tasksById = emptyMap(),
            rescuerPos = rescuer,
            radiusKm = 5.0,
            sortMode = RescuerSortMode.PRIORITY_THEN_DISTANCE,
            nowMs = nowMs
        )
        assertEquals(2, prioQueue.size, "Packet beyond 5 km must be filtered out")
        assertEquals(pCriticalMed.packetIdHex(), prioQueue[0].packet.packetIdHex())
        assertEquals(pSuppliesNear.packetIdHex(), prioQueue[1].packet.packetIdHex())

        val distQueue = RescuerQueue.buildQueue(
            packets = packets,
            tasksById = emptyMap(),
            rescuerPos = rescuer,
            radiusKm = 5.0,
            sortMode = RescuerSortMode.DISTANCE_ONLY,
            nowMs = nowMs
        )
        assertEquals(pSuppliesNear.packetIdHex(), distQueue[0].packet.packetIdHex())
    }

    @Test
    fun `cached route serializes round trip and detects off route`() {
        val route = CachedRoute(
            routeId = "r1",
            origin = LatLon(22.5700, 88.3600),
            destination = LatLon(22.5800, 88.3600),
            distanceMeters = 1112.0,
            durationSec = 800.0,
            geometry = listOf(LatLon(22.5700, 88.3600), LatLon(22.5800, 88.3600)),
            steps = listOf(RouteStep("Head north", 1112.0, 800.0, 11, 0, 1)),
            downloadedAtMs = 1_730_000_000_000L
        )
        val json = route.toJson()
        val parsed = CachedRoute.fromJson(json)
        assertEquals(route, parsed)

        // Point on route -> not off route
        assertFalse(parsed.isOffRoute(LatLon(22.5750, 88.3600), thresholdMeters = 75.0))
        // Point ~500m east -> off route
        assertTrue(parsed.isOffRoute(LatLon(22.5750, 88.3650), thresholdMeters = 75.0))
    }

    @Test
    fun `router ON_ACCEPT delays deliveredId until RescueAccepted event`() {
        val clock = FakeClock(1_730_000_000_000L)
        val rng = FakeRng(ByteArray(32) { 0x11 })
        val router = Router(
            role = NodeRole.GATEWAY,
            nodeId = byteArrayOf(9, 9, 9, 9),
            clock = clock,
            rng = rng,
            deliveredPolicy = DeliveredPolicy.ON_ACCEPT
        )

        val pkt = SosPacket.create(
            nodeId = byteArrayOf(1, 2, 3, 4),
            triage = TriageLevel.TRAPPED,
            headCount = 1u,
            freeText = "HELP",
            latitude = 22.57,
            longitude = 88.36,
            timestamp = clock.nowSec()
        )
        val raw = PacketCodec.encode(pkt)

        val scanActions = router.process(RouterEvent.Scanned(raw, -70, clock.nowMs()))
        val beaconOnScan = scanActions.filterIsInstance<RouterAction.EmitGatewayBeacon>().first().beacon
        assertTrue(beaconOnScan.deliveredIds.isEmpty(), "ON_ACCEPT must NOT mark packet delivered before rescuer accepts")

        val acceptActions = router.process(RouterEvent.RescueAccepted(pkt.packetId))
        val beaconOnAccept = acceptActions.filterIsInstance<RouterAction.EmitGatewayBeacon>().first().beacon
        assertEquals(1, beaconOnAccept.deliveredIds.size)
        assertArrayEquals(pkt.packetId, beaconOnAccept.deliveredIds.first())
    }

    @Test
    fun `rescuer queue preserves victim coordinates from packet with non-zero distance`() {
        val rescuerPos = LatLon(22.5726, 88.3639)
        val victimLat = 22.5826
        val victimLon = 88.3739
        val nowSec = 1_730_000_000L
        val pkt = SosPacket.create(
            nodeId = byteArrayOf(4, 3, 2, 1),
            triage = TriageLevel.CRITICAL,
            headCount = 2u,
            freeText = "VICTIM COORDS",
            latitude = victimLat,
            longitude = victimLon,
            timestamp = nowSec
        )

        val queue = RescuerQueue.buildQueue(
            packets = listOf(pkt),
            tasksById = emptyMap(),
            rescuerPos = rescuerPos,
            radiusKm = 5.0,
            nowMs = nowSec * 1000L
        )
        assertEquals(1, queue.size)
        val item = queue.first()
        assertEquals(victimLat, item.packet.latitudeDegrees, 1e-6)
        assertEquals(victimLon, item.packet.longitudeDegrees, 1e-6)
        assertTrue(item.straightLineMeters > 1000.0, "Distance to victim 1.5km away must be non-zero")
    }

    @Test
    fun `router ON_RECEIVE marks delivered immediately and RescueCompleted emits PublishRescueStatus`() {
        val clock = FakeClock(1_730_000_000_000L)
        val rng = FakeRng(ByteArray(32) { 0x22 })
        val router = Router(
            role = NodeRole.GATEWAY,
            nodeId = byteArrayOf(9, 9, 9, 9),
            clock = clock,
            rng = rng,
            deliveredPolicy = DeliveredPolicy.ON_RECEIVE
        )

        val pkt = SosPacket.create(
            nodeId = byteArrayOf(5, 6, 7, 8),
            triage = TriageLevel.INJURED,
            headCount = 1u,
            freeText = "ON_RECEIVE TEST",
            latitude = 22.57,
            longitude = 88.36,
            timestamp = clock.nowSec()
        )
        val raw = PacketCodec.encode(pkt)

        val scanActions = router.process(RouterEvent.Scanned(raw, -65, clock.nowMs()))
        val beacon = scanActions.filterIsInstance<RouterAction.EmitGatewayBeacon>().first().beacon
        assertEquals(1, beacon.deliveredIds.size)
        assertArrayEquals(pkt.packetId, beacon.deliveredIds.first())

        val completeActions = router.process(RouterEvent.RescueCompleted(pkt.packetId))
        val statusAction = completeActions.filterIsInstance<RouterAction.PublishRescueStatus>().firstOrNull()
        assertNotNull(statusAction)
        assertEquals(RescueStatus.RESCUED, statusAction?.status)
        assertArrayEquals(pkt.packetId, statusAction?.packetId)
    }
}

