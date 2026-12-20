package dtnsos.app.rescue.providers

import dtnsos.core.CachedRoute
import dtnsos.core.LatLon
import dtnsos.core.RouteStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class RouteProfile(val orsPath: String) {
    FOOT_WALKING("foot-walking"),
    DRIVING_CAR("driving-car")
}

interface RoutingProvider {
    suspend fun fetchRoute(
        origin: LatLon,
        destination: LatLon,
        profile: RouteProfile = RouteProfile.FOOT_WALKING
    ): Result<CachedRoute>
}

/**
 * OpenRouteService (ORS v2 by HeiGIT) Directions GeoJSON provider.
 *
 * Verified endpoint: POST https://api.openrouteservice.org/v2/directions/{profile}/geojson
 * Results licensed under CC-BY-SA 4.0:
 *   "© openrouteservice by HeiGIT | Data from OpenStreetMap"
 */
class OpenRouteServiceRoutingProvider(
    private val apiKeyProvider: () -> String,
    private val httpClient: OkHttpClient = OkHttpClient()
) : RoutingProvider {

    override suspend fun fetchRoute(
        origin: LatLon,
        destination: LatLon,
        profile: RouteProfile
    ): Result<CachedRoute> = withContext(Dispatchers.IO) {
        val apiKey = apiKeyProvider().trim()
        if (apiKey.isEmpty()) {
            return@withContext Result.failure(
                IllegalStateException("OpenRouteService API key not configured. Use Direct mode or add a key in Settings.")
            )
        }

        try {
            val payload = JSONObject().apply {
                put(
                    "coordinates",
                    JSONArray().apply {
                        put(JSONArray().put(origin.lon).put(origin.lat))
                        put(JSONArray().put(destination.lon).put(destination.lat))
                    }
                )
                put("instructions", true)
            }

            val request = Request.Builder()
                .url("https://api.openrouteservice.org/v2/directions/${profile.orsPath}/geojson")
                .addHeader("Authorization", apiKey)
                .addHeader("Content-Type", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("ORS HTTP ${response.code}: ${bodyStr.take(160)}")
                    )
                }

                val root = JSONObject(bodyStr)
                val features = root.getJSONArray("features")
                if (features.length() == 0) {
                    return@withContext Result.failure(IllegalStateException("No route found"))
                }

                val feature = features.getJSONObject(0)
                val coordsArr = feature.getJSONObject("geometry").getJSONArray("coordinates")
                val geometry = ArrayList<LatLon>(coordsArr.length())
                for (i in 0 until coordsArr.length()) {
                    val pt = coordsArr.getJSONArray(i)
                    geometry.add(LatLon(lat = pt.getDouble(1), lon = pt.getDouble(0)))
                }

                val props = feature.getJSONObject("properties")
                val summary = props.getJSONObject("summary")
                val distanceMeters = summary.getDouble("distance")
                val durationSec = summary.getDouble("duration")

                val steps = mutableListOf<RouteStep>()
                val segments = props.optJSONArray("segments")
                if (segments != null && segments.length() > 0) {
                    val rawSteps = segments.getJSONObject(0).optJSONArray("steps")
                    if (rawSteps != null) {
                        for (i in 0 until rawSteps.length()) {
                            val s = rawSteps.getJSONObject(i)
                            val wps = s.optJSONArray("way_points")
                            val startWp = if (wps != null && wps.length() >= 2) wps.getInt(0) else 0
                            val endWp = if (wps != null && wps.length() >= 2) wps.getInt(1) else 0
                            steps.add(
                                RouteStep(
                                    instruction = s.optString("instruction", "Continue"),
                                    distanceMeters = s.optDouble("distance", 0.0),
                                    durationSec = s.optDouble("duration", 0.0),
                                    maneuverType = s.optInt("type", 0),
                                    startWaypointIndex = startWp,
                                    endWaypointIndex = endWp
                                )
                            )
                        }
                    }
                }

                Result.success(
                    CachedRoute(
                        routeId = UUID.randomUUID().toString().take(12),
                        origin = origin,
                        destination = destination,
                        distanceMeters = distanceMeters,
                        durationSec = durationSec,
                        geometry = geometry,
                        steps = steps,
                        downloadedAtMs = System.currentTimeMillis()
                    )
                )
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }
}

