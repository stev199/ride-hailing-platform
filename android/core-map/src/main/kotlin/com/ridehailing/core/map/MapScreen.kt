package com.ridehailing.core.map

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory.circleColor
import org.maplibre.android.style.layers.PropertyFactory.circleOpacity
import org.maplibre.android.style.layers.PropertyFactory.circleRadius
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeColor
import org.maplibre.android.style.layers.PropertyFactory.circleStrokeWidth
import org.maplibre.android.style.sources.GeoJsonSource

/** One nearby-driver beacon marker on the map (absolute LatLng, already offset from the rider). */
data class BeaconMapMarker(val lat: Double, val lng: Double) {
    companion object {
        /**
         * GeoJSON FeatureCollection for the runtime-styled overlay (pure, JVM-tested):
         * Point features in [lng, lat] order per the GeoJSON spec, empty FeatureCollection
         * for an empty list (source.setGeoJson accepts it - no null shimming).
         */
        fun toGeoJson(markers: List<BeaconMapMarker>): String {
            val features = markers.joinToString(",") { m ->
                """{"type":"Feature","geometry":{"type":"Point","coordinates":[${m.lng},${m.lat}]}}"""
            }
            return """{"type":"FeatureCollection","features":[$features]}"""
        }
    }
}

/**
 * MapLibre map composable (P2-2). Wraps [MapView] with full lifecycle forwarding and
 * loads the self-hosted style from [MapConfig]. The map DEGRADES GRACEFULLY offline:
 * a failed style load is logged, never crashes, and the attribution widget stays visible
 * (ODbL attribution required wherever tiles are displayed).
 *
 * M-4c slice 3: [beaconMarkers] renders the nearby-driver overlay (GeoJSON source +
 * CircleLayer via runtime styling - NO annotations plugin dependency). The layer lives
 * on the CACHED style; when the style is offline-degraded the overlay simply never
 * attaches (the card aggregate still shows the count - honest v1).
 */
@Composable
fun MapScreen(
    config: MapConfig,
    modifier: Modifier = Modifier,
    beaconMarkers: List<BeaconMapMarker> = emptyList(),
    onMapReady: (MapLibreMap) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner: LifecycleOwner = LocalLifecycleOwner.current

    val mapView = remember(config) {
        MapLibre.getInstance(context)
        MapView(context).apply { onCreate(null) }
    }

    // The GeoJsonSource becomes non-null once the style is loaded; marker updates
    // re-fire on BOTH source availability and marker-list changes.
    var beaconSource by remember(config) { mutableStateOf<GeoJsonSource?>(null) }
    val markerGeoJson = remember(beaconMarkers) { BeaconMapMarker.toGeoJson(beaconMarkers) }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                Lifecycle.Event.ON_STOP -> mapView.onStop()
                Lifecycle.Event.ON_DESTROY -> {
                    mapView.onDestroy()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            // Compose may dispose the view without an ON_DESTROY pass through the owner
            // (e.g. replaced content): mirror the AndroidView teardown here.
            mapView.onDestroy()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { _ ->
            mapView.apply {
                getMapAsync { map ->
                    map.setStyle(config.styleUrl) { style ->
                        // Style load callback fires on success AND failure (null style):
                        // keep the camera setup regardless, attribution stays rendered.
                        if (style != null) {
                            beaconSource = attachBeaconLayer(style)
                        }
                    }
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(config.centerLat, config.centerLng))
                        .zoom(config.zoom)
                        .build()
                    onMapReady(map)
                }
            }
        },
    )

    LaunchedEffect(beaconSource, markerGeoJson) {
        beaconSource?.setGeoJson(markerGeoJson)
    }
}

/** Runtime-styled beacon overlay: one GeoJSON source + one CircleLayer, no plugin deps. */
private fun attachBeaconLayer(style: Style): GeoJsonSource {
    val source = GeoJsonSource(BEACON_SOURCE_ID)
    style.addSource(source)
    style.addLayer(
        CircleLayer(BEACON_LAYER_ID, BEACON_SOURCE_ID).withProperties(
            circleRadius(7f),
            circleColor("#1E88E5"),
            circleOpacity(0.85f),
            circleStrokeWidth(2f),
            circleStrokeColor("#FFFFFF"),
        ),
    )
    return source
}

private const val BEACON_SOURCE_ID = "mesh-beacon-markers"
private const val BEACON_LAYER_ID = "mesh-beacon-layer"
