package dtnsos.core

import kotlin.math.*

data class LatLon(
    val lat: Double,
    val lon: Double
)

data class GeoBounds(
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double
) {
    fun intersects(other: GeoBounds): Boolean {
        return maxLat >= other.minLat &&
            minLat <= other.maxLat &&
            maxLon >= other.minLon &&
            minLon <= other.maxLon
    }

    fun contains(point: LatLon): Boolean {
        return point.lat in minLat..maxLat && point.lon in minLon..maxLon
    }
}

/**
 * Metadata for a pre-built regional .pmtiles pack hosted remotely and cached locally.
 */
data class PmTilesPackSpec(
    val id: String,
    val name: String,
    val bounds: GeoBounds,
    val minZoom: Int,
    val maxZoom: Int,
    val estimatedSizeBytes: Long,
    val downloadUrl: String,
    val sha256: String? = null
)

/**
 * Pure geographic calculations (zero Android imports).
 */
object GeoMath {
    private const val EARTH_RADIUS_METERS = 6_371_000.0

    /** Haversine straight-line distance in meters between [a] and [b]. */
    fun haversineMeters(a: LatLon, b: LatLon): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLon = Math.toRadians(b.lon - a.lon)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)

        val sinDLat = sin(dLat / 2.0)
        val sinDLon = sin(dLon / 2.0)
        val h = sinDLat * sinDLat + cos(lat1) * cos(lat2) * sinDLon * sinDLon
        val c = 2.0 * atan2(sqrt(h), sqrt((1.0 - h).coerceAtLeast(0.0)))
        return EARTH_RADIUS_METERS * c
    }

    /** Initial compass bearing in degrees [0, 360) from [from] to [to]. */
    fun bearingDegrees(from: LatLon, to: LatLon): Double {
        val lat1 = Math.toRadians(from.lat)
        val lat2 = Math.toRadians(to.lat)
        val dLon = Math.toRadians(to.lon - from.lon)

        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        val brng = Math.toDegrees(atan2(y, x))
        return (brng + 360.0) % 360.0
    }

    /** Cardinal/intercardinal compass label for [bearingDeg]. */
    fun compassLabel(bearingDeg: Double): String {
        val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        val idx = (((bearingDeg % 360.0) + 360.0) % 360.0 / 45.0).roundToInt() % 8
        return dirs[idx]
    }

    /** Bounding box enclosing all [points] expanded by [bufferKm] on each side. */
    fun boundingBoxWithBuffer(points: List<LatLon>, bufferKm: Double = Config.DEFAULT_BBOX_BUFFER_KM): GeoBounds {
        require(points.isNotEmpty()) { "points must not be empty" }
        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLon = Double.POSITIVE_INFINITY
        var maxLon = Double.NEGATIVE_INFINITY

        for (p in points) {
            if (p.lat < minLat) minLat = p.lat
            if (p.lat > maxLat) maxLat = p.lat
            if (p.lon < minLon) minLon = p.lon
            if (p.lon > maxLon) maxLon = p.lon
        }

        val midLat = (minLat + maxLat) / 2.0
        val latDelta = bufferKm / 111.32
        val cosLat = cos(Math.toRadians(midLat)).coerceAtLeast(0.01)
        val lonDelta = bufferKm / (111.32 * cosLat)

        return GeoBounds(
            minLat = (minLat - latDelta).coerceIn(-90.0, 90.0),
            minLon = (minLon - lonDelta).coerceIn(-180.0, 180.0),
            maxLat = (maxLat + latDelta).coerceIn(-90.0, 90.0),
            maxLon = (maxLon + lonDelta).coerceIn(-180.0, 180.0)
        )
    }

    /** Bounding box around a [center] point by [radiusKm]. */
    fun boundingBoxFromRadius(center: LatLon, radiusKm: Double): GeoBounds =
        boundingBoxWithBuffer(listOf(center), radiusKm)

    /** Find all pre-built regional .pmtiles packs intersecting [bounds]. */
    fun findMatchingPacks(bounds: GeoBounds, catalog: List<PmTilesPackSpec>): List<PmTilesPackSpec> =
        catalog.filter { it.bounds.intersects(bounds) }
            .sortedBy { it.estimatedSizeBytes }
}

