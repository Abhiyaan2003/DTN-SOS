package dtnsos.core

import kotlin.math.min

data class RouteStep(
    val instruction: String,
    val distanceMeters: Double,
    val durationSec: Double,
    val maneuverType: Int,
    val startWaypointIndex: Int,
    val endWaypointIndex: Int
)

/**
 * Locally cached route geometry and turn-by-turn steps (FR-18, FR-20).
 * Pure Kotlin/JVM serialization with zero external dependencies.
 */
data class CachedRoute(
    val routeId: String,
    val origin: LatLon,
    val destination: LatLon,
    val distanceMeters: Double,
    val durationSec: Double,
    val geometry: List<LatLon>,
    val steps: List<RouteStep>,
    val downloadedAtMs: Long
) {
    /** Minimum straight-line distance in meters from [pos] to any segment of [geometry]. */
    fun distanceToRouteMeters(pos: LatLon): Double {
        if (geometry.isEmpty()) return Double.POSITIVE_INFINITY
        if (geometry.size == 1) return GeoMath.haversineMeters(pos, geometry[0])
        var best = Double.POSITIVE_INFINITY
        for (i in 0 until geometry.size - 1) {
            val d = pointToSegmentMeters(pos, geometry[i], geometry[i + 1])
            if (d < best) best = d
        }
        return best
    }

    fun isOffRoute(pos: LatLon, thresholdMeters: Double = Config.OFF_ROUTE_THRESHOLD_METERS): Boolean =
        distanceToRouteMeters(pos) > thresholdMeters

    fun toJson(): String {
        val sb = StringBuilder()
        sb.append('{')
        sb.append("\"routeId\":\"").append(escapeJson(routeId)).append("\",")
        sb.append("\"origin\":[").append(origin.lat).append(',').append(origin.lon).append("],")
        sb.append("\"destination\":[").append(destination.lat).append(',').append(destination.lon).append("],")
        sb.append("\"distanceMeters\":").append(distanceMeters).append(',')
        sb.append("\"durationSec\":").append(durationSec).append(',')
        sb.append("\"downloadedAtMs\":").append(downloadedAtMs).append(',')
        sb.append("\"geometry\":[")
        geometry.forEachIndexed { idx, p ->
            if (idx > 0) sb.append(',')
            sb.append('[').append(p.lat).append(',').append(p.lon).append(']')
        }
        sb.append("],\"steps\":[")
        steps.forEachIndexed { idx, s ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            sb.append("\"instruction\":\"").append(escapeJson(s.instruction)).append("\",")
            sb.append("\"distanceMeters\":").append(s.distanceMeters).append(',')
            sb.append("\"durationSec\":").append(s.durationSec).append(',')
            sb.append("\"maneuverType\":").append(s.maneuverType).append(',')
            sb.append("\"startWp\":").append(s.startWaypointIndex).append(',')
            sb.append("\"endWp\":").append(s.endWaypointIndex)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    companion object {
        private fun pointToSegmentMeters(p: LatLon, a: LatLon, b: LatLon): Double {
            val dA = GeoMath.haversineMeters(p, a)
            val dB = GeoMath.haversineMeters(p, b)
            val segLen = GeoMath.haversineMeters(a, b)
            if (segLen < 1.0) return min(dA, dB)
            // Project in local equirectangular approximation
            val midLat = Math.toRadians((a.lat + b.lat) / 2.0)
            val cosLat = kotlin.math.cos(midLat)
            val ax = a.lon * cosLat
            val ay = a.lat
            val bx = b.lon * cosLat
            val by = b.lat
            val px = p.lon * cosLat
            val py = p.lat
            val dx = bx - ax
            val dy = by - ay
            val lenSq = dx * dx + dy * dy
            val t = if (lenSq == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
            val proj = LatLon(ay + t * dy, (ax + t * dx) / cosLat)
            return GeoMath.haversineMeters(p, proj)
        }

        private fun escapeJson(s: String): String = buildString(s.length) {
            for (c in s) {
                when (c) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(c)
                }
            }
        }

        /** Deterministic parser for JSON produced by [toJson]. */
        fun fromJson(json: String): CachedRoute {
            val routeId = extractString(json, "routeId")
            val origin = extractLatLonPair(json, "origin")
            val dest = extractLatLonPair(json, "destination")
            val distanceMeters = extractDouble(json, "distanceMeters")
            val durationSec = extractDouble(json, "durationSec")
            val downloadedAtMs = extractLong(json, "downloadedAtMs")
            val geometry = extractGeometry(json)
            val steps = extractSteps(json)
            return CachedRoute(
                routeId = routeId,
                origin = origin,
                destination = dest,
                distanceMeters = distanceMeters,
                durationSec = durationSec,
                geometry = geometry,
                steps = steps,
                downloadedAtMs = downloadedAtMs
            )
        }

        private fun extractString(json: String, key: String): String {
            val pattern = "\"$key\":\""
            val start = json.indexOf(pattern).also { require(it >= 0) { "Missing $key" } } + pattern.length
            val sb = StringBuilder()
            var i = start
            while (i < json.length) {
                val c = json[i]
                if (c == '\\' && i + 1 < json.length) {
                    when (json[i + 1]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        else -> sb.append(json[i + 1])
                    }
                    i += 2
                } else if (c == '"') {
                    break
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        private fun extractDouble(json: String, key: String): Double {
            val pattern = "\"$key\":"
            val start = json.indexOf(pattern).also { require(it >= 0) { "Missing $key" } } + pattern.length
            var end = start
            while (end < json.length && json[end] !in charArrayOf(',', '}', ']')) end++
            return json.substring(start, end).trim().toDouble()
        }

        private fun extractLong(json: String, key: String): Long = extractDouble(json, key).toLong()

        private fun extractLatLonPair(json: String, key: String): LatLon {
            val pattern = "\"$key\":["
            val start = json.indexOf(pattern).also { require(it >= 0) { "Missing $key" } } + pattern.length
            val end = json.indexOf(']', start)
            val parts = json.substring(start, end).split(',')
            return LatLon(parts[0].trim().toDouble(), parts[1].trim().toDouble())
        }

        private fun extractGeometry(json: String): List<LatLon> {
            val marker = "\"geometry\":["
            val start = json.indexOf(marker).also { require(it >= 0) { "Missing geometry" } } + marker.length
            val end = json.indexOf("],\"steps\"", start)
            val body = json.substring(start, end).trim()
            if (body.isEmpty()) return emptyList()
            val out = mutableListOf<LatLon>()
            var idx = 0
            while (idx < body.length) {
                val open = body.indexOf('[', idx)
                if (open < 0) break
                val close = body.indexOf(']', open)
                val parts = body.substring(open + 1, close).split(',')
                out.add(LatLon(parts[0].trim().toDouble(), parts[1].trim().toDouble()))
                idx = close + 1
            }
            return out
        }

        private fun extractSteps(json: String): List<RouteStep> {
            val marker = "\"steps\":["
            val start = json.indexOf(marker).also { require(it >= 0) { "Missing steps" } } + marker.length
            val end = json.lastIndexOf(']')
            val body = json.substring(start, end).trim()
            if (body.isEmpty()) return emptyList()
            val out = mutableListOf<RouteStep>()
            var idx = 0
            while (idx < body.length) {
                val open = body.indexOf('{', idx)
                if (open < 0) break
                val close = body.indexOf('}', open)
                val obj = body.substring(open, close + 1)
                out.add(
                    RouteStep(
                        instruction = extractString(obj, "instruction"),
                        distanceMeters = extractDouble(obj, "distanceMeters"),
                        durationSec = extractDouble(obj, "durationSec"),
                        maneuverType = extractDouble(obj, "maneuverType").toInt(),
                        startWaypointIndex = extractDouble(obj, "startWp").toInt(),
                        endWaypointIndex = extractDouble(obj, "endWp").toInt()
                    )
                )
                idx = close + 1
            }
            return out
        }
    }
}

