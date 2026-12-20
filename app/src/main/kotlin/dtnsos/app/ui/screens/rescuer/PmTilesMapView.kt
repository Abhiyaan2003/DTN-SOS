package dtnsos.app.ui.screens.rescuer

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dtnsos.app.R
import dtnsos.app.ui.theme.DtnColors
import dtnsos.app.ui.theme.DtnShapes
import dtnsos.app.ui.theme.DtnType
import dtnsos.core.CachedRoute
import dtnsos.core.LatLon
import dtnsos.core.RescuerQueueItem
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point

/**
 * MapLibre Native Android (>= 11.7.0) map view supporting local .pmtiles via `pmtiles://file://...`.
 *
 * Verified APIs:
 * - org.maplibre.android.MapLibre.getInstance(context)
 * - org.maplibre.android.maps.MapView + Style.Builder().fromJson(...)
 * - pmtiles://file:// protocol support in MapLibre Android 11.7.0+
 *
 * Attribution: © OpenStreetMap contributors | © openrouteservice by HeiGIT
 */
@Composable
fun PmTilesMapView(
    rescuerPos: LatLon,
    queueItems: List<RescuerQueueItem>,
    activePackUri: String?,
    cachedRoute: CachedRoute? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val mapView = remember {
        MapLibre.getInstance(context.applicationContext)
        MapView(context)
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> mapView.onDestroy()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDestroy()
        }
    }

    val styleBuilder = remember(activePackUri) {
        if (activePackUri != null) {
            val styleJson = """
            {
              "version": 8,
              "sources": {
                "protomaps": {
                  "type": "vector",
                  "url": "$activePackUri"
                }
              },
              "layers": [
                {
                  "id": "background",
                  "type": "background",
                  "paint": { "background-color": "#0A0A0C" }
                },
                {
                  "id": "roads",
                  "type": "line",
                  "source": "protomaps",
                  "source-layer": "roads",
                  "paint": { "line-color": "#2A2A30", "line-width": 1.2 }
                },
                {
                  "id": "water",
                  "type": "fill",
                  "source": "protomaps",
                  "source-layer": "water",
                  "paint": { "fill-color": "#111A24" }
                }
              ]
            }
            """.trimIndent()
            Style.Builder().fromJson(styleJson)
        } else {
            // Live online dark vector style (free, no API key): OpenFreeMap / OpenMapTiles / OSM
            Style.Builder().fromUri("https://tiles.openfreemap.org/styles/dark")
        }
    }

    var loadedPackUri by remember { mutableStateOf<String?>("__init__") }

    Box(
        modifier = modifier
            .clip(DtnShapes.radiusLg)
            .border(1.dp, DtnColors.BorderSubtle, DtnShapes.radiusLg)
            .background(DtnColors.Surface1)
    ) {
        AndroidView(
            factory = { mapView },
            update = { mv ->
                mv.getMapAsync { map ->
                    map.uiSettings.isAttributionEnabled = false
                    map.uiSettings.isLogoEnabled = false
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(rescuerPos.lat, rescuerPos.lon))
                        .zoom(14.5)
                        .build()

                    val applySources: (Style) -> Unit = { style ->
                        val rescuerFeature = Feature.fromGeometry(Point.fromLngLat(rescuerPos.lon, rescuerPos.lat))
                        val existingRescuer = style.getSourceAs<GeoJsonSource>("rescuer-src")
                        if (existingRescuer != null) {
                            existingRescuer.setGeoJson(rescuerFeature)
                        } else {
                            style.addSource(GeoJsonSource("rescuer-src", rescuerFeature))
                            style.addLayer(
                                CircleLayer("rescuer-layer", "rescuer-src").withProperties(
                                    circleColor("#4ADE80"),
                                    circleRadius(7.0f),
                                    circleStrokeColor("#FFFFFF"),
                                    circleStrokeWidth(2.0f)
                                )
                            )
                        }

                        val sosFeatures = queueItems.map { item ->
                            val p = item.packet
                            val f = Feature.fromGeometry(Point.fromLngLat(p.longitudeDegrees, p.latitudeDegrees))
                            f.addNumberProperty("triage", p.triage.toInt())
                            f
                        }
                        val sosFc = FeatureCollection.fromFeatures(sosFeatures)
                        val existingSos = style.getSourceAs<GeoJsonSource>("sos-src")
                        if (existingSos != null) {
                            existingSos.setGeoJson(sosFc)
                        } else {
                            style.addSource(GeoJsonSource("sos-src", sosFc))
                            style.addLayer(
                                CircleLayer("sos-layer", "sos-src").withProperties(
                                    circleColor("#FF4D3D"),
                                    circleRadius(7.5f),
                                    circleStrokeColor("#FFFFFF"),
                                    circleStrokeWidth(1.5f)
                                )
                            )
                        }

                        if (cachedRoute != null && cachedRoute.geometry.isNotEmpty()) {
                            val pts = cachedRoute.geometry.map { Point.fromLngLat(it.lon, it.lat) }
                            val line = LineString.fromLngLats(pts)
                            val existingRoute = style.getSourceAs<GeoJsonSource>("route-src")
                            if (existingRoute != null) {
                                existingRoute.setGeoJson(line)
                            } else {
                                style.addSource(GeoJsonSource("route-src", line))
                                style.addLayer(
                                    LineLayer("route-layer", "route-src").withProperties(
                                        lineColor("#2FA8F0"),
                                        lineWidth(4.5f)
                                    )
                                )
                            }
                        }
                    }

                    val currentStyle = map.style
                    if (loadedPackUri != activePackUri || currentStyle == null || !currentStyle.isFullyLoaded) {
                        loadedPackUri = activePackUri
                        map.setStyle(styleBuilder, applySources)
                    } else {
                        applySources(currentStyle)
                    }
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Status pill top-left when using online live map (no local PMTiles pack yet)
        if (activePackUri == null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .clip(DtnShapes.radiusFull)
                    .background(DtnColors.Surface2.copy(alpha = 0.88f))
                    .border(1.dp, DtnColors.BorderStrong, DtnShapes.radiusFull)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = "Live map (online) · Download area for offline",
                    style = DtnType.captionTag,
                    color = DtnColors.TextSecondary
                )
            }
        }

        // OSM & ORS Attribution (ODbL + CC-BY-SA 4.0)
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .clip(DtnShapes.radiusFull)
                .background(DtnColors.BgBase.copy(alpha = 0.78f))
                .padding(horizontal = 10.dp, vertical = 3.dp)
        ) {
            Text(
                text = stringResource(R.string.rescuer_attribution),
                style = DtnType.caption,
                color = DtnColors.TextSecondary
            )
        }
    }
}

